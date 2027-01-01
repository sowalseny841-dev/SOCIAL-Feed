package com.socialfeed.app.calls

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.socialfeed.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Appels entrants : notification plein écran qui sonne (comme un appel téléphonique),
 * avec « Répondre » et « Refuser ». Déclenchée par la notification push « call » envoyée
 * par la fonction serveur notifyCall, retirée par « call_end ».
 */
object IncomingCalls {
    /** Canal sonore (appels de groupe, et secours si le service de sonnerie est refusé).
     *  Nouvel identifiant : Android fige le son d'un canal à sa création, l'ancien pouvait être muet. */
    const val CHANNEL_ID = "calls_ring_v2"
    private const val SILENT_CHANNEL_ID = "calls_incoming_silent"   // la sonnerie est jouée par CallService
    const val ONGOING_CHANNEL_ID = "calls_ongoing"
    private const val MISSED_CHANNEL_ID = "calls_missed"
    private const val NOTIF_BASE = 0x5ca11
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun idFor(callId: String) = NOTIF_BASE + callId.hashCode()
    private fun missedIdFor(callId: String) = idFor(callId) + 7

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.deleteNotificationChannel("calls_incoming") }   // ancien canal
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Sonnerie des appels", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Sonnerie des appels vocaux et vidéo"
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 800, 600, 800, 600)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        })
        nm.createNotificationChannel(NotificationChannel(SILENT_CHANNEL_ID, "Appels entrants", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Écran d'appel entrant (la sonnerie est celle du téléphone)"
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        })
        nm.createNotificationChannel(NotificationChannel(ONGOING_CHANNEL_ID, "Appel en cours", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Garde l'appel actif quand on quitte l'écran d'appel"
            setSound(null, null)
        })
        nm.createNotificationChannel(NotificationChannel(MISSED_CHANNEL_ID, "Appels manqués", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Appels auxquels vous n'avez pas répondu"
        })
    }

    private fun allowed(context: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Push « call » reçu. */
    fun onPush(context: Context, data: Map<String, String>) {
        val callId = data["callId"] ?: return
        if (!GroupCalls.firstShow(callId)) return   // déjà affiché par l'écoute dans l'appli
        // Déjà en ligne : l'appelant entend « occupé(e) »
        if (Calls.activeCallId != null && Calls.activeCallId != callId) {
            scope.launch { runCatching { Calls.hangup(callId, "busy") } }
            return
        }
        show(context, callId, data["callerName"].orEmpty().ifBlank { "Quelqu'un" }, data["video"] == "true")
    }

    /** Fait sonner : service de sonnerie, ou notification sonore si Android le refuse. */
    fun show(context: Context, callId: String, name: String, video: Boolean) {
        if (!allowed(context)) return
        if (!CallService.ring(context, callId, name, video)) notifyWithSound(context, callId, name, video)
    }

    fun notifyWithSound(context: Context, callId: String, name: String, video: Boolean) {
        if (!allowed(context)) return
        val n = build(context, callId, name, video, silent = false)
        n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
        try { NotificationManagerCompat.from(context).notify(idFor(callId), n) } catch (_: SecurityException) { }
    }

    fun build(context: Context, callId: String, name: String, video: Boolean, silent: Boolean): android.app.Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val ring = CallActivity.incomingIntent(context, callId, accept = false)
        val accept = CallActivity.incomingIntent(context, callId, accept = true)
        val decline = Intent(context, CallActionReceiver::class.java)
            .setAction(CallActionReceiver.ACTION_DECLINE).putExtra(CallActivity.EXTRA_CALL_ID, callId)
        return NotificationCompat.Builder(context, if (silent) SILENT_CHANNEL_ID else CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name.ifBlank { "Quelqu'un" })
            .setContentText(if (video) "Appel vidéo entrant…" else "Appel vocal entrant…")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(silent)
            .setTimeoutAfter(CALL_RING_MS)
            .setContentIntent(PendingIntent.getActivity(context, idFor(callId), ring, flags))
            .setFullScreenIntent(PendingIntent.getActivity(context, idFor(callId) + 1, ring, flags), true)
            .addAction(0, "Refuser", PendingIntent.getBroadcast(context, idFor(callId), decline, flags))
            .addAction(0, "Répondre", PendingIntent.getActivity(context, idFor(callId) + 2, accept, flags))
            .build()
    }

    /** Arrête la sonnerie et retire l'appel entrant. */
    fun cancel(context: Context, callId: String) {
        CallService.stopRing(context, callId)
        NotificationManagerCompat.from(context).cancel(idFor(callId))
    }

    /** « Appel manqué de X » avec « Rappeler » (une seule fois par appel). */
    fun missed(context: Context, callId: String, name: String, groupId: String, otherId: String, video: Boolean) {
        cancel(context, callId)
        if (!allowed(context) || groupId.isEmpty() || otherId.isEmpty()) return
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val back = Intent(context, CallActivity::class.java)
            .putExtra(CallActivity.EXTRA_GROUP_ID, groupId).putExtra(CallActivity.EXTRA_OTHER_ID, otherId)
            .putExtra(CallActivity.EXTRA_OTHER_NAME, name).putExtra(CallActivity.EXTRA_VIDEO, video)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val chat = Intent(context, com.socialfeed.app.groups.GroupChatActivity::class.java)
            .putExtra(com.socialfeed.app.groups.GroupChatActivity.EXTRA_GROUP_ID, groupId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val n = NotificationCompat.Builder(context, MISSED_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (video) "Appel vidéo manqué" else "Appel manqué")
            .setContentText(name.ifBlank { "Quelqu'un" })
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setWhen(System.currentTimeMillis()).setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, missedIdFor(callId), chat, flags))
            .addAction(0, "Rappeler", PendingIntent.getActivity(context, missedIdFor(callId) + 1, back, flags))
            .build()
        android.util.Log.i("Calls", "appel manqué affiché")
        try { NotificationManagerCompat.from(context).notify(missedIdFor(callId), n) } catch (_: SecurityException) { }
    }

    fun decline(context: Context, callId: String) {
        cancel(context, callId)
        scope.launch { runCatching { Calls.hangup(callId) } }
    }
}

/** Bouton « Refuser » de la notification, sans ouvrir l'appli. */
class CallActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_DECLINE = "com.socialfeed.app.calls.DECLINE"
        const val ACTION_HANGUP = "com.socialfeed.app.calls.HANGUP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_HANGUP) {
            // « Raccrocher » de la notification « Appel en cours » : l'écran d'appel voit la fin et se ferme
            val id = Calls.activeCallId?.takeIf { it != "pending" }
            CallService.stop(context)
            if (id == null) return
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try { runCatching { Calls.hangup(id) } } finally { pending.finish() }
            }
            return
        }
        val callId = intent.getStringExtra(CallActivity.EXTRA_CALL_ID) ?: return
        if (intent.action == ACTION_DECLINE) {
            val pending = goAsync()
            IncomingCalls.cancel(context, callId)
            CoroutineScope(Dispatchers.IO).launch {
                try { runCatching { Calls.hangup(callId) } } finally { pending.finish() }
            }
        }
    }
}
