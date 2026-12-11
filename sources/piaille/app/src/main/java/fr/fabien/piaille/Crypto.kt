package fr.fabien.piaille

import android.util.Base64
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.Curve
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.kdf.HKDF
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

val ALEA = SecureRandom()
fun hasard(n: Int) = ByteArray(n).also { ALEA.nextBytes(it) }
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun String.deHex() = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun sha256(vararg b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { b.forEach { update(it) }; digest() }
fun ByteArray.b64() = Base64.encodeToString(this, Base64.NO_WRAP)
fun String.deB64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)

object Aes {
    fun chiffrer(cle: ByteArray, clair: ByteArray): ByteArray {
        val iv = hasard(12)
        return iv + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(cle, "AES"), GCMParameterSpec(128, iv)); doFinal(clair) }
    }

    fun dechiffrer(cle: ByteArray, b: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(cle, "AES"), GCMParameterSpec(128, b, 0, 12)); doFinal(b, 12, b.size - 12) }
}

/** Une invitation = clés publiques + nom. C'est le contenu du QR code. */
class Invitation(val cle: IdentityKey, val preCle: ByteArray, val signature: ByteArray, val nom: String) {
    val boite get() = boite(cle)
    fun texte() = PREFIXE + Base64.encodeToString(byteArrayOf(1) + cle.serialize() + preCle + signature + nom.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    companion object {
        const val PREFIXE = "piaille:"

        /** Retrouve une invitation n'importe où dans un texte collé ; null si absente ou abîmée. */
        fun lire(texte: String): Invitation? = runCatching {
            val b = Base64.decode(Regex("piaille:([A-Za-z0-9_-]+)").find(texte)!!.groupValues[1], Base64.URL_SAFE)
            require(b[0].toInt() == 1)
            val cle = IdentityKey(b.copyOfRange(1, 34)); val pre = b.copyOfRange(34, 67); val sig = b.copyOfRange(67, 131)
            require(cle.publicKey.verifySignature(pre, sig))
            Invitation(cle, pre, sig, String(b, 131, b.size - 131).trim().take(40).ifEmpty { "Sans nom" })
        }.getOrNull()
    }
}

/** Adresse publique d'une personne : empreinte de sa clé. Deux clés différentes = deux adresses. */
fun boite(cle: IdentityKey) = sha256("piaille-boite".toByteArray(), cle.serialize()).hex()

/** Chiffrement de bout en bout : protocole Signal (X3DH + double cliquet), par la bibliothèque officielle. */
class Crypto(private val base: Base) {
    private val paire = IdentityKeyPair(base.secret("identite") { IdentityKeyPair.generate().serialize() })
    private val preCle = SignedPreKeyRecord(base.secret("precle") {
        val k = Curve.generateKeyPair()
        SignedPreKeyRecord(1, System.currentTimeMillis(), k, paire.privateKey.calculateSignature(k.publicKey.serialize())).serialize()
    })
    val cle: IdentityKey = paire.publicKey
    val maBoite = boite(cle)

    private val store = object : InMemorySignalProtocolStore(paire, 1) {
        override fun loadSession(a: SignalProtocolAddress) = base.session(a.name)?.let { SessionRecord(it) } ?: SessionRecord()
        override fun storeSession(a: SignalProtocolAddress, r: SessionRecord) = base.session(a.name, r.serialize())
        override fun containsSession(a: SignalProtocolAddress) = base.session(a.name)?.let { SessionRecord(it).hasSenderChain() } ?: false
        override fun deleteSession(a: SignalProtocolAddress) = base.session(a.name, null)
        override fun saveIdentity(a: SignalProtocolAddress, k: IdentityKey) = false
        // L'adresse est l'empreinte de la clé : une clé qui ne correspond pas est forcément fausse.
        override fun isTrustedIdentity(a: SignalProtocolAddress, k: IdentityKey, d: IdentityKeyStore.Direction) = boite(k) == a.name
        override fun getIdentity(a: SignalProtocolAddress) = base.contact(a.name)?.let { IdentityKey(it.cle) }
    }.apply { storeSignedPreKey(1, preCle) }

    private fun adresse(b: String) = SignalProtocolAddress(b, 1)
    fun invitation(nom: String) = Invitation(cle, preCle.keyPair.publicKey.serialize(), preCle.signature, nom)

