package com.socialfeed.app.ui.feed

import android.content.Context
import android.content.Intent
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.google.firebase.firestore.FirebaseFirestore
import com.socialfeed.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Photos des publications sans Storage : rangées à part (posts/{id}/media/photo),
 * pour que le fil reste léger. Elles ne sont téléchargées qu'à l'affichage,
 * ou au toucher en mode économie de données.
 */
object PostPhotos {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cache = object : LruCache<String, ByteArray>(6 * 1024 * 1024) { // ~6 Mo en mémoire
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val revealed = mutableSetOf<String>()

    fun doc(postId: String) =
        FirebaseFirestore.getInstance().collection("posts").document(postId).collection("media").document("photo")

    fun bind(view: ImageView, postId: String) {
        view.tag = postId
        view.visibility = View.VISIBLE
        val cached = cache.get(postId)
        if (cached != null) { show(view, cached); return }
        if (DataSaver.isOn(view.context) && postId !in revealed) {
            Glide.with(view).clear(view)
            view.scaleType = ImageView.ScaleType.CENTER
            view.setImageResource(R.drawable.ic_l_image)
            view.setBackgroundColor(view.context.getColor(R.color.line))
            view.contentDescription = "Photo masquée (économie de données). Touchez pour l'afficher"
            view.setOnClickListener { revealed += postId; bind(view, postId) }
            return
        }
        view.setOnClickListener(null)
        view.contentDescription = "Photo de la publication"
        Glide.with(view).clear(view)
        view.setImageDrawable(null)
        view.setBackgroundColor(view.context.getColor(R.color.line))
        scope.launch {
            val bytes = runCatching {
                val data = doc(postId).get().await().getString("data").orEmpty()
                android.util.Base64.decode(data.substringAfter("base64,"), android.util.Base64.DEFAULT)
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                if (view.tag == postId) view.visibility = View.GONE
                return@launch
            }
            cache.put(postId, bytes)
            if (view.tag == postId) show(view, bytes)
        }
    }

    private fun show(view: ImageView, bytes: ByteArray) {
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.background = null
        view.setOnClickListener(null)
        Glide.with(view).load(bytes).centerCrop().into(view)
    }

    /** Partager une publication (WhatsApp, SMS…) avec le lien de l'appli. */
    fun share(ctx: Context, post: Post) {
        val who = post.displayName.ifEmpty { "Un membre" }
        val text = buildString {
            append("$who sur SocialFeed :\n\n")
            append(post.content.take(1500))
            append("\n\nRejoins la communauté SocialFeed : https://github.com/sowalseny841-dev/SOCIAL-Feed/releases/latest")
        }
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Partager la publication"))
    }
}

/** Mode économie de données : photos du fil chargées seulement au toucher. */
object DataSaver {
    private const val PREFS = "sf_prefs"
    fun isOn(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("dataSaver", false)
    fun set(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("dataSaver", on).apply()
}
