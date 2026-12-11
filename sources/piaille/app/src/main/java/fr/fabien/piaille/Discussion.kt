package fr.fabien.piaille

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.text.input.rememberTextFieldState
import kotlinx.coroutines.flow.drop
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

private val IMAGES = object : LruCache<String, ImageBitmap>(48 shl 20) { override fun sizeOf(k: String, v: ImageBitmap) = v.width * v.height * 4 }

@Composable
fun Coches(etat: Int, couleur: Color, luCouleur: Color = couleur) = Icon(
    when (etat) { ECHEC -> Icons.Rounded.ErrorOutline; EN_COURS -> Icons.Rounded.Schedule; PARTI -> Icons.Rounded.Done; else -> Icons.Rounded.DoneAll },
    when (etat) { ECHEC -> "Non remis"; EN_COURS -> "En attente"; PARTI -> "Envoyé"; REMIS -> "Remis"; else -> "Lu" }, Modifier.size(16.dp), if (etat == LU) luCouleur else couleur)

/** Réduit une photo avant l'envoi (et efface ainsi le lieu et la date cachés dedans). */
fun photo(ctx: Context, u: Uri): ByteArray? = runCatching {
    val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, u)) { d, i, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val k = 1440f / maxOf(i.size.width, i.size.height); if (k < 1) d.setTargetSize(maxOf(1, (i.size.width * k).toInt()), maxOf(1, (i.size.height * k).toInt()))
    }
    ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 76, it) }.toByteArray()
}.getOrNull()

/** Décode une photo reçue en bornant sa taille (une image piégée ne doit pas saturer la mémoire). */
private fun decoder(o: ByteArray): ImageBitmap? = runCatching {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(o))) { d, i, _ ->
        require(i.size.width.toLong() * i.size.height < 60_000_000)
        val k = 1600f / maxOf(i.size.width, i.size.height); if (k < 1) d.setTargetSize(maxOf(1, (i.size.width * k).toInt()), maxOf(1, (i.size.height * k).toInt()))
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }.asImageBitmap()
}.getOrNull()

object Lecteur {
    var courant by mutableStateOf<String?>(null); private set
    var avance by mutableFloatStateOf(0f)
    private var mp: MediaPlayer? = null

    fun basculer(id: String, o: ByteArray) {
        val meme = courant == id; arreter(); if (meme) return
        runCatching {
            mp = MediaPlayer().apply {
                setDataSource(object : MediaDataSource() {
                    override fun readAt(p: Long, b: ByteArray, off: Int, n: Int): Int { if (p >= o.size) return -1; val k = minOf(n.toLong(), o.size - p).toInt(); System.arraycopy(o, p.toInt(), b, off, k); return k }
                    override fun getSize() = o.size.toLong()
                    override fun close() {}
                })
                setOnCompletionListener { arreter() }
                prepare(); start()
            }
            courant = id
        }.onFailure { arreter() }
    }

    fun maj() { mp?.let { runCatching { avance = it.currentPosition.toFloat() / maxOf(1, it.duration) } } }
    fun arreter() { runCatching { mp?.release() }; mp = null; courant = null; avance = 0f }
}

class Micro(private val ctx: Context) {
    private var r: MediaRecorder? = null
    private val f = File(ctx.cacheDir, "voix.m4a")
    private var debut = 0L

    fun demarrer(): Boolean = runCatching {
        Lecteur.arreter()
        @Suppress("DEPRECATION")
        r = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC); setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(16000); setAudioEncodingBitRate(24000); setAudioChannels(1); setMaxDuration(300_000); setOutputFile(f); prepare(); start()
        }
        debut = System.currentTimeMillis()
    }.onFailure { runCatching { r?.release() }; r = null }.isSuccess

    /** Rend le son et sa durée en secondes, ou null s'il est trop court ou annulé. */
    fun finir(garder: Boolean): Pair<ByteArray, Int>? {
        val ok = runCatching { r?.stop() }.isSuccess; runCatching { r?.release() }; r = null
        val s = ((System.currentTimeMillis() - debut) / 1000).toInt()
        return (if (garder && ok && System.currentTimeMillis() - debut > 700) f.takeIf { it.exists() }?.readBytes()?.let { it to maxOf(1, minOf(s, 300)) } else null).also { f.delete() }
    }
}

