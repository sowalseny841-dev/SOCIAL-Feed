package com.socialfeed.app.ui.feed

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.groups.Media
import com.socialfeed.app.social.Social
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Stories : photo ou texte sur fond coloré, visibles 24 h.
 * stories/{id} (léger) ; photo à part dans stories/{id}/media/photo ; vues dans stories/{id}/views/{uid}.
 */
object Stories {

    /** Fonds des stories texte. */
    val COLORS = intArrayOf(0xFF0B6E55.toInt(), 0xFF1F4E79.toInt(), 0xFF7A1F5C.toInt(), 0xFFB3541E.toInt(),
        0xFF2E2E2E.toInt(), 0xFF5B3FA6.toInt(), 0xFF9C2A2A.toInt(), 0xFF00796B.toInt())
    private const val STORY_MS = 5000L

    data class Story(
        val id: String, val userId: String, val name: String, val kind: String,
        val text: String, val color: Int, val at: Timestamp?
    )

    private val db get() = FirebaseFirestore.getInstance()
    private val me get() = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
    private fun col() = db.collection("stories")

    private fun seenPrefs(ctx: Context) = ctx.getSharedPreferences("sf_stories", Context.MODE_PRIVATE)
    private fun isSeen(ctx: Context, id: String) = seenPrefs(ctx).getBoolean(id, false)

    /** Stories des dernières 24 h, regroupées par personne : moi, mes abonnements, puis les autres. */
    suspend fun load(): List<List<Story>> {
        val now = Timestamp.now()
        val docs = col().whereGreaterThan("expiresAt", now).orderBy("expiresAt", Query.Direction.ASCENDING)
            .limit(150).get().await().documents
        val blocked = runCatching { com.socialfeed.app.safety.Safety.blocked().first().map { it.uid } }
            .getOrDefault(emptyList()).toSet()
        val following = runCatching { Social.followingIds() }.getOrDefault(emptyList()).toSet()
        val all = docs.map { d ->
            Story(d.id, d.getString("userId").orEmpty(), d.getString("name").orEmpty().ifBlank { "Utilisateur" },
                d.getString("kind").orEmpty(), d.getString("text").orEmpty(),
                COLORS[((d.getLong("color") ?: 0).toInt()).coerceIn(0, COLORS.size - 1)], d.getTimestamp("createdAt"))
        }.filter { it.userId !in blocked }
        return all.groupBy { it.userId }.values
            .map { list -> list.sortedBy { it.at?.seconds ?: 0 } }
            .sortedWith(compareBy({ if (it[0].userId == me) 0 else if (it[0].userId in following) 1 else 2 },
                { -(it.last().at?.seconds ?: 0) }))
    }

    /** Barre des stories de l'accueil. */
    fun bindBar(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit) {
        activity.lifecycleScope.launch {
            runCatching { cleanupMine() }
            val groups = runCatching { load() }.getOrDefault(emptyList())
            bar.removeAllViews()
            val mine = groups.firstOrNull { it[0].userId == me }
            if (groups.isEmpty()) {
                // Aucune story en cours : une simple pastille au lieu d'une grosse bulle seule
                bar.addView(addChip(activity) { create(activity, bar, pickPhoto) })
                return@launch
            }
            bar.addView(bubble(activity, if (mine != null) "Ma story" else "Ajouter", "+", R.color.primary, ring = false) {
                if (mine != null) choiceForMine(activity, bar, pickPhoto, mine) else create(activity, bar, pickPhoto)
            })
            groups.filter { it[0].userId != me }.forEach { list ->
                val s = list[0]
                val unseen = list.any { !isSeen(activity, it.id) }
                bar.addView(bubble(activity, s.name.substringBefore(" "), GroupUi.initials(s.name), 0, ring = unseen, colorKey = s.userId) {
                    play(activity, groups.filter { it[0].userId != me }, list, bar, pickPhoto)
                })
            }
        }
    }

    private fun choiceForMine(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit, mine: List<Story>) {
        AlertDialog.Builder(activity)
            .setItems(arrayOf("Voir ma story (${mine.size})", "Ajouter une story")) { _, i ->
                if (i == 0) play(activity, listOf(mine), mine, bar, pickPhoto) else create(activity, bar, pickPhoto)
            }.show()
    }

