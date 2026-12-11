package fr.fabien.piaille

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

sealed interface Ecran
data object Liste : Ecran
data object Ajouter : Ecran
data object Reglages : Ecran
data class TalkieWalkie(val b: String?) : Ecran
data class Discussion(val b: String) : Ecran
data class Fiche(val b: String) : Ecran

class MainActivity : ComponentActivity() {
    lateinit var m: Moteur
    val pile = mutableStateListOf<Ecran>(Liste)
    var verrouille by mutableStateOf(false)
    var recue by mutableStateOf<Invitation?>(null)
    private var sortie = 0L
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        enableEdgeToEdge()
        m = Moteur.get(this)
        Notif.canaux(this)
        verrouille = m.base["verrou"] == "1"
        protegerEcran()
        lancer(); recevoir(intent)
        setContent { Theme { Box(Modifier.fillMaxSize().safeDrawingPadding()) { Appli(this@MainActivity) } } }
    }

    /** Passage clair/sombre : remet les icônes de la barre d'état dans la bonne couleur. */
    override fun onConfigurationChanged(c: android.content.res.Configuration) { super.onConfigurationChanged(c); enableEdgeToEdge() }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); recevoir(i) }

    private fun recevoir(i: Intent?) {
        i?.getStringExtra("boite")?.let { b -> if (m.base.contact(b) != null) { pile.clear(); pile.add(Liste); pile.add(Discussion(b)) } }
        i?.getStringExtra("talkie")?.let { b -> if (m.base.contact(b) != null) { pile.clear(); pile.add(Liste); pile.add(TalkieWalkie(b)); getSystemService(android.app.NotificationManager::class.java).cancel(b, 3) } }
        i?.data?.toString()?.let { Invitation.lire(it) }?.let { recue = it }
    }

    override fun onStart() {
        super.onStart()
        if (sortie > 0 && SystemClock.elapsedRealtime() - sortie > 30_000 && m.base["verrou"] == "1") verrouille = true
        m.visible(true)
        if (verrouille) deverrouiller()
    }

    override fun onStop() { super.onStop(); sortie = SystemClock.elapsedRealtime(); m.talkie.lacher(); m.visible(false) }

    /** Démarre l'écoute dès que le nom est choisi. */
    fun lancer() {
        if (m.nom.isEmpty()) return
        m.demarrer(); Veille.lancer(this)
        if (Build.VERSION.SDK_INT >= 33) permission.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    fun veilleLibre() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife")
    fun libererVeille() { runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } }

    fun dire(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    fun protegerEcran() { if (m.base["verrou"] == "1") window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }

    fun deverrouiller() {
        val p = BiometricPrompt.Builder(this).setTitle("Ouvrir Piaille")
        if (Build.VERSION.SDK_INT >= 30) p.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        else @Suppress("DEPRECATION") p.setDeviceCredentialAllowed(true)
        runCatching {
            p.build().authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult?) { verrouille = false }
            })
        }
    }

    fun aller(e: Ecran) { pile.add(e) }
    fun retour() { if (pile.size > 1) pile.removeAt(pile.lastIndex) }
}

@Composable
fun Appli(a: MainActivity) {
    val m = a.m
    val vide = remember(m.version) { m.nom.isEmpty() }
    if (a.verrouille) { EcranVerrou(a); return }
    if (vide) { EcranBienvenue(a); return }
    BackHandler(a.pile.size > 1) { a.retour() }
    val e = a.pile.last()
    LaunchedEffect(e) { m.ouvrir((e as? Discussion)?.b); if (e is Discussion) Notif.effacer(a, e.b) }
    when (e) {
        Liste -> EcranListe(a)
        Ajouter -> EcranAjouter(a)
        Reglages -> EcranReglages(a)
        is Discussion -> key(e.b) { EcranDiscussion(a, e.b) }
        is TalkieWalkie -> EcranTalkie(a, e.b)
        is Fiche -> EcranFiche(a, e.b)
    }
    a.recue?.let { i -> DemandeAjout(a, i) }
}
