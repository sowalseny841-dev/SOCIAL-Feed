package com.socialfeed.app.ui.feed

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.socialfeed.app.databinding.ActivityMainBinding
import com.socialfeed.app.databinding.ItemPostBinding
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.Media
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.socialfeed.app.groups.GroupsActivity
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.services.Push
import com.socialfeed.app.social.Social
import com.socialfeed.app.social.Track
import com.socialfeed.app.ui.auth.AuthActivity
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

// ── Modèle Post ───────────────────────────────────────────────────────────────
data class Post(
    val id: String = "",
    val userId: String = "",
    val username: String = "",
    val displayName: String = "",
    val userAvatarUrl: String = "",
    val content: String = "",
    val imageUrl: String = "",
    var likesCount: Int = 0,
    var commentsCount: Int = 0,
    var isLikedByMe: Boolean = false,
    val createdAt: com.google.firebase.Timestamp? = null,
    val edited: Boolean = false,
    val hasPhoto: Boolean = false,
    /** Nombre de photos rangées dans Firestore (1 à 6). */
    val photoCount: Int = if (hasPhoto) 1 else 0,
    // Sondage / événement
    val kind: String = "",
    val pollOptions: List<String> = emptyList(),
    val eventTitle: String = "",
    val eventAt: com.google.firebase.Timestamp? = null,
    val eventPlace: String = ""
)

// ── DiffUtil ──────────────────────────────────────────────────────────────────
class PostDiffCallback(
    private val oldList: List<Post>,
    private val newList: List<Post>
) : DiffUtil.Callback() {
    override fun getOldListSize() = oldList.size
    override fun getNewListSize() = newList.size
    override fun areItemsTheSame(o: Int, n: Int) = oldList[o].id == newList[n].id
    override fun areContentsTheSame(o: Int, n: Int): Boolean {
        val old = oldList[o]; val new = newList[n]
        return old.content == new.content &&
                old.likesCount == new.likesCount &&
                old.commentsCount == new.commentsCount &&
                old.isLikedByMe == new.isLikedByMe
    }
}

// ── ViewModel Feed (sans Hilt) ────────────────────────────────────────────────
class FeedViewModel : ViewModel() {

    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()

    private val _posts = MutableStateFlow<List<Post>>(emptyList())
    val posts: StateFlow<List<Post>> = _posts

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    val currentUserId get() = auth.currentUser?.uid ?: ""

    companion object {
        const val MODE_ALL = "all"            // « Pour vous » : toutes les publications récentes
        const val MODE_FOLLOWING = "following" // « Abonnements » : personnes suivies
        const val MODE_PROFILE = "profile"     // publications d'un membre
        private const val PAGE = 12L        // pages de 12 (avant 20)
        private const val CHUNK_PAGE = 6L   // onglet Abonnements : par paquet de 30 personnes
        private const val TTL_MS = 180_000L // un onglet déjà chargé reste valable 3 min
    }

    var mode = MODE_ALL
        private set
    private var profileId = ""
    private var started = false

    /** Choisit le fil à afficher (recharge seulement s'il change). */
    fun show(newMode: String, newProfileId: String = "") {
        if (started && newMode == mode && newProfileId == profileId) return
        if (started) remember()
        started = true
        mode = newMode
        profileId = newProfileId
        // Onglet revu dans les 3 min : affiché tel quel, sans lecture (tirer vers le bas recharge)
        val kept = tabs[mode to profileId]
        if (kept != null && System.currentTimeMillis() - kept.at < TTL_MS) {
            _posts.value = kept.posts; cursor = kept.cursor; endReached = kept.end; likedIds = kept.liked
            android.util.Log.i("Economies", "onglet $mode repris de la mémoire")
            return
        }
        _posts.value = emptyList()
        cursor = null
        endReached = false
        loadPosts()
    }

    private class Tab(val at: Long, val posts: List<Post>, val cursor: com.google.firebase.Timestamp?, val end: Boolean, val liked: Set<String>)
    private val tabs = HashMap<Pair<String, String>, Tab>()
    private var loadedAt = 0L
    private fun remember() {
        if (_posts.value.isNotEmpty()) tabs[mode to profileId] = Tab(loadedAt, _posts.value, cursor, endReached, likedIds)
    }

    // ── Pages de publications : 20 à la fois, la suite quand on arrive en bas du fil ──
    private var cursor: com.google.firebase.Timestamp? = null
    private var endReached = false
    private var likedIds: Set<String> = emptySet()
    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore

    private suspend fun fetchDocs(before: com.google.firebase.Timestamp?, source: Source): List<DocumentSnapshot> {
        val posts = db.collection("posts")
        fun Query.page(n: Long) = (if (before != null) whereLessThan("createdAt", before) else this)
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(n)
        return when (mode) {
            MODE_PROFILE -> posts.whereEqualTo("userId", profileId).page(PAGE).get(source).await().documents
            MODE_FOLLOWING -> {
                // Requêtes « in » par paquets de 30 (limite Firestore), fusionnées par date
                val ids = com.socialfeed.app.social.Social.followingIds()
                ids.chunked(30).take(10).flatMap { chunk ->
                    posts.whereIn("userId", chunk).page(if (ids.size > 30) CHUNK_PAGE else PAGE).get(source).await().documents
                }.sortedByDescending { it.getTimestamp("createdAt")?.seconds ?: 0L }.take(PAGE.toInt())
            }
            else -> posts.page(PAGE).get(source).await().documents
        }
    }

