package com.socialfeed.app.safety

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

data class BlockedUser(val uid: String, val name: String)

/**
 * Signaler et bloquer (exigences Google Play pour les contenus créés par les utilisateurs).
 *
 *   users/{uid}/blocked/{autreUid}   liste privée des personnes bloquées
 *   reports/{id}                     signalements, lisibles uniquement depuis la console Firebase
 */
object Safety {

    private val db get() = FirebaseFirestore.getInstance()
    val uid: String get() = FirebaseAuth.getInstance().currentUser?.uid ?: ""

    val REASONS = listOf(
        "Spam ou arnaque",
        "Harcèlement ou intimidation",
        "Propos haineux",
        "Nudité ou contenu sexuel",
        "Violence ou menace",
        "Fausse information",
        "Autre"
    )

    private fun blockedCol(owner: String = uid) =
        db.collection("users").document(owner).collection("blocked")

    /** Personnes bloquées, en temps réel. */
    fun blocked(): Flow<List<BlockedUser>> = callbackFlow {
        if (uid.isEmpty()) { trySend(emptyList()); awaitClose { }; return@callbackFlow }
        val reg = blockedCol().addSnapshotListener { snap, err ->
            if (err != null || snap == null) return@addSnapshotListener
            trySend(snap.documents.map { BlockedUser(it.id, it.getString("name") ?: "Utilisateur") }
                .sortedBy { it.name.lowercase() })
        }
        awaitClose { reg.remove() }
    }

    suspend fun block(otherId: String, name: String) {
        require(otherId.isNotEmpty() && otherId != uid)
        blockedCol().document(otherId)
            .set(mapOf("name" to name, "at" to FieldValue.serverTimestamp())).await()
    }

    suspend fun unblock(otherId: String) {
        blockedCol().document(otherId).delete().await()
    }

    /**
     * @param type 'post', 'message' ou 'user'
     * @param targetId id du post, du message ou de l'utilisateur
     */
    suspend fun report(
        type: String, targetId: String, targetUserId: String, reason: String,
        excerpt: String = "", groupId: String? = null
    ) {
        val data = mutableMapOf<String, Any>(
            "reporterId" to uid,
            "type" to type,
            "targetId" to targetId,
            "targetUserId" to targetUserId,
            "reason" to reason.take(500),
            "excerpt" to excerpt.take(300),
            "status" to "open",
            "createdAt" to FieldValue.serverTimestamp()
        )
        if (groupId != null) data["groupId"] = groupId
        db.collection("reports").add(data).await()
    }
}

/** Boîtes de dialogue communes : signaler, bloquer. */
object SafetyUi {

    private fun toast(a: Activity, msg: String) = Toast.makeText(a, msg, Toast.LENGTH_SHORT).show()

    /** Choix du motif → envoi → proposition de bloquer l'auteur. */
    fun report(
        activity: Activity, scope: LifecycleCoroutineScope,
        type: String, targetId: String, targetUserId: String, targetName: String,
        excerpt: String = "", groupId: String? = null
    ) {
        val what = when (type) { "post" -> "cette publication"; "message" -> "ce message"; else -> targetName }
        AlertDialog.Builder(activity)
            .setTitle("Signaler $what")
            .setItems(Safety.REASONS.toTypedArray()) { _, i ->
                scope.launch {
                    try {
                        Safety.report(type, targetId, targetUserId, Safety.REASONS[i], excerpt, groupId)
                        if (targetUserId.isNotEmpty() && targetUserId != Safety.uid) {
                            AlertDialog.Builder(activity)
                                .setTitle("Merci, signalement envoyé")
                                .setMessage("Notre équipe va l'examiner. Voulez-vous aussi bloquer $targetName ? " +
                                        "Vous ne verrez plus ses publications ni ses messages.")
                                .setPositiveButton("Bloquer") { _, _ -> doBlock(activity, scope, targetUserId, targetName) }
                                .setNegativeButton("Non merci", null)
                                .show()
                        } else toast(activity, "Merci, signalement envoyé")
                    } catch (e: Exception) {
                        toast(activity, "Envoi impossible, vérifiez votre connexion")
                    }
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    fun confirmBlock(activity: Activity, scope: LifecycleCoroutineScope, userId: String, name: String) {
        AlertDialog.Builder(activity)
            .setTitle("Bloquer $name ?")
            .setMessage("Ses publications et ses messages seront masqués et vous ne recevrez plus de " +
                    "notification de sa part. Cette personne n'est pas prévenue. " +
                    "Vous pouvez débloquer à tout moment depuis votre profil.")
            .setPositiveButton("Bloquer") { _, _ -> doBlock(activity, scope, userId, name) }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun doBlock(activity: Activity, scope: LifecycleCoroutineScope, userId: String, name: String) {
        scope.launch {
            try { Safety.block(userId, name); toast(activity, "$name est bloqué(e)") }
            catch (e: Exception) { toast(activity, "Action impossible, vérifiez votre connexion") }
        }
    }
}
