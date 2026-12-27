package com.socialfeed.app.ui.feed

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.bumptech.glide.Glide
import com.socialfeed.app.groups.Media
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.socialfeed.app.R
import com.socialfeed.app.databinding.ActivityProfileBinding
import com.socialfeed.app.databinding.ViewProfileHeaderBinding
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.social.Social
import com.socialfeed.app.social.Track
import com.socialfeed.app.ui.account.AccountActivity
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Profil d'un membre : compteurs, bouton S'abonner, abonnés / abonnements et publications. */
class ProfileActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_USER_ID = "userId"
        fun open(context: Context, userId: String) {
            if (userId.isEmpty()) return
            context.startActivity(Intent(context, ProfileActivity::class.java).putExtra(EXTRA_USER_ID, userId))
        }
    }

    private lateinit var binding: ActivityProfileBinding
    private lateinit var header: ViewProfileHeaderBinding
    private lateinit var vm: FeedViewModel
    private lateinit var posts: PostAdapter
    private var userId = ""
    private var person: Social.Person? = null
    private var following = false
    private var followers = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userId = intent.getStringExtra(EXTRA_USER_ID).orEmpty()
        if (userId.isEmpty()) { finish(); return }
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Profil"

        vm = ViewModelProvider(this)[FeedViewModel::class.java]
        // Le gestionnaire de mise en page doit exister avant de préparer l'en-tête avec la liste pour parent
        // (sinon : « RecyclerView has no LayoutManager » et l'écran se ferme)
        binding.rvList.layoutManager = LinearLayoutManager(this)
        header = ViewProfileHeaderBinding.inflate(layoutInflater, binding.rvList, false)
        posts = PostAdapter(
            posts = emptyList(),
            currentUserId = vm.currentUserId,
            onLike = { post -> if (!post.isLikedByMe) Track.event(this, "like_post"); vm.toggleLike(post) },
            onComment = { post -> PostUi.commentDialog(this, vm, post) },
            onMore = { post, anchor -> PostUi.menu(this, vm, post, anchor) },
            onProfile = { /* déjà sur ce profil */ }
        )
        binding.rvList.adapter = ConcatAdapter(HeaderAdapter(header.root), posts)
        binding.swipeRefresh.setOnRefreshListener { load(); vm.loadPosts() }

        val own = userId == Social.uid
        if (own && com.socialfeed.app.services.Features.STORAGE) {
            header.tvEditPhoto.visibility = View.VISIBLE
            header.avatarBox.contentDescription = "Changer ma photo de profil"
            header.avatarBox.setOnClickListener { photoMenu() }
        }
        header.btnAccount.visibility = if (own) View.VISIBLE else View.GONE
        header.btnAccount.setOnClickListener { startActivity(Intent(this, AccountActivity::class.java)) }
        header.btnFollow.setOnClickListener { toggleFollow() }
        header.btnMessage.setOnClickListener { openDirect(call = null) }
        header.btnCallProfile.setOnClickListener { openDirect(call = false) }
        header.btnVideoProfile.setOnClickListener { openDirect(call = true) }
        header.tvFollowers.setOnClickListener { showList("followers") }
        header.tvFollowing.setOnClickListener { showList("following") }

        vm.show(FeedViewModel.MODE_PROFILE, userId)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(vm.posts, Safety.blocked(), vm.loading) { list, blocked, _ ->
                    list.filter { p -> blocked.none { it.uid == p.userId } }
                }.collect { list ->
                    posts.updatePosts(list)
                    binding.swipeRefresh.isRefreshing = false
                    header.tvNoPosts.visibility = if (list.isEmpty() && !vm.loading.value) View.VISIBLE else View.GONE
                }
            }
        }
        load()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun load() {
        lifecycleScope.launch {
            val p = runCatching { Social.profile(userId) }.getOrNull()
            if (p == null) {
                GroupUi.toast(this@ProfileActivity, "Profil introuvable")
                binding.swipeRefresh.isRefreshing = false
                return@launch
            }
            person = p
            supportActionBar?.title = p.shownName
            header.tvName.text = p.shownName
            header.tvUsername.text = if (p.username.isNotEmpty()) "@${p.username}" else ""
            header.tvBio.text = p.bio
            header.tvBio.visibility = if (p.bio.isBlank()) View.GONE else View.VISIBLE
            header.tvInitials.text = GroupUi.initials(p.shownName)
            header.tvInitials.background = GroupUi.circle(GroupUi.colorFor(p.uid))
            showAvatar(p.avatarUrl)

            val counts = Social.counts(userId)
            followers = counts.followers
            header.tvPosts.text = count(counts.posts, "publication")
            header.tvFollowing.text = count(counts.following, "abonnement")
            header.tvFollowers.text = count(followers, "abonné")
            header.tvPostsTitle.text = "Publications (${counts.posts})"
            if (userId != Social.uid) {
                following = runCatching { Social.isFollowing(userId) }.getOrDefault(false)
                renderFollow()
                header.btnFollow.visibility = View.VISIBLE
                header.contactRow.visibility = View.VISIBLE
            }
        }
    }

    /** Ouvre la conversation privée ; [call] : null = écrire, false = appel vocal, true = appel vidéo. */
    private fun openDirect(call: Boolean?) {
        val p = person ?: return
        header.btnMessage.isEnabled = false
        lifecycleScope.launch {
            try {
                val id = com.socialfeed.app.groups.GroupRepository.openDirect(p.uid, p.shownName)
                if (call == null) {
                    startActivity(Intent(this@ProfileActivity, com.socialfeed.app.groups.GroupChatActivity::class.java)
                        .putExtra(com.socialfeed.app.groups.GroupChatActivity.EXTRA_GROUP_ID, id))
                } else {
                    com.socialfeed.app.calls.CallActivity.startFor(this@ProfileActivity, id, p.uid, p.shownName, call)
                }
            } catch (e: Exception) {
                GroupUi.toast(this@ProfileActivity, GroupUi.errorText(e))
            } finally {
                header.btnMessage.isEnabled = true
            }
        }
    }

    private fun showAvatar(url: String) {
        if (url.isEmpty()) {
            header.ivAvatar.visibility = View.GONE
            Glide.with(this).clear(header.ivAvatar)
            return
        }
        header.ivAvatar.visibility = View.VISIBLE
        Glide.with(this).load(url).circleCrop().into(header.ivAvatar)
    }

    // ── Photo de profil (son propre profil) ──────────────────────────────────
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) uploadPhoto(uri)
    }

    private fun photoMenu() {
        val hasPhoto = person?.avatarUrl?.isNotEmpty() == true
        val choices = if (hasPhoto) arrayOf("Changer de photo", "Retirer la photo") else arrayOf("Choisir une photo")
        AlertDialog.Builder(this)
            .setTitle("Photo de profil")
            .setItems(choices) { _, i ->
                if (i == 0) pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                else removePhoto()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun uploadPhoto(uri: android.net.Uri) {
        header.pbAvatar.visibility = View.VISIBLE
        header.avatarBox.isEnabled = false
        lifecycleScope.launch {
            runCatching {
                val jpeg = Media.compressAvatar(this@ProfileActivity, uri)
                Social.setAvatar(jpeg)
            }.onSuccess { url ->
                person = person?.copy(avatarUrl = url)
                showAvatar(url)
                Track.event(this@ProfileActivity, "avatar_set")
                GroupUi.toast(this@ProfileActivity, "Photo de profil mise à jour")
            }.onFailure {
                GroupUi.toast(this@ProfileActivity, "La photo n'a pas pu être envoyée. Vérifiez votre connexion.")
            }
            header.pbAvatar.visibility = View.GONE
            header.avatarBox.isEnabled = true
        }
    }

    private fun removePhoto() {
        lifecycleScope.launch {
            runCatching { Social.removeAvatar() }
                .onSuccess { person = person?.copy(avatarUrl = ""); showAvatar("") }
                .onFailure { GroupUi.toast(this@ProfileActivity, GroupUi.errorText(it)) }
        }
    }

    private fun count(n: Long, word: String): CharSequence {
        val num = n.toString()
        return SpannableStringBuilder("$num\n$word${if (n > 1) "s" else ""}").apply {
            setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, num.length, 0)
            setSpan(RelativeSizeSpan(1.3f), 0, num.length, 0)
        }
    }

    private fun renderFollow() {
        header.btnFollow.text = if (following) "Abonné" else "S'abonner"
        header.btnFollow.setBackgroundColor(getColor(if (following) R.color.background else R.color.primary))
        header.btnFollow.setTextColor(getColor(if (following) R.color.text_primary else R.color.white))
        header.tvFollowers.text = count(followers, "abonné")
    }

    private fun toggleFollow() {
        val p = person ?: return
        if (following) {
            AlertDialog.Builder(this)
                .setMessage("Ne plus suivre ${p.shownName} ?")
                .setPositiveButton("Se désabonner") { _, _ -> setFollow(p, false) }
                .setNegativeButton("Annuler", null).show()
        } else setFollow(p, true)
    }

    private fun setFollow(p: Social.Person, on: Boolean) {
        header.btnFollow.isEnabled = false
        lifecycleScope.launch {
            runCatching { if (on) Social.follow(p) else Social.unfollow(p.uid) }
                .onSuccess {
                    following = on
                    followers = (followers + if (on) 1 else -1).coerceAtLeast(0)
                    Track.event(this@ProfileActivity, if (on) "follow" else "unfollow", "source" to "profile")
                    renderFollow()
                }
                .onFailure { GroupUi.toast(this@ProfileActivity, if (on) "Impossible de suivre ce membre" else GroupUi.errorText(it)) }
            header.btnFollow.isEnabled = true
        }
    }

    private fun showList(sub: String) {
        lifecycleScope.launch {
            val people = runCatching { Social.list(userId, sub) }.getOrDefault(emptyList())
            val title = if (sub == "followers") "Abonnés (${people.size})" else "Abonnements (${people.size})"
            val b = AlertDialog.Builder(this@ProfileActivity).setTitle(title).setPositiveButton("Fermer", null)
            if (people.isEmpty()) b.setMessage(if (sub == "followers") "Aucun abonné pour l'instant." else "Aucun abonnement pour l'instant.")
            else b.setItems(people.map { "${it.shownName}   @${it.username}" }.toTypedArray()) { _, i ->
                if (people[i].uid != userId) open(this@ProfileActivity, people[i].uid)
            }
            b.show()
        }
    }

    /** Un seul élément : l'en-tête du profil, au-dessus des publications. */
    private class HeaderAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1
        override fun getItemViewType(position: Int) = R.layout.view_profile_header
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(view.also { (it.parent as? ViewGroup)?.removeView(it) }) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
    }
}
