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

    /** Jusqu'à 6 photos par publication. */
    const val MAX = 6

    fun doc(postId: String) = doc(postId, 0)

    /** Photo n° [i] (0 = la première, document « photo » ; puis « photo2 » … « photo6 »). */
    fun doc(postId: String, i: Int) =
        FirebaseFirestore.getInstance().collection("posts").document(postId).collection("media")
            .document(if (i == 0) "photo" else "photo${i + 1}")

    private fun key(postId: String, i: Int) = if (i == 0) postId else "$postId#$i"

    /** Octets de la photo n° [i] (mémoire, sinon Firestore). */
    suspend fun fetch(postId: String, i: Int): ByteArray? {
        cache.get(key(postId, i))?.let { return it }
        disk(key(postId, i))?.let { android.util.Log.i("Economies", "photo lue depuis le téléphone"); cache.put(key(postId, i), it); return it }
        val bytes = runCatching {
            val data = doc(postId, i).get().await().getString("data").orEmpty()
            android.util.Base64.decode(data.substringAfter("base64,"), android.util.Base64.DEFAULT)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        cache.put(key(postId, i), bytes)
        saveDisk(key(postId, i), bytes)
        return bytes
    }

    // Disque : lecture et écriture hors du fil principal
    private suspend fun disk(k: String) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        com.socialfeed.app.services.DiskCache.get("post_$k")
    }
    private fun saveDisk(k: String, bytes: ByteArray) {
        scope.launch(Dispatchers.IO) { com.socialfeed.app.services.DiskCache.put("post_$k", bytes) }
    }

    /**
     * Grille façon Facebook pour 2 à 6 photos (2 côte à côte ; 1 grande + 2 ; 2 × 2 avec « +N »).
     * Toucher une photo ouvre la visionneuse sur celle-ci.
     */
    fun bindGrid(grid: android.widget.LinearLayout, postId: String, count: Int, onOpen: (Int) -> Unit) {
        val ctx = grid.context
        val gap = (2 * ctx.resources.displayMetrics.density).toInt()
        val w = (grid.parent as? View)?.width?.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        grid.removeAllViews()
        grid.visibility = View.VISIBLE
        grid.orientation = android.widget.LinearLayout.HORIZONTAL
        val hideSaver = DataSaver.isOn(ctx) && postId !in revealed
        fun tile(i: Int, extra: Int = 0): View {
            val frame = android.widget.FrameLayout(ctx)
            val img = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(ctx.getColor(R.color.line))
                contentDescription = "Photo ${i + 1} sur $count"
            }
            frame.addView(img, android.widget.FrameLayout.LayoutParams(-1, -1))
            if (extra > 0) frame.addView(android.widget.TextView(ctx).apply {
                text = "+$extra"; textSize = 28f; gravity = android.view.Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0x80000000.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, android.widget.FrameLayout.LayoutParams(-1, -1))
            if (hideSaver) {
                img.scaleType = ImageView.ScaleType.CENTER
                img.setImageResource(R.drawable.ic_l_image)
                frame.contentDescription = "$count photos masquées (économie de données). Touchez pour les afficher"
                frame.setOnClickListener { revealed += postId; bindGrid(grid, postId, count, onOpen) }
            } else {
                frame.contentDescription = img.contentDescription
                frame.setOnClickListener { onOpen(i) }
                img.tag = key(postId, i)
                scope.launch {
                    val bytes = fetch(postId, i)
                    if (bytes != null && img.tag == key(postId, i)) Glide.with(img).load(bytes).centerCrop().into(img)
                }
            }
            return frame
        }
        fun col(vararg v: View) = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            v.forEachIndexed { n, t -> addView(t, android.widget.LinearLayout.LayoutParams(-1, 0, 1f).apply { if (n > 0) topMargin = gap }) }
        }
        val h: Int
        when (count) {
            2 -> { h = w / 2; grid.addView(tile(0), lp(gap, false)); grid.addView(tile(1), lp(gap, true)) }
            3 -> { h = w * 2 / 3
                grid.addView(tile(0), android.widget.LinearLayout.LayoutParams(0, -1, 2f))
                grid.addView(col(tile(1), tile(2)), lp(gap, true)) }
            else -> { h = w
                grid.addView(col(tile(0), tile(2)), lp(gap, false))
                grid.addView(col(tile(1), tile(3, count - 4)), lp(gap, true)) }
        }
        grid.layoutParams = grid.layoutParams.apply { height = h }
    }

    private fun lp(gap: Int, second: Boolean) =
        android.widget.LinearLayout.LayoutParams(0, -1, 1f).apply { if (second) marginStart = gap }

    /**
     * Visionneuse plein écran : les photos d'une publication, à faire glisser,
     * avec l'auteur, le texte et le numéro de la photo. [load] remplit la photo n° i.
     */
    fun viewer(activity: android.app.Activity, author: String, text: String, count: Int, start: Int,
               load: (Int, ImageView) -> Unit) {
        val d = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val dialog = android.app.Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = android.widget.FrameLayout(activity).apply { setBackgroundColor(0xFF000000.toInt()) }
        val pager = androidx.recyclerview.widget.RecyclerView(activity).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(activity, androidx.recyclerview.widget.RecyclerView.HORIZONTAL, false)
            adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
                override fun getItemCount() = count
                override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int) =
                    object : androidx.recyclerview.widget.RecyclerView.ViewHolder(ImageView(activity).apply {
                        layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(-1, -1)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }) {}
                override fun onBindViewHolder(h: androidx.recyclerview.widget.RecyclerView.ViewHolder, i: Int) {
                    val img = h.itemView as ImageView
                    img.setImageDrawable(null)
                    img.contentDescription = "Photo ${i + 1} sur $count"
                    load(i, img)
                }
            }
        }
        androidx.recyclerview.widget.PagerSnapHelper().attachToRecyclerView(pager)
        root.addView(pager, android.widget.FrameLayout.LayoutParams(-1, -1))
        val counter = android.widget.TextView(activity).apply {
            textSize = 14f; setTextColor(0xFFFFFFFF.toInt()); setPadding(d(12), d(6), d(12), d(6))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = d(14).toFloat(); setColor(0x66000000) }
            visibility = if (count > 1) View.VISIBLE else View.GONE
        }
        fun setCounter(i: Int) { counter.text = "${i + 1} / $count" }
        setCounter(start)
        pager.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, state: Int) {
                if (state == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE)
                    (rv.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).findFirstCompletelyVisibleItemPosition()
                        .takeIf { it >= 0 }?.let { setCounter(it) }
            }
        })
        root.addView(counter, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply { topMargin = d(20) })
        root.addView(android.widget.TextView(activity).apply {
            this.text = "✕"; textSize = 22f; setTextColor(0xFFFFFFFF.toInt()); gravity = android.view.Gravity.CENTER
            contentDescription = "Fermer"
            setOnClickListener { dialog.dismiss() }
        }, android.widget.FrameLayout.LayoutParams(d(52), d(52), android.view.Gravity.TOP or android.view.Gravity.END).apply { topMargin = d(10) })
        // Auteur et texte en bas (touchez le texte pour le lire en entier)
        root.addView(android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(d(16), d(24), d(16), d(24))
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xCC000000.toInt(), 0x00000000))
            addView(android.widget.TextView(activity).apply {
                this.text = author; textSize = 15f; setTextColor(0xFFFFFFFF.toInt()); setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            if (text.isNotBlank()) addView(android.widget.TextView(activity).apply {
                this.text = text; textSize = 14f; setTextColor(0xFFEEEEEE.toInt()); maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, d(4), 0, 0)
                setOnClickListener { maxLines = if (maxLines == 3) 40 else 3 }
            })
        }, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        dialog.setContentView(root)
        dialog.show()
        if (start > 0) pager.scrollToPosition(start)
    }

    /** Visionneuse pour les photos rangées dans Firestore. */
    fun open(activity: android.app.Activity, post: Post, start: Int) {
        val count = post.photoCount.coerceAtLeast(1)
        viewer(activity, post.displayName.ifEmpty { post.username }, post.content, count, start) { i, img ->
            img.tag = key(post.id, i)
            scope.launch {
                val bytes = fetch(post.id, i)
                if (bytes != null && img.tag == key(post.id, i)) Glide.with(img).load(bytes).into(img)
            }
        }
    }

    /** Hauteur d'attente avant de connaître la forme de la photo. */
    private fun placeholderHeight(view: ImageView) = (view.resources.displayMetrics.density * 280).toInt()

    private fun setHeight(view: ImageView, h: Int) {
        val lp = view.layoutParams
        if (lp != null && lp.height != h) { lp.height = h; view.layoutParams = lp }
    }

    fun bind(view: ImageView, postId: String, onOpen: (() -> Unit)? = null) {
        openers[view] = onOpen
        view.tag = postId
        view.visibility = View.VISIBLE
        setHeight(view, placeholderHeight(view))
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
            val bytes = fetch(postId, 0)
            if (bytes == null) {
                if (view.tag == postId) view.visibility = View.GONE
                return@launch
            }
            if (view.tag == postId) show(view, bytes)
        }
    }

    /**
     * Comme Facebook : la photo garde sa forme (pas de coupe), de la plus large (2:1)
     * à la plus haute (4:5) ; au-delà seulement, le haut et le bas sont rognés.
     */
    private val openers = java.util.WeakHashMap<ImageView, (() -> Unit)?>()

    private fun show(view: ImageView, bytes: ByteArray) {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        val width = (view.parent as? View)?.width?.takeIf { it > 0 } ?: view.resources.displayMetrics.widthPixels
        if (o.outWidth > 0 && o.outHeight > 0) {
            val ratio = (o.outHeight.toFloat() / o.outWidth).coerceIn(0.5f, 1.25f)
            setHeight(view, (width * ratio).toInt())
        }
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.background = null
        val open = openers[view]
        view.setOnClickListener(if (open != null) View.OnClickListener { open() } else null)
        view.contentDescription = "Photo de la publication. Touchez pour l'agrandir"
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
