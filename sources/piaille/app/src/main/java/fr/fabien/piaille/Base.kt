package fr.fabien.piaille

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val DEMANDE = 0   // il veut m'écrire, j'ai à accepter
const val AMI = 1
const val ATTENTE = 2   // je l'ai invité, il n'a pas encore accepté
const val BLOQUE = 3

// état d'un message envoyé
const val EN_COURS = 0
const val PARTI = 1     // déposé chiffré sur un relais
const val REMIS = 2
const val LU = 3
const val ECHEC = -1
// état d'un message reçu : 10 = pas lu, 11 = lu

data class Contact(val boite: String, val nom: String, val cle: ByteArray, val etat: Int, val verifie: Boolean, val ephemere: Int) {
    override fun equals(other: Any?) = other is Contact && boite == other.boite && nom == other.nom && etat == other.etat && verifie == other.verifie && ephemere == other.ephemere
    override fun hashCode() = boite.hashCode()
}

data class Message(
    val id: String, val boite: String, val moi: Boolean, val type: String, val corps: String, val date: Long,
    val etat: Int, val ephemere: Int, val duree: Int, val complet: Boolean, val reponse: String, val reacMoi: String, val reacLui: String,
)

class Envoi(val rang: Long, val id: String, val boite: String, val msg: String, val env: ByteArray, val date: Long, val essais: Int, val relais: Int)

/** Clé de la base, elle-même protégée par la puce de sécurité du téléphone. */
object Coffre {
    fun cle(ctx: Context): ByteArray {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val k = ks.getKey("piaille", null) as SecretKey? ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("piaille", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        val p = ctx.getSharedPreferences("coffre", 0)
        p.getString("cle", null)?.let { s ->
            val b = s.deB64()
            return Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, b, 0, 12)); doFinal(b, 12, b.size - 12) }
        }
        val neuve = hasard(32)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k) }
        check(p.edit().putString("cle", (c.iv + c.doFinal(neuve)).b64()).commit())
        return neuve
    }
}

/** Tout ce qui est écrit sur le téléphone : contacts, messages et clés (contenus chiffrés). */
class Base(ctx: Context, nom: String, private val cle: ByteArray) : SQLiteOpenHelper(ctx, nom, null, 1) {
    private val dossier = File(ctx.filesDir, "medias-$nom").apply { mkdirs() }

    override fun onCreate(d: SQLiteDatabase) {
        listOf(
            "kv(k TEXT PRIMARY KEY, v BLOB)",
            "contacts(boite TEXT PRIMARY KEY, nom TEXT, cle BLOB, etat INT, verifie INT DEFAULT 0, ephemere INT DEFAULT 0)",
            "sessions(boite TEXT PRIMARY KEY, rec BLOB)",
            "messages(id TEXT, boite TEXT, moi INT, type TEXT, corps BLOB, date INT, etat INT, ephemere INT DEFAULT 0, fin INT DEFAULT 0, duree INT DEFAULT 0, morceaux INT DEFAULT 0, complet INT DEFAULT 1, reponse TEXT DEFAULT '', reacmoi TEXT DEFAULT '', reaclui TEXT DEFAULT '', PRIMARY KEY(boite, id))",
            "morceaux(boite TEXT, msg TEXT, i INT, data BLOB, PRIMARY KEY(boite, msg, i))",
            "envois(rang INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE, boite TEXT, msg TEXT, env BLOB, date INT, essais INT DEFAULT 0, prochain INT DEFAULT 0, relais INT DEFAULT 0)",
            "recus(id TEXT PRIMARY KEY, date INT)",
        ).forEach { d.execSQL("CREATE TABLE $it") }
        d.execSQL("CREATE INDEX im ON messages(boite, date)")
    }

    override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {}

