package fr.fabien.piaille

import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

fun heure(t: Long): String = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date(t))
fun jour(t: Long): String {
    val c = Calendar.getInstance().apply { listOf(Calendar.HOUR_OF_DAY, Calendar.MINUTE, Calendar.SECOND, Calendar.MILLISECOND).forEach { set(it, 0) } }
    if (t >= c.timeInMillis) return "Aujourd'hui"
    c.add(Calendar.DAY_OF_YEAR, -1); if (t >= c.timeInMillis) return "Hier"
    c.add(Calendar.DAY_OF_YEAR, -5)
    return SimpleDateFormat(if (t >= c.timeInMillis) "EEEE" else "d MMMM yyyy", Locale.FRANCE).format(Date(t)).replaceFirstChar { it.uppercase() }
}

@Composable
fun Logo(taille: Int) = Box(Modifier.size(taille.dp).clip(RoundedCornerShape((taille * .3).dp)).background(DEGRADE), Alignment.Center) {
    Icon(painterResource(R.drawable.ic_notif), null, Modifier.size((taille * .62).dp), Color.White)
}

@Composable
fun champs() = OutlinedTextFieldDefaults.colors(focusedBorderColor = P.accent, unfocusedBorderColor = P.trait, focusedContainerColor = P.carte, unfocusedContainerColor = P.carte, cursorColor = P.accent)

@Composable
fun EcranVerrou(a: MainActivity) = Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
    Logo(96); Spacer(Modifier.height(28.dp)); Bouton("Déverrouiller", Icons.Rounded.Fingerprint) { a.deverrouiller() }
}

@Composable
fun EcranBienvenue(a: MainActivity) = Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(28.dp), Arrangement.Center) {
    var n by remember { mutableStateOf("") }
    Logo(88); Spacer(Modifier.height(26.dp))
    T("Piaille", 40, true); T("Vos messages, lisibles par vous seuls.", 18, couleur = P.gris)
    Spacer(Modifier.height(34.dp))
    OutlinedTextField(n, { n = it.take(40) }, Modifier.fillMaxWidth(), placeholder = { T("Ton prénom", couleur = P.gris) }, singleLine = true, shape = RoundedCornerShape(20.dp), colors = champs())
    Spacer(Modifier.height(16.dp))
    Bouton("Commencer", actif = n.isNotBlank(), modifier = Modifier.fillMaxWidth()) { a.m.renommer(n.trim()); a.lancer() }
    Spacer(Modifier.height(18.dp))
    T("Pas de compte, pas de numéro. Tes clés restent dans ce téléphone : si tu désinstalles Piaille, tes messages sont perdus.", 14, couleur = P.gris)
}

