package fr.fabien.piaille

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

const val HZ = 16000
const val TRAME = 640   // 40 ms

/** Voix compressée quatre fois (IMA ADPCM, 64 kbit/s) : sans retard, et assez légère pour le Bluetooth. */
class Adpcm {
    private var pred = 0
    private var idx = 0

    fun coder(s: ShortArray): ByteArray {
        val o = ByteArray(3 + (s.size + 1) / 2)
        o[0] = (pred shr 8).toByte(); o[1] = pred.toByte(); o[2] = idx.toByte()
        s.forEachIndexed { i, x ->
            val pas = PAS[idx]; var d = abs(x - pred); var n = if (x < pred) 8 else 0
            if (d >= pas) { n = n or 4; d -= pas }
            if (d >= pas / 2) { n = n or 2; d -= pas / 2 }
            if (d >= pas / 4) n = n or 1
            avancer(n)
            o[3 + i / 2] = (o[3 + i / 2].toInt() or (n shl (4 * (i % 2)))).toByte()
        }
        return o
    }

    fun decoder(o: ByteArray): ShortArray {
        pred = (o[0].toInt() shl 8) or (o[1].toInt() and 255); idx = o[2].toInt().coerceIn(0, 88)
        return ShortArray((o.size - 3) * 2) { i -> avancer((o[3 + i / 2].toInt() shr (4 * (i % 2))) and 15); pred.toShort() }
    }

    private fun avancer(n: Int) {
        val pas = PAS[idx]
        val d = (pas shr 3) + (if (n and 4 != 0) pas else 0) + (if (n and 2 != 0) pas shr 1 else 0) + (if (n and 1 != 0) pas shr 2 else 0)
        pred = (if (n and 8 != 0) pred - d else pred + d).coerceIn(-32768, 32767)
        idx = (idx + SAUT[n and 7]).coerceIn(0, 88)
    }

    private companion object {
        val SAUT = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        val PAS = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)
    }
}

/**
 * Talkie-walkie : la voix en direct, seulement sur le même Wi-Fi ou à proximité (Bluetooth), jamais par Internet.
 * Une clé jetable par prise de parole, envoyée par le message chiffré « talkie » ; puis des trames [2][id 8][AES-GCM(n° + son)].
 */
class Talkie(private val m: Moteur) {
    /** Je suis en train de parler. */
    var parle by mutableStateOf(false); private set
    /** Adresse de la personne qu'on entend. */
    var entend by mutableStateOf<String?>(null); private set
    var info by mutableStateOf("")
    private var fige by mutableStateOf(m.base["talkie"] == "1")
    /** Rester à l'écoute même quand Piaille n'est pas à l'écran. */
    var permanent: Boolean
        get() = fige
        set(v) { fige = v; m.base["talkie"] = if (v) "1" else "0"; m.proche.regler() }

    private val audio = m.ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var stop = AtomicBoolean(true)

    // ---- parler ----
    fun parler(cibles: List<String>): Boolean {
        if (parle || entend != null || cibles.isEmpty()) return false
        parle = true; info = ""
        val s = AtomicBoolean(false); stop = s
        Lecteur.arreter()
        thread(name = "talkie") { try { enregistrer(cibles, s) } catch (e: Exception) { info = "Micro indisponible." } finally { parle = false } }
        return true
    }

    fun lacher() { stop.set(true) }

    @SuppressLint("MissingPermission")
    private fun enregistrer(cibles: List<String>, s: AtomicBoolean) {
        // Deux secondes de réserve : rien n'est perdu pendant que la liaison se prépare.
        val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, HZ * 4)
        try {
            check(r.state == AudioRecord.STATE_INITIALIZED)
            r.startRecording(); check(r.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val id = hasard(8); val cle = hasard(32); val code = Adpcm()
            var vers = emptyList<Canal>(); val pret = CountDownLatch(1)
            m.faire { try { vers = cibles.mapNotNull { m.talkieDebut(it, JSONObject().put("t", "talkie").put("k", "debut").put("id", id.hex()).put("cle", cle.b64())) } } finally { pret.countDown() } }
            pret.await(3, TimeUnit.SECONDS)
            if (vers.isEmpty()) { info = "Plus personne à portée."; return }
            val pcm = ShortArray(TRAME); var n = 0; val fin = System.currentTimeMillis() + 60_000
            while (!s.get() && System.currentTimeMillis() < fin) {
                var lu = 0
                while (lu < TRAME) { val k = r.read(pcm, lu, TRAME - lu); check(k > 0); lu += k }
                val t = trame(id, cle, n++, code.coder(pcm))
                if (vers.count { it.envoyer(t) } == 0) { info = "Liaison perdue."; return }
            }
            val t = trame(id, cle, n, ByteArray(0)); vers.forEach { it.envoyer(t) }
        } finally { runCatching { r.stop() }; r.release() }
    }

