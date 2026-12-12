package fr.fabien.piaille

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

const val MORCEAU = 24_000

/** Le cœur : file d'envoi, choix du chemin (direct ou relais), réception. Tout passe par un seul fil. */
class Moteur(val ctx: Context, val base: Base, val rtcPermis: Boolean = true) {
    private val fil = Executors.newSingleThreadScheduledExecutor { Thread(it, "moteur").apply { isDaemon = true } }
    var crypto = Crypto(base); private set
    val relais = RELAIS.map { Relais(it, this) }
    private val rtc = Rtc(this)
    val lan = Lan(this)
    val proche = Proche(this)
    val talkie by lazy { Talkie(this) }
    private val canaux = HashMap<String, MutableList<Canal>>()
    private val accuses = HashMap<String, MutableSet<String>>()
    private val attendus = LinkedHashMap<String, Pair<String, String>>()   // dépôt sur relais → (boîte, message)
    private val derniersTs = HashMap<String, Long>()
    @Volatile var actif = false; private set
    @Volatile var visible = false; private set
    @Volatile var ouverte: String? = null; private set

    /** Change à chaque nouveauté : les écrans se redessinent. */
    var version by mutableIntStateOf(0); private set
    /** Liaisons directes en cours : adresse → « direct par Wi-Fi »… */
    val directs = mutableStateMapOf<String, String>()
    /** Parmi elles, celles où le talkie-walkie est possible (Wi-Fi ou proximité). */
    val locaux = mutableStateMapOf<String, String>()
    /** Adresse → heure jusqu'à laquelle on affiche « écrit… ». */
    val ecrit = mutableStateMapOf<String, Long>()
    var surMessage: (Contact, Message?) -> Unit = { _, _ -> }

    fun faire(f: () -> Unit) { fil.execute { runCatching(f).onFailure { Log.w("piaille", it) } } }
    fun plusTard(ms: Long, f: () -> Unit) { fil.schedule({ runCatching(f).onFailure { Log.w("piaille", it) } }, ms, TimeUnit.MILLISECONDS) }
    fun change() { version++ }

    val nom get() = base["nom"] ?: ""
    /** Réglage : ne jamais rien déposer sur les relais, même chiffré. */
    var directSeul: Boolean
        get() = base["direct"] == "1"
        set(v) { base["direct"] = if (v) "1" else "0"; change(); faire { pomper() } }

