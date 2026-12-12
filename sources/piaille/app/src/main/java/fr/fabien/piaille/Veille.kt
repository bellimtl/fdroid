package fr.fabien.piaille

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon

/** Garde Piaille à l'écoute en arrière-plan : sans serveur central, personne d'autre ne peut réveiller le téléphone. */
class Veille : Service() {
    override fun onBind(i: Intent?) = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        Notif.canaux(this)
        val n = Notification.Builder(this, "veille").setSmallIcon(R.drawable.ic_notif).setContentTitle("Piaille est à l'écoute")
            .setContentIntent(Notif.ouvrir(this, null)).setOngoing(true).setShowWhen(false).build()
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING) else startForeground(1, n)
        }.onFailure { stopSelf(); return START_NOT_STICKY }
        val m = runCatching { Moteur.get(this) }.getOrNull() ?: return START_NOT_STICKY
        m.demarrer()
        if (i?.action == "repondre") {
            val b = i.getStringExtra("boite"); val t = RemoteInput.getResultsFromIntent(i)?.getCharSequence("texte")?.toString()?.trim()
            if (b != null && !t.isNullOrEmpty()) { m.ecrire(b, t); m.marquerLu(b) }
            if (b != null) Notif.effacer(this, b)
        }
        if (i?.action == "lu") i.getStringExtra("boite")?.let { m.marquerLu(it); Notif.effacer(this, it) }
        return START_STICKY
    }

    companion object {
        fun lancer(c: Context) { runCatching { c.startForegroundService(Intent(c, Veille::class.java)) } }
    }
}

class Demarrage : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = goAsync()
        Thread { runCatching { if (Moteur.get(c).nom.isNotEmpty()) Veille.lancer(c) }; p.finish() }.start()
    }
}

object Notif {
    fun canaux(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
        NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH),
        NotificationChannel("veille", "À l'écoute", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) }))

    fun ouvrir(c: Context, b: String?): PendingIntent = PendingIntent.getActivity(c, b.hashCode(),
        Intent(c, MainActivity::class.java).setAction("ouvrir-$b").putExtra("boite", b).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun effacer(c: Context, b: String) = c.getSystemService(NotificationManager::class.java).cancel(b, 2)

    fun brancher(m: Moteur) { m.surMessage = { c, msg -> runCatching { montrer(m, c, msg) } } }

    private fun montrer(m: Moteur, c: Contact, msg: Message?) {
        val ctx = m.ctx
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33) return
        canaux(ctx)
        val cache = m.base["verrou"] == "1"   // appli verrouillée : rien de lisible dans la notification
        val n = Notification.Builder(ctx, "messages").setSmallIcon(R.drawable.ic_notif).setColor(0xFFF0643C.toInt()).setAutoCancel(true)
            .setContentIntent(ouvrir(ctx, if (c.etat == DEMANDE) null else c.boite)).setCategory(Notification.CATEGORY_MESSAGE).setVisibility(Notification.VISIBILITY_PRIVATE)
        when {
            cache -> n.setContentTitle("Piaille").setContentText("Nouveau message")
            msg == null || c.etat == DEMANDE -> n.setContentTitle(c.nom).setContentText("veut t'écrire sur Piaille")
            else -> {
                // Forme exigée par Android Auto : MessagingStyle + actions « Répondre » et « Lu » sans écran.
                val lui = Person.Builder().setName(c.nom).setKey(c.boite).build()
                n.setStyle(Notification.MessagingStyle(Person.Builder().setName("Moi").setKey("moi").build()).setConversationTitle(c.nom).setGroupConversation(false).also { s ->
                    (listOf(msg) + m.base.messages(c.boite, 6)).distinctBy { it.id }.filter { !it.moi && it.etat == 10 }.sortedBy { it.date }.forEach { s.addMessage(apercu(it), it.date, lui) }
                })
                val rep = PendingIntent.getForegroundService(ctx, c.boite.hashCode(), Intent(ctx, Veille::class.java).setAction("repondre").putExtra("boite", c.boite), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                n.addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_notif), "Répondre", rep).addRemoteInput(RemoteInput.Builder("texte").setLabel("Message").build())
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).addExtras(sansEcran()).setAllowGeneratedReplies(true).build())
                val lu = PendingIntent.getForegroundService(ctx, ("lu" + c.boite).hashCode(), Intent(ctx, Veille::class.java).setAction("lu").putExtra("boite", c.boite), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                n.addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_notif), "Lu", lu)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ).addExtras(sansEcran()).build())
            }
        }
        ctx.getSystemService(NotificationManager::class.java).notify(c.boite, 2, n.build())
    }

    /** Quelqu'un parle au talkie-walkie mais on n'est pas à l'écoute. */
    fun talkie(m: Moteur, c: Contact) = runCatching {
        val ctx = m.ctx; val cache = m.base["verrou"] == "1"; canaux(ctx)
        val ouvrir = PendingIntent.getActivity(ctx, ("t" + c.boite).hashCode(), Intent(ctx, MainActivity::class.java).setAction("talkie-${c.boite}").putExtra("talkie", c.boite).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        ctx.getSystemService(NotificationManager::class.java).notify(c.boite, 3, Notification.Builder(ctx, "messages").setSmallIcon(R.drawable.ic_notif).setColor(0xFFF0643C.toInt()).setAutoCancel(true).setContentIntent(ouvrir)
            .setContentTitle(if (cache) "Piaille" else c.nom).setContentText("${if (cache) "Quelqu'un" else c.nom} te parle au talkie-walkie").build())
    }

    /** Lu par Android Auto (via NotificationCompat) : l'action se fait sans ouvrir d'écran. */
    private fun sansEcran() = android.os.Bundle().apply { putBoolean("android.support.action.showsUserInterface", false) }

    fun apercu(m: Message) = when (m.type) { "photo" -> "📷 Photo"; "voix" -> "🎤 Message vocal"; else -> m.corps }
}
