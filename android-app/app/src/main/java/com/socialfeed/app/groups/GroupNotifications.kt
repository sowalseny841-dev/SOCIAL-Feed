package com.socialfeed.app.groups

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

/**
 * Notifications des messages de groupe : une notification par groupe, qui empile les
 * derniers messages (« 3 nouveaux messages »), et qui ouvre directement la discussion.
 */
object GroupNotifications {

    const val CHANNEL_ID = "group_messages"
    private const val MAX_LINES = 6

    /** Groupe actuellement affiché à l'écran : pas de notification pour lui. */
    @Volatile var openGroupId: String? = null

    private val pending = mutableMapOf<String, MutableList<String>>()

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, "Messages de groupe", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Nouveaux messages dans vos groupes"
            enableVibration(true)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun idFor(groupId: String) = groupId.hashCode()

    fun show(context: Context, data: Map<String, String>) {
        val groupId = data["groupId"] ?: return
        if (groupId == openGroupId) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return

        // Conversation privée : le titre est le nom de la personne, sans répéter l'expéditeur
        val direct = data["direct"] == "true"
        val title = if (direct) data["senderName"].orEmpty().ifBlank { "Message privé" }
            else "${data["groupEmoji"] ?: "💬"} ${data["groupName"] ?: "Groupe"}"
        val line = if (direct) data["text"].orEmpty() else "${data["senderName"].orEmpty()} : ${data["text"].orEmpty()}"
        val lines = synchronized(pending) {
            pending.getOrPut(groupId) { mutableListOf() }.apply {
                add(line); while (size > MAX_LINES) removeAt(0)
            }.toList()
        }
        val count = lines.size

        // Retour arrière logique : Accueil → Groupes → Discussion
        val chat = Intent(context, GroupChatActivity::class.java).putExtra(GroupChatActivity.EXTRA_GROUP_ID, groupId)
        val pi = TaskStackBuilder.create(context)
            .addNextIntent(Intent(context, MainActivity::class.java))
            .addNextIntent(Intent(context, GroupsActivity::class.java))
            .addNextIntent(chat)
            .getPendingIntent(idFor(groupId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
        lines.forEach { style.addLine(it) }
        if (count > 1) style.setSummaryText("$count nouveaux messages")

        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(if (count > 1) "$count nouveaux messages · $line" else line)
            .setStyle(style)
            .setNumber(count)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(idFor(groupId), n)
        } catch (_: SecurityException) { }
    }

    /** À l'ouverture de la discussion : la notification disparaît. */
    fun clear(context: Context, groupId: String) {
        synchronized(pending) { pending.remove(groupId) }
        NotificationManagerCompat.from(context).cancel(idFor(groupId))
    }
}
