package com.socialfeed.app.calls

import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions
import com.socialfeed.app.groups.GroupRepository
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection

/** Durée de sonnerie avant « Pas de réponse » (identique au site et aux fonctions serveur). */
const val CALL_RING_MS = 45_000L

/**
 * Document calls/{id} : la « signalisation » d'un appel, partagée avec le site.
 *   ringing → accepted → ended   (ou declined / busy / missed, ou ended si l'appelant annule)
 * L'offre et la réponse WebRTC contiennent déjà tous les chemins réseau (pas d'échange au fil de l'eau).
 */
data class CallDoc(
    val id: String,
    val callerId: String,
    val calleeId: String,
    val callerName: String,
    val calleeName: String,
    val groupId: String,
    val video: Boolean,
    val status: String,
    val offerSdp: String,
    val answerSdp: String,
    val createdAt: Timestamp?
) {
    fun isCaller(uid: String) = uid == callerId
    fun otherName(uid: String) = if (isCaller(uid)) calleeName else callerName
    fun otherId(uid: String) = if (isCaller(uid)) calleeId else callerId
    /** Un appel resté « ringing » trop longtemps (appelant parti sans raccrocher) */
    val stale: Boolean get() = status == "ringing" && createdAt != null &&
        System.currentTimeMillis() - createdAt.toDate().time > CALL_RING_MS + 15_000

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(doc: DocumentSnapshot): CallDoc? {
            if (!doc.exists()) return null
            val offer = doc.get("offer") as? Map<String, Any?>
            val answer = doc.get("answer") as? Map<String, Any?>
            return CallDoc(
                id = doc.id,
                callerId = doc.getString("callerId") ?: return null,
                calleeId = doc.getString("calleeId") ?: return null,
                callerName = doc.getString("callerName") ?: "",
                calleeName = doc.getString("calleeName") ?: "",
                groupId = doc.getString("groupId") ?: "",
                video = doc.getBoolean("video") ?: false,
                status = doc.getString("status") ?: "ended",
                offerSdp = offer?.get("sdp") as? String ?: "",
                answerSdp = answer?.get("sdp") as? String ?: "",
                createdAt = doc.getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            )
        }
    }
}

object Calls {
    private val db get() = FirebaseFirestore.getInstance()
    private fun ref(id: String) = db.collection("calls").document(id)
    val uid: String get() = FirebaseAuth.getInstance().currentUser?.uid ?: ""

    /** Tâches qui doivent aller au bout même si l'écran d'appel se ferme (raccrocher…) */
    val bg = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Appel en cours sur ce téléphone (un seul à la fois : les autres reçoivent « occupé »). */
    @Volatile var activeCallId: String? = null

    suspend fun create(groupId: String, calleeId: String, calleeName: String, video: Boolean, offerSdp: String): String {
        val me = GroupRepository.me()
        val doc = ref(db.collection("calls").document().id)
        doc.set(mapOf(
            "callerId" to me.uid, "calleeId" to calleeId,
            "callerName" to me.displayName, "calleeName" to calleeName,
            "groupId" to groupId, "video" to video, "status" to "ringing",
            "offer" to mapOf("type" to "offer", "sdp" to offerSdp), "answer" to null,
            "createdAt" to FieldValue.serverTimestamp()
        )).await()
        com.socialfeed.app.services.Push.notify("call", "callId" to doc.id)   // fait sonner le téléphone même appli fermée
        return doc.id
    }

    suspend fun get(id: String): CallDoc? = CallDoc.from(ref(id).get().await())

    fun watch(id: String): Flow<CallDoc?> = callbackFlow {
        val reg = ref(id).addSnapshotListener { snap, err ->
            if (err != null || snap == null) return@addSnapshotListener
            trySend(CallDoc.from(snap))
        }
        awaitClose { reg.remove() }
    }

    suspend fun answer(id: String, sdp: String) {
        ref(id).update(mapOf(
            "status" to "accepted",
            "answer" to mapOf("type" to "answer", "sdp" to sdp),
            "answeredAt" to FieldValue.serverTimestamp()
        )).await()
        com.socialfeed.app.services.Push.notify("call_end", "callId" to id)   // mes autres téléphones arrêtent de sonner
    }

