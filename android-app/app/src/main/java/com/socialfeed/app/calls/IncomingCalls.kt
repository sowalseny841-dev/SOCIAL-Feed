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
    const val CHANNEL_ID = "calls_incoming"
    private const val NOTIF_BASE = 0x5ca11
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun idFor(callId: String) = NOTIF_BASE + callId.hashCode()

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Appels entrants", NotificationManager.IMPORTANCE_HIGH).apply {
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
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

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

    fun show(context: Context, callId: String, name: String, video: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val ring = CallActivity.incomingIntent(context, callId, accept = false)
        val accept = CallActivity.incomingIntent(context, callId, accept = true)
        val decline = Intent(context, CallActionReceiver::class.java)
            .setAction(CallActionReceiver.ACTION_DECLINE).putExtra(CallActivity.EXTRA_CALL_ID, callId)
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name)
            .setContentText(if (video) "Appel vidéo entrant…" else "Appel vocal entrant…")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setTimeoutAfter(CALL_RING_MS)
            .setContentIntent(PendingIntent.getActivity(context, idFor(callId), ring, flags))
            .setFullScreenIntent(PendingIntent.getActivity(context, idFor(callId) + 1, ring, flags), true)
            .addAction(0, "Refuser", PendingIntent.getBroadcast(context, idFor(callId), decline, flags))
            .addAction(0, if (video) "Répondre" else "Répondre", PendingIntent.getActivity(context, idFor(callId) + 2, accept, flags))
            .build()
        n.flags = n.flags or android.app.Notification.FLAG_INSISTENT
        try {
            NotificationManagerCompat.from(context).notify(idFor(callId), n)
        } catch (_: SecurityException) { }
    }

    fun cancel(context: Context, callId: String) {
        NotificationManagerCompat.from(context).cancel(idFor(callId))
    }

    fun decline(context: Context, callId: String) {
        cancel(context, callId)
        scope.launch { runCatching { Calls.hangup(callId) } }
    }
}

/** Bouton « Refuser » de la notification, sans ouvrir l'appli. */
class CallActionReceiver : BroadcastReceiver() {
    companion object { const val ACTION_DECLINE = "com.socialfeed.app.calls.DECLINE" }

    override fun onReceive(context: Context, intent: Intent) {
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