    private fun toPost(doc: DocumentSnapshot): Post? = try {
        Post(
            id = doc.id,
            userId = doc.getString("userId") ?: "",
            username = doc.getString("username") ?: "",
            displayName = doc.getString("displayName") ?: "",
            userAvatarUrl = doc.getString("userAvatarUrl") ?: "",
            content = doc.getString("content") ?: "",
            imageUrl = doc.getString("imageUrl") ?: "",
            likesCount = (doc.getLong("likesCount") ?: 0).toInt(),
            commentsCount = (doc.getLong("commentsCount") ?: 0).toInt(),
            createdAt = doc.getTimestamp("createdAt"),
            edited = doc.getTimestamp("editedAt") != null,
            hasPhoto = doc.getBoolean("hasPhoto") == true,
            photoCount = if (doc.getBoolean("hasPhoto") == true) ((doc.getLong("photoCount") ?: 1).toInt()).coerceIn(1, PostPhotos.MAX) else 0,
            kind = doc.getString("kind").orEmpty(),
            pollOptions = (doc.get("pollOptions") as? List<*>)?.filterIsInstance<String>().orEmpty(),
            eventTitle = doc.getString("eventTitle").orEmpty(),
            eventAt = doc.getTimestamp("eventAt"),
            eventPlace = doc.getString("eventPlace").orEmpty(),
            isLikedByMe = doc.id in likedIds
        )
    } catch (e: Exception) { null }

    /** Parmi [ids], les publications que j'aime (au plus 20 lectures par page, au lieu de tous mes j'aime). */
    private suspend fun fetchLikes(ids: List<String>, source: Source): Set<String> {
        val uid = currentUserId
        if (uid.isEmpty() || ids.isEmpty()) return emptySet()
        val col = db.collection("userLikes").document(uid).collection("likedPosts")
        return ids.distinct().chunked(30).flatMap { chunk ->
            col.whereIn(com.google.firebase.firestore.FieldPath.documentId(), chunk).get(source).await().documents.map { it.id }
        }.toSet()
    }

    /**
     * Recharge le fil depuis le début.
     * 1) ce qui est déjà sur le téléphone s'affiche tout de suite (et reste visible hors connexion) ;
     * 2) puis la version à jour du serveur remplace l'affichage.
     */
    fun loadPosts() {
        val requested = mode to profileId
        viewModelScope.launch {
            _loading.value = true
            try {
                if (_posts.value.isEmpty()) runCatching {
                    val cachedDocs = fetchDocs(null, Source.CACHE)
                    likedIds = runCatching { fetchLikes(cachedDocs.map { it.id }, Source.CACHE) }.getOrDefault(emptySet())
                    val cached = cachedDocs.mapNotNull(::toPost)
                    if (cached.isNotEmpty() && requested == mode to profileId && _posts.value.isEmpty()) _posts.value = cached
                }
                val docs = fetchDocs(null, Source.DEFAULT)
                likedIds = runCatching { fetchLikes(docs.map { it.id }, Source.DEFAULT) }.getOrDefault(likedIds)
                // Ignorer une réponse arrivée après un changement d'onglet
                if (requested == mode to profileId) {
                    loadedAt = System.currentTimeMillis()
                    _posts.value = docs.mapNotNull(::toPost)
                    cursor = docs.lastOrNull()?.getTimestamp("createdAt")
                    endReached = docs.size < PAGE
                }
            } catch (e: Exception) {
                // On garde l'affichage actuel (cache) ; les vraies erreurs partent dans Crashlytics
                com.socialfeed.app.services.Crash.log("feed:load:$mode", e)
            } finally {
                _loading.value = false
            }
        }
    }

    /** Page suivante, appelée quand on approche du bas du fil. */
    fun loadMore() {
        val before = cursor ?: return
        if (endReached || _loading.value || _loadingMore.value) return
        val requested = mode to profileId
        viewModelScope.launch {
            _loadingMore.value = true
            try {
                val docs = fetchDocs(before, Source.DEFAULT)
                if (requested != mode to profileId) return@launch
                likedIds = likedIds + runCatching { fetchLikes(docs.map { it.id }, Source.DEFAULT) }.getOrDefault(emptySet())
                val known = _posts.value.map { it.id }.toSet()
                _posts.value = _posts.value + docs.mapNotNull(::toPost).filter { it.id !in known }
                cursor = docs.lastOrNull()?.getTimestamp("createdAt") ?: cursor
                endReached = docs.size < PAGE
            } catch (e: Exception) {
                com.socialfeed.app.services.Crash.log("feed:more:$mode", e)
            } finally {
                _loadingMore.value = false
            }
        }
    }