    fun ouvrirSession(i: Invitation) = SessionBuilder(store, adresse(i.boite))
        .process(PreKeyBundle(1, 1, PreKeyBundle.NULL_PRE_KEY_ID, null, 1, Curve.decodePoint(i.preCle, 0), i.signature, i.cle))

    fun chiffrer(pour: String, clair: ByteArray): ByteArray = SessionCipher(store, adresse(pour)).encrypt(clair).let { byteArrayOf(it.type.toByte()) + it.serialize() }

    /** Rend le message et, si c'est un premier contact, la clé de l'expéditeur. */
    fun dechiffrer(de: String, b: ByteArray): Pair<ByteArray, IdentityKey?> {
        val c = SessionCipher(store, adresse(de)); val corps = b.copyOfRange(1, b.size)
        if (b[0].toInt() != CiphertextMessage.PREKEY_TYPE) return c.decrypt(SignalMessage(corps)) to null
        val m = PreKeySignalMessage(corps)
        require(boite(m.identityKey) == de) { "clé et adresse différentes" }
        return c.decrypt(m) to m.identityKey
    }

    // ---- enveloppe : cache aux relais qui écrit à qui (clé jetable + AES-GCM) ----
    fun sceller(pour: IdentityKey, clair: ByteArray): ByteArray {
        val k = Curve.generateKeyPair(); val pub = k.publicKey.serialize()
        return pub + Aes.chiffrer(cleEnveloppe(k, pub, pour), clair)
    }

    private fun cleEnveloppe(k: ECKeyPair, pub: ByteArray, pour: IdentityKey) =
        HKDF.deriveSecrets(Curve.calculateAgreement(pour.publicKey, k.privateKey), pub + pour.serialize(), "piaille-enveloppe-1".toByteArray(), 32)

    fun ouvrir(b: ByteArray): ByteArray? = runCatching {
        val pub = b.copyOfRange(0, 33)
        val cleAes = HKDF.deriveSecrets(Curve.calculateAgreement(Curve.decodePoint(pub, 0), paire.privateKey), pub + cle.serialize(), "piaille-enveloppe-1".toByteArray(), 32)
        Aes.dechiffrer(cleAes, b.copyOfRange(33, b.size))
    }.getOrNull()

    fun signer(b: ByteArray): ByteArray = paire.privateKey.calculateSignature(b)

    /** Les 60 chiffres à comparer de vive voix. */
    fun empreinte(autre: IdentityKey): String = NumericFingerprintGenerator(5200)
        .createFor(2, maBoite.toByteArray(), cle, boite(autre).toByteArray(), autre).displayableFingerprint.displayText
}

/** Signature BIP340, exigée par les relais. Clé jetable à chaque dépôt : elle ne protège rien et n'identifie personne. */
object Schnorr {
    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val G = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16) to
        BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)

    private fun plus(a: Pair<BigInteger, BigInteger>?, b: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
        if (a == null) return b
        if (b == null) return a
        val l = if (a.first == b.first) {
            if (a.second != b.second) return null
            a.first.pow(2).multiply(BigInteger.valueOf(3)).multiply(a.second.shiftLeft(1).modInverse(P)).mod(P)
        } else (b.second - a.second).multiply((b.first - a.first).mod(P).modInverse(P)).mod(P)
        val x = (l * l - a.first - b.first).mod(P)
        return x to (l * (a.first - x) - a.second).mod(P)
    }

    private fun fois(k: BigInteger): Pair<BigInteger, BigInteger> {
        var r: Pair<BigInteger, BigInteger>? = null
        for (i in k.bitLength() - 1 downTo 0) { r = plus(r, r); if (k.testBit(i)) r = plus(r, G) }
        return r!!
    }

    private fun BigInteger.o32() = toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
    private fun scalaire(): BigInteger { while (true) { val k = BigInteger(256, ALEA); if (k.signum() > 0 && k < N) return k } }

    class Cle {
        private val d: BigInteger
        val pub: ByteArray
        init { val k = scalaire(); val p = fois(k); d = if (p.second.testBit(0)) N - k else k; pub = p.first.o32() }

        fun signer(m: ByteArray): ByteArray {
            var k = scalaire(); val r = fois(k); if (r.second.testBit(0)) k = N - k
            val t = sha256("BIP0340/challenge".toByteArray())
            val e = BigInteger(1, sha256(t, t, r.first.o32(), pub, m)).mod(N)
            return r.first.o32() + (k + e * d).mod(N).o32()
        }
    }
}