fun mmss(s: Int) = "%d:%02d".format(s / 60, s % 60)

@Composable
fun EcranDiscussion(a: MainActivity, b: String) {
    val m = a.m; val portee = rememberCoroutineScope()
    var nombre by remember { mutableIntStateOf(80) }
    val c = remember(m.version) { m.base.contact(b) } ?: run { LaunchedEffect(Unit) { a.pile.clear(); a.pile.add(Liste) }; return }
    val messages = remember(m.version, nombre) { m.base.messages(b, nombre) }
    val parId = remember(messages) { messages.associateBy { it.id } }
    var choisi by remember { mutableStateOf<Message?>(null) }
    var reponse by remember { mutableStateOf<Message?>(null) }
    var plein by remember { mutableStateOf<ImageBitmap?>(null) }
    val liste = rememberLazyListState()
    val dernier = messages.firstOrNull()
    LaunchedEffect(dernier?.id) { if (dernier?.moi == true || liste.firstVisibleItemIndex < 3) liste.animateScrollToItem(0) }
    LaunchedEffect(liste) { snapshotFlow { liste.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { if (it >= nombre - 5) nombre += 80 } }
    DisposableEffect(Unit) { onDispose { Lecteur.arreter() } }
    LaunchedEffect(m.ecrit[b]) { m.ecrit[b]?.let { delay(maxOf(0, it - System.currentTimeMillis())); m.ecrit.remove(b) } }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp, 6.dp, 8.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ a.retour() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour", tint = P.texte) }
            Row(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).clickable { a.aller(Fiche(b)) }.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(c.nom, b, 42.dp, m.directs[b] != null); Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) { T(c.nom, 18, true, lignes = 1); if (c.verifie) { Spacer(Modifier.width(5.dp)); Icon(Icons.Rounded.VerifiedUser, "Vérifié", Modifier.size(16.dp), P.vert) } }
                    val d = m.directs[b]
                    T(when { m.ecrit[b] != null -> "écrit…"; d != null -> "Connecté, $d"; c.etat == ATTENTE -> "Invitation en attente"; else -> "Chiffré de bout en bout" }, 13, couleur = if (d != null) P.vert else P.gris, lignes = 1)
                }
            }
            if (c.etat == AMI) IconButton({ a.aller(TalkieWalkie(b)) }) { Icon(Icons.Rounded.Sensors, "Talkie-walkie", tint = if (m.locaux[b] != null) P.vert else P.gris) }
            if (c.ephemere > 0) IconButton({ a.aller(Fiche(b)) }) { Icon(Icons.Rounded.Timer, "Messages éphémères", tint = P.gris) }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), liste, PaddingValues(14.dp, 8.dp), reverseLayout = true) {
            itemsIndexed(messages, { _, x -> x.id }) { i, x ->
                val avant = messages.getOrNull(i + 1); val apres = messages.getOrNull(i - 1)
                val nouveauJour = avant == null || jour(avant.date) != jour(x.date)
                val suite = avant != null && !nouveauJour && avant.moi == x.moi && avant.type != "info" && x.date - avant.date < 300_000
                val finGroupe = apres == null || apres.moi != x.moi || apres.type == "info" || apres.date - x.date >= 300_000
                Column(Modifier.fillMaxWidth().padding(top = if (suite) 3.dp else 10.dp)) {
                    if (nouveauJour) Centre(jour(x.date))
                    if (x.type == "info") Centre(x.corps) else Bulle(m, x, parId[x.reponse], c.nom, suite, finGroupe, { choisi = x }) { plein = it }
                }
            }
            if (messages.isEmpty()) item { Centre(if (c.etat == ATTENTE) "${c.nom} n'a pas encore accepté. Tu peux déjà écrire." else "Dis bonjour à ${c.nom}") }
        }
        reponse?.let { r ->
            Row(Modifier.fillMaxWidth().padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Rounded.Reply, null, tint = P.accent); Spacer(Modifier.width(10.dp))
                T(Notif.apercu(r), 14, couleur = P.gris, lignes = 1, modifier = Modifier.weight(1f))
                IconButton({ reponse = null }) { Icon(Icons.Rounded.Close, "Annuler", tint = P.gris) }
            }
        }
        Saisie(a, b, { t -> m.ecrire(b, t, reponse?.id ?: ""); reponse = null }) { u -> portee.launch { val o = withContext(Dispatchers.IO) { photo(a, u) }; if (o == null) a.dire("Photo illisible.") else m.media(b, "photo", o) } }
    }

    plein?.let { img ->
        BackHandler { plein = null }
        var z by remember { mutableFloatStateOf(1f) }; var dx by remember { mutableFloatStateOf(0f) }; var dy by remember { mutableFloatStateOf(0f) }
        Image(img, "Photo", Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { plein = null } }
            .transformable(rememberTransformableState { k, p, _ -> z = (z * k).coerceIn(1f, 5f); if (z > 1f) { dx += p.x; dy += p.y } else { dx = 0f; dy = 0f } })
            .graphicsLayer { scaleX = z; scaleY = z; translationX = dx; translationY = dy }, contentScale = ContentScale.Fit)
    }
    choisi?.let { x ->
        ModalBottomSheet({ choisi = null }, containerColor = P.carte) {
            Row(Modifier.fillMaxWidth().padding(12.dp, 0.dp, 12.dp, 8.dp), Arrangement.SpaceEvenly) {
                listOf("❤️", "👍", "😂", "😮", "😢", "🙏").forEach { e ->
                    Box(Modifier.size(52.dp).clip(CircleShape).background(if (x.reacMoi == e) P.trait else Color.Transparent).clickable { m.reagir(b, x.id, if (x.reacMoi == e) "" else e); choisi = null }, Alignment.Center) { Text(e, fontSize = 28.sp) }
                }
            }
            Ligne(Icons.AutoMirrored.Rounded.Reply, "Répondre") { reponse = x; choisi = null }
            if (x.type == "txt") Ligne(Icons.Rounded.ContentCopy, "Copier") { a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("message", x.corps)); choisi = null }
            Ligne(Icons.Rounded.Delete, "Supprimer pour moi") { m.supprimer(b, x.id, false); choisi = null }
            if (x.moi) Ligne(Icons.Rounded.DeleteForever, "Supprimer pour tous les deux", couleur = P.accent) { m.supprimer(b, x.id, true); choisi = null }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Centre(t: String) = Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), Alignment.Center) { T(t, 13, couleur = P.gris) }

