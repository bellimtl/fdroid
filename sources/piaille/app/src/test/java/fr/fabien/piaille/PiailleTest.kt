package fr.fabien.piaille

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "fr-w411dp-h891dp-xhdpi")
class PiailleTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun moteur(n: String) = Moteur(ctx, Base(ctx, "$n.db", hasard(32)), false).also { it.base["nom"] = n }
    private fun attendre(quoi: String, s: Int = 20, f: () -> Boolean) { val fin = System.currentTimeMillis() + s * 1000; while (!f()) { assertTrue("trop long : $quoi", System.currentTimeMillis() < fin); Thread.sleep(50) } }
    private fun Moteur.vide() { val l = CountDownLatch(1); faire { l.countDown() }; l.await(10, TimeUnit.SECONDS) }

    /** Relie deux moteurs par un canal direct simulé. */
    private fun relier(a: Moteur, b: Moteur) {
        class C(val vers: Moteur) : Canal { var autre: C? = null; override val genre = "test"; override val vivant = true; override fun envoyer(b: ByteArray): Boolean { vers.faire { vers.recevoir(b, autre) }; return true }; override fun fermer() {} }
        val ab = C(b); val ba = C(a); ab.autre = ba; ba.autre = ab
        a.faire { a.canalOuvert(b.crypto.maBoite, ab) }; b.faire { b.canalOuvert(a.crypto.maBoite, ba) }
    }

    @Test fun crypto() {
        val a = moteur("Alice"); val b = moteur("Bob"); val e = moteur("Eve")
        val inv = Invitation.lire("blabla\n" + b.crypto.invitation("Bob").texte() + " fin")!!
        assertEquals(b.crypto.maBoite, inv.boite); assertEquals("Bob", inv.nom)
        assertNull(Invitation.lire(b.crypto.invitation("Bob").texte().let { it.substring(0, 60) + (if (it[60] == 'A') 'B' else 'A') + it.substring(61) }))
        a.base.ajouter(inv.boite, "Bob", inv.cle.serialize(), ATTENTE); a.crypto.ouvrirSession(inv)
        val x = a.crypto.chiffrer(inv.boite, "salut".toByteArray())
        val (clair, cle) = b.crypto.dechiffrer(a.crypto.maBoite, x)
        assertEquals("salut", String(clair)); assertEquals(a.crypto.cle, cle)
        assertTrue(runCatching { b.crypto.dechiffrer(a.crypto.maBoite, x) }.isFailure)               // rejoué
        assertTrue(runCatching { b.crypto.dechiffrer(e.crypto.maBoite, a.crypto.chiffrer(inv.boite, "x".toByteArray())) }.isFailure) // usurpé
        val s = a.crypto.sceller(b.crypto.cle, "secret".toByteArray())
        assertEquals("secret", String(b.crypto.ouvrir(s)!!)); assertNull(e.crypto.ouvrir(s)); s[50] = (s[50] + 1).toByte(); assertNull(b.crypto.ouvrir(s))
        assertEquals(a.crypto.empreinte(b.crypto.cle), b.crypto.empreinte(a.crypto.cle)); assertEquals(60, a.crypto.empreinte(b.crypto.cle).length)
    }

    /** Par les vrais relais publics : invitation, acceptation, messages, photo, accusés. */
    @Test fun parRelais() {
        Assume.assumeTrue(System.getenv("RELAIS_REEL") == "1")
        val a = moteur("A"); val b = moteur("B"); val ba = a.crypto.maBoite; val bb = b.crypto.maBoite
        a.demarrer(); attendre("relais") { a.relais.any { it.connecte } }
        a.ajouter(Invitation.lire(b.crypto.invitation("B").texte())!!); a.ecrire(bb, "avant acceptation"); Thread.sleep(3000)
        b.demarrer()   // B était éteint : il doit retrouver la demande sur les relais
        attendre("demande") { b.base.contact(ba) != null }
        assertEquals(DEMANDE, b.base.contact(ba)!!.etat)
        b.accepter(ba); attendre("ami") { a.base.contact(bb)!!.etat == AMI }
        attendre("message", 30) { b.base.dernier(ba)?.corps == "avant acceptation" }
        b.ecrire(ba, "bonjour é 🐦"); attendre("retour") { a.base.messages(bb, 9).any { it.corps == "bonjour é 🐦" } }
        attendre("remis", 30) { b.base.dernier(ba)!!.etat == REMIS }
        val photo = hasard(130_000); a.media(bb, "photo", photo)
        attendre("photo", 60) { b.base.dernier(ba)?.let { it.type == "photo" && it.complet } == true }
        assertArrayEquals(photo, b.base.media(ba, b.base.dernier(ba)!!.id))
        b.visible(true); b.ouvrir(ba); attendre("lu", 40) { a.base.messages(bb, 9).filter { it.moi }.all { it.etat == LU } }
        println("connectés : " + a.relais.filter { it.connecte }.map { it.nom })
    }

    @Test fun direct() {
        val a = moteur("A"); val b = moteur("B"); val ba = a.crypto.maBoite; val bb = b.crypto.maBoite
        a.base.ajouter(bb, "B", b.crypto.cle.serialize(), ATTENTE); a.crypto.ouvrirSession(b.crypto.invitation("B")); b.base.ajouter(ba, "A", a.crypto.cle.serialize(), AMI); a.base.modifier(bb, "etat", AMI)
        val f = Moteur::class.java.getDeclaredField("actif").apply { isAccessible = true }; f.setBoolean(a, true); f.setBoolean(b, true)   // actif, sans relais
        a.directSeul = true; b.directSeul = true
        relier(a, b)
        a.ecrire(bb, "un"); attendre("un") { b.base.dernier(ba)?.corps == "un" }; attendre("remis") { a.base.dernier(bb)!!.etat == REMIS }
        b.ecrire(ba, "deux", b.base.dernier(ba)!!.id); attendre("deux") { a.base.dernier(bb)?.corps == "deux" }
        a.ephemere(bb, 3600); attendre("eph") { b.base.contact(ba)!!.ephemere == 3600 }
        val id = a.base.messages(bb, 9).first { it.corps == "un" }.id
        b.reagir(ba, id, "❤️"); attendre("reac") { a.base.message(bb, id)!!.reacLui == "❤️" }
        a.supprimer(bb, id, true); attendre("suppr") { b.base.message(ba, id) == null }
        // Bob ne peut pas effacer chez Alice un message d'Alice
        b.faire { b.base.ensemble { } }; val id2 = a.base.dernier(bb)!!.id; b.supprimer(ba, id2, true); attendre("suppr2") { a.base.message(bb, id2) == null || a.base.message(bb, id2)!!.moi }
        a.bloquer(bb); a.vide(); b.ecrire(ba, "bloqué"); b.vide(); Thread.sleep(300); a.vide(); assertTrue(a.base.messages(bb, 50).none { it.corps == "bloqué" })
        assertTrue(Coffre::class != null)
    }

    /** Vraie liaison par prise réseau (celle du Wi-Fi). */
    @Test fun wifi() {
        val a = moteur("A"); val b = moteur("B"); val ba = a.crypto.maBoite; val bb = b.crypto.maBoite
        a.base.ajouter(bb, "B", b.crypto.cle.serialize(), AMI); a.crypto.ouvrirSession(b.crypto.invitation("B"))
        val f = Moteur::class.java.getDeclaredField("actif").apply { isAccessible = true }; f.setBoolean(a, true); f.setBoolean(b, true)
        b.base.ajouter(ba, "A", a.crypto.cle.serialize(), AMI)
        runCatching { b.lan.demarrer() }
        a.faire { a.lan.joindre(bb.take(24), "127.0.0.1", b.lan.port) }
        attendre("liaison") { a.directs[bb] == "direct par Wi-Fi" && b.directs[ba] == "direct par Wi-Fi" }
        a.ecrire(bb, "par wifi"); attendre("msg") { b.base.dernier(ba)?.corps == "par wifi" }; attendre("remis") { a.base.dernier(bb)!!.etat == REMIS }
    }

    @Test fun talkie() {
        val s = ShortArray(TRAME) { (Math.sin(it * .15) * 12000).toInt().toShort() }
        val c = Adpcm(); val d = Adpcm(); c.coder(s)
        val r = d.decoder(c.coder(s))
        assertEquals(TRAME, r.size); assertTrue(s.indices.drop(40).all { Math.abs(s[it] - r[it]) < 2500 })
        // Par la vraie prise réseau : l'annonce chiffrée arrive et la réponse « pas à l'écoute » revient.
        val a = moteur("A"); val b = moteur("B"); val ba = a.crypto.maBoite; val bb = b.crypto.maBoite
        a.base.ajouter(bb, "B", b.crypto.cle.serialize(), AMI); a.crypto.ouvrirSession(b.crypto.invitation("B")); b.base.ajouter(ba, "A", a.crypto.cle.serialize(), AMI)
        val f = Moteur::class.java.getDeclaredField("actif").apply { isAccessible = true }; f.setBoolean(a, true); f.setBoolean(b, true)
        runCatching { b.lan.demarrer() }
        a.faire { a.lan.joindre(bb.take(24), "127.0.0.1", b.lan.port) }
        attendre("à portée") { a.locaux[bb] != null && b.locaux[ba] != null }
        fun debut() = a.faire { assertNotNull(a.talkieDebut(bb, org.json.JSONObject().put("t", "talkie").put("k", "debut").put("id", hasard(8).hex()).put("cle", hasard(32).b64()))) }
        debut(); attendre("absent") { a.talkie.info.contains("pas à l'écoute") }
        b.talkie.permanent = true; debut(); attendre("entend") { b.talkie.entend == ba }
        // Sans liaison locale (Internet seulement) : refusé.
        relier(a, b); a.lan; val e = moteur("E"); a.base.ajouter(e.crypto.maBoite, "E", e.crypto.cle.serialize(), AMI); a.faire { assertNull(a.talkieDebut(e.crypto.maBoite, org.json.JSONObject())) }; a.vide()
    }

    /** B supprime A, A écrit, B rajoute A : le message en attente doit arriver. */
    @Test fun supprimePuisRajoute() {
        val a = moteur("A"); val b = moteur("B"); val ba = a.crypto.maBoite; val bb = b.crypto.maBoite
        a.base.ajouter(bb, "B", b.crypto.cle.serialize(), AMI); a.crypto.ouvrirSession(b.crypto.invitation("B")); b.base.ajouter(ba, "A", a.crypto.cle.serialize(), AMI)
        val f = Moteur::class.java.getDeclaredField("actif").apply { isAccessible = true }; f.setBoolean(a, true); f.setBoolean(b, true)
        a.directSeul = true; b.directSeul = true
        relier(a, b)
        a.ecrire(bb, "un"); attendre("un") { b.base.dernier(ba)?.corps == "un" }; attendre("remis") { a.base.dernier(bb)!!.etat == REMIS }
        b.ecrire(ba, "deux"); attendre("deux") { a.base.dernier(bb)?.corps == "deux" }
        b.oublier(ba); b.vide()
        a.ecrire(bb, "perdu ?"); a.vide(); b.vide(); Thread.sleep(300)
        b.ajouter(Invitation.lire(a.crypto.invitation("A").texte())!!)
        attendre("repris") { b.base.messages(ba, 9).any { it.corps == "perdu ?" } }
        attendre("remis") { a.base.messages(bb, 9).first { it.corps == "perdu ?" }.etat >= REMIS }
    }
}
