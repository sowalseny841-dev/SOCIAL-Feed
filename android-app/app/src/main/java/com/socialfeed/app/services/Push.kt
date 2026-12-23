package com.socialfeed.app.services

import android.os.Build
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.tasks.await

/**
 * Enregistre l'appareil pour recevoir les notifications.
 * Un document par appareil : users/{uid}/devices/{token}
 * La fonction serveur notifyGroupMessage lit ces documents pour envoyer les notifications.
 */
object Push {

    private val db get() = FirebaseFirestore.getInstance()
    private val uid get() = FirebaseAuth.getInstance().currentUser?.uid

    /** À appeler après la connexion (sans risque si appelé plusieurs fois). */
    suspend fun register() {
        val token = runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull() ?: return
        save(token)
    }

    /** Appelé aussi par FCMService.onNewToken. */
    fun save(token: String) {
        val u = uid ?: return
        db.collection("users").document(u).collection("devices").document(token).set(
            mapOf(
                "token" to token,
                "platform" to "android",
                "model" to "${Build.MANUFACTURER} ${Build.MODEL}".take(60),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        )
    }

    /** À appeler AVANT la déconnexion : cet appareil ne reçoit plus les notifications du compte. */
    suspend fun unregister() {
        val u = uid ?: return
        runCatching {
            val token = FirebaseMessaging.getInstance().token.await()
            db.collection("users").document(u).collection("devices").document(token).delete().await()
        }
    }
}
