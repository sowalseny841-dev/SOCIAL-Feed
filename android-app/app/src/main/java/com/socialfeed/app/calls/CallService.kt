package com.socialfeed.app.calls

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.socialfeed.app.R

/**
 * Service des appels, au premier plan (comme WhatsApp) :
 *  - RING : fait sonner le téléphone pour un appel entrant, même appli fermée. La sonnerie est
 *    jouée ici (sonnerie du téléphone, en boucle) et non par le canal de notification, que certains
 *    téléphones rendent muet. Respecte le mode du téléphone : silencieux → rien, vibreur → vibre.
 *  - ONGOING : « Appel en cours » : Android ne coupe pas le micro quand on quitte l'écran d'appel.
 */
class CallService : Service() {

    companion object {
        private const val ACTION_RING = "ring"
        private const val ACTION_ONGOING = "ongoing"
        private const val ACTION_STOP_RING = "stop_ring"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_VIDEO = "video"
        private const val EXTRA_GROUP = "group"
        private const val ONGOING_ID = 0x5ca1f

        @Volatile private var ringingCallId: String? = null
        @Volatile private var ongoing = false

        /** Appel entrant : sonne. Renvoie false si Android refuse (la notification sonore prend le relais). */
        fun ring(context: Context, callId: String, name: String, video: Boolean): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, CallService::class.java)
                .setAction(ACTION_RING).putExtra(CallActivity.EXTRA_CALL_ID, callId)
                .putExtra(EXTRA_NAME, name).putExtra(EXTRA_VIDEO, video))
            true
        }.getOrElse { Log.w("Calls", "service de sonnerie refusé : ${it.message}"); false }

        /** Arrête la sonnerie de cet appel (répondu, refusé, terminé…). */
        fun stopRing(context: Context, callId: String) {
            if (ringingCallId != callId) return
            ringingCallId = null
            runCatching {
                context.startService(Intent(context, CallService::class.java)
                    .setAction(ACTION_STOP_RING).putExtra(CallActivity.EXTRA_CALL_ID, callId))
            }.onFailure { if (!ongoing) context.stopService(Intent(context, CallService::class.java)) }
        }

        /** Appel en cours (démarré depuis l'écran d'appel, au premier plan). */
        /** groupId non vide : appel de groupe (la notification rouvre l'écran d'appel de groupe). */
        fun startOngoing(context: Context, name: String, video: Boolean, groupId: String = "") {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, CallService::class.java)
                    .setAction(ACTION_ONGOING).putExtra(EXTRA_NAME, name).putExtra(EXTRA_VIDEO, video)
                    .putExtra(EXTRA_GROUP, groupId))
            }.onFailure { Log.w("Calls", "service d'appel refusé : ${it.message}") }
        }

        fun stop(context: Context) {
            ongoing = false; ringingCallId = null
            context.stopService(Intent(context, CallService::class.java))
        }
    }

    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { ringingCallId = null; stopRinging(); if (!ongoing) stopSelf() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RING -> {
                val callId = intent.getStringExtra(CallActivity.EXTRA_CALL_ID) ?: return stopIfIdle()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                val video = intent.getBooleanExtra(EXTRA_VIDEO, false)
                val n = IncomingCalls.build(this, callId, name, video, silent = true)
                if (!foreground(IncomingCalls.idFor(callId), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)) {
                    // Android a refusé le premier plan : notification sonore classique
                    IncomingCalls.notifyWithSound(this, callId, name, video)
                    return stopIfIdle()
                }
                ringingCallId = callId
                startRinging()
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, CALL_RING_MS)
            }
            ACTION_STOP_RING -> {
                stopRinging()
                intent.getStringExtra(CallActivity.EXTRA_CALL_ID)?.let { NotificationManagerCompat.from(this).cancel(IncomingCalls.idFor(it)) }
                if (!ongoing) { stopForegroundCompat(); stopSelf() }
            }
            ACTION_ONGOING -> {
                stopRinging()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                val video = intent.getBooleanExtra(EXTRA_VIDEO, false)
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                ongoing = foreground(ONGOING_ID, ongoingNotification(name, video, intent.getStringExtra(EXTRA_GROUP).orEmpty()), types)
                if (!ongoing) stopSelf()
            }
            else -> return stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun stopIfIdle(): Int { if (!ongoing && ringingCallId == null) stopSelf(); return START_NOT_STICKY }

    /** Passe au premier plan ; si le type « micro » est refusé, essaie « appel » seul (sinon Android ferme l'appli). */
    private fun foreground(id: Int, n: Notification, types: Int): Boolean {
        val tries = if (types != ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL) listOf(types, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                    else listOf(types)
        for (t in tries) {
            val ok = runCatching { ServiceCompat.startForeground(this, id, n, if (Build.VERSION.SDK_INT >= 30) t else 0); true }
                .getOrElse { Log.w("Calls", "premier plan refusé ($t) : ${it.message}"); false }
            if (ok) return true
        }
        return false
    }

    private fun stopForegroundCompat() = runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }

    private fun ongoingNotification(name: String, video: Boolean, groupId: String): Notification {
        val flags = android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        val open = (if (groupId.isEmpty()) Intent(this, CallActivity::class.java) else Intent(this, GroupCallActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val hang = Intent(this, CallActionReceiver::class.java).setAction(CallActionReceiver.ACTION_HANGUP)
        val builder = NotificationCompat.Builder(this, IncomingCalls.ONGOING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name.ifBlank { "Appel" })
            .setContentText(if (video) "Appel vidéo en cours" else "Appel en cours")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setSilent(true)
            .setUsesChronometer(true)
            .setContentIntent(android.app.PendingIntent.getActivity(this, ONGOING_ID, open, flags))
        if (groupId.isEmpty()) builder.addAction(0, "Raccrocher", android.app.PendingIntent.getBroadcast(this, ONGOING_ID, hang, flags))
        return builder.build()
    }

    // ── Sonnerie ─────────────────────────────────────────────────────────────
    private fun startRinging() {
        stopRinging()
        val audio = getSystemService(AudioManager::class.java)
        val mode = audio?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        Log.i("Calls", "sonnerie : mode du téléphone $mode")
        if (mode == AudioManager.RINGER_MODE_SILENT) return
        vibrate()
        if (mode != AudioManager.RINGER_MODE_NORMAL) return
        runCatching {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }.onFailure { Log.w("Calls", "sonnerie impossible : ${it.message}") }
    }

    private fun vibrate() {
        val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
                else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        vibrator = v
        val pattern = longArrayOf(0, 800, 600, 800, 600)
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) v?.vibrate(VibrationEffect.createWaveform(pattern, 1),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            else @Suppress("DEPRECATION") v?.vibrate(pattern, 1)
        }
    }

    private fun stopRinging() {
        handler.removeCallbacks(timeout)
        runCatching { ringtone?.stop() }; ringtone = null
        runCatching { vibrator?.cancel() }; vibrator = null
    }

    override fun onDestroy() {
        stopRinging()
        ongoing = false
        super.onDestroy()
    }
}
