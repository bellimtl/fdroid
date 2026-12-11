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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "fr-w411dp-h891dp-xhdpi")
class EcransTest : Ecrans() {
    @Test fun ecransClairs() = ecrans("")
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "fr-w411dp-h891dp-night-xhdpi")
class EcransNuitTest : Ecrans() {
    @Test fun ecransSombres() = ecrans("-sombre")
}

abstract class Ecrans {
    @get:Rule val r = createEmptyComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun moteur(n: String) = Moteur(ctx, Base(ctx, "$n.db", hasard(32)), false).also { it.base["nom"] = n }
    private lateinit var sc: ActivityScenario<MainActivity>
    private fun image(n: String) { r.waitForIdle(); sc.onActivity { a -> val v = a.window.decorView; val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(android.graphics.Canvas(b)); File("build/essais").mkdirs(); File("build/essais/$n.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } } }

    fun ecrans(suffixe: String) {
        val m = moteur(""); m.base.faire("DELETE FROM kv WHERE k='nom'"); Moteur.poser(m)
        ActivityScenario.launch(MainActivity::class.java).use { s -> sc = s
            r.onNodeWithText("Commencer").assertExists(); image("1-accueil$suffixe")
            r.onNode(hasSetTextAction()).performTextInput("Alice"); r.onNodeWithText("Commencer").performClick()
            r.onNodeWithText("Invite quelqu'un").assertExists()
            val c = moteur("Z"); val d = moteur("Y"); val b = c.crypto.maBoite; val t = System.currentTimeMillis()
            m.base.ajouter(b, "Camille", c.crypto.cle.serialize(), AMI); m.base.ajouter(d.crypto.maBoite, "Nadir", d.crypto.cle.serialize(), DEMANDE)
            fun msg(id: String, moi: Boolean, x: String, i: Int, type: String = "txt", rep: String = "") = m.base.inserer(Message(id, b, moi, type, x, t - 600_000 + i * 60_000, if (moi) LU else 10, 0, 14, true, rep, "", ""))
            msg("1", false, "Coucou ! Tu viens dimanche ?", 0); msg("2", false, "On fait un barbecue", 1); msg("3", true, "Avec plaisir, j'apporte le dessert", 2, rep = "1"); msg("4", true, "", 3, "voix"); msg("5", false, "Génial", 4); m.base.champ(b, "3", "reaclui", "❤️")
            r.runOnUiThread { m.change() }
            r.onNodeWithText("Accepter").assertExists(); image("2-liste$suffixe")
            r.onNodeWithText("Camille").performClick(); r.onNodeWithText("On fait un barbecue").assertExists(); image("3-discussion$suffixe")
            r.onNode(hasSetTextAction()).performTextInput("À dimanche"); r.onNodeWithContentDescription("Envoyer").performClick()
            r.onNodeWithText("Génial").performTouchInput { longClick() }; r.onNodeWithText("Copier").assertExists(); s.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            s.onActivity { it.aller(Fiche(b)) }; r.onNodeWithText("Code de sécurité").assertExists(); image("4-fiche$suffixe"); s.onActivity { it.retour(); it.retour(); it.aller(Ajouter) }
            r.onNodeWithText("Scanner un QR code").assertExists(); image("5-ajouter$suffixe"); s.onActivity { it.retour(); it.aller(Reglages) }
            r.onNodeWithText("Direct seulement").assertExists(); image("6-reglages$suffixe")
            s.onActivity { it.retour(); it.aller(TalkieWalkie(null)) }; r.onNodeWithText("Personne à portée").assertExists(); image("7-talkie$suffixe")
        }
    }
}
