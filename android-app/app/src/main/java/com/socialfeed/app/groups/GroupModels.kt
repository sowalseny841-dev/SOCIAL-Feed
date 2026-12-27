package com.socialfeed.app.groups

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot

/** Emojis proposés comme icône de groupe (même liste que la version web). */
/** Réactions possibles (même liste que les règles Firestore) */
val REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

val GROUP_EMOJIS = listOf("💬", "👨‍👩‍👧", "⚽", "🎓", "💼", "🎉", "🙏", "🏘️", "🎮", "🎵", "🍲", "✈️")

const val MAX_MESSAGE_LENGTH = 2000
const val TYPE_TEXT = "text"
const val TYPE_IMAGE = "image"
const val TYPE_AUDIO = "audio"
const val TYPE_VIDEO = "video"
const val TYPE_FILE = "file"
/** Vidéos : 3 minutes et 25 Mo au plus ; documents : 25 Mo (mêmes limites que les règles) */
const val MAX_VIDEO_MS = 3 * 60 * 1000L
const val MAX_FILE_BYTES = 25L * 1024 * 1024
/** Durée maximale d'un message vocal */
val MAX_VOICE_MS: Long get() = if (com.socialfeed.app.services.Features.STORAGE) 5 * 60 * 1000L else 30_000L
/** Photo / vocal intégrés au message (sans Storage) : taille maximale de l'adresse data: (mêmes limites que les règles) */
const val MAX_INLINE_CHARS = 190_000
const val MAX_GROUP_NAME = 50

data class LastMessage(
    val text: String = "",
    val senderId: String = "",
    val senderName: String = "",
    val system: Boolean = false,
    val at: Timestamp? = null
)

data class PinnedRef(val id: String, val name: String, val text: String)

data class Group(
    val id: String,
    val name: String,
    val emoji: String,
    val description: String,
    val inviteCode: String,
    val ownerId: String,
    val adminIds: List<String>,
    val memberIds: List<String>,
    val memberNames: Map<String, String>,
    val onlyAdminsPost: Boolean,
    val pinned: PinnedRef?,
    val lastMessage: LastMessage?,
    val updatedAt: Timestamp?,
    val unread: Map<String, Long>,
    val mutedBy: List<String> = emptyList(),
    /** Conversation privée à deux (id « dm_{uidA}_{uidB} », sans admin ni code d'invitation) */
    val direct: Boolean = false,
    /** Dernière lecture de chaque membre (heure du serveur) : sert aux accusés de lecture */
    val readAt: Map<String, Timestamp> = emptyMap(),
    /** Groupe public : visible dans « Découvrir », rejoint sans code */
    val isPublic: Boolean = false,
    /** Modérateurs : suppriment des messages, retirent de simples membres, épinglent */
    val modIds: List<String> = emptyList()
) {
    /** Membres (autres que l'auteur) qui ont lu un message envoyé à [at] */
    fun readersOf(senderId: String, at: Timestamp?): List<String> {
        if (at == null) return emptyList()
        return memberIds.filter { it != senderId && (readAt[it]?.let { r -> r >= at } ?: false) }
    }
    /** Lu par tous les autres membres */
    fun readByAll(senderId: String, at: Timestamp?): Boolean =
        memberIds.size > 1 && readersOf(senderId, at).size == memberIds.size - 1

    /** L'autre personne d'une conversation privée */
    fun otherOf(uid: String) = memberIds.firstOrNull { it != uid } ?: uid
    /** Nom affiché : celui du groupe, ou celui de l'autre personne en privé */
    fun titleFor(uid: String) = if (direct) nameOf(otherOf(uid)) else name
    fun isMuted(uid: String) = uid in mutedBy
    fun isAdmin(uid: String) = uid in adminIds
    fun isMod(uid: String) = uid in modIds
    fun canModerate(uid: String) = isAdmin(uid) || isMod(uid)
    fun canPost(uid: String) = !onlyAdminsPost || canModerate(uid)
    fun unreadFor(uid: String) = (unread[uid] ?: 0L).toInt()
    fun nameOf(uid: String) = memberNames[uid] ?: "Membre"

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(doc: DocumentSnapshot): Group? = try {
            val lm = doc.get("lastMessage") as? Map<String, Any?>
            val pin = doc.get("pinned") as? Map<String, Any?>
            Group(
                id = doc.id,
                name = doc.getString("name") ?: "Groupe",
                emoji = doc.getString("emoji") ?: "💬",
                description = doc.getString("description") ?: "",
                inviteCode = doc.getString("inviteCode") ?: "",
                ownerId = doc.getString("ownerId") ?: "",
                adminIds = (doc.get("adminIds") as? List<String>) ?: emptyList(),
                memberIds = (doc.get("memberIds") as? List<String>) ?: emptyList(),
                memberNames = (doc.get("memberNames") as? Map<String, String>) ?: emptyMap(),
                onlyAdminsPost = doc.getBoolean("onlyAdminsPost") ?: false,
                isPublic = doc.getBoolean("isPublic") ?: false,
                modIds = (doc.get("modIds") as? List<String>) ?: emptyList(),
                pinned = pin?.let { PinnedRef(it["id"] as? String ?: "", it["name"] as? String ?: "", it["text"] as? String ?: "") },
                lastMessage = lm?.let {
                    LastMessage(
                        text = it["text"] as? String ?: "",
                        senderId = it["senderId"] as? String ?: "",
                        senderName = it["senderName"] as? String ?: "",
                        system = it["system"] as? Boolean ?: false,
                        at = it["at"] as? Timestamp
                    )
                },
                updatedAt = doc.getTimestamp("updatedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE),
                mutedBy = (doc.get("mutedBy") as? List<String>) ?: emptyList(),
                direct = doc.getBoolean("direct") ?: false,
                unread = ((doc.get("unread") as? Map<String, Any?>) ?: emptyMap())
                    .mapValues { (it.value as? Number)?.toLong() ?: 0L },
                readAt = ((doc.get("readAt") as? Map<String, Any?>) ?: emptyMap())
                    .mapNotNull { (k, v) -> (v as? Timestamp)?.let { k to it } }.toMap()
            )
        } catch (e: Exception) {
            null
        }
    }
}

