package com.socialfeed.app.calls

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.socialfeed.app.R
import com.socialfeed.app.groups.Group
import com.socialfeed.app.groups.GroupRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/** Jusqu'à 6 personnes par appel de groupe (chacun envoie son son aux autres : ça reste léger). */
const val GROUP_CALL_MAX = 6

/** Au-delà, un appel resté « actif » est considéré comme abandonné. */
const val GROUP_CALL_STALE_MS = 6 * 3600_000L

/**
 * Appel de groupe : document groupCalls/{groupId} (un appel à la fois par groupe).
 *   participants : qui est dans l'appel ; activeFor : membres prévenus (vide à la fin) ;
 *   session : change à chaque nouvel appel. Les liaisons deux à deux sont dans links/.
 */
data class GroupCallDoc(
    val groupId: String, val groupName: String, val startedBy: String, val startedByName: String,
    val video: Boolean, val status: String, val session: String, val participants: List<String>,
    val names: Map<String, String>, val startedAt: Timestamp?
) {
    val active get() = status == "active" &&
        (startedAt == null || System.currentTimeMillis() - startedAt.toDate().time < GROUP_CALL_STALE_MS)

    companion object {
        fun from(d: DocumentSnapshot): GroupCallDoc? {
            if (!d.exists()) return null
            @Suppress("UNCHECKED_CAST")
            return GroupCallDoc(
                d.id, d.getString("groupName").orEmpty(), d.getString("startedBy").orEmpty(),
                d.getString("startedByName").orEmpty(), d.getBoolean("video") == true,
                d.getString("status") ?: "ended", d.getString("session").orEmpty(),
                (d.get("participants") as? List<*>)?.filterIsInstance<String>().orEmpty(),
                (d.get("names") as? Map<String, Any?>)?.mapValues { it.value as? String ?: "" }.orEmpty(),
                d.getTimestamp("startedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            )
        }
    }
}

object GroupCalls {
    private val db get() = FirebaseFirestore.getInstance()
    fun ref(gid: String) = db.collection("groupCalls").document(gid)
    fun links(gid: String) = ref(gid).collection("links")

    suspend fun get(gid: String): GroupCallDoc? = runCatching { GroupCallDoc.from(ref(gid).get().await()) }.getOrNull()

    /** Lance un nouvel appel (si aucun n'est en cours) ; renvoie l'appel à rejoindre. */
    suspend fun startOrJoin(g: Group, video: Boolean): GroupCallDoc {
        val cur = get(g.id)
        if (cur != null && cur.active) { join(g.id); return cur }
        val me = GroupRepository.me()
        val session = db.collection("x").document().id
        ref(g.id).set(mapOf(
            "groupId" to g.id, "groupName" to g.name.take(100), "startedBy" to me.uid,
            "startedByName" to me.displayName.take(100), "video" to video, "status" to "active",
            "session" to session, "participants" to listOf(me.uid),
            "names" to mapOf(me.uid to me.displayName.take(100)),
            "memberIds" to g.memberIds, "activeFor" to g.memberIds,
            "startedAt" to FieldValue.serverTimestamp()
        )).await()
        com.socialfeed.app.services.Push.notify("group_call", "groupId" to g.id)
        return get(g.id) ?: throw IllegalStateException("Appel introuvable")
    }

    suspend fun join(gid: String) {
        val me = GroupRepository.me()
        ref(gid).update(mapOf("participants" to FieldValue.arrayUnion(me.uid),
            "names.${me.uid}" to me.displayName.take(100))).await()
    }

    /** Quitter ; le dernier à partir termine l'appel. */
    suspend fun leave(gid: String) {
        val me = FirebaseAuth.getInstance().currentUser?.uid ?: return
        runCatching {
            db.runTransaction { tr ->
                val d = tr.get(ref(gid))
                val parts = (d.get("participants") as? List<*>)?.filterIsInstance<String>().orEmpty()
                if (d.getString("status") != "active" || me !in parts) return@runTransaction
                val rest = parts - me
                if (rest.isEmpty()) tr.update(ref(gid), mapOf("participants" to emptyList<String>(),
                    "status" to "ended", "activeFor" to emptyList<String>(), "endedAt" to FieldValue.serverTimestamp()))
                else tr.update(ref(gid), "participants", rest)
            }.await()
        }
        // Liaisons de cette personne : plus utiles
        for (field in listOf("from", "to")) runCatching {
            links(gid).whereEqualTo(field, me).get().await().documents.forEach { it.reference.delete() }
        }
    }

    // ── Sonnerie sans fonction serveur : écoute tant que l'appli tourne ──────────
    private var regs = listOf<ListenerRegistration>()
    private var watchingUid: String? = null
    private val shownGroup = mutableSetOf<String>()
    private val shownCalls = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Sonnerie déjà affichée (écoute dans l'appli ou notification du serveur : une seule fois). */
    fun firstShow(callId: String) = shownCalls.add(callId)

    fun watch(ctx: Context) {
        val app = ctx.applicationContext
        FirebaseAuth.getInstance().addAuthStateListener { auth ->
            val uid = auth.currentUser?.uid
            if (uid == watchingUid) return@addAuthStateListener
            regs.forEach { it.remove() }; regs = emptyList(); watchingUid = uid
            if (uid == null) return@addAuthStateListener
            regs = listOf(
                // Appel privé qui sonne pour moi
                db.collection("calls").whereEqualTo("calleeId", uid).whereEqualTo("status", "ringing")
                    .addSnapshotListener { snap, _ ->
                        snap?.documentChanges?.forEach { ch ->
                            val c = CallDoc.from(ch.document) ?: return@forEach
                            when (ch.type) {
                                DocumentChange.Type.REMOVED -> IncomingCalls.cancel(app, c.id)
                                else -> if (!c.stale && firstShow(c.id)) {
                                    if (Calls.activeCallId != null && Calls.activeCallId != c.id) Calls.bg.launch { runCatching { Calls.hangup(c.id, "busy") } }
                                    else IncomingCalls.show(app, c.id, c.callerName.ifBlank { "Quelqu'un" }, c.video)
                                }
                            }
                        }
                    },
                // Appel de groupe lancé dans un de mes groupes
                db.collection("groupCalls").whereArrayContains("activeFor", uid)
                    .addSnapshotListener { snap, _ ->
                        snap?.documents?.forEach { d ->
                            val c = GroupCallDoc.from(d) ?: return@forEach
                            val fresh = c.startedAt != null && System.currentTimeMillis() - c.startedAt.toDate().time < CALL_RING_MS
                            if (c.active && fresh && c.startedBy != uid && uid !in c.participants && shownGroup.add(c.session))
                                notifyGroupCall(app, c)
                        }
                        snap?.documentChanges?.filter { it.type == DocumentChange.Type.REMOVED }?.forEach {
                            NotificationManagerCompat.from(app).cancel(notifId(it.document.id))
                        }
                    }
            )
        }
    }

    fun notifId(gid: String) = 0x6ca11 + gid.hashCode()

    /** Appel de groupe signalé par le serveur des notifications (appli fermée). */
    fun onPush(ctx: Context, data: Map<String, String>) {
        val gid = data["groupId"] ?: return
        notify(ctx, gid, data["groupName"].orEmpty(), data["startedByName"].orEmpty(), data["video"] == "true")
    }

    private fun notifyGroupCall(ctx: Context, c: GroupCallDoc) = notify(ctx, c.groupId, c.groupName, c.startedByName, c.video)

    private fun notify(ctx: Context, groupId: String, groupName: String, startedByName: String, video: Boolean) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(ctx, notifId(groupId), GroupCallActivity.intent(ctx, groupId, video), flags)
        val n = NotificationCompat.Builder(ctx, IncomingCalls.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(groupName.ifBlank { "Appel de groupe" })
            .setContentText("${startedByName.ifBlank { "Quelqu'un" }} lance un appel ${if (video) "vidéo" else "vocal"} de groupe")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setTimeoutAfter(CALL_RING_MS)
            .setContentIntent(open)
            .addAction(0, "Rejoindre", open)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(notifId(groupId), n) }
    }
}
