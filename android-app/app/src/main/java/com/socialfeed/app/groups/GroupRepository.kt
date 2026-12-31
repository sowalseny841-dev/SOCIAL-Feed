package com.socialfeed.app.groups

import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.WriteBatch
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

/**
 * Accès Firestore pour les groupes.
 *
 * Structure :
 *   groups/{groupId}                 nom, emoji, membres, admins, dernier message, compteurs de non-lus
 *   groups/{groupId}/messages/{id}   messages (texte, photo, vocal ou système)
 *   Storage groups/{groupId}/{uid}/  photos et messages vocaux (règles : android-app/storage.rules)
 *   invites/{code}                   code d'invitation -> groupId (lisible seulement si on connaît le code)
 *
 * Les règles de sécurité correspondantes sont dans android-app/firestore.rules.
 */
object GroupRepository {

    private val auth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()
    private fun groupRef(id: String) = db.collection("groups").document(id)
    private fun messagesCol(id: String) = groupRef(id).collection("messages")

    val uid: String get() = auth.currentUser?.uid ?: ""

    class GroupException(message: String) : Exception(message)

    // ── Profil courant (nom affiché dans les messages) ───────────────────────
    private var cachedMe: UserLite? = null

    suspend fun me(): UserLite {
        cachedMe?.takeIf { it.uid == uid }?.let { return it }
        val u = auth.currentUser ?: throw GroupException("Non connecté")
        val doc = db.collection("users").document(u.uid).get().await()
        val me = UserLite(
            uid = u.uid,
            username = doc.getString("username") ?: "",
            displayName = doc.getString("displayName")?.takeIf { it.isNotBlank() } ?: u.displayName ?: "Moi"
        )
        cachedMe = me
        return me
    }