data class ReplyRef(val id: String, val name: String, val text: String)

data class GroupMessage(
    val id: String,
    val senderId: String,
    val senderName: String,
    val text: String,
    val system: Boolean,
    val deleted: Boolean,
    val replyTo: ReplyRef?,
    val createdAt: Timestamp?,
    /** true tant que le message n'a pas été confirmé par le serveur */
    val pending: Boolean,
    /** "text", "image" (photo, text = légende) ou "audio" (message vocal) */
    val type: String = TYPE_TEXT,
    val mediaUrl: String = "",
    val durationMs: Long = 0,
    /** Réactions : uid → emoji (une par personne) */
    val reactions: Map<String, String> = emptyMap(),
    /** Vidéo : miniature JPEG en base64 */
    val thumb: String = "",
    /** Document : nom, taille (octets) et type */
    val fileName: String = "",
    val fileSize: Long = 0,
    val mime: String = ""
) {
    val isVideo get() = !deleted && type == TYPE_VIDEO && mediaUrl.isNotEmpty()
    val isFile get() = !deleted && type == TYPE_FILE && mediaUrl.isNotEmpty()
    /** Réactions regroupées, les plus fréquentes d'abord : [(❤️, 3), (👍, 1)] */
    fun reactionCounts(): List<Pair<String, Int>> =
        reactions.values.groupingBy { it }.eachCount().toList().sortedByDescending { it.second }

    val isImage get() = !deleted && type == TYPE_IMAGE && mediaUrl.isNotEmpty()
    val isAudio get() = !deleted && type == TYPE_AUDIO && mediaUrl.isNotEmpty()

    /** Texte d'aperçu (citation, épinglé, copie) — identique au site et aux notifications. */
    fun preview(): String = when (type) {
        TYPE_IMAGE -> if (text.isNotBlank()) "📷 ${text.trim()}" else "📷 Photo"
        TYPE_AUDIO -> "🎤 Message vocal"
        TYPE_VIDEO -> if (text.isNotBlank()) "🎬 ${text.trim()}" else "🎬 Vidéo"
        TYPE_FILE -> "📄 ${fileName.ifBlank { "Document" }}"
        else -> text
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(doc: DocumentSnapshot): GroupMessage? = try {
            val r = doc.get("replyTo") as? Map<String, Any?>
            GroupMessage(
                id = doc.id,
                senderId = doc.getString("senderId") ?: "",
                senderName = doc.getString("senderName") ?: "",
                text = doc.getString("text") ?: "",
                system = doc.getBoolean("system") ?: false,
                deleted = doc.getBoolean("deleted") ?: false,
                replyTo = r?.let { ReplyRef(it["id"] as? String ?: "", it["name"] as? String ?: "", it["text"] as? String ?: "") },
                createdAt = doc.getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE),
                pending = doc.metadata.hasPendingWrites(),
                type = doc.getString("type") ?: TYPE_TEXT,
                mediaUrl = doc.getString("mediaUrl") ?: "",
                durationMs = doc.getLong("durationMs") ?: 0L,
                thumb = doc.getString("thumb") ?: "",
                fileName = doc.getString("fileName") ?: "",
                fileSize = doc.getLong("fileSize") ?: 0L,
                mime = doc.getString("mime") ?: "",
                reactions = ((doc.get("reactions") as? Map<String, Any?>) ?: emptyMap())
                    .mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
            )
        } catch (e: Exception) {
            null
        }
    }
}

data class UserLite(val uid: String, val username: String, val displayName: String)

/** Id de la conversation privée entre deux personnes (le même sur le site et l'appli). */
fun directId(a: String, b: String) = "dm_" + listOf(a, b).sorted().joinToString("_")

/** Codes d'invitation lisibles : 8 caractères sans lettres ambiguës (pas de O/0, I/1/L). */
object InviteCodes {
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private val PATTERN = Regex("""\b([A-HJ-KM-NP-Z2-9]{4})-?([A-HJ-KM-NP-Z2-9]{4})\b""")

    fun generate(): String {
        val rnd = java.security.SecureRandom()
        return (1..8).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
    }

    /** "ABCD2345" -> "ABCD-2345" */
    fun pretty(code: String) = if (code.length == 8) code.substring(0, 4) + "-" + code.substring(4) else code

    /** Extrait un code d'un texte quelconque (message d'invitation collé, code tapé à la main…). */
    fun extract(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = PATTERN.find(text.uppercase()) ?: return null
        return m.groupValues[1] + m.groupValues[2]
    }
}