@Composable
fun EcranListe(a: MainActivity) {
    val m = a.m
    val contacts = remember(m.version) { m.base.contacts() }
    val demandes = contacts.filter { it.etat == DEMANDE }; val autres = contacts.filter { it.etat == AMI || it.etat == ATTENTE }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 100.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(20.dp, 18.dp, 12.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    T("Piaille", 32, true, modifier = Modifier.weight(1f))
                    if (m.relais.none { it.connecte }) T("Hors ligne", 13, couleur = P.gris)
                    if (contacts.any { it.etat == AMI }) IconButton({ a.aller(TalkieWalkie(null)) }) { Icon(Icons.Rounded.Sensors, "Talkie-walkie", tint = if (m.locaux.isNotEmpty()) P.vert else P.gris) }
                    IconButton({ a.aller(Reglages) }) { Icon(Icons.Rounded.Settings, "Réglages", tint = P.gris) }
                }
            }
            items(demandes, { "d" + it.boite }) { c ->
                Carte(Modifier.padding(16.dp, 6.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(c.nom, c.boite, 46.dp); Spacer(Modifier.width(14.dp))
                            Column { T(c.nom, 17, true); T("veut t'écrire", 14, couleur = P.gris) }
                        }
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Bouton("Refuser", plein = false, modifier = Modifier.weight(1f)) { m.oublier(c.boite) }
                            Bouton("Accepter", modifier = Modifier.weight(1f)) { m.accepter(c.boite); a.aller(Discussion(c.boite)) }
                        }
                    }
                }
            }
            items(autres, { it.boite }) { c ->
                val d = remember(m.version) { m.base.dernier(c.boite) }; val n = remember(m.version) { m.base.nonLus(c.boite) }
                Row(Modifier.fillMaxWidth().clickable { a.aller(Discussion(c.boite)) }.padding(20.dp, 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(c.nom, c.boite, 54.dp, m.directs[c.boite] != null); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        T(c.nom, 17, true, lignes = 1)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (d != null && d.moi) { Coches(d.etat, P.gris, if (d.etat == LU) P.accent else P.gris); Spacer(Modifier.width(4.dp)) }
                            T(when { m.ecrit[c.boite] != null -> "écrit…"; d != null -> Notif.apercu(d); c.etat == ATTENTE -> "Invitation envoyée, en attente"; else -> "Dis bonjour" }, 15, couleur = if (n > 0 || m.ecrit[c.boite] != null) P.texte else P.gris, lignes = 1)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        if (d != null) T(jour(d.date).let { if (it == "Aujourd'hui") heure(d.date) else it }, 13, couleur = if (n > 0) P.accent else P.gris)
                        if (n > 0) { Spacer(Modifier.height(4.dp)); Box(Modifier.defaultMinSize(24.dp, 24.dp).clip(CircleShape).background(DEGRADE).padding(horizontal = 7.dp), Alignment.Center) { T("$n", 13, true, Color.White) } }
                    }
                }
            }
            if (contacts.none { it.etat != BLOQUE }) item {
                Column(Modifier.fillMaxWidth().padding(32.dp, 70.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Logo(84); Spacer(Modifier.height(22.dp))
                    T("Invite quelqu'un", 22, true); Spacer(Modifier.height(6.dp))
                    Text("Montre-lui ton QR code ou envoie-lui ton invitation.", color = P.gris, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(22.dp)); Bouton("Ajouter un contact", Icons.Rounded.PersonAdd) { a.aller(Ajouter) }
                }
            }
        }
        if (contacts.any { it.etat != BLOQUE }) Box(Modifier.align(Alignment.BottomEnd).padding(20.dp).size(62.dp).clip(RoundedCornerShape(22.dp)).background(DEGRADE).clickable { a.aller(Ajouter) }, Alignment.Center) {
            Icon(Icons.Rounded.PersonAdd, "Ajouter un contact", tint = Color.White)
        }
    }
}

@Composable
fun DemandeAjout(a: MainActivity, i: Invitation) = AlertDialog({ a.recue = null },
    { TextButton({ a.recue = null; a.m.ajouter(i) { a.dire(it) }; a.pile.clear(); a.pile.add(Liste) }) { Text("Ajouter") } },
    dismissButton = { TextButton({ a.recue = null }) { Text("Annuler") } },
    title = { T("Ajouter ${i.nom} ?", 20, true) }, text = { T("${i.nom} recevra ta demande et pourra te répondre.", 15) })

@Composable
fun EcranAjouter(a: MainActivity) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
    val texte = remember { a.m.crypto.invitation(a.m.nom).texte() }
    val qr = remember {
        val b = QRCodeWriter().encode(texte, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
        val k = 10
        android.graphics.Bitmap.createBitmap(b.width * k, b.height * k, android.graphics.Bitmap.Config.ARGB_8888).apply { for (x in 0 until width) for (y in 0 until height) setPixel(x, y, if (b[x / k, y / k]) 0xFF2A1A22.toInt() else -1) }.asImageBitmap()
    }
    fun trouver(t: String?) { val i = t?.let { Invitation.lire(it) }; if (i == null) a.dire("Pas d'invitation Piaille trouvée.") else a.recue = i }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> if (r.contents != null) trouver(r.contents) }
    Entete("Ajouter un contact") { a.retour() }
    Column(Modifier.padding(20.dp, 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(30.dp)).background(DEGRADE).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(qr, "Mon QR code", Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(22.dp)).background(Color.White).padding(18.dp))
            Spacer(Modifier.height(14.dp)); T(a.m.nom, 20, true, Color.White); T("À scanner avec Piaille", 14, couleur = Color.White)
        }
        Spacer(Modifier.height(18.dp))
        Bouton("Scanner un QR code", Icons.Rounded.QrCodeScanner, modifier = Modifier.fillMaxWidth()) {
            scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("").setBeepEnabled(false).setOrientationLocked(false))
        }
        Spacer(Modifier.height(10.dp))
        Bouton("Envoyer mon invitation", Icons.Rounded.Share, false, modifier = Modifier.fillMaxWidth()) {
            a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Écris-moi sur Piaille ! Copie ce message en entier, puis dans Piaille : Ajouter un contact → Coller.\n\n$texte"), null))
        }
        Spacer(Modifier.height(10.dp))
        Bouton("Coller une invitation reçue", Icons.Rounded.ContentPaste, false, modifier = Modifier.fillMaxWidth()) {
            trouver(a.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(a)?.toString())
        }
    }
}