    // ── Flux temps réel ──────────────────────────────────────────────────────
    fun myGroups(): Flow<List<Group>> = callbackFlow {
        val reg = db.collection("groups").whereArrayContains("memberIds", uid)
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                // Tri côté client : évite d'exiger un index composite Firestore
                val list = snap.documents.mapNotNull { Group.from(it) }
                    .sortedByDescending { it.updatedAt?.seconds ?: 0L }
                trySend(list)
            }
        awaitClose { reg.remove() }
    }

    /** Émet null si le groupe n'existe plus ou si on n'en est plus membre. */
    fun group(id: String): Flow<Group?> = callbackFlow {
        val reg = groupRef(id).addSnapshotListener { snap, err ->
            if (err != null) { trySend(null); return@addSnapshotListener }
            val g = snap?.takeIf { it.exists() }?.let { Group.from(it) }
            trySend(g?.takeIf { uid in it.memberIds })
        }
        awaitClose { reg.remove() }
    }

    fun messages(id: String, limit: Long = 300): Flow<List<GroupMessage>> = callbackFlow {
        val reg = messagesCol(id).orderBy("createdAt", Query.Direction.ASCENDING).limitToLast(limit)
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                trySend(snap.documents.mapNotNull { GroupMessage.from(it) })
            }
        awaitClose { reg.remove() }
    }

    // ── Création / adhésion ──────────────────────────────────────────────────
    suspend fun createGroup(name: String, emoji: String, description: String): String {
        val me = me()
        val ref = db.collection("groups").document()
        val code = InviteCodes.generate()
        val sys = "${me.displayName} a créé le groupe « $name »"
        val batch = db.batch()
        batch.set(ref, mapOf(
            "name" to name.take(MAX_GROUP_NAME),
            "emoji" to (emoji.takeIf { it in GROUP_EMOJIS } ?: "💬"),
            "description" to description.take(200),
            "inviteCode" to code,
            "ownerId" to me.uid,
            "adminIds" to listOf(me.uid),
            "memberIds" to listOf(me.uid),
            "memberNames" to mapOf(me.uid to me.displayName),
            "onlyAdminsPost" to false,
            "unread" to mapOf(me.uid to 0),
            "lastMessage" to lastMessage(sys, me, system = true),
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp()
        ))
        batch.set(db.collection("invites").document(code), mapOf(
            "groupId" to ref.id, "name" to name, "emoji" to emoji, "createdBy" to me.uid
        ))
        addSystemMessage(batch, ref.id, me, sys)
        batch.commit().await()
        return ref.id
    }

    /**
     * Ouvre (ou crée) la conversation privée avec [otherUid] ; renvoie son id.
     * Refusée par les règles si l'autre personne nous a bloqués.
     */
    suspend fun openDirect(otherUid: String, otherName: String): String {
        val me = me()
        if (otherUid == me.uid) throw GroupException("Vous ne pouvez pas vous écrire à vous-même")
        val id = directId(me.uid, otherUid)
        val ref = groupRef(id)
        // La lecture d'une conversation qui n'existe pas encore est refusée : on la crée alors.
        val exists = try { ref.get().await().exists() } catch (e: FirebaseFirestoreException) { false }
        if (exists) return id
        val ids = listOf(me.uid, otherUid).sorted()
        try {
            ref.set(mapOf(
                "direct" to true, "name" to "", "emoji" to "", "description" to "", "ownerId" to "",
                "adminIds" to emptyList<String>(), "memberIds" to ids,
                "memberNames" to mapOf(me.uid to me.displayName, otherUid to otherName.ifBlank { "Membre" }),
                "unread" to mapOf(ids[0] to 0, ids[1] to 0), "onlyAdminsPost" to false,
                "createdAt" to FieldValue.serverTimestamp(), "updatedAt" to FieldValue.serverTimestamp()
            )).await()
        } catch (e: FirebaseFirestoreException) {
            throw GroupException("Impossible d'écrire à cette personne.")
        }
        return id
    }

    data class InvitePreview(val code: String, val groupId: String, val name: String, val emoji: String)

    suspend fun previewInvite(rawCode: String): InvitePreview {
        val code = InviteCodes.extract(rawCode) ?: throw GroupException("Code invalide. Il ressemble à ABCD-2345.")
        val doc = db.collection("invites").document(code).get().await()
        if (!doc.exists()) throw GroupException("Ce code n'existe pas ou a été remplacé. Demandez un nouveau code.")
        return InvitePreview(code, doc.getString("groupId") ?: "", doc.getString("name") ?: "Groupe", doc.getString("emoji") ?: "💬")
    }

    /** Rejoint le groupe ; renvoie son id. Sans effet si on est déjà membre. */
    suspend fun join(invite: InvitePreview): String {
        val me = me()
        val ref = groupRef(invite.groupId)
        // Déjà membre ? (la lecture n'est autorisée qu'aux membres)
        try {
            val g = ref.get().await()
            val members = g.get("memberIds") as? List<*>
            if (g.exists() && members?.any { it == me.uid } == true) return invite.groupId
        } catch (e: FirebaseFirestoreException) { /* pas encore membre : normal */ }

        val sys = "${me.displayName} a rejoint le groupe avec le code d'invitation"
        val batch = db.batch()
        batch.update(ref, mapOf(
            "memberIds" to FieldValue.arrayUnion(me.uid),
            "memberNames.${me.uid}" to me.displayName,
            "unread.${me.uid}" to 0,
            "joinCode" to invite.code,
            "lastMessage" to lastMessage(sys, me, system = true),
            "updatedAt" to FieldValue.serverTimestamp()
        ))
        addSystemMessage(batch, invite.groupId, me, sys)
        try {
            batch.commit().await()
        } catch (e: FirebaseFirestoreException) {
            throw GroupException("Impossible de rejoindre ce groupe. Le code a peut-être été remplacé.")
        }
        return invite.groupId
    }

    // ── Messages ─────────────────────────────────────────────────────────────
    suspend fun send(group: Group, text: String, replyTo: GroupMessage?) {
        val clean = text.trim().take(MAX_MESSAGE_LENGTH)
        if (clean.isEmpty()) return
        write(group, messagesCol(group.id).document(), clean, replyTo, emptyMap())
    }

    /**
     * Photo (bytes JPEG, légende facultative) ou message vocal (m4a).
     * Le fichier est d'abord envoyé dans Storage, puis le message est écrit (même format que le site).
     */
    suspend fun sendMedia(
        group: Group, type: String, bytes: ByteArray, contentType: String, ext: String,
        caption: String, durationMs: Long, replyTo: GroupMessage?,
        extra: Map<String, Any> = emptyMap()
    ) {
        val me = me()
        if (!group.canPost(me.uid)) throw GroupException("Seuls les administrateurs peuvent écrire dans ce groupe")
        // Le texte part même hors connexion, mais une photo ou un vocal doit d'abord être téléversé
        if (!com.socialfeed.app.services.Net.isOnline)
            throw GroupException("Pas de connexion : " + when (type) {
                TYPE_IMAGE -> "la photo n'a pas été envoyée"
                TYPE_VIDEO -> "la vidéo n'a pas été envoyée"
                TYPE_FILE -> "le document n'a pas été envoyé"
                else -> "le message vocal n'a pas été envoyé"
            })
        val msg = messagesCol(group.id).document()
        if (!com.socialfeed.app.services.Features.STORAGE) {
            // Sans Storage (plan gratuit) : photo ou vocal rangé dans le message lui-même
            if (type != TYPE_IMAGE && type != TYPE_AUDIO) throw GroupException("Envoi indisponible pour le moment")
            val url = Media.dataUrl(bytes, if (type == TYPE_IMAGE) "image/jpeg" else "audio/mp4")
            if (url.length > MAX_INLINE_CHARS)
                throw GroupException(if (type == TYPE_IMAGE) "Photo trop lourde" else "Message vocal trop long (30 secondes au maximum)")
            val media = mutableMapOf<String, Any>("type" to type, "mediaUrl" to url)
            if (type == TYPE_AUDIO) media["durationMs"] = durationMs.coerceIn(0L, 60_000L)
            write(group, msg, if (type == TYPE_IMAGE) caption.trim().take(MAX_MESSAGE_LENGTH) else "", replyTo, media)
            return
        }
        val path = "groups/${group.id}/${me.uid}/${msg.id}.$ext"
        val url = Media.upload(path, bytes, contentType)
        val media = mutableMapOf<String, Any>("type" to type, "mediaUrl" to url, "mediaPath" to path)
        if (type == TYPE_AUDIO || type == TYPE_VIDEO) media["durationMs"] = durationMs.coerceIn(0L, 600_000L)
        media.putAll(extra)
        try {
            write(group, msg, if (type == TYPE_IMAGE || type == TYPE_VIDEO) caption.trim().take(MAX_MESSAGE_LENGTH) else "", replyTo, media)
        } catch (e: Exception) {
            Media.delete(path)
            throw e
        }
    }

    private suspend fun write(group: Group, msg: DocumentReference, text: String, replyTo: GroupMessage?, media: Map<String, Any>) {
        val me = me()
        if (!group.canPost(me.uid)) throw GroupException("Seuls les administrateurs peuvent écrire dans ce groupe")
        val batch = db.batch()
        batch.set(msg, mapOf(
            "senderId" to me.uid,
            "senderName" to me.displayName,
            "text" to text,
            "system" to false,
            "deleted" to false,
            "replyTo" to replyTo?.let { mapOf("id" to it.id, "name" to it.senderName, "text" to it.preview().take(200)) },
            "createdAt" to FieldValue.serverTimestamp()
        ) + media)
        val preview = GroupMessage("", me.uid, "", text, false, false, null, null, false,
            type = media["type"] as? String ?: TYPE_TEXT, fileName = media["fileName"] as? String ?: "").preview()
        val update = mutableMapOf<String, Any>(
            "lastMessage" to lastMessage(preview, me, system = false),
            "updatedAt" to FieldValue.serverTimestamp(),
            "unread.${me.uid}" to 0
        )
        // +1 non-lu pour chaque autre membre
        group.memberIds.filter { it != me.uid }.forEach { update["unread.$it"] = FieldValue.increment(1) }
        batch.update(groupRef(group.id), update)
        batch.commit().await()
        com.socialfeed.app.services.Push.notify("group_message", "groupId" to group.id, "messageId" to msg.id)
    }

    private val markedUpTo = mutableMapOf<String, Timestamp?>()

    /**
     * Discussion ouverte : non-lus à zéro et heure de lecture (accusés « lu » chez les autres).
     * Une seule écriture par nouveau message reçu.
     */
    fun markRead(group: Group) {
        val last = group.lastMessage
        val lastAt = last?.at
        val mine = group.readAt[uid]
        val behind = group.unreadFor(uid) > 0 ||
            (last != null && last.senderId != uid && lastAt != null && (mine == null || mine < lastAt))
        if (!behind || uid.isEmpty()) return
        if (lastAt != null && markedUpTo[group.id] == lastAt) return
        markedUpTo[group.id] = lastAt
        groupRef(group.id).update(mapOf("readAt.$uid" to FieldValue.serverTimestamp(), "unread.$uid" to 0))
    }

    // ── « … est en train d'écrire » ─────────────────────────────────────────
    private var lastTypingPing = 0L
    private var typingIn = ""

    /**
     * Je tape (true) ou j'ai arrêté (false). Au plus une écriture toutes les 4 s pendant la frappe,
     * jamais hors connexion (un signal arrivé en retard serait faux).
     */
    fun setTyping(group: Group, typing: Boolean) {
        if (uid.isEmpty()) return
        val doc = groupRef(group.id).collection("typing").document(uid)
        if (typing) {
            val now = System.currentTimeMillis()
            if (!com.socialfeed.app.services.Net.isOnline || (typingIn == group.id && now - lastTypingPing < 4000)) return
            lastTypingPing = now
            typingIn = group.id
            doc.set(mapOf("at" to FieldValue.serverTimestamp(), "name" to group.nameOf(uid).take(60)))
        } else if (typingIn == group.id && lastTypingPing != 0L) {
            lastTypingPing = 0L
            doc.delete()
        }
    }

    /** Signaux de frappe des autres membres : uid → (prénom, heure du signal). */
    fun typing(groupId: String): Flow<Map<String, Pair<String, Timestamp>>> = callbackFlow {
        val reg = groupRef(groupId).collection("typing").addSnapshotListener { snap, _ ->
            if (snap == null) return@addSnapshotListener
            trySend(snap.documents.filter { it.id != uid }.mapNotNull { d ->
                val at = d.getTimestamp("at") ?: return@mapNotNull null
                d.id to ((d.getString("name") ?: "Quelqu'un") to at)
            }.toMap())
        }
        awaitClose { reg.remove() }
    }

    /** Pose, change ou retire (emoji = null) ma réaction à un message. */
    suspend fun react(groupId: String, messageId: String, emoji: String?) {
        messagesCol(groupId).document(messageId)
            .update("reactions.$uid", emoji ?: FieldValue.delete()).await()
    }

    suspend fun deleteMessage(groupId: String, messageId: String) {
        // L'adresse du fichier est effacée ; la fonction serveur supprime le fichier lui-même
        messagesCol(groupId).document(messageId)
            .update(mapOf("deleted" to true, "text" to "", "mediaUrl" to "", "mediaPath" to "", "thumb" to "")).await()
    }

    suspend fun pin(groupId: String, msg: GroupMessage?) {
        groupRef(groupId).update("pinned",
            msg?.let { mapOf("id" to it.id, "name" to it.senderName, "text" to it.preview().take(200)) } ?: FieldValue.delete()
        ).await()
    }

    // ── Membres ──────────────────────────────────────────────────────────────
    suspend fun searchUsers(query: String): List<UserLite> {
        val q = query.trim().removePrefix("@").lowercase()
        if (q.isEmpty()) return emptyList()
        val snap = db.collection("users").orderBy("username")
            .startAt(q).endAt(q + "\uf8ff").limit(8).get().await()
        return snap.documents.filter { it.id != uid }.map {
            UserLite(it.id, it.getString("username") ?: "", it.getString("displayName") ?: "")
        }
    }

    suspend fun addMember(group: Group, user: UserLite) {
        if (user.uid in group.memberIds) return
        val me = me()
        val sys = "${me.displayName} a ajouté ${user.displayName}"
        val batch = db.batch()
        batch.update(groupRef(group.id), mapOf(
            "memberIds" to FieldValue.arrayUnion(user.uid),
            "memberNames.${user.uid}" to user.displayName,
            "unread.${user.uid}" to 0,
            "lastMessage" to lastMessage(sys, me, system = true),
            "updatedAt" to FieldValue.serverTimestamp()
        ))
        addSystemMessage(batch, group.id, me, sys)
        batch.commit().await()
    }

    suspend fun removeMember(group: Group, memberId: String) {
        if (memberId == group.ownerId) throw GroupException("Le créateur du groupe ne peut pas être retiré")
        val me = me()
        val sys = "${group.nameOf(memberId)} a été retiré(e) du groupe"
        val batch = db.batch()
        batch.update(groupRef(group.id), mapOf(
            "memberIds" to FieldValue.arrayRemove(memberId),
            "adminIds" to FieldValue.arrayRemove(memberId),
            "modIds" to FieldValue.arrayRemove(memberId),
            "memberNames.$memberId" to FieldValue.delete(),
            "unread.$memberId" to FieldValue.delete(),
            "mutedBy" to FieldValue.arrayRemove(memberId),
            "lastMessage" to lastMessage(sys, me, system = true),
            "updatedAt" to FieldValue.serverTimestamp()
        ))
        addSystemMessage(batch, group.id, me, sys)
        batch.commit().await()
    }

    /** Groupe public (visible dans « Découvrir ») ou privé (sur code uniquement). Admins. */
    suspend fun setPublic(group: Group, public: Boolean) {
        groupRef(group.id).update("isPublic", public).await()
    }

    /** Nommer / retirer un modérateur. Admins. */
    suspend fun toggleMod(group: Group, memberId: String) {
        val op = if (group.isMod(memberId)) FieldValue.arrayRemove(memberId) else FieldValue.arrayUnion(memberId)
        groupRef(group.id).update("modIds", op).await()
    }

    /** Groupes publics, les plus actifs d'abord. */
    suspend fun publicGroups(): List<Group> =
        db.collection("groups").whereEqualTo("isPublic", true).limit(60).get().await().documents
            .mapNotNull { Group.from(it) }
            .sortedByDescending { it.updatedAt?.seconds ?: 0 }

    /** Rejoindre un groupe public, sans code. */
    suspend fun joinPublic(group: Group): String {
        val me = me()
        if (me.uid in group.memberIds) return group.id
        val sys = "${me.displayName} a rejoint le groupe"
        val batch = db.batch()
        batch.update(groupRef(group.id), mapOf(
            "memberIds" to FieldValue.arrayUnion(me.uid),
            "memberNames.${me.uid}" to me.displayName,
            "unread.${me.uid}" to 0,
            "lastMessage" to lastMessage(sys, me, system = true),
            "updatedAt" to FieldValue.serverTimestamp()
        ))
        addSystemMessage(batch, group.id, me, sys)
        try { batch.commit().await() } catch (e: FirebaseFirestoreException) {
            throw GroupException("Impossible de rejoindre ce groupe (il est peut-être devenu privé ou complet).")
        }
        return group.id
    }

    suspend fun toggleAdmin(group: Group, memberId: String) {
        if (memberId == group.ownerId) return
        val op = if (group.isAdmin(memberId)) FieldValue.arrayRemove(memberId) else FieldValue.arrayUnion(memberId)
        groupRef(group.id).update("adminIds", op).await()
    }

    suspend fun updateSettings(group: Group, name: String, emoji: String, description: String, onlyAdminsPost: Boolean) {
        val batch = db.batch()
        batch.update(groupRef(group.id), mapOf(
            "name" to name.take(MAX_GROUP_NAME),
            "emoji" to (emoji.takeIf { it in GROUP_EMOJIS } ?: group.emoji),
            "description" to description.take(200),
            "onlyAdminsPost" to onlyAdminsPost
        ))
        // L'aperçu affiché avant de rejoindre suit le nouveau nom
        batch.update(db.collection("invites").document(group.inviteCode), mapOf("name" to name, "emoji" to emoji))
        batch.commit().await()
    }

    /** Remplace le code d'invitation : l'ancien ne fonctionne plus. */
    suspend fun regenerateInvite(group: Group): String {
        val code = InviteCodes.generate()
        val batch = db.batch()
        batch.delete(db.collection("invites").document(group.inviteCode))
        batch.set(db.collection("invites").document(code), mapOf(
            "groupId" to group.id, "name" to group.name, "emoji" to group.emoji, "createdBy" to uid
        ))
        batch.update(groupRef(group.id), "inviteCode", code)
        batch.commit().await()
        return code
    }

    suspend fun leave(group: Group) {
        val me = me()
        val others = group.memberIds.filter { it != me.uid }
        if (others.isEmpty()) { deleteGroup(group); return }
        val sys = "${me.displayName} a quitté le groupe"
        val update = mutableMapOf<String, Any>(
            "memberIds" to FieldValue.arrayRemove(me.uid),
            "adminIds" to FieldValue.arrayRemove(me.uid),
            "memberNames.${me.uid}" to FieldValue.delete(),
            "unread.${me.uid}" to FieldValue.delete(),
            "mutedBy" to FieldValue.arrayRemove(me.uid),
            "lastMessage" to lastMessage(sys, me, system = true),
            "updatedAt" to FieldValue.serverTimestamp()
        )
        // Le groupe ne reste jamais sans administrateur : le membre le plus ancien est promu.
        val remainingAdmins = group.adminIds.filter { it != me.uid }
        val successor = remainingAdmins.firstOrNull() ?: others.first()
        if (remainingAdmins.isEmpty()) update["adminIds"] = listOf(successor)
        if (group.ownerId == me.uid) update["ownerId"] = successor
        val batch = db.batch()
        // Message système écrit avant de partir (les règles l'acceptent car on est encore membre)
        addSystemMessage(batch, group.id, me, sys)
        batch.update(groupRef(group.id), update)
        batch.commit().await()
    }

    /** Couper ou réactiver les notifications de ce groupe (pour soi uniquement). */
    suspend fun setMuted(groupId: String, muted: Boolean) {
        groupRef(groupId).update(
            "mutedBy", if (muted) FieldValue.arrayUnion(uid) else FieldValue.arrayRemove(uid)
        ).await()
    }

    /** Oublie le profil en cache (déconnexion, suppression de compte). */
    fun clearCache() { cachedMe = null }

    suspend fun deleteGroup(group: Group) {
        // Firestore ne supprime pas les sous-collections : on efface les messages par lots de 400.
        while (true) {
            val snap = messagesCol(group.id).limit(400).get().await()
            if (snap.isEmpty) break
            val batch = db.batch()
            snap.documents.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }
        val batch = db.batch()
        if (group.inviteCode.isNotEmpty()) batch.delete(db.collection("invites").document(group.inviteCode))
        batch.delete(groupRef(group.id))
        batch.commit().await()
    }

    // ── Utilitaires ──────────────────────────────────────────────────────────
    private fun lastMessage(text: String, me: UserLite, system: Boolean) = mapOf(
        "text" to text.take(200),
        "senderId" to me.uid,
        "senderName" to me.displayName,
        "system" to system,
        "at" to Timestamp.now()
    )

    private fun addSystemMessage(batch: WriteBatch, groupId: String, me: UserLite, text: String): DocumentReference {
        val ref = messagesCol(groupId).document()
        batch.set(ref, mapOf(
            "senderId" to me.uid,
            "senderName" to me.displayName,
            "text" to text,
            "system" to true,
            "deleted" to false,
            "createdAt" to FieldValue.serverTimestamp()
        ))
        return ref
    }
}