private val LIEN = Regex("https?://[^\\s<>\"]+")

@Composable
private fun Bulle(m: Moteur, x: Message, cite: Message?, nom: String, suite: Boolean, fin: Boolean, longue: () -> Unit, agrandir: (ImageBitmap) -> Unit) {
    val g = 22.dp; val p = 6.dp
    val forme = if (x.moi) RoundedCornerShape(g, if (suite) p else g, if (fin) g else p, g) else RoundedCornerShape(if (suite) p else g, g, g, if (fin) g else p)
    val encre = if (x.moi) Color.White else P.texte; val faible = if (x.moi) Color.White.copy(alpha = .85f) else P.gris
    val uri = LocalUriHandler.current
    val lien = if (x.type == "txt") LIEN.find(x.corps)?.value else null
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (x.moi) Alignment.End else Alignment.Start) {
        Column(Modifier.widthIn(max = 310.dp).clip(forme).then(if (x.moi) Modifier.background(DEGRADE) else Modifier.background(P.bulle))
            .combinedClickable(onLongClick = longue) { if (lien != null) runCatching { uri.openUri(lien) } }.padding(if (x.type == "photo") 4.dp else 0.dp)) {
            if (x.reponse.isNotEmpty()) Column(Modifier.padding(10.dp, 8.dp, 10.dp, 0.dp).clip(RoundedCornerShape(12.dp)).background(encre.copy(alpha = .13f)).padding(10.dp, 6.dp)) {
                T(if (cite == null) "Message" else if (cite.moi) "Toi" else nom, 12, true, faible); T(cite?.let { Notif.apercu(it) } ?: "effacé ou plus ancien", 14, couleur = encre, lignes = 2)
            }
            when (x.type) {
                "photo" -> {
                    val cle = x.boite + x.id
                    val img by produceState(IMAGES.get(cle), x.complet) { if (value == null && x.complet) value = withContext(Dispatchers.IO) { m.base.media(x.boite, x.id)?.let { decoder(it) }?.also { IMAGES.put(cle, it) } } }
                    val i = img
                    if (i != null) Image(i, "Photo", Modifier.width(260.dp).aspectRatio((i.width.toFloat() / i.height).coerceIn(.6f, 2f)).clip(RoundedCornerShape(19.dp)).combinedClickable(onLongClick = longue) { agrandir(i) }, contentScale = ContentScale.Crop)
                    else Box(Modifier.size(260.dp, 180.dp), Alignment.Center) { if (!x.complet) CircularProgressIndicator(color = encre) else T("Photo illisible", 14, couleur = faible) }
                }
                "voix" -> Row(Modifier.padding(8.dp, 8.dp, 16.dp, 0.dp).width(220.dp), verticalAlignment = Alignment.CenterVertically) {
                    val joue = Lecteur.courant == x.id
                    LaunchedEffect(joue) { while (joue && Lecteur.courant == x.id) { Lecteur.maj(); delay(100) } }
                    val portee = rememberCoroutineScope()
                    IconButton({ portee.launch { withContext(Dispatchers.IO) { m.base.media(x.boite, x.id) }?.let { Lecteur.basculer(x.id, it) } } }, enabled = x.complet) {
                        if (!x.complet) CircularProgressIndicator(Modifier.size(22.dp), encre, 2.dp) else Icon(if (joue) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, if (joue) "Arrêter" else "Écouter", Modifier.size(32.dp), encre)
                    }
                    Spacer(Modifier.width(6.dp))
                    LinearProgressIndicator({ if (joue) Lecteur.avance else 0f }, Modifier.weight(1f).clip(CircleShape), color = encre, trackColor = encre.copy(alpha = .3f), gapSize = 0.dp, drawStopIndicator = {})
                    Spacer(Modifier.width(10.dp)); T(mmss(x.duree), 14, couleur = encre)
                }
                else -> {
                    val seulEmoji = x.corps.length <= 8 && x.corps.isNotBlank() && x.corps.none { it.isLetterOrDigit() || it.code in 33..126 }
                    val texte: AnnotatedString = buildAnnotatedString { append(x.corps); LIEN.findAll(x.corps).forEach { addStyle(SpanStyle(textDecoration = TextDecoration.Underline), it.range.first, it.range.last + 1) } }
                    Text(texte, Modifier.padding(16.dp, 10.dp, 16.dp, 0.dp), encre, if (seulEmoji) 38.sp else 16.sp, lineHeight = if (seulEmoji) 46.sp else 22.sp)
                }
            }
            Row(Modifier.align(Alignment.End).padding(16.dp, 2.dp, 12.dp, 7.dp), verticalAlignment = Alignment.CenterVertically) {
                if (x.ephemere > 0) { Icon(Icons.Rounded.Timer, "Éphémère", Modifier.size(13.dp), faible); Spacer(Modifier.width(3.dp)) }
                T(heure(x.date), 12, couleur = faible)
                if (x.moi) { Spacer(Modifier.width(4.dp)); Coches(x.etat, faible, Color(0xFFFFE08A)) }
            }
        }
        val r = listOf(x.reacLui, x.reacMoi).filter { it.isNotEmpty() }.distinct()
        if (r.isNotEmpty()) Text(r.joinToString(" "), Modifier.padding(8.dp, 3.dp).clip(CircleShape).background(P.carte).padding(9.dp, 3.dp), fontSize = 15.sp)
    }
}