    private val w get() = writableDatabase
    private fun <T> lire(sql: String, vararg a: Any, f: (Cursor) -> T): List<T> =
        w.rawQuery(sql, a.map { it.toString() }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(f(c)) } }
    fun faire(sql: String, vararg a: Any?) = w.execSQL(sql, a)
    fun <T> ensemble(f: () -> T): T { w.beginTransaction(); try { return f().also { w.setTransactionSuccessful() } } finally { w.endTransaction() } }
    private fun c(b: ByteArray) = Aes.chiffrer(cle, b)
    private fun d(b: ByteArray) = Aes.dechiffrer(cle, b)

    // ---- réglages et secrets ----
    operator fun get(k: String): String? = lire("SELECT v FROM kv WHERE k=?", k) { String(d(it.getBlob(0))) }.firstOrNull()
    operator fun set(k: String, v: String) = faire("INSERT OR REPLACE INTO kv VALUES(?,?)", k, c(v.toByteArray()))
    fun secret(k: String, neuf: () -> ByteArray): ByteArray = get(k)?.deB64() ?: neuf().also { set(k, it.b64()) }

    fun session(b: String) = lire("SELECT rec FROM sessions WHERE boite=?", b) { d(it.getBlob(0)) }.firstOrNull()
    fun session(b: String, r: ByteArray?) = if (r == null) faire("DELETE FROM sessions WHERE boite=?", b) else faire("INSERT OR REPLACE INTO sessions VALUES(?,?)", b, c(r))

    // ---- contacts ----
    private fun contact(c: Cursor) = Contact(c.getString(0), c.getString(1), c.getBlob(2), c.getInt(3), c.getInt(4) == 1, c.getInt(5))
    fun contact(b: String) = lire("SELECT * FROM contacts WHERE boite=?", b, f = ::contact).firstOrNull()
    fun contacts() = lire("SELECT * FROM contacts ORDER BY (SELECT MAX(date) FROM messages m WHERE m.boite=contacts.boite) DESC, nom", f = ::contact)
    fun ajouter(b: String, nom: String, cle: ByteArray, etat: Int) = faire("INSERT OR IGNORE INTO contacts(boite,nom,cle,etat) VALUES(?,?,?,?)", b, nom, cle, etat)
    fun modifier(b: String, champ: String, v: Any) = faire("UPDATE contacts SET $champ=? WHERE boite=?", v, b)
    fun oublier(b: String) = ensemble {
        viderMessages(b)
        for (t in listOf("contacts", "sessions", "envois")) faire("DELETE FROM $t WHERE boite=?", b)
    }

    fun viderMessages(b: String) {
        lire("SELECT id FROM messages WHERE boite=?", b) { it.getString(0) }.forEach { fichier(b, it).delete() }
        faire("DELETE FROM messages WHERE boite=?", b); faire("DELETE FROM morceaux WHERE boite=?", b)
        faire("DELETE FROM envois WHERE boite=? AND msg<>''", b)
    }

    // ---- messages ----
    private val champs = "id,boite,moi,type,corps,date,etat,ephemere,duree,complet,reponse,reacmoi,reaclui"
    private fun message(c: Cursor) = Message(c.getString(0), c.getString(1), c.getInt(2) == 1, c.getString(3), String(d(c.getBlob(4))), c.getLong(5), c.getInt(6), c.getInt(7), c.getInt(8), c.getInt(9) == 1, c.getString(10), c.getString(11), c.getString(12))
    fun messages(b: String, n: Int) = lire("SELECT $champs FROM messages WHERE boite=? ORDER BY date DESC, rowid DESC LIMIT $n", b, f = ::message)
    fun message(b: String, id: String) = lire("SELECT $champs FROM messages WHERE boite=? AND id=?", b, id, f = ::message).firstOrNull()
    fun dernier(b: String) = messages(b, 1).firstOrNull()
    fun nonLus(b: String) = lire("SELECT COUNT(*) FROM messages WHERE boite=? AND etat=10", b) { it.getInt(0) }.first()
    fun combien(b: String) = lire("SELECT COUNT(*) FROM messages WHERE boite=?", b) { it.getInt(0) }.first()

    fun inserer(m: Message, morceaux: Int = 0): Boolean = w.insertWithOnConflict("messages", null, ContentValues().apply {
        put("id", m.id); put("boite", m.boite); put("moi", m.moi); put("type", m.type); put("corps", c(m.corps.toByteArray())); put("date", m.date)
        put("etat", m.etat); put("ephemere", m.ephemere); put("duree", m.duree); put("complet", m.complet); put("reponse", m.reponse); put("morceaux", morceaux)
        if (m.moi && m.ephemere > 0) put("fin", System.currentTimeMillis() + m.ephemere * 1000L)
    }, SQLiteDatabase.CONFLICT_IGNORE) >= 0

    fun avancer(b: String, id: String, etat: Int) = faire("UPDATE messages SET etat=? WHERE boite=? AND id=? AND moi=1 AND etat<?", etat, b, id, etat)
    fun champ(b: String, id: String, champ: String, v: Any) = faire("UPDATE messages SET $champ=? WHERE boite=? AND id=?", v, b, id)
    fun supprimer(b: String, id: String) {
        faire("DELETE FROM messages WHERE boite=? AND id=?", b, id); faire("DELETE FROM morceaux WHERE boite=? AND msg=?", b, id)
        fichier(b, id).delete()
    }

    /** Marque tout comme lu et rend les messages concernés ; les éphémères commencent à s'effacer. */
    fun lireTout(b: String): List<String> {
        val ids = lire("SELECT id FROM messages WHERE boite=? AND etat=10", b) { it.getString(0) }
        if (ids.isNotEmpty()) {
            faire("UPDATE messages SET fin=?+ephemere*1000 WHERE boite=? AND etat=10 AND ephemere>0", System.currentTimeMillis(), b)
            faire("UPDATE messages SET etat=11 WHERE boite=? AND etat=10", b)
        }
        return ids
    }

    fun perimes(): Boolean {
        val l = lire("SELECT boite,id FROM messages WHERE fin>0 AND fin<?", System.currentTimeMillis()) { it.getString(0) to it.getString(1) }
        l.forEach { supprimer(it.first, it.second); faire("DELETE FROM envois WHERE boite=? AND msg=?", it.first, it.second) }
        return l.isNotEmpty()
    }

    // ---- photos et messages vocaux (fichiers chiffrés) ----
    private fun fichier(b: String, id: String) = File(dossier, sha256("$b/$id".toByteArray()).hex().take(32))
    fun media(b: String, id: String): ByteArray? = fichier(b, id).takeIf { it.exists() }?.let { f -> runCatching { d(f.readBytes()) }.getOrNull() }
    fun media(b: String, id: String, o: ByteArray) = fichier(b, id).writeBytes(c(o))

    fun morceau(b: String, msg: String, i: Int, o: ByteArray) = faire("INSERT OR IGNORE INTO morceaux VALUES(?,?,?,?)", b, msg, i, c(o))

    /** Si tous les morceaux sont là, recolle le fichier. */
    fun recoller(b: String, msg: String): Boolean {
        val n = lire("SELECT morceaux FROM messages WHERE boite=? AND id=? AND complet=0", b, msg) { it.getInt(0) }.firstOrNull() ?: return false
        val l = lire("SELECT i,data FROM morceaux WHERE boite=? AND msg=? ORDER BY i", b, msg) { it.getInt(0) to it.getBlob(1) }.filter { it.first in 0 until n }
        if (l.size < n) return false
        media(b, msg, java.io.ByteArrayOutputStream().apply { l.forEach { write(d(it.second)) } }.toByteArray())
        faire("DELETE FROM morceaux WHERE boite=? AND msg=?", b, msg); champ(b, msg, "complet", 1)
        return true
    }

    fun tailleMorceaux(b: String) = lire("SELECT COUNT(*) FROM morceaux WHERE boite=?", b) { it.getInt(0) }.first()

    // ---- file d'envoi ----
    private fun envoi(c: Cursor) = Envoi(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getBlob(4), c.getLong(5), c.getInt(6), c.getInt(7))
    fun envoyer(id: String, b: String, msg: String, env: ByteArray) = faire("INSERT INTO envois(id,boite,msg,env,date) VALUES(?,?,?,?,?)", id, b, msg, env, System.currentTimeMillis())
    fun aEnvoyer(n: Int) = lire("SELECT rang,id,boite,msg,env,date,essais,relais FROM envois WHERE prochain<=${System.currentTimeMillis()} ORDER BY rang LIMIT $n", f = ::envoi)
    fun prochainEnvoi() = lire("SELECT MIN(prochain) FROM envois") { if (it.isNull(0)) null else it.getLong(0) }.first()
    fun reporter(e: Envoi, ms: Long, relais: Boolean) = faire("UPDATE envois SET essais=essais+1, relais=relais+?, prochain=? WHERE rang=?", if (relais) 1 else 0, System.currentTimeMillis() + ms, e.rang)
    fun relancer(b: String) = faire("UPDATE envois SET prochain=0 WHERE boite=?", b)
    fun resteEnvoi(b: String, msg: String) = lire("SELECT COUNT(*) FROM envois WHERE boite=? AND msg=?", b, msg) { it.getInt(0) }.first()
    fun enAttente(b: String) = lire("SELECT msg FROM envois WHERE boite=? AND msg<>'' GROUP BY msg ORDER BY MIN(rang)", b) { it.getString(0) }
    fun viderEnvois(b: String) = faire("DELETE FROM envois WHERE boite=?", b)
    fun grosEnvoi(b: String) = lire("SELECT COUNT(*) FROM envois WHERE boite=? AND length(env)>8000", b) { it.getInt(0) }.first() > 0
    fun accuse(b: String, id: String): String? {
        val m = lire("SELECT msg FROM envois WHERE id=? AND boite=?", id, b) { it.getString(0) }.firstOrNull() ?: return null
        faire("DELETE FROM envois WHERE id=?", id); return m
    }

    /** Vrai si l'identifiant est nouveau. */
    fun nouveau(id: String): Boolean = w.insertWithOnConflict("recus", null, ContentValues().apply { put("id", id); put("date", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_IGNORE) >= 0
    fun oublierRecu(id: String) = faire("DELETE FROM recus WHERE id=?", id)
    fun nettoyer() = faire("DELETE FROM recus WHERE date<?", System.currentTimeMillis() - 30 * 86400_000L)

    fun toutEffacer() { dossier.listFiles()?.forEach { it.delete() }; for (t in listOf("kv", "contacts", "sessions", "messages", "morceaux", "envois", "recus")) faire("DELETE FROM $t") }
}