    private fun trame(id: ByteArray, cle: ByteArray, n: Int, son: ByteArray) = byteArrayOf(2) + id + Aes.chiffrer(cle, ByteBuffer.allocate(4 + son.size).putInt(n).put(son).array())

    // ---- entendre ----
    private class Flux(val id: String, val cle: ByteArray) { val file = LinkedBlockingQueue<ByteArray>(200) }
    private val attente = ArrayList<Triple<String, Long, ByteArray>>()   // trames arrivées avant leur clé
    private var flux: Flux? = null

    /** Suis-je en état d'entendre quelqu'un tout de suite ? */
    private fun disponible() = audio.mode == AudioManager.MODE_NORMAL && (m.visible || permanent && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL)

    /** Message « talkie » reçu (fil du moteur). */
    fun signal(c: Contact, o: JSONObject) {
        fun repondre(k: String) = m.faire { m.talkieRepondre(c.boite, k) }
        when (o.getString("k")) {
            "debut" -> when {
                !disponible() -> { repondre("absent"); Notif.talkie(m, c) }
                parle -> repondre("occupe")
                else -> {
                    val f = Flux(o.getString("id").take(16), o.getString("cle").deB64().also { require(it.size == 32) })
                    val ok = synchronized(attente) {
                        if (flux != null) false
                        else { flux = f; attente.filter { it.first == f.id }.forEach { f.file.offer(it.third) }; attente.clear(); true }
                    }
                    if (!ok) { repondre("occupe"); return }
                    entend = c.boite; Lecteur.arreter()
                    thread(name = "talkie-son") { try { jouer(f) } catch (_: Exception) {} finally { synchronized(attente) { flux = null }; entend = null } }
                }
            }
            "absent" -> info = "${c.nom} n'est pas à l'écoute : une notification vient de lui être envoyée."
            "occupe" -> info = "${c.nom} est déjà en conversation."
        }
    }

    /** Trame de voix : traitée sur le fil de la liaison, pour ne jamais attendre le moteur. */
    fun trame(o: ByteArray) {
        if (o.size !in 41..2000) return
        val id = o.copyOfRange(1, 9).hex(); val t = System.currentTimeMillis()
        synchronized(attente) {
            val f = flux
            if (f?.id == id) f.file.offer(o)
            else { attente.removeAll { t - it.second > 3000 }; if (attente.size < 100) attente.add(Triple(id, t, o)) }
        }
    }

    private fun jouer(f: Flux) {
        val attr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val min = AudioTrack.getMinBufferSize(HZ, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attr).build()
        val p = AudioTrack.Builder().setAudioAttributes(attr).setAudioFormat(AudioFormat.Builder().setSampleRate(HZ).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, TRAME * 2 * 4)).build()
        try {
            audio.requestAudioFocus(focus)
            // Petite réserve de départ, contre les à-coups du réseau.
            val depart = System.currentTimeMillis()
            while (f.file.size < 4 && System.currentTimeMillis() - depart < 400) Thread.sleep(10)
            p.play()
            val code = Adpcm(); var dernier = -1; var ecrit = 0
            while (System.currentTimeMillis() - depart < 70_000) {
                val o = f.file.poll(1500, TimeUnit.MILLISECONDS) ?: break
                val clair = runCatching { Aes.dechiffrer(f.cle, o.copyOfRange(9, o.size)) }.getOrNull() ?: continue
                val b = ByteBuffer.wrap(clair); val n = b.int
                if (n <= dernier) continue
                dernier = n
                val son = ByteArray(b.remaining()).also { b.get(it) }
                if (son.isEmpty()) break
                if (son.size < 4 || f.file.size > 25) continue   // plus d'une seconde de retard : on rattrape
                val pcm = code.decoder(son); p.write(pcm, 0, pcm.size); ecrit += pcm.size
            }
            val bip = ShortArray(HZ / 8) { (sin(2 * PI * 1200 * it / HZ) * 5000 * (1 - it * 8.0 / HZ)).toInt().toShort() }
            p.write(bip, 0, bip.size); ecrit += bip.size
            p.stop()
            val t = System.currentTimeMillis()
            while (p.playbackHeadPosition in 1 until ecrit && System.currentTimeMillis() - t < 1000) Thread.sleep(20)
        } finally { p.release(); audio.abandonAudioFocusRequest(focus) }
    }
}
