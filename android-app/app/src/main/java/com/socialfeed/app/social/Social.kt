package com.socialfeed.app.social

import android.content.Context
import android.os.Bundle
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.analytics.FirebaseAnalytics
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Abonnements, notifications d'activité et mesure de la fidélité.
 * Même modèle Firestore que le site (src/social.ts) :
 *   users/{moi}/following/{lui} et users/{lui}/followers/{moi}  (écrits ensemble)
 *   users/{uid}/activity/{AAAA-MM-JJ}                            (un document par jour actif)
 */
object Social {

    private val auth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()
    val uid: String get() = auth.currentUser?.uid ?: ""

    private fun user(id: String) = db.collection("users").document(id)

    data class Person(
        val uid: String,
        val username: String,
        val displayName: String,
        val avatarUrl: String = "",
        val bio: String = "",
        val since: Timestamp? = null
    ) {
        val shownName get() = displayName.ifBlank { if (username.isNotEmpty()) "@$username" else "Membre" }

        companion object {
            fun from(d: DocumentSnapshot, idField: String? = null) = Person(
                uid = idField?.let { d.getString(it) } ?: d.id,
                username = d.getString("username") ?: "",
                displayName = d.getString("displayName") ?: "",
                avatarUrl = d.getString("avatarUrl") ?: "",
                bio = d.getString("bio") ?: "",
                since = d.getTimestamp("createdAt")
            )
        }
    }

    data class Counts(val posts: Long, val followers: Long, val following: Long)

    // ── Profils ──────────────────────────────────────────────────────────────
    suspend fun profile(id: String): Person? =
        user(id).get().await().takeIf { it.exists() }?.let { Person.from(it) }

    /** Compteurs par agrégation côté serveur : pas besoin de télécharger les listes. */
    /** Hors ligne : la dernière valeur connue (gardée sur le téléphone), sinon -1 = inconnu. */
    suspend fun counts(ctx: Context, id: String): Counts = coroutineScope {
        val prefs = ctx.getSharedPreferences("profile_counts", Context.MODE_PRIVATE)
        fun one(k: String, q: suspend () -> Long) = async {
            runCatching { q() }.onSuccess { prefs.edit().putLong("$id/$k", it).apply() }
                .getOrElse { prefs.getLong("$id/$k", -1L) }
        }
        val posts = one("posts") { db.collection("posts").whereEqualTo("userId", id).count().get(AggregateSource.SERVER).await().count }
        val followers = one("followers") { user(id).collection("followers").count().get(AggregateSource.SERVER).await().count }
        val following = one("following") { user(id).collection("following").count().get(AggregateSource.SERVER).await().count }
        Counts(posts.await(), followers.await(), following.await())
    }

    suspend fun setBio(text: String) {
        user(uid).update("bio", text.trim().take(160)).await()
    }

    // ── Photo de profil : avatars/{uid}/{horodatage}.jpg (même emplacement que le site) ──
    // La fonction serveur syncAvatar la recopie sur les publications et efface l'ancienne.
    suspend fun setAvatar(jpeg: ByteArray): String {
        val me = uid
        require(me.isNotEmpty())
        if (!com.socialfeed.app.services.Features.STORAGE) {
            // Plan Spark : petite photo dans Firestore, repère léger dans le profil
            val marker = Avatars.save(me, jpeg); Avatars.forget(me)
            user(me).update(mapOf("avatarUrl" to marker, "avatarPath" to "")).await()
            return marker
        }
        val path = "avatars/$me/${System.currentTimeMillis()}.jpg"
        val url = com.socialfeed.app.groups.Media.upload(path, jpeg, "image/jpeg")
        try {
            user(me).update(mapOf("avatarUrl" to url, "avatarPath" to path)).await()
        } catch (e: Exception) {
            com.socialfeed.app.groups.Media.delete(path)
            throw e
        }
        return url
    }

    suspend fun removeAvatar() {
        user(uid).update(mapOf("avatarUrl" to "", "avatarPath" to "")).await()
        Avatars.delete(uid); Avatars.forget(uid)
    }

    // ── Abonnements ──────────────────────────────────────────────────────────
    suspend fun isFollowing(other: String): Boolean =
        uid.isNotEmpty() && user(uid).collection("following").document(other).get().await().exists()

