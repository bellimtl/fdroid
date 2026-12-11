package fr.fabien.piaille

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Une liaison directe de téléphone à téléphone. */
interface Canal {
    val genre: String
    val vivant: Boolean
    /** Même Wi-Fi ou à proximité : le talkie-walkie est possible. */
    val local: Boolean get() = false
    fun envoyer(b: ByteArray): Boolean
    fun fermer()
}

/** Liaison locale, où l'on se reconnaît par un message « wifi » signé. */
interface Voisin : Canal { fun reconnu(c: Contact) }

/** Liaison directe par Internet (WebRTC) : les relais ne servent qu'à se donner rendez-vous. */
class Rtc(private val m: Moteur) {
    private val fabrique: PeerConnectionFactory? by lazy {
        runCatching {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(m.ctx).createInitializationOptions())
            PeerConnectionFactory.builder().createPeerConnectionFactory()
        }.getOrElse { if (it is Exception || it is LinkageError) null else throw it }
    }
    private val liens = HashMap<String, Lien>()
    private val derniers = HashMap<String, Long>()

    /** Tente d'établir une liaison (au plus une fois toutes les 30 s par personne). Fil du moteur seulement. */
    fun appeler(b: String): Boolean {
        if (!m.rtcPermis || liens[b] != null || System.currentTimeMillis() - (derniers[b] ?: 0) < 30_000) return false
        derniers[b] = System.currentTimeMillis()
        val l = Lien(b, true).takeIf { it.pc != null } ?: return false
        liens[b] = l
        l.brancher(l.pc!!.createDataChannel("piaille", DataChannel.Init()))
        l.pc.createOffer(l.apres({ s -> l.local(s, "offre") }), MediaConstraints())
        return true
    }

    fun signal(de: String, o: JSONObject) {
        if (!m.rtcPermis) return
        when (o.getString("k")) {
            "offre" -> {
                liens[de]?.let { l ->
                    // Deux appels croisés : celui de la plus grande adresse l'emporte.
                    if (l.appelant && !l.ouvert && m.crypto.maBoite > de) return
                    l.fermer()
                }
                val l = Lien(de, false); val pc = l.pc ?: return
                liens[de] = l
                pc.setRemoteDescription(l.apres(null) { pc.createAnswer(l.apres({ s -> l.local(s, "reponse") }), MediaConstraints()) }, SessionDescription(SessionDescription.Type.OFFER, o.getString("sdp")))
            }
            "reponse" -> liens[de]?.let { l -> if (l.appelant && !l.ouvert) l.pc?.setRemoteDescription(l.apres(null) {}, SessionDescription(SessionDescription.Type.ANSWER, o.getString("sdp"))) }
        }
    }

    fun tout() = liens.values.toList().forEach { it.fermer() }

    /** Écran éteint et plus d'échange depuis 5 min : on raccroche pour la batterie. */
    fun reposer() = liens.values.toList().forEach { if (it.ouvert && System.currentTimeMillis() - it.vu > 300_000) it.fermer() }

    private inner class Lien(val b: String, val appelant: Boolean) : PeerConnection.Observer, Canal {
        private var dc: DataChannel? = null
        @Volatile private var fini = false
        @Volatile var ouvert = false
        @Volatile var vu = System.currentTimeMillis()
        private var dit = false
        val pc: PeerConnection? = fabrique?.createPeerConnection(PeerConnection.RTCConfiguration(listOf("stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478")
            .map { PeerConnection.IceServer.builder(it).createIceServer() }).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }, this)

        init { m.plusTard(25_000) { if (!ouvert) fermer() } }

        fun local(s: SessionDescription, k: String) {
            if (fini) return
            pc?.setLocalDescription(apres(null) { m.plusTard(3000) { dire(k) } }, s)
        }

        private fun dire(k: String = if (appelant) "offre" else "reponse") {
            if (dit || fini) return
            val s = pc?.localDescription ?: return
            dit = true
            m.controle(b, JSONObject().put("k", k).put("sdp", s.description))
        }

        fun brancher(d: DataChannel) {
            dc = d
            d.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(p: Long) {}
                override fun onStateChange() {
                    val s = d.state()
                    m.faire {
                        if (fini) return@faire
                        if (s == DataChannel.State.OPEN && !ouvert) { ouvert = true; m.canalOuvert(b, this@Lien) }
                        if (s == DataChannel.State.CLOSED) fermer()
                    }
                }
                override fun onMessage(x: DataChannel.Buffer) {
                    vu = System.currentTimeMillis()
                    val o = ByteArray(x.data.remaining()).also { x.data.get(it) }
                    m.faire { m.recevoir(o, this@Lien) }
                }
            })
            if (d.state() == DataChannel.State.OPEN) m.faire { if (!fini && !ouvert) { ouvert = true; m.canalOuvert(b, this) } }
        }

        override val genre = "direct par Internet"
        override val vivant get() = ouvert && !fini
        override fun envoyer(b: ByteArray): Boolean {
            val d = dc ?: return false
            if (!vivant || d.bufferedAmount() > 4_000_000) return false
            vu = System.currentTimeMillis()
            return d.send(DataChannel.Buffer(ByteBuffer.wrap(b), true))
        }

        // dispose() est interdit depuis un rappel WebRTC : toujours sur le fil du moteur.
        override fun fermer() = m.faire {
            if (fini) return@faire
            fini = true; if (liens[b] === this) liens.remove(b)
            runCatching { dc?.unregisterObserver(); dc?.close(); dc?.dispose() }
            runCatching { pc?.dispose() }
            m.canalFerme(b, this)
        }

        fun apres(cree: ((SessionDescription) -> Unit)? = null, pose: () -> Unit = {}) = object : SdpObserver {
            override fun onCreateSuccess(s: SessionDescription) = m.faire { if (!fini) cree?.invoke(s) }
            override fun onSetSuccess() = m.faire { if (!fini) pose() }
            override fun onCreateFailure(e: String?) = fermer()
            override fun onSetFailure(e: String?) = fermer()
        }

        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { if (s == PeerConnection.IceGatheringState.COMPLETE) m.faire { dire() } }
        override fun onDataChannel(d: DataChannel) = m.faire { if (!fini) brancher(d) }
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
            if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) fermer()
            if (s == PeerConnection.IceConnectionState.DISCONNECTED) m.plusTard(8000) { if (!fini && pc?.iceConnectionState() != PeerConnection.IceConnectionState.CONNECTED && pc?.iceConnectionState() != PeerConnection.IceConnectionState.COMPLETED) fermer() }
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceCandidate(c: IceCandidate?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
    }
}