@Composable
private fun Saisie(a: MainActivity, b: String, envoyer: (String) -> Unit, surPhoto: (Uri) -> Unit) {
    val m = a.m
    // Champ à état (et non l'ancien à texte) : l'ancien plante au retour d'une demande d'autorisation, clavier ouvert (Compose 1.7).
    val champ = rememberTextFieldState(); val t = champ.text
    LaunchedEffect(champ) { snapshotFlow { champ.text.toString() }.drop(1).collect { if (it.isNotEmpty()) m.tape(b) } }
    var menu by remember { mutableStateOf(false) }
    var enregistre by remember { mutableStateOf(false) }
    var secondes by remember { mutableIntStateOf(0) }
    val micro = remember { Micro(a) }
    val prise = remember { FileProvider.getUriForFile(a, "fr.fabien.piaille.partage", File(a.cacheDir, "photos").apply { mkdirs() }.resolve("prise.jpg")) }
    val galerie = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) surPhoto(u) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) surPhoto(prise) }
    // La permission caméra est déclarée (QR code) : Android exige alors qu'elle soit accordée aussi ici.
    val permCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) runCatching { camera.launch(prise) } }
    val permMicro = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) enregistre = micro.demarrer() }
    fun finir(garder: Boolean) { if (!enregistre) return; enregistre = false; micro.finir(garder)?.let { (o, s) -> m.media(b, "voix", o, s) } }
    LaunchedEffect(enregistre) { secondes = 0; while (enregistre) { delay(1000); if (++secondes >= 300) finir(true) } }
    DisposableEffect(Unit) { onDispose { if (enregistre) micro.finir(false) } }

    Row(Modifier.fillMaxWidth().padding(10.dp, 8.dp), verticalAlignment = Alignment.Bottom) {
        Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(26.dp)).background(P.carte), verticalAlignment = Alignment.CenterVertically) {
            if (enregistre) {
                IconButton({ finir(false) }) { Icon(Icons.Rounded.Delete, "Annuler", tint = P.gris) }
                Box(Modifier.size(10.dp).clip(CircleShape).background(P.accent)); Spacer(Modifier.width(10.dp))
                T(mmss(secondes), 16)
            } else {
                Box {
                    IconButton({ menu = true }) { Icon(Icons.Rounded.Add, "Joindre une photo", tint = P.gris) }
                    DropdownMenu(menu, { menu = false }, containerColor = P.carte) {
                        DropdownMenuItem({ T("Prendre une photo") }, { menu = false; if (a.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) runCatching { camera.launch(prise) } else permCamera.launch(Manifest.permission.CAMERA) }, leadingIcon = { Icon(Icons.Rounded.PhotoCamera, null) })
                        DropdownMenuItem({ T("Choisir une photo") }, { menu = false; galerie.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, leadingIcon = { Icon(Icons.Rounded.Image, null) })
                    }
                }
                Box(Modifier.weight(1f).padding(end = 16.dp, top = 14.dp, bottom = 14.dp)) {
                    if (t.isEmpty()) T("Message", 16, couleur = P.gris)
                    BasicTextField(champ, Modifier.fillMaxWidth(), inputTransformation = { if (length > 8000) delete(8000, length) }, textStyle = TextStyle(P.texte, 16.sp, lineHeight = 22.sp), cursorBrush = SolidColor(P.accent), lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6), keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences))
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        val ecrit = t.isNotBlank()
        Box(Modifier.size(52.dp).clip(CircleShape).background(DEGRADE).clickable {
            when {
                enregistre -> finir(true)
                ecrit -> { envoyer(t.toString().trim()); champ.clearText() }
                a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> { enregistre = micro.demarrer(); if (!enregistre) a.dire("Micro indisponible.") }
                else -> permMicro.launch(Manifest.permission.RECORD_AUDIO)
            }
        }, Alignment.Center) { Icon(if (ecrit || enregistre) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Mic, if (ecrit || enregistre) "Envoyer" else "Message vocal", tint = Color.White) }
    }
}
