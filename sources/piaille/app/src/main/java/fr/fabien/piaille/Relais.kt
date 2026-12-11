package fr.fabien.piaille

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Relais publics et indépendants (réseau Nostr) : boîtes aux lettres qui ne voient passer que du chiffré. */
val RELAIS = listOf("wss://nos.lol", "wss://relay.primal.net", "wss://nostr.mom", "wss://relay.snort.social", "wss://nostr.data.haus", "wss://relay.ditto.pub")
const val DEPOT = 1059      // gardé par le relais jusqu'au retour du destinataire
const val APPEL = 21059     // jamais gardé : sert à établir la liaison directe
const val GARDE_JOURS = 14L

class Relais(private val url: String, private val m: Moteur) : WebSocketListener() {
    @Volatile var connecte = false; private set
    private var ws: WebSocket? = null
    private var echecs = 0
    private var prevu = false
    val nom get() = url.removePrefix("wss://")

    fun ouvrir() { if (ws == null) { ws = HTTP.newWebSocket(Request.Builder().url(url).build(), this) } }
    fun fermer() { val w = ws; ws = null; connecte = false; w?.cancel() }
    fun rouvrir() { echecs = 0; if (!connecte) { fermer(); ouvrir() } }
    fun publier(evt: String) = connecte && ws?.send(evt) == true

    override fun onOpen(w: WebSocket, r: Response) = m.faire {
        if (w !== ws) return@faire
        connecte = true; echecs = 0
        val depuis = (m.base["vu"]?.toLong() ?: 0L).let { if (it == 0L) System.currentTimeMillis() / 1000 - GARDE_JOURS * 86400 else it - 2 * 86400 }
        fun filtre(k: Int, s: Long) = JSONObject().put("kinds", JSONArray(listOf(k))).put("#p", JSONArray(listOf(m.crypto.maBoite))).put("since", s)
        w.send(JSONArray().put("REQ").put("p").put(filtre(DEPOT, depuis)).put(filtre(APPEL, System.currentTimeMillis() / 1000 - 60)).toString())
        m.change(); m.pomper()
    }

    override fun onMessage(w: WebSocket, text: String) {
        val a = runCatching { JSONArray(text) }.getOrNull() ?: return
        when (a.optString(0)) {
            "EVENT" -> a.optJSONObject(2)?.let { e ->
                val o = runCatching { e.getString("content").deB64() }.getOrNull() ?: return
                m.faire { m.duRelais(e.optString("id"), e.optLong("created_at"), o) }
            }
            "OK" -> m.faire { m.reponseRelais(a.optString(1), a.optBoolean(2)) }
        }
    }

    override fun onClosing(w: WebSocket, code: Int, reason: String) { w.close(1000, null); perdu(w) }
    override fun onFailure(w: WebSocket, t: Throwable, r: Response?) = perdu(w)
    private fun perdu(w: WebSocket) = m.faire {
        if (w !== ws) return@faire
        ws = null; connecte = false; m.change()
        if (!prevu) { prevu = true; m.plusTard(minOf(300_000L, 3000L shl minOf(echecs++, 7))) { prevu = false; if (m.actif) ouvrir() } }
    }

    companion object {
        private val HTTP by lazy { OkHttpClient.Builder().pingInterval(55, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).build() }

        /** Rend (identifiant, texte à envoyer au relais). */
        fun evenement(genre: Int, pour: String, contenu: ByteArray): Pair<String, String> {
            val k = Schnorr.Cle(); val t = System.currentTimeMillis() / 1000; val pub = k.pub.hex(); val c = contenu.b64(); val fin = t + GARDE_JOURS * 86400
            // Écrit à la main : la norme exige cette forme exacte pour calculer l'identifiant.
            val tags = """[["p","$pour"],["expiration","$fin"]]"""
            val id = sha256("""[0,"$pub",$t,$genre,$tags,"$c"]""".toByteArray())
            return id.hex() to """["EVENT",{"id":"${id.hex()}","pubkey":"$pub","created_at":$t,"kind":$genre,"tags":$tags,"content":"$c","sig":"${k.signer(id).hex()}"}]"""
        }
    }
}
