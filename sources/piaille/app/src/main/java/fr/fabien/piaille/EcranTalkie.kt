package fr.fabien.piaille

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Talkie-walkie : on choisit à qui, on maintient le gros bouton, on parle. */
@Composable
fun EcranTalkie(a: MainActivity, b: String?) {
    val m = a.m; val w = m.talkie
    val amis = remember(m.version) { m.base.contacts().filter { it.etat == AMI } }
    var choix by remember(b) { mutableStateOf(b) }   // null = tout le monde à portée
    val portee = amis.filter { m.locaux[it.boite] != null }
    val cibles = portee.filter { choix == null || it.boite == choix }.map { it.boite }
    val ciblesA by rememberUpdatedState(cibles)
    var proche by remember { mutableStateOf(m.proche.permis()) }
    val permProche = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { proche = m.proche.permis(); m.proche.regler() }
    val permMicro = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val toc = LocalHapticFeedback.current
    DisposableEffect(Unit) { w.info = ""; a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); onDispose { w.lacher(); a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } }

    Column(Modifier.fillMaxSize()) {
        Entete("Talkie-walkie") { a.retour() }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp, 6.dp)) {
            Cible("Tous", choix == null, { choix = null }) { Box(Modifier.size(56.dp).clip(CircleShape).background(P.trait), Alignment.Center) { Icon(Icons.Rounded.Groups, null, tint = P.texte) } }
            amis.sortedByDescending { m.locaux[it.boite] != null }.forEach { c -> Cible(c.nom, choix == c.boite, { choix = c.boite }) { Avatar(c.nom, c.boite, 56.dp, m.locaux[c.boite] != null) } }
        }
        val entend = w.entend?.let { x -> amis.find { it.boite == x }?.nom ?: "Quelqu'un" }
        val actif = cibles.isNotEmpty() && entend == null
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            val onde = if (w.parle || entend != null) rememberInfiniteTransition(label = "onde").animateFloat(1f, 1.07f, infiniteRepeatable(tween(450), RepeatMode.Reverse), label = "onde").value else 1f
            Box(
                Modifier.size(230.dp).scale(onde).clip(CircleShape).then(if (entend != null) Modifier.background(P.vert) else if (actif) Modifier.background(DEGRADE) else Modifier.background(P.trait))
                    .semantics { contentDescription = "Maintenir pour parler" }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown()
                            if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { permMicro.launch(Manifest.permission.RECORD_AUDIO); return@awaitEachGesture }
                            if (!w.parler(ciblesA)) return@awaitEachGesture
                            toc.performHapticFeedback(HapticFeedbackType.LongPress)
                            try { do { val e = awaitPointerEvent() } while (e.changes.any { it.pressed }) } finally { w.lacher() }
                        }
                    }, Alignment.Center) {
                Icon(if (entend != null) Icons.AutoMirrored.Rounded.VolumeUp else Icons.Rounded.Mic, null, Modifier.size(96.dp), if (actif || entend != null) Color.White else P.gris)
            }
            Spacer(Modifier.height(26.dp))
            val nomChoix = amis.find { it.boite == choix }?.nom
            T(when {
                w.parle -> "Parle…"
                entend != null -> "$entend parle"
                cibles.isEmpty() -> if (nomChoix != null) "$nomChoix n'est pas à portée" else "Personne à portée"
                else -> "Maintiens pour parler"
            }, 22, true, modifier = Modifier.align(Alignment.CenterHorizontally))
            Spacer(Modifier.height(6.dp))
            Text(when {
                w.info.isNotEmpty() -> w.info
                cibles.isEmpty() -> "Il faut être sur le même Wi-Fi, ou tout près l'un de l'autre, avec Piaille ouverte."
                choix == null && cibles.size > 1 -> "${cibles.size} personnes t'entendront"
                else -> "${portee.first { it.boite == cibles[0] }.nom}, ${m.locaux[cibles[0]]}"
            }, color = P.gris, fontSize = 15.sp, textAlign = TextAlign.Center)
        }
        Carte(Modifier.padding(16.dp, 8.dp, 16.dp, 16.dp)) {
            Ligne(Icons.Rounded.Hearing, "Rester à l'écoute", "Entendre les autres même appli fermée, sauf en silencieux. Use un peu plus la batterie.", droite = { Switch(w.permanent, { w.permanent = it }) }) { w.permanent = !w.permanent }
            if (!proche) Ligne(Icons.Rounded.Bluetooth, "Activer la proximité", "Pour se parler sans Wi-Fi, par Bluetooth", couleur = P.accent) { permProche.launch(Proche.permissions().toTypedArray()) }
        }
    }
}

@Composable
private fun Cible(nom: String, choisie: Boolean, clic: () -> Unit, image: @Composable () -> Unit) =
    Column(Modifier.padding(4.dp).clip(RoundedCornerShape(20.dp)).background(if (choisie) P.carte else Color.Transparent).clickable(onClick = clic).padding(8.dp).width(72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        image(); Spacer(Modifier.height(6.dp)); T(nom, 14, choisie, lignes = 1)
    }
