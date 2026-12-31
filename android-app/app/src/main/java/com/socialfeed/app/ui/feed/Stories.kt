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
        val text: String, val color: Int, val at: Timestamp?,
        val music: StoryMusic.Track? = null
    ) {
        /** Avec musique : 15 s pour l'écouter, sinon 5 s. */
        val durationMs get() = if (music != null) 15000L else STORY_MS
    }

    private val db get() = FirebaseFirestore.getInstance()
    private val me get() = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
    private fun col() = db.collection("stories")

    private fun seenPrefs(ctx: Context) = ctx.getSharedPreferences("sf_stories", Context.MODE_PRIVATE)
    private fun isSeen(ctx: Context, id: String) = seenPrefs(ctx).getBoolean(id, false)

    /** Stories des dernières 24 h, regroupées par personne : moi, mes abonnements, puis les autres. */
    suspend fun load(): List<List<Story>> {
        val now = Timestamp.now()
        val docs = col().whereGreaterThan("expiresAt", now).orderBy("expiresAt", Query.Direction.ASCENDING)
            .limit(60).get().await().documents   // informations seulement (avant 150) ; la photo à l'ouverture
        val blocked = runCatching { com.socialfeed.app.safety.Safety.blocked().first().map { it.uid } }
            .getOrDefault(emptyList()).toSet()
        val following = runCatching { Social.followingIds() }.getOrDefault(emptyList()).toSet()
        val all = docs.map { d ->
            Story(d.id, d.getString("userId").orEmpty(), d.getString("name").orEmpty().ifBlank { "Utilisateur" },
                d.getString("kind").orEmpty(), d.getString("text").orEmpty(),
                COLORS[((d.getLong("color") ?: 0).toInt()).coerceIn(0, COLORS.size - 1)], d.getTimestamp("createdAt"),
                StoryMusic.Track.from(d.get("music")))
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
            // Comme Facebook : « Créer une story » toujours en premier, puis ma story, puis les autres
            bar.addView(createCard(activity) { create(activity, bar, pickPhoto) })
            val mine = groups.firstOrNull { it[0].userId == me }
            if (mine != null) bar.addView(storyCard(activity, mine, "Votre story", ring = false) {
                play(activity, listOf(mine), mine, bar, pickPhoto)
            })
            val others = groups.filter { it[0].userId != me }
            others.forEach { list ->
                val unseen = list.any { !isSeen(activity, it.id) }
                bar.addView(storyCard(activity, list, list[0].name.substringBefore(" "), ring = unseen) {
                    play(activity, others, list, bar, pickPhoto)
                })
            }
        }
    }

    private const val CARD_W = 104
    private const val CARD_H = 172
    private val previews = android.util.LruCache<String, ByteArray>(3 * 1024 * 1024)

    private fun cardFrame(ctx: Context, desc: String, onClick: () -> Unit): FrameLayout {
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        return FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(d(CARD_W), d(CARD_H)).apply { setMargins(d(4), 0, d(4), 0) }
            background = GradientDrawable().apply {
                cornerRadius = d(14).toFloat()
                setColor(ctx.getColor(R.color.surface))
                setStroke(d(1), ctx.getColor(R.color.line))
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    outline.setRoundRect(0, 0, view.width, view.height, d(14).toFloat())
            }
            foreground = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a ->
                a.getDrawable(0).also { a.recycle() }
            }
            isClickable = true
            isFocusable = true
            contentDescription = desc
            setOnClickListener { onClick() }
        }
    }

    /** Carte « Créer une story » : ma photo (ou mes initiales) en haut, bouton ＋ à cheval. */
    private fun createCard(activity: AppCompatActivity, onClick: () -> Unit): View {
        val ctx: Context = activity
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val card = cardFrame(ctx, "Créer une story", onClick)
        val myName = FirebaseAuth.getInstance().currentUser?.displayName.orEmpty().ifBlank { "Moi" }
        val top = TextView(ctx).apply {
            text = GroupUi.initials(myName)
            gravity = Gravity.CENTER
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.white))
            setBackgroundColor(GroupUi.colorFor(me))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        card.addView(top, FrameLayout.LayoutParams(-1, d(112)))
        val photo = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        card.addView(photo, FrameLayout.LayoutParams(-1, d(112)))
        activity.lifecycleScope.launch {
            val url = runCatching { Social.profile(me)?.avatarUrl }.getOrNull().orEmpty()
            if (url.isNotEmpty()) {
                photo.visibility = View.VISIBLE
                com.socialfeed.app.social.Avatars.load(photo, me, url, android.R.color.transparent) { photo.visibility = View.GONE }
            }
        }
        card.addView(TextView(ctx).apply {
            text = "Créer une\nstory"
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(0, d(16), 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(-1, d(CARD_H - 112), Gravity.BOTTOM))
        card.addView(TextView(ctx).apply {
            text = "+"
            gravity = Gravity.CENTER
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.white))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ctx.getColor(R.color.primary_fill))
                setStroke(d(3), ctx.getColor(R.color.surface))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(d(36), d(36), Gravity.CENTER_HORIZONTAL).apply { topMargin = d(112 - 18) })
        return card
    }

    /** Carte d'une personne : aperçu de sa dernière story, pastille en haut, prénom en bas. */
    private fun storyCard(activity: AppCompatActivity, list: List<Story>, label: String, ring: Boolean, onClick: () -> Unit): View {
        val ctx: Context = activity
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val s = list.last()
        val card = cardFrame(ctx, "Story de ${list[0].name}${if (ring) ", nouvelle" else ""}", onClick)
        card.background = GradientDrawable().apply { cornerRadius = d(14).toFloat(); setColor(s.color) }
        if (s.kind == "photo") {
            val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            card.addView(img, FrameLayout.LayoutParams(-1, -1))
            // La photo ne se télécharge qu'à l'ouverture : la barre montre l'aperçu seulement s'il est déjà sur le téléphone
            val cached = previews.get(s.id) ?: com.socialfeed.app.services.DiskCache.get("story_${s.id}")
            if (cached != null) Glide.with(activity).load(cached).centerCrop().into(img)
            else { img.scaleType = ImageView.ScaleType.CENTER; img.setImageResource(R.drawable.ic_l_image); img.setColorFilter(0xCCFFFFFF.toInt()) }
        } else if (s.text.isNotBlank()) {
            card.addView(TextView(ctx).apply {
                text = s.text
                gravity = Gravity.CENTER
                textSize = 13f
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ctx.getColor(R.color.white))
                setPadding(d(8), d(8), d(8), d(8))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(-1, -1))
        }
        // Dégradé sombre en bas : le prénom reste lisible sur toutes les photos
        card.addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB3000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(-1, d(64), Gravity.BOTTOM))
        // Voile sombre en haut : le rond de l'auteur reste visible, même sur une capture d'écran claire
        card.addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x66000000, 0x00000000))
        }, FrameLayout.LayoutParams(-1, d(56), Gravity.TOP))
        // Rond de l'auteur (sa photo actuelle, sinon ses initiales), anneau vert si story nouvelle
        card.addView(ImageView(ctx).apply {
            setPadding(d(3), d(3), d(3), d(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCCFFFFFF.toInt())
                setStroke(d(3), if (ring) ctx.getColor(R.color.primary_fill) else 0xCCFFFFFF.toInt())
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            com.socialfeed.app.social.Avatars.loadCurrent(this, list[0].userId, "",
                GroupUi.initialsDrawable(ctx, list[0].name, list[0].userId))
        }, FrameLayout.LayoutParams(d(34), d(34)).apply { setMargins(d(8), d(8), 0, 0) })
        card.addView(TextView(ctx).apply {
            text = label
            textSize = 13f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.white))
            setShadowLayer(4f, 0f, 1f, 0x99000000.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(d(8), 0, d(8), d(8)) })
        return card
    }

    // ── Créer ────────────────────────────────────────────────────────────────
    /** Appareil photo pour les stories (fourni par l'écran d'accueil). */
    var takePhoto: (((Uri) -> Unit) -> Unit)? = null

    /** Écran « Créer une story » façon Facebook : 4 grandes cartes. */
    private fun create(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit) {
        val d = { v: Int -> GroupUi.dp(activity, v) }
        val dialog = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar)
        val night = (activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(activity.getColor(R.color.surface))
            setPadding(d(16), d(8), d(16), d(16))
        }
        val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(activity).apply {
            text = "✕"; textSize = 22f; gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.text_primary))
            contentDescription = "Fermer"
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(d(48), d(48)))
        top.addView(TextView(activity).apply {
            text = "Créer une story"; textSize = 20f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(activity.getColor(R.color.text_primary)); setPadding(d(8), 0, 0, 0)
        })
        root.addView(top)
        root.addView(TextView(activity).apply {
            text = "Visible 24 h par vos abonnés et membres de vos groupes"
            textSize = 13f; setTextColor(activity.getColor(R.color.text_secondary)); setPadding(d(4), 0, 0, d(16))
        })
        fun card(emoji: String, label: String, color: Int, action: () -> Unit) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = d(16).toFloat(); setColor(color) }
            isClickable = true; isFocusable = true
            foreground = activity.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a -> a.getDrawable(0).also { a.recycle() } }
            contentDescription = label
            addView(TextView(activity).apply { text = emoji; textSize = 34f; gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
            addView(TextView(activity).apply {
                text = label; textSize = 15f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFFFFFFFF.toInt()); setPadding(d(8), d(8), d(8), 0)
            })
            setOnClickListener { dialog.dismiss(); action() }
        }
        val cards = listOf(
            card("📷", "Prendre une photo", COLORS[1]) {
                val cam = takePhoto
                if (cam != null) cam { uri -> photoStory(activity, bar, pickPhoto, uri) }
                else pickPhoto { uri -> photoStory(activity, bar, pickPhoto, uri) }
            },
            card("🖼️", "Galerie", COLORS[0]) { pickPhoto { uri -> photoStory(activity, bar, pickPhoto, uri) } },
            card("✍️", "Texte", COLORS[2]) { textStory(activity, bar, pickPhoto) },
            card("🎵", "Musique", COLORS[3]) {
                StoryMusic.pick(activity) { t -> textStory(activity, bar, pickPhoto, t, "🎵 ${t.title}\n${t.artist}") }
            })
        for (row in cards.chunked(2)) {
            root.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEachIndexed { n, c ->
                    addView(c, LinearLayout.LayoutParams(0, d(150), 1f).apply { if (n == 0) marginEnd = d(6) else marginStart = d(6) })
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = d(12) })
        }
        dialog.setContentView(root)
        dialog.window?.let { w ->
            @Suppress("DEPRECATION")
            w.statusBarColor = activity.getColor(R.color.surface)
            androidx.core.view.WindowCompat.getInsetsController(w, w.decorView).isAppearanceLightStatusBars = !night
        }
        dialog.show()
    }

    /** Pastille « 🎵 Ajouter une musique » des fenêtres de création ; [holder] garde le choix. */
    private fun musicChip(activity: AppCompatActivity, holder: Array<StoryMusic.Track?>, onChange: () -> Unit = {}): TextView {
        val d = { v: Int -> GroupUi.dp(activity, v) }
        return TextView(activity).apply {
            fun refresh() {
                val t = holder[0]
                text = if (t == null) "🎵  Ajouter une musique" else "🎵  ${t.label}  ·  Régler"
                contentDescription = if (t == null) "Ajouter une musique" else "Musique : ${t.label}. Toucher pour régler le passage et le volume"
            }
            refresh()
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(activity.getColor(R.color.primary_text))
            gravity = Gravity.CENTER_VERTICAL
            minHeight = d(44)
            setPadding(d(14), 0, d(14), 0)
            background = activity.getDrawable(R.drawable.bg_compose_pill)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(10) }
            setOnClickListener {
                val cur = holder[0]
                if (cur != null) StoryMusic.adjust(activity, cur) { holder[0] = it; refresh(); onChange() }
                else StoryMusic.pick(activity) { t -> holder[0] = t; refresh(); onChange()
                    StoryMusic.adjust(activity, t) { holder[0] = it; refresh(); onChange() } }
            }
        }
    }

    private fun textStory(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit,
                          presetMusic: StoryMusic.Track? = null, presetText: String = "") {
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
        val music = arrayOfNulls<StoryMusic.Track>(1)
        music[0] = presetMusic
        if (presetText.isNotEmpty()) input.setText(presetText)
        box.addView(musicChip(activity, music) { StoryMusic.placeSticker(preview, music) })
        if (music[0] != null) preview.post { StoryMusic.placeSticker(preview, music) }
        box.addView(TextView(activity).apply {
            text = "Astuce : faites glisser l'autocollant musique, touchez-le pour changer son style."
            textSize = 12f; setTextColor(activity.getColor(R.color.text_secondary)); setPadding(0, d(6), 0, 0)
        })
        AlertDialog.Builder(activity)
            .setTitle("Story texte")
            .setView(box)
            .setPositiveButton("Publier") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) GroupUi.toast(activity, "Écrivez quelque chose")
                else publish(activity, bar, pickPhoto, "text", text, color, null, music[0])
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
            val music = arrayOfNulls<StoryMusic.Track>(1)
            AlertDialog.Builder(activity)
                .setTitle("Story photo")
                .setView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(d(16), d(8), d(16), 0)
                    val area = FrameLayout(activity).apply { addView(img, FrameLayout.LayoutParams(-1, -2)) }
                    addView(area); addView(caption)
                    addView(musicChip(activity, music) { StoryMusic.placeSticker(area, music) })
                })
                .setPositiveButton("Publier") { _, _ -> publish(activity, bar, pickPhoto, "photo", caption.text.toString().trim(), 0, bytes, music[0]) }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    private fun publish(activity: AppCompatActivity, bar: LinearLayout, pickPhoto: ((Uri) -> Unit) -> Unit,
                        kind: String, text: String, color: Int, photo: ByteArray?, music: StoryMusic.Track? = null) {
        GroupUi.toast(activity, "Publication de la story…")
        activity.lifecycleScope.launch {
            val ok = runCatching {
                val name = runCatching { GroupRepository.me().displayName }.getOrDefault("")
                val ref = col().document()
                val expires = Timestamp(java.util.Date(System.currentTimeMillis() + 24 * 3600 * 1000L))
                val batch = db.batch()
                val data = mutableMapOf<String, Any>("userId" to me, "name" to name.take(60), "kind" to kind, "text" to text.take(300),
                    "color" to color, "createdAt" to FieldValue.serverTimestamp(), "expiresAt" to expires)
                if (music != null) data["music"] = music.toMap()
                batch.set(ref, data)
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
        // Au plus une fois par jour (avant : à chaque affichage de la barre, jusqu'à 50 lectures)
        if (com.socialfeed.app.services.DiskCache.getText("stories_cleanup_$me", 86_400_000L) != null) return
        com.socialfeed.app.services.DiskCache.putText("stories_cleanup_$me", "ok")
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
        // Pastille musique (titre · artiste, crédit) ; la toucher ouvre le morceau ou sa licence
        val musicTag = TextView(activity).apply {
            textSize = 14f; setTextColor(0xFFFFFFFF.toInt()); maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(d(14), d(8), d(14), d(8))
            background = GradientDrawable().apply { cornerRadius = d(18).toFloat(); setColor(0x66000000) }
            visibility = View.GONE
        }
        val muteBtn = TextView(activity).apply {
            textSize = 20f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER; visibility = View.GONE
        }
        var muted = DataSaver.isOn(activity)   // économie de données : pas de son sans le demander
        root.addView(photo, FrameLayout.LayoutParams(-1, -1))
        root.addView(text, FrameLayout.LayoutParams(-1, -1))
        root.addView(caption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = d(90) })
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(bars, LinearLayout.LayoutParams(-1, d(14)))
            addView(header)
        }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(close, FrameLayout.LayoutParams(d(52), d(52), Gravity.TOP or Gravity.END).apply { topMargin = d(22) })
        root.addView(muteBtn, FrameLayout.LayoutParams(d(52), d(52), Gravity.TOP or Gravity.END).apply { topMargin = d(22); marginEnd = d(52) })
        root.addView(musicTag, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = d(78); marginStart = d(14); marginEnd = d(14) })
        // Autocollant musique posé par l'auteur (position et style choisis)
        val stickerSlot = FrameLayout(activity)
        root.addView(stickerSlot, FrameLayout.LayoutParams(-1, -1))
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
        fun current() = people[person][index]
        val tick = object : Runnable {
            override fun run() {
                // Écran fermé ou appli quittée : on arrête (sinon plantage « not attached to window manager »)
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return
                if (!paused) {
                    val p = ((System.currentTimeMillis() - startedAt) * 1000 / current().durationMs).toInt()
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
            StoryMusic.Player.stop()
            val m = s.music
            stickerSlot.removeAllViews()
            musicTag.visibility = if (m != null && m.x < 0) View.VISIBLE else View.GONE
            muteBtn.visibility = if (m != null) View.VISIBLE else View.GONE
            if (m != null && m.x >= 0) {
                val st = StoryMusic.sticker(activity, m, big = true)
                st.contentDescription = "Musique : ${m.label}. ${m.credit}. Toucher pour l'ouvrir"
                st.setOnClickListener { paused = true; StoryMusic.Player.pause(); StoryMusic.openLink(activity, m) }
                stickerSlot.addView(st, FrameLayout.LayoutParams(-2, -2))
                android.util.Log.i("StoryMusic", "autocollant : ${m.x},${m.y} style ${m.style}")
                st.post {
                    st.translationX = (m.x / 1000f * stickerSlot.width - st.width / 2f).coerceIn(0f, (stickerSlot.width - st.width).toFloat().coerceAtLeast(0f))
                    st.translationY = (m.y / 1000f * stickerSlot.height - st.height / 2f).coerceIn(0f, (stickerSlot.height - st.height).toFloat().coerceAtLeast(0f))
                }
            }
            if (m != null) {
                musicTag.text = "🎵  ${m.label}\n${m.credit}"
                musicTag.contentDescription = "Musique : ${m.label}. ${m.credit}. Toucher pour l'ouvrir"
                musicTag.setOnClickListener { paused = true; StoryMusic.Player.pause(); StoryMusic.openLink(activity, m) }
                fun startSound() {
                    activity.lifecycleScope.launch {
                        val url = StoryMusic.playableUrl(activity, m)
                        if (dialog.isShowing && people[person].getOrNull(index)?.id == s.id && !muted)
                            StoryMusic.Player.play(url, s.id, m.startMs, m.volume)
                    }
                }
                fun styleMute() {
                    muteBtn.text = if (muted) "🔇" else "🔊"
                    muteBtn.contentDescription = if (muted) "Activer le son" else "Couper le son"
                }
                styleMute()
                muteBtn.setOnClickListener {
                    muted = !muted; styleMute()
                    if (muted) StoryMusic.Player.stop() else startSound()
                }
                startSound()
            }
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
                    val bytes = previews.get(s.id) ?: com.socialfeed.app.services.DiskCache.get("story_${s.id}") ?: runCatching {
                        val data = col().document(s.id).collection("media").document("photo").get().await().getString("data").orEmpty()
                        android.util.Base64.decode(data.substringAfter("base64,"), android.util.Base64.DEFAULT)
                    }.getOrNull()?.takeIf { it.isNotEmpty() }?.also {
                        previews.put(s.id, it)
                        com.socialfeed.app.services.DiskCache.put("story_${s.id}", it)   // revue : plus de téléchargement
                    }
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
                MotionEvent.ACTION_DOWN -> { downAt = System.currentTimeMillis(); paused = true; StoryMusic.Player.pause() }
                MotionEvent.ACTION_UP -> {
                    paused = false
                    StoryMusic.Player.resume()
                    if (System.currentTimeMillis() - downAt < 300) {
                        if (e.x < v.width / 3f) prev() else tick.next()
                    } else startedAt = System.currentTimeMillis() - (progress?.progress ?: 0) * current().durationMs / 1000
                }
            }
            true
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            handler.removeCallbacks(tick)
            StoryMusic.Player.stop()
            if (!activity.isDestroyed) bindBar(activity, bar, pickPhoto)
        }
        // L'appli passe en arrière-plan ou l'écran est détruit : pause / fermeture propre
        activity.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onPause(owner: androidx.lifecycle.LifecycleOwner) { paused = true; StoryMusic.Player.pause() }
            override fun onResume(owner: androidx.lifecycle.LifecycleOwner) {
                if (paused && dialog.isShowing) {
                    paused = false; StoryMusic.Player.resume()
                    startedAt = System.currentTimeMillis() - (progress?.progress ?: 0) * current().durationMs / 1000
                }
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
