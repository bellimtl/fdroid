package fr.fabien.piaille

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import org.json.JSONObject

/** Liaison à proximité, sans Wi-Fi ni Internet (Bluetooth, par le module « à proximité » d'Android). */
class Proche(private val m: Moteur) {
    private val client by lazy { Nearby.getConnectionsClient(m.ctx) }
    private var annonce = false
    private var cherche = false
    private val trouves = HashMap<String, Pair<String, Long>>()   // appareil → (adresse, vu à)
    private val fils = HashMap<String, Fil>()
    private val enCours = HashMap<String, Long>()
    private val nom get() = m.crypto.maBoite.take(24)

    fun permis() = permissions().all { m.ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** Allume ou éteint selon le besoin : visible des autres quand on écoute, recherche seulement appli à l'écran. */
    fun regler() = m.faire {
        val ecoute = m.actif && m.rtcPermis && permis() && (m.visible || m.talkie.permanent)
        val veut = ecoute && m.visible
        if (!ecoute && (annonce || cherche)) {
            annonce = false; cherche = false; trouves.clear()
            runCatching { client.stopAdvertising(); client.stopDiscovery(); client.stopAllEndpoints() }
            fils.values.toList().forEach { it.fermer() }
            return@faire
        }
        if (ecoute && !annonce) {
            annonce = true
            // NON_DISRUPTIVE : ne coupe jamais le Wi-Fi du téléphone pour aller plus vite.
            client.startAdvertising(nom, SERVICE, liaison, AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).setConnectionType(ConnectionType.NON_DISRUPTIVE).build())
                .addOnFailureListener { e -> android.util.Log.w("piaille", "proximité : annonce", e); m.faire { annonce = false } }
        }
        if (veut && !cherche) {
            cherche = true
            client.startDiscovery(SERVICE, recherche, DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build())
                .addOnSuccessListener { android.util.Log.i("piaille", "proximité : recherche en cours") }
                .addOnFailureListener { e -> android.util.Log.w("piaille", "proximité : recherche", e); m.faire { cherche = false } }
            m.plusTard(5000) { ronde() }
        }
        if (!veut && cherche) { cherche = false; trouves.clear(); runCatching { client.stopDiscovery() } }
    }

    private var rondeA = 0L
    private fun ronde() {
        if (!cherche) return
        val t = System.currentTimeMillis()
        trouves.toList().forEach { (id, x) -> joindre(id, x.first, x.second) }
        if (t - rondeA < 4000) return
        rondeA = t; m.plusTard(8000) { ronde() }
    }

    private fun joindre(id: String, b: String, vu: Long) {
        val t = System.currentTimeMillis()
        if (m.canalLocal(b) != null || fils[id] != null || t - (enCours[id] ?: 0) < 12_000) return
        // Un seul des deux appelle d'abord ; l'autre prend le relais s'il ne se passe rien.
        if (m.crypto.maBoite > b && t - vu < 10_000) return
        enCours[id] = t
        client.requestConnection(nom, id, liaison, ConnectionOptions.Builder().setConnectionType(ConnectionType.NON_DISRUPTIVE).build())
    }

    private fun contact(n: String) = if (n.length != 24) null else m.base.contacts().find { it.etat != BLOQUE && it.boite.startsWith(n) }

    private val recherche = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, i: DiscoveredEndpointInfo) = m.faire { contact(i.endpointName)?.let { c -> val t = System.currentTimeMillis(); trouves[id] = c.boite to t; joindre(id, c.boite, t) } }
        override fun onEndpointLost(id: String) = m.faire { trouves.remove(id) }
    }

    private val liaison = object : ConnectionLifecycleCallback() {
        private val attendus = HashMap<String, Contact>()
        override fun onConnectionInitiated(id: String, i: ConnectionInfo) = m.faire {
            val c = contact(i.endpointName)
            if (c == null || m.canalLocal(c.boite) != null) client.rejectConnection(id)
            else { attendus[id] = c; client.acceptConnection(id, donnees) }
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) = m.faire {
            enCours.remove(id); val c = attendus.remove(id)
            if (r.status.isSuccess) { if (c != null) { fils[id]?.fermer(); fils[id] = Fil(id, c).also { it.saluer() } } else client.disconnectFromEndpoint(id) }
        }
        override fun onDisconnected(id: String) = m.faire { fils[id]?.fermer() }
    }

    private val donnees = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            val b = p.asBytes() ?: return
            if (b.isNotEmpty() && b[0].toInt() == 2) m.talkie.trame(b) else m.faire { fils[id]?.let { m.recevoir(b, it) } }
        }
        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {}
    }

    private inner class Fil(val id: String, val vers: Contact) : Voisin {
        @Volatile private var fini = false
        @Volatile private var qui: String? = null
        private var salue = false
        override val genre = "à proximité"
        override val local = true
        override val vivant get() = !fini && qui != null

        init { m.plusTard(15_000) { if (qui == null) fermer() } }

        fun saluer() { if (!salue) { salue = true; client.sendPayload(id, Payload.fromBytes(m.paquet(vers, JSONObject().put("k", "wifi")))) } }
        override fun reconnu(c: Contact) { if (c.boite != vers.boite) { fermer(); return }; saluer(); if (qui == null) { qui = c.boite; m.canalOuvert(c.boite, this) } }
        override fun envoyer(b: ByteArray): Boolean {
            if (!vivant || b.size > 32_000) return false
            client.sendPayload(id, Payload.fromBytes(b)); return true
        }
        override fun fermer() = m.faire {
            if (fini) return@faire
            fini = true; if (fils[id] === this) fils.remove(id)
            runCatching { client.disconnectFromEndpoint(id) }
            qui?.let { m.canalFerme(it, this) }
        }
    }

    companion object {
        const val SERVICE = "fr.fabien.piaille"
        fun permissions() = when {
            Build.VERSION.SDK_INT >= 33 -> listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
            Build.VERSION.SDK_INT >= 31 -> listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
}
