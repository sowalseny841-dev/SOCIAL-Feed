package com.socialfeed.app.services

import android.os.Build
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.launch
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

    // ── Serveur des notifications (Cloudflare, gratuit) ─────────────────────
    // Après une action (appel, j'aime, commentaire, abonnement, message), l'appli demande au serveur
    // de prévenir le destinataire, même appli fermée. Le serveur vérifie tout dans Firestore.
    // Adresse lue dans config/push (écrite au déploiement) ; sans serveur, rien ne change.
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var serverUrl: String? = null
    @Volatile private var urlAt = 0L

    private suspend fun server(): String? {
        if (serverUrl != null && System.currentTimeMillis() - urlAt < 3_600_000) return serverUrl!!.ifEmpty { null }
        val url = runCatching { db.collection("config").document("push").get().await().getString("url") }.getOrNull()
        serverUrl = url.orEmpty().trimEnd('/'); urlAt = System.currentTimeMillis()
        return serverUrl!!.ifEmpty { null }
    }

    fun notify(type: String, vararg params: Pair<String, String>) {
        val user = FirebaseAuth.getInstance().currentUser ?: return
        scope.launch {
            runCatching {
                val base = server() ?: return@launch
                val token = user.getIdToken(false).await().token ?: return@launch
                val body = org.json.JSONObject().apply { put("type", type); params.forEach { (k, v) -> put(k, v) } }.toString()
                val c = java.net.URL("$base/notify").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.connectTimeout = 8000; c.readTimeout = 10000; c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                val reply = runCatching { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() }.getOrNull()
                android.util.Log.i("Push", "notification $type → $code ${reply.orEmpty().take(120)}")
                c.disconnect()
            }.onFailure { android.util.Log.w("Push", "notification $type impossible : ${it.message}") }
        }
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