    // Liste gardée 5 min (fil, stories, suggestions la demandent souvent : jusqu'à 1000 lectures chaque fois)
    private var followingCache: Triple<String, Long, List<String>>? = null

    suspend fun followingIds(): List<String> {
        if (uid.isEmpty()) return emptyList()
        followingCache?.let { (who, at, ids) -> if (who == uid && System.currentTimeMillis() - at < 300_000) return ids }
        val ids = user(uid).collection("following").limit(1000).get().await().documents.map { it.id }
        followingCache = Triple(uid, System.currentTimeMillis(), ids)
        return ids
    }

    /** Les deux documents sont écrits ensemble : les règles Firestore l'exigent. */
    suspend fun follow(other: Person) {
        require(uid.isNotEmpty() && other.uid != uid)
        val me = com.socialfeed.app.groups.GroupRepository.me()
        val now = FieldValue.serverTimestamp()
        db.batch()
            .set(user(uid).collection("following").document(other.uid), mapOf(
                "userId" to other.uid, "username" to other.username, "displayName" to other.displayName, "createdAt" to now))
            .set(user(other.uid).collection("followers").document(uid), mapOf(
                "userId" to uid, "username" to me.username, "displayName" to me.displayName, "createdAt" to now))
            .commit().await()
        followingCache = null
        com.socialfeed.app.services.Push.notify("follow", "userId" to other.uid)
    }

    suspend fun unfollow(other: String) {
        db.batch()
            .delete(user(uid).collection("following").document(other))
            .delete(user(other).collection("followers").document(uid))
            .commit().await()
        followingCache = null
    }

    /** @param sub "followers" ou "following" */
    suspend fun list(id: String, sub: String): List<Person> =
        user(id).collection(sub).orderBy("createdAt", Query.Direction.DESCENDING).limit(200)
            .get().await().documents.map { Person.from(it) }

    /** Membres de mes groupes, puis personnes qui publient en ce moment (non suivis, non bloqués). */
    suspend fun suggestions(exclude: Set<String>, max: Int = 8): List<Pair<Person, String>> {
        if (uid.isEmpty()) return emptyList()
        val reason = LinkedHashMap<String, String>()
        runCatching {
            db.collection("groups").whereArrayContains("memberIds", uid).limit(30).get().await().documents.forEach { g ->
                @Suppress("UNCHECKED_CAST")
                ((g.get("memberIds") as? List<String>) ?: emptyList()).forEach { m ->
                    reason.putIfAbsent(m, if (g.getBoolean("direct") == true) "Vous discutez ensemble" else "Dans le groupe « ${g.getString("name").orEmpty()} »")
                }
            }
        }
        runCatching {
            db.collection("posts").orderBy("createdAt", Query.Direction.DESCENDING).limit(50).get().await().documents.forEach { p ->
                p.getString("userId")?.let { reason.putIfAbsent(it, "A publié récemment") }
            }
        }
        val ids = reason.keys.filter { it != uid && it !in exclude }.take(max * 2)
        return coroutineScope {
            ids.map { id -> async { runCatching { profile(id) }.getOrNull() } }.mapNotNull { it.await() }
        }.filter { it.username.isNotEmpty() }.take(max).map { it to reason[it.uid].orEmpty() }
    }

    // ── Notifications d'activité ─────────────────────────────────────────────
    data class Notif(
        val kind: String,          // like | comment | follow
        val actorId: String,
        val actorName: String,
        val actorUsername: String,
        val postId: String,
        val text: String,
        val at: Timestamp?
    )