    /** Publication, avec photo facultative (JPEG déjà réduit) : posts/{uid}/{id}.jpg dans Storage. */
    fun createPost(content: String, image: ByteArray? = null, extra: Map<String, Any> = emptyMap(),
                   images: List<ByteArray> = listOfNotNull(image), onDone: (Boolean) -> Unit) {
        tabs.clear() // les autres onglets gardés en mémoire seraient périmés
        // Sans réseau, la publication attendrait indéfiniment : on le dit tout de suite
        if (!com.socialfeed.app.services.Net.isOnline) { onDone(false); return }
        viewModelScope.launch {
            var imagePath = ""
            try {
                val user = auth.currentUser ?: run { onDone(false); return@launch }
                val userDoc = db.collection("users").document(user.uid).get().await()
                val ref = db.collection("posts").document()
                var imageUrl = ""
                val photos = images.take(PostPhotos.MAX)
                val inline = photos.isNotEmpty() && !com.socialfeed.app.services.Features.STORAGE
                if (photos.isNotEmpty() && !inline) {
                    imagePath = "posts/${user.uid}/${ref.id}.jpg"
                    imageUrl = Media.upload(imagePath, photos[0], "image/jpeg")
                }
                val batch = db.batch()
                batch.set(ref,
                    mapOf(
                        "hasPhoto" to inline,
                        "photoCount" to (if (inline) photos.size else 0),
                        "keywords" to SearchKeys.words(content + " " + (extra["eventTitle"] ?: "") + " " + (extra["eventPlace"] ?: "")),
                        "userId" to user.uid,
                        "username" to (userDoc.getString("username") ?: ""),
                        "displayName" to (userDoc.getString("displayName") ?: user.displayName ?: ""),
                        "userAvatarUrl" to (userDoc.getString("avatarUrl") ?: ""),
                        "content" to content,
                        "imageUrl" to imageUrl,
                        "imagePath" to imagePath,
                        "likesCount" to 0,
                        "commentsCount" to 0,
                        "createdAt" to com.google.firebase.Timestamp.now()
                    ) + extra
                )
                // Photo sans Storage : document à part, chargé seulement à l'affichage
                if (inline) photos.forEachIndexed { i, ph ->
                    batch.set(PostPhotos.doc(ref.id, i), mapOf("data" to Media.dataUrl(ph, "image/jpeg"), "userId" to user.uid))
                }
                batch.commit().await()
                db.collection("users").document(user.uid)
                    .update("postsCount", com.google.firebase.firestore.FieldValue.increment(1))
                loadPosts()
                onDone(true)
            } catch (e: Exception) {
                com.socialfeed.app.services.Crash.log("feed:post", e)
                if (imagePath.isNotEmpty()) Media.delete(imagePath)
                onDone(false)
            }
        }
    }