    fun demarrer() = faire {
        if (actif || nom.isEmpty()) return@faire
        actif = true
        relais.forEach { it.ouvrir() }
        runCatching { lan.demarrer() }
        if (visible) lan.chercher(true)
        proche.regler()
        base.nettoyer()
        runCatching {
            ctx.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) = faire { relais.forEach { it.fermer(); it.rouvrir() }; lan.chercher(false); if (visible) lan.chercher(true) }
            })
        }
        fil.scheduleWithFixedDelay({ runCatching { if (base.perimes()) change(); if (!visible) rtc.reposer(); ecrit.entries.removeAll { it.value < System.currentTimeMillis() }; pomper() } }, 5, 20, TimeUnit.SECONDS)
        pomper()
    }

    fun visible(oui: Boolean) = faire {
        visible = oui
        if (!actif) return@faire
        lan.chercher(oui); proche.regler()
        if (oui) { relais.forEach { it.rouvrir() }; base.perimes(); change(); ouverte?.let { lus(it) } }
    }

    /** La conversation affichée à l'écran (ou null). */
    fun ouvrir(b: String?) = faire {
        ouverte = b
        if (b != null) { lus(b); if (canal(b) == null) rtc.appeler(b) }
    }

    private fun lus(b: String, force: Boolean = false) {
        if ((!visible && !force) || base.contact(b)?.etat == DEMANDE) return
        val ids = base.lireTout(b)
        if (ids.isNotEmpty()) { ids.chunked(50).forEach { expedier(b, JSONObject().put("t", "lu").put("ids", JSONArray(it))) }; change() }
    }

    /** Lu depuis la notification (téléphone ou Android Auto) : marque lu ET prévient l'autre. */
    fun marquerLu(b: String) = faire { lus(b, true) }

    // ---- liaisons directes ----
    fun canal(b: String): Canal? = canaux[b]?.lastOrNull { it.vivant }
    fun canalLocal(b: String): Canal? = canaux[b]?.lastOrNull { it.vivant && it.local }
    private fun majDirects(b: String) {
        val ami = base.contact(b)?.etat == AMI; val c = canal(b); val l = canalLocal(b)
        if (ami && c != null) directs[b] = c.genre else directs.remove(b)
        if (ami && l != null) locaux[b] = l.genre else locaux.remove(b)
        if (c == null) ecrit.remove(b)
    }
    fun canalOuvert(b: String, c: Canal) {
        val k = base.contact(b)
        if (k == null || k.etat == BLOQUE) { c.fermer(); return }
        canaux.getOrPut(b) { mutableListOf() }.add(c)
        majDirects(b)
        base.relancer(b); pomper()
    }

    fun canalFerme(b: String, c: Canal) {
        canaux[b]?.remove(c)
        majDirects(b)
    }

    // ---- paquets de service, signés (rendez-vous WebRTC, reconnaissance sur le Wi-Fi) ----
    fun paquet(c: Contact, o: JSONObject): ByteArray {
        val corps = o.put("pour", c.boite).put("ts", System.currentTimeMillis()).toString()
        val p = JSONObject().put("o", corps).put("cle", crypto.cle.serialize().b64()).put("sig", crypto.signer(corps.toByteArray()).b64())
        return byteArrayOf(1) + crypto.sceller(IdentityKey(c.cle), p.toString().toByteArray())
    }

    fun controle(b: String, o: JSONObject) {
        val c = base.contact(b) ?: return
        val evt = Relais.evenement(APPEL, b, paquet(c, o)).second
        relais.forEach { it.publier(evt) }
    }

    private fun lirePaquet(clair: ByteArray, par: Canal?) {
        val p = JSONObject(String(clair)); val corps = p.getString("o"); val cle = IdentityKey(p.getString("cle").deB64())
        if (!cle.publicKey.verifySignature(corps.toByteArray(), p.getString("sig").deB64())) return
        val o = JSONObject(corps); val de = boite(cle); val ts = o.getLong("ts")
        if (o.getString("pour") != crypto.maBoite) return
        val c = base.contact(de)
        if (c?.etat == BLOQUE) return
        if (o.getString("k") == "wifi") {
            (par as? Voisin)?.reconnu(c ?: Contact(de, "", cle.serialize(), DEMANDE, false, 0))
            return
        }
        // Vieux ou rejoué : on ignore (2 min de tolérance d'horloge).
        if (c == null || c.etat == DEMANDE || Math.abs(System.currentTimeMillis() - ts) > 120_000 || ts <= (derniersTs[de + o.getString("k")] ?: 0)) return
        derniersTs[de + o.getString("k")] = ts
        rtc.signal(de, o)
    }

    // ---- envoi ----
    private fun emballer(b: String, id: ByteArray, o: JSONObject, data: ByteArray): ByteArray {
        val j = o.toString().toByteArray()
        val clair = ByteBuffer.allocate(4 + j.size + data.size).putInt(j.size).put(j).put(data).array()
        val cle = IdentityKey(base.contact(b)!!.cle)
        return byteArrayOf(0) + crypto.sceller(cle, id + crypto.maBoite.deHex() + crypto.chiffrer(b, clair))
    }

    /** Met en file : réessayé jusqu'à l'accusé de réception. */
    private fun mettreEnFile(b: String, o: JSONObject, msg: String = "", data: ByteArray = ByteArray(0)) = base.ensemble {
        val id = hasard(8)
        base.envoyer(id.hex(), b, msg, emballer(b, id, o, data))
    }

    /** Envoi simple, sans nouvel essai (accusés, « écrit… »). */
    private fun expedier(b: String, o: JSONObject, directSeulement: Boolean = false) {
        val c = canal(b)
        if (c == null && (directSeulement || directSeul)) return
        val env = base.ensemble { emballer(b, hasard(8), o, ByteArray(0)) }
        if (c?.envoyer(env) == true || directSeulement || directSeul) return
        val evt = Relais.evenement(DEPOT, b, env).second
        relais.forEach { it.publier(evt) }
    }

    /** Annonce une prise de parole ; rend la liaison locale à utiliser, ou null si la personne n'est pas à portée. */
    fun talkieDebut(b: String, o: JSONObject): Canal? {
        val c = canalLocal(b) ?: return null
        if (base.contact(b)?.etat != AMI) return null
        return c.takeIf { it.envoyer(base.ensemble { emballer(b, hasard(8), o, ByteArray(0)) }) }
    }
    fun talkieRepondre(b: String, k: String) = expedier(b, JSONObject().put("t", "talkie").put("k", k), true)

    private var pompeA = Long.MAX_VALUE

    fun pomper() {
        if (!actif) return
        val rtcTente = HashSet<String>(); val patiente = HashSet<String>()
        var surRelais = 0
        for (e in base.aEnvoyer(30)) {
            val c = canal(e.boite)
            if (c != null && c.envoyer(e.env)) { base.reporter(e, 10_000, false); continue }
            if (System.currentTimeMillis() - e.date > GARDE_JOURS * 86400_000) {
                if (e.msg.isNotEmpty()) base.faire("UPDATE messages SET etat=$ECHEC WHERE boite=? AND id=? AND etat<$REMIS", e.boite, e.msg)
                base.faire("DELETE FROM envois WHERE rang=?", e.rang); change(); continue
            }
            val appelle = rtcTente.add(e.boite) && e.relais < 3 && rtc.appeler(e.boite)
            if (directSeul) { base.reporter(e, 15_000, false); continue }
            // Photo ou vocal : on laisse d'abord sa chance à la liaison directe.
            if (e.boite in patiente) continue
            if (appelle && base.grosEnvoi(e.boite)) { patiente.add(e.boite); base.faire("UPDATE envois SET prochain=? WHERE boite=?", System.currentTimeMillis() + 9000, e.boite); continue }
            if (surRelais >= 3) { base.faire("UPDATE envois SET prochain=? WHERE rang=?", System.currentTimeMillis() + 1500, e.rang); continue }
            val (id, evt) = Relais.evenement(DEPOT, e.boite, e.env)
            val n = relais.filter { it.connecte }.let { if (e.env.size > 8000) it.take(4) else it }.count { it.publier(evt) }
            if (n == 0) { base.reporter(e, 5000, false); continue }
            surRelais++
            attendus[id] = e.boite to e.msg
            if (attendus.size > 500) attendus.remove(attendus.keys.first())
            base.reporter(e, when (e.relais) { 0 -> 60_000L; 1 -> 900_000L; 2 -> 3 * 3600_000L; else -> 24 * 3600_000L }, true)
        }
        base.prochainEnvoi()?.let { p ->
            val quand = maxOf(p, System.currentTimeMillis() + 700)
            if (quand < pompeA || pompeA < System.currentTimeMillis()) { pompeA = quand; plusTard(quand - System.currentTimeMillis()) { pompeA = Long.MAX_VALUE; pomper() } }
        }
    }

    fun reponseRelais(id: String, ok: Boolean) {
        if (!ok) return
        val (b, msg) = attendus.remove(id) ?: return
        if (msg.isNotEmpty()) { base.avancer(b, msg, PARTI); change() }
    }

    // ---- réception ----
    fun duRelais(id: String, ts: Long, o: ByteArray) {
        if (id.length != 64 || !base.nouveau("r$id")) return
        val vu = base["vu"]?.toLong() ?: 0
        if (o.isNotEmpty() && o[0].toInt() == 0 && ts > vu && ts < System.currentTimeMillis() / 1000 + 600) base["vu"] = ts.toString()
        recevoir(o, null)
    }

    fun recevoir(o: ByteArray, par: Canal?) {
        if (o.size < 50) return
        val clair = crypto.ouvrir(o.copyOfRange(1, o.size)) ?: return
        if (o[0].toInt() == 1) { lirePaquet(clair, par); return }
        if (clair.size < 42) return
        val id = clair.copyOfRange(0, 8).hex(); val de = clair.copyOfRange(8, 40).hex()
        val c = base.contact(de)
        if (c?.etat == BLOQUE || de == crypto.maBoite) return
        if (!base.nouveau("$de$id")) { if (c != null) accuser(de, id); return }   // déjà reçu : l'accusé s'est perdu
        try {
            base.ensemble {
                val (brut, cle) = crypto.dechiffrer(de, clair.copyOfRange(40, clair.size))
                val n = ByteBuffer.wrap(brut).int; require(n in 2..brut.size - 4)
                traiter(de, JSONObject(String(brut, 4, n)), brut.copyOfRange(4 + n, brut.size), cle, id)
            }
        } catch (e: PasEncore) {
            // Arrivé avant la présentation, ou personne pas encore acceptée : rien n'est consommé ni confirmé.
            base.oublierRecu("$de$id")
            if (tenus.size < 60) tenus.add(de to o)
            return
        } catch (e: Exception) {
            if (e !is org.signal.libsignal.protocol.DuplicateMessageException) base.oublierRecu("$de$id")
            throw e
        }
        change()
    }

    private class PasEncore : Exception()
    private val tenus = mutableListOf<Pair<String, ByteArray>>()
    private fun rejouer(b: String) { val l = tenus.filter { it.first == b }; tenus.removeAll(l); l.forEach { x -> runCatching { recevoir(x.second, null) } } }

    private fun accuser(b: String, id: String) {
        val s = accuses.getOrPut(b) { mutableSetOf() }
        if (s.isEmpty()) plusTard(300) { val l = accuses.remove(b)?.toList().orEmpty(); if (l.isNotEmpty() && base.contact(b) != null) expedier(b, JSONObject().put("t", "ok").put("ids", JSONArray(l))) }
        s.add(id)
    }

    private fun JSONObject.ids() = optJSONArray("ids")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

    private fun traiter(de: String, o: JSONObject, data: ByteArray, cle: IdentityKey?, id: String) {
        val t = o.getString("t")
        var c = base.contact(de)
        if (t == "bonjour") {
            val n = o.optString("nom").trim().take(40).ifEmpty { "Sans nom" }
            if (c == null && cle != null) {
                base.ajouter(de, n, cle.serialize(), DEMANDE)
                surMessage(base.contact(de)!!, null); faire { rejouer(de) }
            } else if (c?.etat == ATTENTE) { base.modifier(de, "etat", AMI); majDirects(de); mettreEnFile(de, JSONObject().put("t", "oui").put("nom", nom)) }
            else if (c?.etat == AMI) { reprendre(de); mettreEnFile(de, JSONObject().put("t", "oui").put("nom", nom)) }
            if (base.contact(de) != null) accuser(de, id)
            return
        }
        if (c == null) throw PasEncore()
        if (t == "ok") { o.ids().forEach { x -> base.accuse(de, x)?.let { msg -> if (msg.isNotEmpty() && base.resteEnvoi(de, msg) == 0) base.avancer(de, msg, REMIS) } }; return }
        // Un inconnu pas encore accepté ne peut pas remplir le téléphone.
        if (c.etat == DEMANDE && (t == "bout" || t == "media" || base.combien(de) >= 30)) throw PasEncore()
        if (t != "tape" && t != "lu" && t != "talkie") accuser(de, id)
        if (c.etat == ATTENTE && t in listOf("oui", "txt", "media")) { base.modifier(de, "etat", AMI); c = base.contact(de)!!; majDirects(de); base.relancer(de); faire { pomper() } }
        when (t) {
            "oui", "nom" -> o.optString("nom").trim().take(40).let { if (it.isNotEmpty() && base["surnom-$de"] == null) base.modifier(de, "nom", it) }
            "lu" -> o.ids().forEach { base.avancer(de, it, LU) }
            "tape" -> ecrit[de] = System.currentTimeMillis() + 6000
            "talkie" -> if (c.etat == AMI) talkie.signal(c, o)
            "suppr" -> o.getString("id").let { if (base.message(de, it)?.moi == false) base.supprimer(de, it) }
            "reac" -> base.champ(de, o.getString("id"), "reaclui", o.optString("c").take(8))
            "eph" -> {
                base.modifier(de, "ephemere", o.optInt("s").coerceIn(0, 2_592_000))
                base.inserer(Message(hasard(8).hex(), de, false, "info", libelleEphemere(o.optInt("s"), c.nom), System.currentTimeMillis(), 11, 0, 0, true, "", "", ""))
            }
            "txt", "media" -> {
                ecrit.remove(de)
                val media = t == "media"; val n = o.optInt("n")
                require(!media || n in 1..400)
                // Heure de l'expéditeur, sauf si son horloge est en avance.
                val date = minOf(o.optLong("d"), System.currentTimeMillis())
                val m = Message(o.getString("id").take(32), de, false, if (media) (if (o.getString("m") == "voix") "voix" else "photo") else "txt", o.optString("c").take(20_000), date, 10, o.optInt("e").coerceIn(0, 2_592_000), o.optInt("du"), !media, o.optString("r").take(32), "", "")
                if (base.inserer(m, n)) {
                    if (media) base.recoller(de, m.id)
                    if (visible && ouverte == de) faire { lus(de) } else surMessage(c, m)
                }
            }
            "bout" -> {
                require(data.size <= MORCEAU && base.tailleMorceaux(de) < 2000)
                base.morceau(de, o.getString("id"), o.getInt("i"), data); base.recoller(de, o.getString("id"))
            }
        }
    }

    // ---- actions de l'utilisateur ----
    fun ajouter(i: Invitation, fin: (String) -> Unit = {}) = faire {
        val c = base.contact(i.boite)
        when {
            i.boite == crypto.maBoite -> fin("C'est ta propre invitation.")
            c?.etat == AMI -> fin("${c.nom} est déjà dans tes contacts.")
            c?.etat == DEMANDE -> { accepter(i.boite); fin("${c.nom} est ajouté à tes contacts.") }
            else -> {
                if (c?.etat == BLOQUE) base.oublier(i.boite)
                base.ensemble {
                    base.ajouter(i.boite, i.nom, i.cle.serialize(), ATTENTE)
                    crypto.ouvrirSession(i)
                    mettreEnFile(i.boite, JSONObject().put("t", "bonjour").put("nom", nom))
                }
                change(); pomper(); lan.chercher(false); if (visible) lan.chercher(true)
                fin("Invitation envoyée à ${i.nom}.")
            }
        }
    }

    fun accepter(b: String) = faire {
        base.modifier(b, "etat", AMI); mettreEnFile(b, JSONObject().put("t", "oui").put("nom", nom))
        majDirects(b)
        rejouer(b); change(); pomper(); rtc.appeler(b)
    }

    fun bloquer(b: String) = faire { base.modifier(b, "etat", BLOQUE); base.faire("DELETE FROM envois WHERE boite=?", b); canaux[b]?.toList()?.forEach { it.fermer() }; change() }
    fun debloquer(b: String) = faire { base.modifier(b, "etat", AMI); change() }
    fun oublier(b: String) = faire { canaux[b]?.toList()?.forEach { it.fermer() }; base.oublier(b); change() }

    private fun poster(b: String, m: Message, morceaux: Int) { base.inserer(m, morceaux); if (base.contact(b)?.etat == DEMANDE) accepter(b); change() }

    private fun couper(o: ByteArray) = o.indices.step(MORCEAU).map { o.copyOfRange(it, minOf(o.size, it + MORCEAU)) }

    private fun enFile(m: Message, parts: List<ByteArray> = emptyList()) {
        val o = JSONObject().put("id", m.id).put("d", m.date).put("e", m.ephemere)
        if (m.type == "txt") mettreEnFile(m.boite, o.put("t", "txt").put("c", m.corps).put("r", m.reponse), m.id)
        else mettreEnFile(m.boite, o.put("t", "media").put("m", m.type).put("n", parts.size).put("du", m.duree), m.id)
        parts.forEachIndexed { i, p -> mettreEnFile(m.boite, JSONObject().put("t", "bout").put("id", m.id).put("i", i), m.id, p) }
    }

    /** L'autre m'avait supprimé puis rajouté : ce qui attend a été chiffré pour l'ancienne session, illisible chez lui. On rechiffre. */
    private fun reprendre(b: String) {
        val l = base.enAttente(b); base.viderEnvois(b)
        l.mapNotNull { base.message(b, it) }.forEach { m -> if (m.type == "txt") enFile(m) else base.media(b, m.id)?.let { enFile(m, couper(it)) } }
        faire { pomper() }
    }

    fun ecrire(b: String, texte: String, reponse: String = "") = faire {
        val c = base.contact(b) ?: return@faire
        val m = Message(hasard(8).hex(), b, true, "txt", texte, System.currentTimeMillis(), EN_COURS, c.ephemere, 0, true, reponse, "", "")
        poster(b, m, 0)
        enFile(m)
        pomper()
    }

    fun media(b: String, genre: String, o: ByteArray, duree: Int = 0) = faire {
        val c = base.contact(b) ?: return@faire
        val parts = couper(o)
        val m = Message(hasard(8).hex(), b, true, genre, "", System.currentTimeMillis(), EN_COURS, c.ephemere, duree, true, "", "", "")
        base.media(b, m.id, o); poster(b, m, parts.size)
        enFile(m, parts)
        pomper()
    }

    private var tape = 0L
    fun tape(b: String) = faire { if (System.currentTimeMillis() - tape > 4000) { tape = System.currentTimeMillis(); expedier(b, JSONObject().put("t", "tape"), true) } }

    fun reagir(b: String, id: String, e: String) = faire { base.champ(b, id, "reacmoi", e); mettreEnFile(b, JSONObject().put("t", "reac").put("id", id).put("c", e)); change(); pomper() }

    fun supprimer(b: String, id: String, partout: Boolean) = faire {
        base.supprimer(b, id); base.faire("DELETE FROM envois WHERE boite=? AND msg=?", b, id)
        if (partout) { mettreEnFile(b, JSONObject().put("t", "suppr").put("id", id)); pomper() }
        change()
    }

    fun ephemere(b: String, s: Int) = faire {
        base.modifier(b, "ephemere", s); mettreEnFile(b, JSONObject().put("t", "eph").put("s", s))
        base.inserer(Message(hasard(8).hex(), b, false, "info", libelleEphemere(s, "Tu"), System.currentTimeMillis(), 11, 0, 0, true, "", "", ""))
        change(); pomper()
    }

    fun renommer(n: String) { val avant = nom; base["nom"] = n; change(); if (avant.isNotEmpty()) faire { base.contacts().filter { it.etat == AMI }.forEach { mettreEnFile(it.boite, JSONObject().put("t", "nom").put("nom", n)) }; pomper() } }
    fun surnom(b: String, n: String) = faire { base["surnom-$b"] = "1"; base.modifier(b, "nom", n); change() }
    fun verifier(b: String, oui: Boolean) = faire { base.modifier(b, "verifie", if (oui) 1 else 0); change() }
    fun viderConversation(b: String) = faire { base.viderMessages(b); change() }

    companion object {
        @Volatile private var unique: Moteur? = null
        fun get(ctx: Context): Moteur = unique ?: synchronized(this) {
            unique ?: Moteur(ctx.applicationContext, Base(ctx.applicationContext, "piaille.db", Coffre.cle(ctx))).also { unique = it; Notif.brancher(it) }
        }
        fun poser(m: Moteur) { unique = m }

        fun libelleEphemere(s: Int, qui: String) = "$qui ${if (qui == "Tu") "as" else "a"} " + if (s == 0) "coupé les messages éphémères" else "réglé les messages pour s'effacer après ${duree(s)}"
        fun duree(s: Int) = when (s) { 0 -> "Jamais"; 3600 -> "1 heure"; 86400 -> "1 jour"; 604800 -> "1 semaine"; else -> "${s / 60} min" }
    }
}