    /**
     * Raccrocher, refuser ou annuler, selon l'état de l'appel :
     * en cours → ended ; sonne et je suis appelé(e) → declined (ou busy) ; sonne et j'appelle → ended (ou missed).
     */
    suspend fun hangup(id: String, reason: String = "") {
        val c = get(id) ?: return
        val status = when {
            c.status == "accepted" -> "ended"
            c.status != "ringing" -> return
            c.isCaller(uid) -> if (reason == "timeout") "missed" else "ended"
            else -> if (reason == "busy") "busy" else "declined"
        }
        ref(id).update(mapOf("status" to status, "endedAt" to FieldValue.serverTimestamp())).await()
        com.socialfeed.app.services.Push.notify("call_end", "callId" to id)   // arrête la sonnerie partout
    }

    /**
     * Serveurs pour traverser les box et réseaux mobiles : fonction « iceServers » (relais TURN si
     * configuré), sinon serveurs STUN publics.
     */
    /** Relais seulement (config/turn.relayOnly) : utile pour tester le relais, ou sur les réseaux très fermés. */
    @Volatile var relayOnly = false

    /** Lit config/turn : { iceServers: [{urls, username, credential}], relayOnly, expiresAt } (renouvelé automatiquement). */
    private suspend fun fromConfig(): List<PeerConnection.IceServer>? = withTimeoutOrNull(4_000) {
        runCatching {
            val d = db.collection("config").document("turn").get().await()
            if (!d.exists()) return@runCatching null
            val exp = d.getTimestamp("expiresAt")
            if (exp != null && exp.toDate().time < System.currentTimeMillis()) return@runCatching null
            relayOnly = d.getBoolean("relayOnly") == true
            parse(d.get("iceServers") as? List<*>)
        }.getOrNull()
    }?.takeIf { it.isNotEmpty() }

    private fun parse(raw: List<*>?): List<PeerConnection.IceServer> = raw?.mapNotNull { s ->
        val m = s as? Map<*, *> ?: return@mapNotNull null
        val urls = when (val u = m["urls"]) {
            is String -> listOf(u)
            is List<*> -> u.filterIsInstance<String>()
            else -> emptyList()
        }
        if (urls.isEmpty()) return@mapNotNull null
        val b = PeerConnection.IceServer.builder(urls)
        (m["username"] as? String)?.let { b.setUsername(it) }
        (m["credential"] as? String)?.let { b.setPassword(it) }
        b.createIceServer()
    }.orEmpty()

    suspend fun iceServers(): List<PeerConnection.IceServer> {
        relayOnly = false
        // 1) Relais TURN publié dans Firestore (fonctionne sur le forfait gratuit)
        fromConfig()?.let { turn ->
            return if (relayOnly) turn else turn + PeerConnection.IceServer.builder(
                listOf("stun:stun.cloudflare.com:3478", "stun:stun.l.google.com:19302")).createIceServer()
        }
        val fallback = listOf(
            PeerConnection.IceServer.builder(listOf("stun:stun.cloudflare.com:3478", "stun:stun.l.google.com:19302")).createIceServer()
        )
        val data = withTimeoutOrNull(5_000) {
            runCatching {
                FirebaseFunctions.getInstance("europe-west1").getHttpsCallable("iceServers").call().await().data
            }.getOrNull()
        } as? Map<*, *> ?: return fallback
        val list = (data["iceServers"] as? List<*>)?.mapNotNull { s ->
            val m = s as? Map<*, *> ?: return@mapNotNull null
            val urls = when (val u = m["urls"]) {
                is String -> listOf(u)
                is List<*> -> u.filterIsInstance<String>()
                else -> emptyList()
            }
            if (urls.isEmpty()) return@mapNotNull null
            val b = PeerConnection.IceServer.builder(urls)
            (m["username"] as? String)?.let { b.setUsername(it) }
            (m["credential"] as? String)?.let { b.setPassword(it) }
            b.createIceServer()
        }.orEmpty()
        return list.ifEmpty { fallback }
    }
}