    fun toggleLike(post: Post) {
        tabs.clear() // les autres onglets gardés en mémoire seraient périmés
        viewModelScope.launch {
            val uid = currentUserId
            if (uid.isEmpty()) return@launch
            try {
                // Mise à jour optimiste locale immédiate
                val currentPosts = _posts.value.toMutableList()
                val idx = currentPosts.indexOfFirst { it.id == post.id }
                if (idx >= 0) {
                    currentPosts[idx] = currentPosts[idx].copy(
                        isLikedByMe = !post.isLikedByMe,
                        likesCount = if (post.isLikedByMe) post.likesCount - 1 else post.likesCount + 1
                    )
                    _posts.value = currentPosts.toList()
                }

                val likeRef = db.collection("userLikes").document(uid)
                    .collection("likedPosts").document(post.id)
                val postRef = db.collection("posts").document(post.id)
                // Même format que le site : posts/{id}/likes/{uid} sert aux notifications et statistiques
                val publicLikeRef = postRef.collection("likes").document(uid)
                val batch = db.batch()
                if (post.isLikedByMe) {
                    batch.delete(likeRef)
                    batch.delete(publicLikeRef)
                    batch.update(postRef, "likesCount", com.google.firebase.firestore.FieldValue.increment(-1))
                } else {
                    val me = GroupRepository.me()
                    batch.set(likeRef, mapOf("timestamp" to com.google.firebase.Timestamp.now()))
                    batch.set(publicLikeRef, mapOf(
                        "userId" to uid,
                        "username" to me.username,
                        "displayName" to me.displayName,
                        "postOwnerId" to post.userId,
                        "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                    ))
                    batch.update(postRef, "likesCount", com.google.firebase.firestore.FieldValue.increment(1))
                }
                batch.commit().await()
                if (!post.isLikedByMe) com.socialfeed.app.services.Push.notify("like", "postId" to post.id)
            } catch (e: Exception) {
                loadPosts()
            }
        }
    }

    /** Modifier le texte de sa publication (marquée « modifiée »). */
    fun editPost(postId: String, content: String, onDone: (Boolean) -> Unit) {
        tabs.clear() // les autres onglets gardés en mémoire seraient périmés
        viewModelScope.launch {
            val ok = runCatching {
                db.collection("posts").document(postId)
                    .update(mapOf("content" to content, "keywords" to SearchKeys.words(content),
                        "editedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())).await()
            }.isSuccess
            if (ok) _posts.value = _posts.value.map { if (it.id == postId) it.copy(content = content, edited = true) else it }
            onDone(ok)
        }
    }

    fun deletePost(postId: String, onDone: () -> Unit) {
        tabs.clear() // les autres onglets gardés en mémoire seraient périmés
        viewModelScope.launch {
            try {
                for (i in 0 until PostPhotos.MAX) runCatching { PostPhotos.doc(postId, i).delete().await() }
                db.collection("posts").document(postId).delete().await()
                _posts.value = _posts.value.filter { it.id != postId }
                onDone()
            } catch (e: Exception) {
                onDone()
            }
        }
    }

    /** Compteur local de commentaires (après une suppression dans l'écran des commentaires). */
    fun adjustComments(postId: String, delta: Int) {
        tabs.clear() // les autres onglets gardés en mémoire seraient périmés
        _posts.value = _posts.value.map { if (it.id == postId) it.copy(commentsCount = (it.commentsCount + delta).coerceAtLeast(0)) else it }
    }

    fun addComment(post: Post, content: String, onDone: (Boolean) -> Unit) = addComment(post, content, "", "", onDone)

    /** parentId : commentaire auquel la réponse est rattachée (vide = nouveau commentaire). */
    fun addComment(post: Post, content: String, parentId: String, replyToName: String, onDone: (Boolean) -> Unit) {
        val postId = post.id
        viewModelScope.launch {
            val uid = currentUserId
            if (uid.isEmpty()) { onDone(false); return@launch }
            try {
                val userDoc = db.collection("users").document(uid).get().await()
                val added = db.collection("posts").document(postId)
                    .collection("comments").add(
                        mapOf(
                            "userId" to uid,
                            "username" to (userDoc.getString("username") ?: ""),
                            "displayName" to (userDoc.getString("displayName") ?: ""),
                            "userAvatarUrl" to (userDoc.getString("avatarUrl") ?: ""),
                            "content" to content,
                            "postOwnerId" to post.userId,
                            "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                        ) + (if (parentId.isNotEmpty()) mapOf("parentId" to parentId, "replyToName" to replyToName.take(80)) else emptyMap())
                    ).await()
                com.socialfeed.app.services.Push.notify("comment", "postId" to postId, "commentId" to added.id)
                db.collection("posts").document(postId)
                    .update("commentsCount", com.google.firebase.firestore.FieldValue.increment(1))
                // Mise à jour locale
                val currentPosts = _posts.value.toMutableList()
                val idx = currentPosts.indexOfFirst { it.id == postId }
                if (idx >= 0) {
                    currentPosts[idx] = currentPosts[idx].copy(
                        commentsCount = currentPosts[idx].commentsCount + 1
                    )
                    _posts.value = currentPosts.toList()
                }
                onDone(true)
            } catch (e: Exception) {
                onDone(false)
            }
        }
    }

    fun logout() { viewModelScope.launch { com.socialfeed.app.services.Push.unregister(); auth.signOut() } }
}

// ── Adapter RecyclerView ──────────────────────────────────────────────────────
class PostAdapter(
    private var posts: List<Post>,
    private val currentUserId: String,
    private val onLike: (Post) -> Unit,
    private val onComment: (Post) -> Unit,
    private val onMore: (Post, View) -> Unit,
    private val onProfile: (Post) -> Unit
) : RecyclerView.Adapter<PostAdapter.PostViewHolder>() {

    inner class PostViewHolder(val binding: ItemPostBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PostViewHolder {
        val binding = ItemPostBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return PostViewHolder(binding)
    }

    override fun getItemCount() = posts.size

    override fun onBindViewHolder(holder: PostViewHolder, position: Int) {
        val post = posts[position]
        val b = holder.binding

        b.tvDisplayName.text = post.displayName.ifEmpty { "Utilisateur" }
        b.tvUsername.text = if (post.username.isNotEmpty()) "@${post.username}" else ""
        b.tvContent.text = post.content
        // Photo sans texte : pas de ligne vide entre le nom et la photo
        b.tvContent.visibility = if (post.content.isBlank()) View.GONE else View.VISIBLE
        b.tvLikesCount.text = "${post.likesCount} J'aime"
        b.tvCommentsCount.text = "${post.commentsCount} commentaires"
        b.btnComment.text = if (post.commentsCount > 0) post.commentsCount.toString() else ""
        b.btnComment.contentDescription = if (post.commentsCount > 0) "${post.commentsCount} commentaires" else "Commenter"
        b.tvTime.text = post.createdAt?.toDate()?.let {
            android.text.format.DateUtils.getRelativeTimeSpanString(
                it.time, System.currentTimeMillis(),
                android.text.format.DateUtils.MINUTE_IN_MILLIS
            ).toString()
        } ?: "À l'instant"
        if (post.edited) b.tvTime.text = "${b.tvTime.text} · modifiée"
        // Le @pseudo rejoint la ligne de l'heure : une ligne de moins sous chaque publication
        if (post.username.isNotEmpty()) b.tvTime.text = "@${post.username} · ${b.tvTime.text}"

        // Photo actuelle de l'auteur (même sur les anciennes publications) ; sinon ses initiales
        com.socialfeed.app.social.Avatars.loadCurrent(b.ivAvatar, post.userId, post.userAvatarUrl,
            com.socialfeed.app.groups.GroupUi.initialsDrawable(b.root.context, post.displayName.ifEmpty { post.username }, post.userId))

        PostExtras.bind(b.extraBox, post)
        val act = b.root.context as? android.app.Activity
        b.photoGrid.visibility = View.GONE
        if (post.photoCount >= 2) {
            // Plusieurs photos : grille ; toucher une photo ouvre la visionneuse
            b.ivPostImage.visibility = View.GONE
            PostPhotos.bindGrid(b.photoGrid, post.id, post.photoCount) { i -> act?.let { PostPhotos.open(it, post, i) } }
        } else if (post.hasPhoto) {
            PostPhotos.bind(b.ivPostImage, post.id) { act?.let { PostPhotos.open(it, post, 0) } }
        } else if (post.imageUrl.isNotEmpty()) {
            b.ivPostImage.tag = null
            b.ivPostImage.visibility = View.VISIBLE
            b.ivPostImage.layoutParams = b.ivPostImage.layoutParams.apply { height = (280 * b.root.resources.displayMetrics.density).toInt() }
            Glide.with(b.root)
                .load(post.imageUrl)
                .diskCacheStrategy(DiskCacheStrategy.ALL)
                .centerCrop()
                .into(b.ivPostImage)
            b.ivPostImage.setOnClickListener {
                act?.let { a -> PostPhotos.viewer(a, post.displayName.ifEmpty { post.username }, post.content, 1, 0) { _, img ->
                    Glide.with(img).load(post.imageUrl).into(img) } }
            }
        } else {
            b.ivPostImage.visibility = View.GONE
        }

        b.btnLike.text = if (post.likesCount > 0) post.likesCount.toString() else "J'aime"
        (b.btnLike as com.google.android.material.button.MaterialButton).apply {
            setIconResource(if (post.isLikedByMe) com.socialfeed.app.R.drawable.ic_l_heart_filled else com.socialfeed.app.R.drawable.ic_l_heart)
            iconTint = android.content.res.ColorStateList.valueOf(if (post.isLikedByMe) 0xFFC4342D.toInt() else context.getColor(com.socialfeed.app.R.color.text_primary))
            setTextColor(if (post.isLikedByMe) 0xFFC4342D.toInt() else context.getColor(com.socialfeed.app.R.color.text_primary))
        }
        b.btnLike.setOnClickListener { onLike(post) }
        b.btnComment.setOnClickListener { onComment(post) }
        b.btnShare.setOnClickListener { PostPhotos.share(b.root.context, post) }
        b.btnMore.setOnClickListener { onMore(post, it) }
        b.ivAvatar.setOnClickListener { onProfile(post) }
        b.tvDisplayName.setOnClickListener { onProfile(post) }
    }

    fun updatePosts(newPosts: List<Post>) {
        val diff = DiffUtil.calculateDiff(PostDiffCallback(posts, newPosts))
        posts = newPosts
        diff.dispatchUpdatesTo(this)
    }
}

// ── MainActivity (sans Hilt) ──────────────────────────────────────────────────
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_COMPOSE = "compose"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var header: com.socialfeed.app.databinding.ViewFeedHeaderBinding
    private lateinit var viewModel: FeedViewModel
    private lateinit var adapter: PostAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Le gestionnaire de mise en page doit exister avant de préparer l'en-tête (sinon plantage)
        binding.rvFeed.layoutManager = LinearLayoutManager(this)
        header = com.socialfeed.app.databinding.ViewFeedHeaderBinding.inflate(layoutInflater, binding.rvFeed, false)

        // Créer le ViewModel sans Hilt
        viewModel = ViewModelProvider(this)[FeedViewModel::class.java]

        setupRecyclerView()
        setupTabs()
        setupCreatePost()
        setupBottomNav()
        setupTopBar()
        observeData()
        setupNotifications()
        viewModel.show(viewModel.mode) // 1er affichage ; rien à recharger après une recréation
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_COMPOSE, false)) showCreatePostDialog()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // « Publier quelque chose » depuis son profil vide
        if (intent.getBooleanExtra(EXTRA_COMPOSE, false)) showCreatePostDialog()
    }

    override fun onStart() {
        super.onStart()
        Stories.takePhoto = { cb ->
            onCamera = cb
            if (checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) launchCamera()
            else askCamera.launch(android.Manifest.permission.CAMERA)
        }
        lifecycleScope.launch { Social.recordActive() }
        lifecycleScope.launch { runCatching { SearchKeys.backfill(this@MainActivity) } }
        val now = System.currentTimeMillis()
        if (now - lastTopRefresh > 180_000) {
            lastTopRefresh = now
            refreshStories()
        }
        refreshNotifBadge() // 3 comptages seulement : la pastille reste juste au retour des notifications
        showMyAvatar()
    }

    /** Barre du haut façon Facebook : logo, boutons ronds ; barre d'état claire assortie. */
    private fun setupTopBar() {
        binding.btnTopCreate.setOnClickListener { showCreatePostDialog() }
        binding.btnTopSearch.setOnClickListener { SearchActivity.open(this) }
        binding.btnTopTournaments.setOnClickListener { com.socialfeed.app.tournament.TournamentsActivity.open(this) }
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        @Suppress("DEPRECATION")
        window.statusBarColor = getColor(com.socialfeed.app.R.color.surface)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !night
    }

    /** Ma photo à côté de « Quoi de neuf ? » (toucher : ouvrir mon profil). */
    private fun showMyAvatar() {
        header.ivCurrentUserAvatar.setOnClickListener { ProfileActivity.open(this, viewModel.currentUserId) }
        header.ivCurrentUserAvatar.contentDescription = "Mon profil"
        lifecycleScope.launch {
            val url = runCatching { Social.profile(viewModel.currentUserId)?.avatarUrl }.getOrNull().orEmpty()
            if (url.isNotEmpty()) com.socialfeed.app.social.Avatars.load(header.ivCurrentUserAvatar,
                viewModel.currentUserId, url, com.socialfeed.app.R.drawable.ic_default_avatar)
            else header.ivCurrentUserAvatar.setImageResource(com.socialfeed.app.R.drawable.ic_default_avatar)
        }
    }

    /** Onglets « Pour vous » / « Abonnements ». */
    private fun setupTabs() {
        val tabs = header.tabsFeed
        tabs.addTab(tabs.newTab().setText("Pour vous"))
        tabs.addTab(tabs.newTab().setText("Abonnements"))
        if (viewModel.mode == FeedViewModel.MODE_FOLLOWING) tabs.getTabAt(1)?.select()
        tabs.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                val following = tab.position == 1
                Track.event(this@MainActivity, "feed_tab", "tab" to if (following) "following" else "all")
                viewModel.show(if (following) FeedViewModel.MODE_FOLLOWING else FeedViewModel.MODE_ALL)
                binding.rvFeed.scrollToPosition(0)
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) { binding.rvFeed.smoothScrollToPosition(0); binding.appbar.setExpanded(true, true) }
        })
        header.btnSuggestions.setOnClickListener { PostUi.suggestions(this) }
    }

    private fun refreshNotifBadge() {
        lifecycleScope.launch {
            val n = runCatching { Social.unseenCount() }.getOrDefault(0)
            binding.tvNotifBadge.visibility = if (n > 0) View.VISIBLE else View.GONE
            binding.tvNotifBadge.text = if (n > 99) "99+" else n.toString()
            binding.btnNavNotifications.contentDescription = if (n > 0) "Notifications, $n nouvelles" else "Notifications"
        }
    }

    // ── Notifications ────────────────────────────────────────────────────────
    private val notifPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* rien : l'appareil est enregistré dans tous les cas */ }

    private fun setupNotifications() {
        lifecycleScope.launch { Push.register() }
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val prefs = getSharedPreferences("socialfeed", MODE_PRIVATE)
        if (granted || prefs.getBoolean("notif_asked", false)) return
        prefs.edit().putBoolean("notif_asked", true).apply()
        // Explication simple avant la demande Android
        android.app.AlertDialog.Builder(this)
            .setTitle("Activer les notifications ?")
            .setMessage("Soyez prévenu(e) des messages de vos groupes, des « J'aime », " +
                    "des commentaires et de vos nouveaux abonnés. Réglable à tout moment.")
            .setPositiveButton("Activer") { _, _ ->
                notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton("Plus tard", null)
            .show()
    }

    private fun setupRecyclerView() {
        adapter = PostAdapter(
            posts = emptyList(),
            currentUserId = viewModel.currentUserId,
            onLike = { post ->
                if (!post.isLikedByMe) Track.event(this, "like_post")
                viewModel.toggleLike(post)
            },
            onComment = { post -> PostUi.commentDialog(this, viewModel, post) },
            onMore = { post, anchor -> PostUi.menu(this, viewModel, post, anchor) },
            onProfile = { post -> ProfileActivity.open(this, post.userId) }
        )
        // « Quoi de neuf ? » et les stories défilent avec le fil (première ligne de la liste)
        binding.rvFeed.adapter = androidx.recyclerview.widget.ConcatAdapter(
            SingleViewAdapter(header.root, com.socialfeed.app.R.layout.view_feed_header), adapter)
        binding.rvFeed.setHasFixedSize(false)
        binding.rvFeed.recycledViewPool.setMaxRecycledViews(0, 10)

        binding.swipeRefresh.setOnRefreshListener {
            lastTopRefresh = System.currentTimeMillis()
            refreshStories()
            refreshNotifBadge()
            viewModel.loadPosts()
        }
        // Fil par pages : on charge la suite à 5 publications de la fin
        binding.rvFeed.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lm = rv.layoutManager as LinearLayoutManager
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 5) viewModel.loadMore()
            }
        })
    }

    private fun setupCreatePost() {
        header.btnCreatePost.setOnClickListener { showCreatePostDialog() }
        header.etCreatePostHint.setOnClickListener { showCreatePostDialog() }
    }

    private fun setupBottomNav() {
        // Comme Facebook : toucher Accueil quand on y est déjà remonte en haut du fil
        binding.btnNavFeed.setOnClickListener {
            binding.rvFeed.smoothScrollToPosition(0)
            binding.appbar.setExpanded(true, true)
        }
        binding.btnNavGroups.setOnClickListener {
            startActivity(Intent(this, GroupsActivity::class.java))
        }
        binding.btnNavNotifications.setOnClickListener {
            binding.tvNotifBadge.visibility = View.GONE
            startActivity(Intent(this, NotificationsActivity::class.java))
        }
        binding.btnNavProfile.setOnClickListener {
            ProfileActivity.open(this, viewModel.currentUserId)
        }
        // Réglages : compte, confidentialité, déconnexion (écran Compte)
        binding.btnNavLogout.setOnClickListener {
            startActivity(Intent(this, com.socialfeed.app.ui.account.AccountActivity::class.java))
        }
    }

    private fun observeData() {
        // Badge : total des messages non lus dans les groupes (temps réel)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (GroupRepository.uid.isEmpty()) return@repeatOnLifecycle
                GroupRepository.myGroups().collect { groups ->
                    val total = groups.sumOf { it.unreadFor(GroupRepository.uid) }
                    binding.tvGroupsBadge.visibility = if (total > 0) View.VISIBLE else View.GONE
                    binding.tvGroupsBadge.text = if (total > 99) "99+" else total.toString()
                    binding.btnNavGroups.contentDescription =
                        if (total > 0) "Discussions, $total messages non lus" else "Discussions"
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Les publications des personnes bloquées sont masquées
                combine(viewModel.posts, Safety.blocked(), viewModel.loading) { posts, blocked, _ ->
                    val ids = blocked.map { it.uid }.toSet()
                    posts.filter { it.userId !in ids }
                }.collect { posts ->
                    adapter.updatePosts(posts)
                    binding.swipeRefresh.isRefreshing = false
                    header.tvEmptyFeed.text = if (viewModel.mode == FeedViewModel.MODE_FOLLOWING)
                        "Rien ici pour l'instant.\nAbonnez-vous à des membres pour voir leurs publications."
                    else "Aucune publication pour l'instant.\nSoyez le premier à publier !"
                    header.btnSuggestions.visibility =
                        if (posts.isEmpty() && viewModel.mode == FeedViewModel.MODE_FOLLOWING) View.VISIBLE else View.GONE
                    header.tvEmptyFeed.visibility =
                        if (posts.isEmpty() && !viewModel.loading.value) View.VISIBLE else View.GONE
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.loading.collect { loading ->
                    header.progressBar.visibility =
                        if (loading) View.VISIBLE else View.GONE
                }
            }
        }
    }

    // Photo d'une publication : choisie dans la galerie (sélecteur système, sans permission)
    private var onPostPhoto: ((android.net.Uri) -> Unit)? = null
    private val pickPostPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onPostPhoto?.invoke(uri)
    }
    // Plusieurs photos pour une publication (sélecteur système, jusqu'à 6)
    private var onPostPhotos: ((List<android.net.Uri>) -> Unit)? = null
    private val pickPostPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(PostPhotos.MAX)) { uris ->
        if (uris.isNotEmpty()) onPostPhotos?.invoke(uris)
    }

    // Appareil photo des stories : photo enregistrée dans le cache de l'appli, puis compressée
    private var onCamera: ((android.net.Uri) -> Unit)? = null
    private var cameraUri: android.net.Uri? = null
    private val takeStoryPicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri
        if (ok && uri != null) onCamera?.invoke(uri)
    }
    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera()
        else com.socialfeed.app.groups.GroupUi.toast(this, "Autorisez l'appareil photo pour prendre une photo")
    }

    private fun launchCamera() {
        val f = java.io.File(cacheDir, "story_camera.jpg")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        cameraUri = uri
        runCatching { takeStoryPicture.launch(uri) }
            .onFailure { com.socialfeed.app.groups.GroupUi.toast(this, "Aucun appareil photo disponible") }
    }

    private var lastTopRefresh = 0L

    /** Barre des stories (photo choisie avec le même sélecteur que les publications). */
    private fun refreshStories() = Stories.bindBar(this, header.storyBar) { cb ->
        onPostPhoto = cb
        pickPostPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun showCreatePostDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "Quoi de neuf ?"
            setPadding(48, 32, 48, 32)
            maxLines = 6
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        // Jusqu'à 6 photos (miniatures avec ✕ pour en retirer une)
        val photos = mutableListOf<ByteArray>()
        val dp = resources.displayMetrics.density
        val strip = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        val preview = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; visibility = View.GONE; addView(strip)
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        }
        val photoBtn = com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "Ajouter des photos"
        }
        lateinit var refresh: () -> Unit
        refresh = {
            strip.removeAllViews()
            photos.forEachIndexed { n, bytes ->
                strip.addView(android.widget.FrameLayout(this).apply {
                    addView(android.widget.ImageView(this@MainActivity).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        contentDescription = "Photo ${n + 1}"
                        Glide.with(this@MainActivity).load(bytes).centerCrop().into(this)
                    }, android.widget.FrameLayout.LayoutParams(-1, -1))
                    addView(android.widget.TextView(this@MainActivity).apply {
                        text = "✕"; textSize = 14f; gravity = android.view.Gravity.CENTER
                        setTextColor(0xFFFFFFFF.toInt())
                        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xAA000000.toInt()) }
                        contentDescription = "Retirer la photo ${n + 1}"
                        setOnClickListener { photos.removeAt(n); refresh() }
                    }, android.widget.FrameLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt(), android.view.Gravity.TOP or android.view.Gravity.END).apply {
                        setMargins(0, (4 * dp).toInt(), (4 * dp).toInt(), 0) })
                }, android.widget.LinearLayout.LayoutParams((96 * dp).toInt(), (96 * dp).toInt()).apply { marginEnd = (6 * dp).toInt() })
            }
            preview.visibility = if (photos.isEmpty()) View.GONE else View.VISIBLE
            photoBtn.isEnabled = photos.size < PostPhotos.MAX
            photoBtn.text = when {
                photos.isEmpty() -> "Ajouter des photos"
                photos.size < PostPhotos.MAX -> "Ajouter des photos (${photos.size}/${PostPhotos.MAX})"
                else -> "${PostPhotos.MAX} photos au maximum"
            }
        }
        photoBtn.setOnClickListener {
            onPostPhotos = { uris ->
                photoBtn.isEnabled = false
                photoBtn.text = "Préparation…"
                lifecycleScope.launch {
                    var failed = 0
                    for (uri in uris.take(PostPhotos.MAX - photos.size)) {
                        runCatching { Media.compressImage(this@MainActivity, uri) }
                            .onSuccess { photos += it }.onFailure { failed++ }
                    }
                    if (failed > 0) Toast.makeText(this@MainActivity, "Impossible d'ouvrir $failed photo(s)", Toast.LENGTH_SHORT).show()
                    if (uris.size > PostPhotos.MAX) Toast.makeText(this@MainActivity, "${PostPhotos.MAX} photos au maximum par publication", Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
            pickPostPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, 0, p, 0)
            addView(input); addView(preview); addView(photoBtn)
            // Sondage et événement (formulaires à part)
            addView(android.widget.LinearLayout(this@MainActivity).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                listOf("📊  Sondage" to true, "📅  Événement" to false).forEach { (label, isPoll) ->
                    addView(com.google.android.material.button.MaterialButton(this@MainActivity, null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = label
                        setOnClickListener {
                            composer?.dismiss()
                            if (isPoll) PostExtras.createPoll(this@MainActivity) { q, extra -> publishExtra(q, extra) }
                            else PostExtras.createEvent(this@MainActivity) { t, extra -> publishExtra(t, extra) }
                        }
                    }, android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = 8 })
                }
            })
        }
        composer = android.app.AlertDialog.Builder(this)
            .setTitle("Créer une publication")
            .setView(box)
            .setPositiveButton("Publier") { _, _ ->
                val content = input.text.toString().trim()
                val images = photos.toList()
                val image = images.firstOrNull()
                if (content.isNotEmpty() || image != null) {
                    if (image != null) Toast.makeText(this, if (images.size > 1) "⏫ Envoi des ${images.size} photos…" else "⏫ Envoi de la photo…", Toast.LENGTH_SHORT).show()
                    viewModel.createPost(content, images = images) { success ->
                        runOnUiThread {
                            if (success) {
                                Track.event(this, "post_created", "photo" to (image != null).toString(), "photos" to images.size.toString())
                                Toast.makeText(this, "Publié !", Toast.LENGTH_SHORT).show()
                            }
                            else
                                Toast.makeText(this, if (com.socialfeed.app.services.Net.isOnline) "Publication impossible, réessayez" else "Pas de connexion : publication non envoyée", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private var composer: android.app.AlertDialog? = null

    private fun publishExtra(content: String, extra: Map<String, Any>) {
        viewModel.createPost(content, null, extra) { success ->
            runOnUiThread {
                if (success) Track.event(this, "post_created", "kind" to extra["kind"].toString())
                Toast.makeText(this, if (success) "Publié !" else "Publication impossible, vérifiez la connexion", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