    suspend fun notifications(): List<Notif> = coroutineScope {
        // 10 par type, les 30 plus récentes affichées (avant : jusqu'à 90 lectures à chaque ouverture)
        val me = uid
        val likes = async {
            db.collectionGroup("likes").whereEqualTo("postOwnerId", me)
                .orderBy("createdAt", Query.Direction.DESCENDING).limit(10).get().await().documents
                .map { Notif("like", it.getString("userId").orEmpty(), it.getString("displayName").orEmpty(), it.getString("username").orEmpty(), it.reference.parent.parent?.id.orEmpty(), "", it.getTimestamp("createdAt")) }
        }
        val comments = async {
            db.collectionGroup("comments").whereEqualTo("postOwnerId", me)
                .orderBy("createdAt", Query.Direction.DESCENDING).limit(10).get().await().documents
                .map { Notif("comment", it.getString("userId").orEmpty(), it.getString("displayName").orEmpty(), it.getString("username").orEmpty(), it.reference.parent.parent?.id.orEmpty(), it.getString("content").orEmpty(), it.getTimestamp("createdAt")) }
        }
        val follows = async {
            user(me).collection("followers").orderBy("createdAt", Query.Direction.DESCENDING).limit(10).get().await().documents
                .map { Notif("follow", it.id, it.getString("displayName").orEmpty(), it.getString("username").orEmpty(), "", "", it.getTimestamp("createdAt")) }
        }
        (runCatching { likes.await() }.getOrDefault(emptyList()) +
            runCatching { comments.await() }.getOrDefault(emptyList()) +
            runCatching { follows.await() }.getOrDefault(emptyList()))
            .filter { it.actorId != me }
            .sortedByDescending { it.at?.seconds ?: 0L }
            .take(50)
    }

    /** Nouveautés depuis la dernière ouverture de l'écran Notifications (pastille 🔔). */
    suspend fun unseenCount(): Int = coroutineScope {
        if (uid.isEmpty()) return@coroutineScope 0
        val me = uid
        val profile = user(me).get().await()
        // Compteur tenu par le serveur des notifications : 1 seule lecture
        profile.getLong("unreadCount")?.let { hasCounter = true; return@coroutineScope it.toInt().coerceAtLeast(0) }
        val seen = profile.getTimestamp("notificationsSeenAt")
            ?: Timestamp(Date(System.currentTimeMillis() - 7L * 86_400_000))
        suspend fun n(q: Query) = runCatching { q.whereGreaterThan("createdAt", seen).count().get(AggregateSource.SERVER).await().count }.getOrDefault(0L)
        val a = async { n(db.collectionGroup("likes").whereEqualTo("postOwnerId", me)) }
        val b = async { n(db.collectionGroup("comments").whereEqualTo("postOwnerId", me)) }
        val c = async { n(user(me).collection("followers")) }
        (a.await() + b.await() + c.await()).toInt()
    }

    @Volatile private var hasCounter = false

    suspend fun markSeen() {
        if (uid.isEmpty()) return
        val changes = mutableMapOf<String, Any>("notificationsSeenAt" to FieldValue.serverTimestamp())
        if (hasCounter) changes["unreadCount"] = 0
        user(uid).update(changes).await()
    }

    suspend fun notifyActivity(): Boolean = user(uid).get().await().getBoolean("notifyActivity") != false

    suspend fun setNotifyActivity(on: Boolean) { user(uid).update("notifyActivity", on).await() }

    // ── Fidélité : « actif aujourd'hui » (une écriture par jour au plus) ─────
    @Volatile private var lastDay = ""

    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    suspend fun recordActive() {
        val day = today()
        val me = uid
        if (me.isEmpty() || day == lastDay) return
        runCatching {
            user(me).collection("activity").document(day).set(mapOf(
                "day" to day, "at" to FieldValue.serverTimestamp(), "platforms" to FieldValue.arrayUnion("android")
            ), SetOptions.merge()).await()
            lastDay = day
        }
    }

    /** Suppression du compte : abonnements, abonnés et historique d'activité. */
    suspend fun deleteMyData() {
        val me = uid
        if (me.isEmpty()) return
        runCatching {
            user(me).collection("following").get().await().documents.forEach { d ->
                runCatching { user(d.id).collection("followers").document(me).delete().await() }
                d.reference.delete().await()
            }
        }
        for (sub in listOf("followers", "activity")) {
            runCatching { user(me).collection(sub).get().await().documents.forEach { it.reference.delete().await() } }
        }
    }
}

/** Événements Firebase Analytics (tableaux de bord produit : quoi est utilisé, par qui). */
object Track {
    fun event(context: Context, name: String, vararg params: Pair<String, String>) {
        runCatching {
            FirebaseAnalytics.getInstance(context).logEvent(name, Bundle().apply { params.forEach { (k, v) -> putString(k, v) } })
        }
    }
}
