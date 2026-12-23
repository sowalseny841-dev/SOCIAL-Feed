package com.socialfeed.app.social

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.TaskStackBuilder
import androidx.core.content.ContextCompat
import com.socialfeed.app.R
import com.socialfeed.app.ui.feed.MainActivity
import com.socialfeed.app.ui.feed.NotificationsActivity

/** « J'aime », commentaires et nouveaux abonnés (envoyés par les Cloud Functions notifyLike/Comment/Follow). */
object ActivityNotifications {

    const val CHANNEL_ID = "activity"

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Activité", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "« J'aime », commentaires et nouveaux abonnés"
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    fun show(context: Context, data: Map<String, String>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val name = data["actorName"].orEmpty().ifBlank { "Quelqu'un" }
        val (title, text) = when (data["kind"]) {
            "like" -> "❤️ $name aime votre publication" to "Touchez pour voir vos notifications"
            "comment" -> "💬 $name a commenté votre publication" to data["text"].orEmpty()
            "follow" -> "👤 $name s'est abonné(e) à vous" to "Touchez pour voir son profil et vous abonner en retour"
            else -> return
        }
        val pi = TaskStackBuilder.create(context)
            .addNextIntent(Intent(context, MainActivity::class.java))
            .addNextIntent(Intent(context, NotificationsActivity::class.java))
            .getPendingIntent(CHANNEL_ID.hashCode(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Une notification par publication (ou par abonné) : les « J'aime » suivants la remplacent
        val tag = "${data["kind"]}-${data["postId"].orEmpty().ifEmpty { data["actorId"].orEmpty() }}"
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(tag, 1, n) }
    }
}
