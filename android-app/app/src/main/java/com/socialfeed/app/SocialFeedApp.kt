package com.socialfeed.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.google.firebase.FirebaseApp
import com.socialfeed.app.groups.GroupNotifications

class SocialFeedApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.socialfeed.app.services.CrashReport.install(this)
        com.socialfeed.app.ui.account.AppSettings.applyTheme(this)
        FirebaseApp.initializeApp(this)
        // Mode démo (captures d'écran) : émulateurs Firebase de l'ordinateur hôte, pas la vraie base
        if (resources.getBoolean(R.bool.demo_emulator)) {
            com.google.firebase.auth.FirebaseAuth.getInstance().useEmulator("10.0.2.2", 9099)
            com.google.firebase.firestore.FirebaseFirestore.getInstance().useEmulator("10.0.2.2", 8080)
        }
        com.socialfeed.app.services.Crash.start(this)
        com.socialfeed.app.services.Net.start(this)
        createNotificationChannels()
        // Sonnerie des appels (privés et de groupe) sans fonction serveur
        com.socialfeed.app.services.DiskCache.init(this)
        com.socialfeed.app.calls.GroupCalls.watch(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "socialfeed_notifications",
                "Notifications SocialFeed",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Likes, commentaires, abonnés"
                enableVibration(true)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
        GroupNotifications.createChannel(this)
        com.socialfeed.app.social.ActivityNotifications.createChannel(this)
        com.socialfeed.app.calls.IncomingCalls.createChannel(this)
    }
}