@Composable
fun Saisie(titre: String, depart: String, fermer: () -> Unit, ok: (String) -> Unit) {
    var v by remember { mutableStateOf(depart) }
    AlertDialog(fermer, { TextButton({ fermer(); ok(v.trim()) }, enabled = v.isNotBlank()) { Text("Enregistrer") } }, dismissButton = { TextButton(fermer) { Text("Annuler") } },
        title = { T(titre, 20, true) }, text = { OutlinedTextField(v, { v = it.take(40) }, singleLine = true, shape = RoundedCornerShape(16.dp), colors = champs()) })
}

@Composable
fun Confirmer(titre: String, texte: String, bouton: String, fermer: () -> Unit, ok: () -> Unit) =
    AlertDialog(fermer, { TextButton({ fermer(); ok() }) { Text(bouton) } }, dismissButton = { TextButton(fermer) { Text("Annuler") } }, title = { T(titre, 20, true) }, text = { T(texte, 15) })

@Composable
fun EcranFiche(a: MainActivity, b: String) {
    val m = a.m
    val c = remember(m.version) { m.base.contact(b) } ?: run { LaunchedEffect(Unit) { a.pile.clear(); a.pile.add(Liste) }; return }
    var dialogue by remember { mutableStateOf("") }
    val code = remember(b) { runCatching { m.crypto.empreinte(org.signal.libsignal.protocol.IdentityKey(c.cle)) }.getOrDefault("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Entete("Contact") { a.retour() }
        Column(Modifier.padding(16.dp, 4.dp), Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally) {
            Avatar(c.nom, b, 104.dp, m.directs[b] != null)
            T(c.nom, 26, true)
            Carte {
                Column(Modifier.padding(18.dp)) {
                    T("Code de sécurité", 17, true)
                    T("Compare ces chiffres avec ceux affichés chez ${c.nom}. S'ils sont identiques, personne ne peut lire vos messages.", 14, couleur = P.gris)
                    Spacer(Modifier.height(12.dp))
                    Text(code.chunked(5).chunked(4).joinToString("\n") { it.joinToString("  ") }, Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(P.fond).padding(16.dp), P.texte, 18.sp, fontFamily = FontFamily.Monospace, lineHeight = 28.sp, textAlign = TextAlign.Center)
                }
                Ligne(Icons.Rounded.VerifiedUser, "Code vérifié", couleur = if (c.verifie) P.vert else P.texte, droite = { Switch(c.verifie, { m.verifier(b, it) }) })
            }
            Carte {
                Ligne(Icons.Rounded.Timer, "Messages éphémères", "S'effacent après : " + Moteur.duree(c.ephemere).lowercase()) { dialogue = "eph" }
                Ligne(Icons.Rounded.Edit, "Changer le nom affiché") { dialogue = "nom" }
            }
            Carte {
                Ligne(Icons.Rounded.CleaningServices, "Vider la conversation") { dialogue = "vider" }
                Ligne(Icons.Rounded.Block, "Bloquer", couleur = P.accent) { dialogue = "bloquer" }
                Ligne(Icons.Rounded.Delete, "Supprimer le contact", couleur = P.accent) { dialogue = "suppr" }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
    val f = { dialogue = "" }
    when (dialogue) {
        "nom" -> Saisie("Nom affiché", c.nom, f) { m.surnom(b, it) }
        "vider" -> Confirmer("Vider la conversation ?", "Les messages sont effacés de ce téléphone seulement.", "Vider", f) { m.viderConversation(b) }
        "bloquer" -> Confirmer("Bloquer ${c.nom} ?", "Tu ne recevras plus ses messages.", "Bloquer", f) { m.bloquer(b); a.pile.clear(); a.pile.add(Liste) }
        "suppr" -> Confirmer("Supprimer ${c.nom} ?", "Le contact et toute la conversation sont effacés de ce téléphone.", "Supprimer", f) { m.oublier(b) }
        "eph" -> AlertDialog(f, {}, title = { T("Effacer les messages après…", 20, true) }, text = {
            Column { listOf(0, 3600, 86400, 604800).forEach { s -> Row(Modifier.fillMaxWidth().clickable { f(); if (s != c.ephemere) m.ephemere(b, s) }.padding(4.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) { RadioButton(s == c.ephemere, null); Spacer(Modifier.width(12.dp)); T(Moteur.duree(s)) } } }
        })
    }
}

@Composable
fun EcranReglages(a: MainActivity) {
    val m = a.m
    var dialogue by remember { mutableStateOf("") }
    var tic by remember { mutableIntStateOf(0) }
    val libre = remember(tic, m.version) { a.veilleLibre() }
    val verrou = remember(tic) { m.base["verrou"] == "1" }; val direct = remember(m.version) { m.directSeul }
    val bloques = remember(m.version) { m.base.contacts().filter { it.etat == BLOQUE } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Entete("Réglages") { a.retour() }
        Column(Modifier.padding(16.dp, 4.dp), Arrangement.spacedBy(14.dp)) {
            Carte { Row(Modifier.fillMaxWidth().clickable { dialogue = "nom" }.padding(18.dp), verticalAlignment = Alignment.CenterVertically) { Avatar(m.nom, m.crypto.maBoite, 56.dp); Spacer(Modifier.width(16.dp)); Column(Modifier.weight(1f)) { T(m.nom, 20, true); T("Changer mon nom", 14, couleur = P.gris) } } }
            Carte {
                Ligne(Icons.Rounded.Fingerprint, "Verrouiller Piaille", "Empreinte ou code du téléphone", droite = { Switch(verrou, {
                    if (it && !a.getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure) a.dire("Mets d'abord un code ou une empreinte sur ton téléphone.")
                    else { m.base["verrou"] = if (it) "1" else "0"; a.protegerEcran(); tic++ }
                }) })
                Ligne(Icons.Rounded.SyncAlt, "Direct seulement", "Sans jamais passer par un relais : l'autre doit être connecté en même temps", droite = { Switch(direct, { m.directSeul = it }) })
                Ligne(Icons.Rounded.BatteryChargingFull, "Recevoir en arrière-plan", if (libre) "Autorisé" else "À autoriser, sinon les messages arrivent en retard", couleur = if (libre) P.texte else P.accent, clic = if (libre) null else ({ a.libererVeille(); tic++ }))
            }
            Carte {
                Ligne(Icons.Rounded.Hub, "Relais", "${m.relais.count { it.connecte }} sur ${m.relais.size} connectés") { dialogue = "relais" }
                Ligne(Icons.Rounded.Lock, "Comment ça marche") { dialogue = "aide" }
            }
            if (bloques.isNotEmpty()) Carte { bloques.forEach { c -> Ligne(Icons.Rounded.Block, c.nom, "Bloqué · toucher pour débloquer") { m.debloquer(c.boite) } } }
            T("Piaille ${BuildConfig.VERSION_NAME}", 13, couleur = P.gris)
            Spacer(Modifier.height(20.dp))
        }
    }
    val f = { dialogue = "" }
    when (dialogue) {
        "nom" -> Saisie("Mon nom", m.nom, f) { m.renommer(it) }
        "relais" -> AlertDialog(f, { TextButton(f) { Text("Fermer") } }, title = { T("Relais", 20, true) }, text = { Column { m.relais.forEach { r -> Row(Modifier.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(9.dp).clip(CircleShape).background(if (r.connecte) P.vert else P.gris)); Spacer(Modifier.width(12.dp)); T(r.nom, 15) } } } })
        "aide" -> AlertDialog(f, { TextButton(f) { Text("Fermer") } }, title = { T("Comment ça marche", 20, true) }, text = {
            T("Quand vous êtes connectés tous les deux, les messages vont directement d'un téléphone à l'autre, par le Wi-Fi ou par Internet.\n\nSi l'autre est éteint, le message attend, chiffré, sur plusieurs relais publics indépendants, 14 jours au plus. Les relais ne voient ni le texte, ni qui écrit. Ils voient l'adresse Internet du téléphone et le code anonyme de la boîte qui reçoit.\n\nLe chiffrement est celui de Signal.", 15) })
    }
}