    private fun addChip(ctx: Context, onClick: () -> Unit): View {
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        return TextView(ctx).apply {
            text = "＋  Ajouter une story"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.primary_text))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = d(40)
            setPadding(d(14), 0, d(16), 0)
            background = ctx.getDrawable(R.drawable.bg_compose_pill)
            contentDescription = "Ajouter une story"
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, d(40)).apply {
                setMargins(d(6), d(2), d(6), d(2))
            }
        }
    }

    private fun bubble(ctx: Context, label: String, initials: String, colorRes: Int, ring: Boolean,
                       colorKey: String = "", onClick: () -> Unit): View {
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(d(6), d(4), d(6), d(4))
            isClickable = true
            contentDescription = if (initials == "+") label else "Story de $label${if (ring) ", nouvelle" else ""}"
            setOnClickListener { onClick() }
        }
        val circle = TextView(ctx).apply {
            text = initials
            gravity = Gravity.CENTER
            textSize = if (initials == "+") 26f else 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (colorRes != 0) ctx.getColor(colorRes) else GroupUi.colorFor(colorKey))
                setStroke(d(3), ctx.getColor(if (ring) R.color.primary else R.color.surface))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        box.addView(circle, LinearLayout.LayoutParams(d(56), d(56)))
        box.addView(TextView(ctx).apply {
            text = label
            textSize = 12f
            maxLines = 1
            maxWidth = d(68)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(0, d(4), 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        return box
    }

    // ── Créer ────────────────────────────────────────────────────────────────
    private fun create(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Nouvelle story (24 h)")
            .setItems(arrayOf("📷  Photo", "✍️  Texte")) { _, i ->
                if (i == 0) pickPhoto { uri -> photoStory(activity, bar, pickPhoto, uri) } else textStory(activity, bar, pickPhoto)
            }.show()
    }

    private fun textStory(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit) {
        var color = 0
        val d = { v: Int -> GroupUi.dp(activity, v) }
        val input = EditText(activity).apply {
            hint = "Écrivez votre story…"
            gravity = Gravity.CENTER
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(activity.getColor(R.color.white))
            setHintTextColor(0xB3FFFFFF.toInt())
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(android.text.InputFilter.LengthFilter(300))
            setPadding(d(16), d(16), d(16), d(16))
        }
        val preview = FrameLayout(activity).apply {
            setBackgroundColor(COLORS[0])
            addView(input, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, d(240)))
        }
        val palette = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, d(10), 0, 0) }
        COLORS.forEachIndexed { i, c ->
            palette.addView(View(activity).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }
                contentDescription = "Couleur ${i + 1}"
                setOnClickListener { color = i; preview.setBackgroundColor(c) }
            }, LinearLayout.LayoutParams(d(30), d(30)).apply { marginEnd = d(6) })
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(8), d(16), 0)
            addView(preview); addView(palette)
        }
        AlertDialog.Builder(activity)
            .setTitle("Story texte")
            .setView(box)
            .setPositiveButton("Publier") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) GroupUi.toast(activity, "Écrivez quelque chose")
                else publish(activity, bar, pickPhoto, "text", text, color, null)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun photoStory(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit, uri: Uri) {
        activity.lifecycleScope.launch {
            val bytes = runCatching { Media.compressImage(activity, uri) }.getOrNull()
                ?: return@launch GroupUi.toast(activity, "Impossible d'ouvrir cette photo")
            val d = { v: Int -> GroupUi.dp(activity, v) }
            val img = ImageView(activity).apply { adjustViewBounds = true; maxHeight = d(320); scaleType = ImageView.ScaleType.CENTER_CROP }
            Glide.with(activity).load(bytes).into(img)
            val caption = EditText(activity).apply {
                hint = "Légende (facultatif)"
                filters = arrayOf(android.text.InputFilter.LengthFilter(300))
            }
            AlertDialog.Builder(activity)
                .setTitle("Story photo")
                .setView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(d(16), d(8), d(16), 0); addView(img); addView(caption)
                })
                .setPositiveButton("Publier") { _, _ -> publish(activity, bar, pickPhoto, "photo", caption.text.toString().trim(), 0, bytes) }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    private fun publish(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit,
                        kind: String, text: String, color: Int, photo: ByteArray?) {
        GroupUi.toast(activity, "Publication de la story…")
        activity.lifecycleScope.launch {
            val ok = runCatching {
                val name = runCatching { GroupRepository.me().displayName }.getOrDefault("")
                val ref = col().document()
                val expires = Timestamp(java.util.Date(System.currentTimeMillis() + 24 * 3600 * 1000L))
                val batch = db.batch()
                batch.set(ref, mapOf("userId" to me, "name" to name.take(60), "kind" to kind, "text" to text.take(300),
                    "color" to color, "createdAt" to FieldValue.serverTimestamp(), "expiresAt" to expires))
                if (photo != null) batch.set(ref.collection("media").document("photo"),
                    mapOf("data" to Media.dataUrl(photo, "image/jpeg"), "userId" to me))
                batch.commit().await()
            }.isSuccess
            GroupUi.toast(activity, if (ok) "Story publiée pour 24 h" else "Story non publiée, vérifiez la connexion")
            if (ok) bindBar(activity, bar, pickPhoto)
        }
    }

    /** Mes stories expirées : supprimées (et leur photo). */
    private suspend fun cleanupMine() {
        if (me.isEmpty()) return
        col().whereEqualTo("userId", me).limit(50).get().await().documents
            .filter { (it.getTimestamp("expiresAt")?.toDate()?.time ?: 0) < System.currentTimeMillis() }
            .forEach { delete(it.id) }
    }

    private suspend fun delete(id: String) {
        runCatching { col().document(id).collection("media").document("photo").delete().await() }
        col().document(id).delete().await()
    }

    // ── Lire ─────────────────────────────────────────────────────────────────
    private fun play(activity: AppCompatActivity, people: List<List<Story>>, start: List<Story>,
                     bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit) {
        val d = { v: Int -> GroupUi.dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(activity).apply { setBackgroundColor(0xFF000000.toInt()) }
        val photo = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val text = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(d(28), d(28), d(28), d(28))
        }
        val caption = TextView(activity).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x88000000.toInt())
            setPadding(d(16), d(12), d(16), d(12))
        }
        val bars = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(d(8), d(10), d(8), 0) }
        val header = TextView(activity).apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt())
            setPadding(d(14), d(20), d(14), 0)
        }
        val close = TextView(activity).apply {
            this.text = "✕"; textSize = 22f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
            contentDescription = "Fermer"
        }
        val footer = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, d(8), 0, d(20)) }
        val views = TextView(activity).apply {
            textSize = 15f; setTextColor(0xFFFFFFFF.toInt()); setPadding(d(16), d(10), d(16), d(10))
            background = GradientDrawable().apply { cornerRadius = d(20).toFloat(); setColor(0x55FFFFFF) }
        }
        val del = TextView(activity).apply {
            this.text = "🗑  Supprimer"; textSize = 15f; setTextColor(0xFFFFFFFF.toInt()); setPadding(d(16), d(10), d(16), d(10))
            background = GradientDrawable().apply { cornerRadius = d(20).toFloat(); setColor(0x55FFFFFF) }
        }
        footer.addView(views); footer.addView(View(activity), LinearLayout.LayoutParams(d(12), 1)); footer.addView(del)
        root.addView(photo, FrameLayout.LayoutParams(-1, -1))
        root.addView(text, FrameLayout.LayoutParams(-1, -1))
        root.addView(caption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = d(90) })
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(bars, LinearLayout.LayoutParams(-1, d(14)))
            addView(header)
        }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(close, FrameLayout.LayoutParams(d(52), d(52), Gravity.TOP or Gravity.END).apply { topMargin = d(22) })
        root.addView(footer, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        dialog.setContentView(root)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        var person = people.indexOf(start).coerceAtLeast(0)
        var index = start.indexOfFirst { !isSeen(activity, it.id) }.coerceAtLeast(0)
        val handler = Handler(Looper.getMainLooper())
        var progress: ProgressBar? = null
        var startedAt = 0L
        var paused = false
        lateinit var show: () -> Unit
        val tick = object : Runnable {
            override fun run() {
                // Écran fermé ou appli quittée : on arrête (sinon plantage « not attached to window manager »)
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return
                if (!paused) {
                    val p = ((System.currentTimeMillis() - startedAt) * 1000 / STORY_MS).toInt()
                    progress?.progress = p.coerceAtMost(1000)
                    if (p >= 1000) { next(); return }
                }
                handler.postDelayed(this, 50)
            }
            fun close() { handler.removeCallbacks(this); if (dialog.isShowing && !activity.isDestroyed) dialog.dismiss() }
            fun next() {
                val list = people.getOrNull(person) ?: return close()
                if (index < list.size - 1) index++ else if (person < people.size - 1) { person++; index = 0 } else return close()
                show()
            }
        }
        fun prev() {
            if (index > 0) index-- else if (person > 0) { person--; index = 0 }
            show()
        }
        show = {
            handler.removeCallbacks(tick)
            val list = people[person]
            val s = list[index]
            bars.removeAllViews()
            list.forEachIndexed { i, _ ->
                val pb = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 1000; this.progress = if (i < index) 1000 else 0
                    progressTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x66FFFFFF)
                }
                if (i == index) progress = pb
                bars.addView(pb, LinearLayout.LayoutParams(0, d(4), 1f).apply { marginEnd = d(3) })
            }
            header.text = "${s.name}  ·  ${ago(s.at)}"
            val mine = s.userId == me
            footer.visibility = if (mine) View.VISIBLE else View.GONE
            if (s.kind == "photo") {
                root.setBackgroundColor(0xFF000000.toInt())
                text.visibility = View.GONE
                photo.visibility = View.VISIBLE
                photo.setImageDrawable(null)
                caption.text = s.text
                caption.visibility = if (s.text.isNotEmpty()) View.VISIBLE else View.GONE
                activity.lifecycleScope.launch {
                    val bytes = runCatching {
                        val data = col().document(s.id).collection("media").document("photo").get().await().getString("data").orEmpty()
                        android.util.Base64.decode(data.substringAfter("base64,"), android.util.Base64.DEFAULT)
                    }.getOrNull()
                    if (bytes != null && people[person].getOrNull(index)?.id == s.id) Glide.with(activity).load(bytes).into(photo)
                }
            } else {
                root.setBackgroundColor(s.color)
                photo.visibility = View.GONE
                caption.visibility = View.GONE
                text.visibility = View.VISIBLE
                text.text = s.text
            }
            root.contentDescription = "Story de ${s.name} : ${if (s.kind == "photo") "photo. " else ""}${s.text}"
            if (!mine && !isSeen(activity, s.id)) {
                seenPrefs(activity).edit().putBoolean(s.id, true).apply()
                activity.lifecycleScope.launch {
                    runCatching {
                        val name = GroupRepository.me().displayName
                        col().document(s.id).collection("views").document(me)
                            .set(mapOf("name" to name.take(60), "at" to FieldValue.serverTimestamp())).await()
                    }
                }
            }
            if (mine) {
                views.text = "👁  …"
                activity.lifecycleScope.launch {
                    val list2 = runCatching { col().document(s.id).collection("views").limit(300).get().await().documents }.getOrDefault(emptyList())
                    views.text = "👁  ${list2.size} vue${if (list2.size > 1) "s" else ""}"
                    views.setOnClickListener {
                        paused = true
                        AlertDialog.Builder(activity)
                            .setTitle("Vue par ${list2.size} personne${if (list2.size > 1) "s" else ""}")
                            .setMessage(if (list2.isEmpty()) "Personne pour l'instant." else list2.joinToString("\n") { it.getString("name").orEmpty().ifBlank { "Utilisateur" } })
                            .setPositiveButton("OK", null)
                            .setOnDismissListener { paused = false; startedAt = System.currentTimeMillis() }
                            .show()
                    }
                }
                del.setOnClickListener {
                    paused = true
                    AlertDialog.Builder(activity)
                        .setMessage("Supprimer cette story ?")
                        .setPositiveButton("Supprimer") { _, _ ->
                            activity.lifecycleScope.launch {
                                val ok = runCatching { delete(s.id) }.isSuccess
                                GroupUi.toast(activity, if (ok) "Story supprimée" else "Suppression impossible")
                                dialog.dismiss()
                                bindBar(activity, bar, pickPhoto)
                            }
                        }
                        .setNegativeButton("Annuler") { _, _ -> paused = false }
                        .show()
                }
            }
            startedAt = System.currentTimeMillis()
            handler.post(tick)
        }
        // Toucher à gauche : précédente ; à droite : suivante ; appui long : pause
        var downAt = 0L
        root.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downAt = System.currentTimeMillis(); paused = true }
                MotionEvent.ACTION_UP -> {
                    paused = false
                    if (System.currentTimeMillis() - downAt < 300) {
                        if (e.x < v.width / 3f) prev() else tick.next()
                    } else startedAt = System.currentTimeMillis() - (progress?.progress ?: 0) * STORY_MS / 1000
                }
            }
            true
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            handler.removeCallbacks(tick)
            if (!activity.isDestroyed) bindBar(activity, bar, pickPhoto)
        }
        // L'appli passe en arrière-plan ou l'écran est détruit : pause / fermeture propre
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onPause(owner: androidx.lifecycle.LifecycleOwner) { paused = true }
            override fun onResume(owner: androidx.lifecycle.LifecycleOwner) {
                if (paused) { paused = false; startedAt = System.currentTimeMillis() - (progress?.progress ?: 0) * STORY_MS / 1000 }
            }
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) { handler.removeCallbacks(tick); runCatching { dialog.dismiss() } }
        })
        dialog.show()
        show()
    }

    private fun ago(ts: Timestamp?): String {
        val s = ((System.currentTimeMillis() - (ts?.toDate()?.time ?: System.currentTimeMillis())) / 1000).coerceAtLeast(0)
        return when { s < 60 -> "à l'instant"; s < 3600 -> "il y a ${s / 60} min"; else -> "il y a ${s / 3600} h" }
    }
}
