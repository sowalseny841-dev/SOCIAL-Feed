package com.socialfeed.app.services

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupNotifications
import com.socialfeed.app.ui.auth.AuthActivity

class FCMService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Push.save(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // Téléphone utilisé avant avec un autre compte : il peut encore recevoir les notifications de ce compte.
        // On n'affiche rien si personne n'est connecté, ni pour ses propres actions (ex. son propre appel).
        val me = com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
        val author = message.data["callerId"] ?: message.data["actorId"] ?: message.data["senderId"] ?: message.data["startedById"]
        if (message.data["type"] != null && (me == null || author == me)) {
            android.util.Log.i("Push", "notification ignorée (autre compte ou ma propre action)")
            return
        }
        if (message.data["type"] == "group_message") {
            GroupNotifications.show(this, message.data)
            return
        }
        if (message.data["type"] == "call") {
            com.socialfeed.app.calls.IncomingCalls.onPush(this, message.data)
            return
        }
        if (message.data["type"] == "group_call") {
            com.socialfeed.app.calls.GroupCalls.onPush(this, message.data)
            return
        }
        if (message.data["type"] == "call_end") {
            val d = message.data
            d["callId"]?.let { id ->
                if (d["missed"] == "true") com.socialfeed.app.calls.IncomingCalls.missed(this, id,
                    d["callerName"].orEmpty(), d["groupId"].orEmpty(), d["otherId"].orEmpty(), d["video"] == "true")
                else com.socialfeed.app.calls.IncomingCalls.cancel(this, id)
            }
            return
        }
        if (message.data["type"] == "activity") {
            com.socialfeed.app.social.ActivityNotifications.show(this, message.data)
            return
        }
        val title = message.notification?.title ?: "SocialFeed"
        val body = message.notification?.body ?: return

        val intent = Intent(this, AuthActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        else PendingIntent.FLAG_UPDATE_CURRENT

        val pendingIntent = PendingIntent.getActivity(this, 0, intent, flags)

        val notification = NotificationCompat.Builder(this, "socialfeed_notifications")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        val notifId = System.currentTimeMillis().toInt()
        getSystemService(NotificationManager::class.java)
            ?.notify(notifId, notification)
    }
}