/** Liaison directe sur le même Wi-Fi, même sans Internet. */
class Lan(private val m: Moteur) {
    private val nsd = m.ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var serveur: ServerSocket? = null
    private var verrou: WifiManager.MulticastLock? = null
    private var chercheur: NsdManager.DiscoveryListener? = null
    private val aResoudre = LinkedBlockingQueue<NsdServiceInfo>()
    private var resout = false
    private val vus = HashMap<String, Long>()
    val port get() = serveur?.localPort ?: 0

    fun demarrer() {
        if (serveur != null) return
        val s = ServerSocket(0); serveur = s
        thread(isDaemon = true) { while (!s.isClosed) { val c = runCatching { s.accept() }.getOrNull() ?: continue; Fil(c, false) } }
        runCatching {
            nsd.registerService(NsdServiceInfo().apply { serviceName = m.crypto.maBoite.take(24); serviceType = TYPE; port = s.localPort }, NsdManager.PROTOCOL_DNS_SD, object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo?) {}
                override fun onRegistrationFailed(i: NsdServiceInfo?, e: Int) {}
                override fun onServiceUnregistered(i: NsdServiceInfo?) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo?, e: Int) {}
            })
        }
    }

    /** La recherche ne tourne que lorsque l'appli est à l'écran. */
    fun chercher(oui: Boolean) {
        if (!oui) {
            chercheur?.let { runCatching { nsd.stopServiceDiscovery(it) } }; chercheur = null
            verrou?.let { if (it.isHeld) it.release() }; return
        }
        if (chercheur != null) return
        runCatching { verrou = (m.ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("piaille").apply { setReferenceCounted(false); acquire() } }
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) = m.faire {
                if (m.base.contacts().any { it.etat != BLOQUE && i.serviceName.startsWith(it.boite.take(24)) }) { aResoudre.add(i); resoudre() }
            }
            override fun onServiceLost(i: NsdServiceInfo?) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onStartDiscoveryFailed(t: String?, e: Int) { chercheur = null }
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
        }
        if (runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l) }.isSuccess) chercheur = l
    }

    @Suppress("DEPRECATION")
    private fun resoudre() {
        if (resout) return
        val i = aResoudre.poll() ?: return
        resout = true
        fun suite() = m.faire { resout = false; resoudre() }
        runCatching {
            nsd.resolveService(i, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo?, e: Int) = suite()
                override fun onServiceResolved(i: NsdServiceInfo) { val h = i.host?.hostAddress; m.faire { if (h != null) joindre(i.serviceName, h, i.port) }; suite() }
            })
        }.onFailure { suite() }
    }

    fun joindre(nom: String, hote: String, port: Int) {
        val c = m.base.contacts().find { nom.startsWith(it.boite.take(24)) } ?: return
        if (m.canal(c.boite) != null || System.currentTimeMillis() - (vus[c.boite] ?: 0) < 5000) return
        vus[c.boite] = System.currentTimeMillis()
        thread(isDaemon = true) { runCatching { Socket().apply { connect(InetSocketAddress(hote, port), 3000) } }.onSuccess { s -> Fil(s, true, c) } }
    }

    inner class Fil(private val s: Socket, appelant: Boolean, vers: Contact? = null) : Voisin {
        private val file = LinkedBlockingQueue<ByteArray>(400)
        @Volatile private var fini = false
        @Volatile private var qui: String? = null
        private var salue = false
        override val genre = "direct par Wi-Fi"
        override val local = true
        override val vivant get() = !fini && qui != null

        init {
            runCatching { s.keepAlive = true; s.tcpNoDelay = true; s.soTimeout = 90_000 }
            thread(isDaemon = true) { runCatching { val o = DataOutputStream(s.getOutputStream()); while (!fini) { val b = file.poll(30, java.util.concurrent.TimeUnit.SECONDS) ?: ByteArray(0); o.writeInt(b.size); o.write(b); o.flush() } }; fermer() }
            thread(isDaemon = true) {
                runCatching {
                    val e = DataInputStream(s.getInputStream())
                    while (!fini) { val n = e.readInt(); require(n in 0..100_000); val b = ByteArray(n).also { e.readFully(it) }; if (n > 0 && b[0].toInt() == 2) { if (vivant) m.talkie.trame(b) } else if (n > 0) m.faire { m.recevoir(b, this) } }
                }
                fermer()
            }
            if (appelant && vers != null) m.faire { saluer(vers) }
            m.plusTard(10_000) { if (qui == null) fermer() }
        }

        private fun saluer(c: Contact) { if (!salue) { salue = true; file.offer(m.paquet(c, JSONObject().put("k", "wifi"))) } }

        /** Message « wifi » signé reçu : on sait qui est au bout. */
        override fun reconnu(c: Contact) { saluer(c); if (qui == null) { qui = c.boite; m.canalOuvert(c.boite, this) } }
        override fun envoyer(b: ByteArray) = vivant && file.offer(b)
        override fun fermer() { if (!fini) { fini = true; runCatching { s.close() }; qui?.let { q -> m.faire { m.canalFerme(q, this) } } } }
    }

    companion object { const val TYPE = "_piaille._tcp" }
}
