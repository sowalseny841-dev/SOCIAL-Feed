package com.socialfeed.app.ui.feed

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Musique des stories, gratuite et légale :
 *  - Deezer : catalogue mondial (> 100 millions de titres), extraits de 30 s, lien « Écouter sur Deezer » ;
 *  - Openverse : sons et musiques libres (Jamendo, Freesound, Wikimedia…), avec auteur et licence affichés.
 * Rien n'est copié dans la base : seulement le titre, l'artiste et les liens (≈ 300 octets).
 */
object StoryMusic {
    private const val TAG = "StoryMusic"

    data class Track(
        val source: String, val id: String, val title: String, val artist: String,
        val url: String, val link: String, val cover: String, val license: String,
        /** Début du passage joué (ms dans l'extrait de 30 s) et volume (0 à 100). */
        val startMs: Int = 0, val volume: Int = 100,
        /** Autocollant sur la story : centre en millièmes de la largeur / hauteur (-1 = ancienne pastille), style 0 à 2. */
        val x: Int = -1, val y: Int = -1, val style: Int = 0
    ) {
        fun toMap() = mapOf("source" to source, "id" to id, "title" to title.take(120), "artist" to artist.take(120),
            "url" to url.take(500), "link" to link.take(500), "cover" to cover.take(500), "license" to license.take(60),
            "start" to startMs.coerceIn(0, MAX_START_MS), "volume" to volume.coerceIn(0, 100))
            .let { if (x in 0..1000 && y in 0..1000) it + mapOf("x" to x, "y" to y, "style" to style.coerceIn(0, 2)) else it }
        /** Ligne affichée sur la story. */
        val label get() = "$title · $artist"
        val credit get() = when (source) {
            "deezer" -> "Extrait 30 s · Deezer"
            "selection" -> "Sélection SocialFeed · $license"
            else -> "Son libre · $license"
        }

        companion object {
            fun from(m: Any?): Track? {
                val map = m as? Map<*, *> ?: return null
                fun s(k: String) = map[k] as? String ?: ""
                if (s("source") !in listOf("deezer", "openverse", "selection") || s("title").isBlank()) return null
                return Track(s("source"), s("id"), s("title"), s("artist"), s("url"), s("link"), s("cover"), s("license"),
                    ((map["start"] as? Number)?.toInt() ?: 0).coerceIn(0, MAX_START_MS),
                    ((map["volume"] as? Number)?.toInt() ?: 100).coerceIn(0, 100),
                    ((map["x"] as? Number)?.toInt() ?: -1).coerceIn(-1, 1000),
                    ((map["y"] as? Number)?.toInt() ?: -1).coerceIn(-1, 1000),
                    ((map["style"] as? Number)?.toInt() ?: 0).coerceIn(0, 2))
            }
        }
    }

    // ── Sélection SocialFeed : 40 sons aux licences vérifiées, catalogue dans l'appli ──
    data class LibTrack(val track: Track, val category: String, val file: String, val bytes: Int, val peaks: List<Int>)

    val CATEGORIES = listOf("" to "Tout", "afro" to "🥁 Afro", "fete" to "🎉 Fête", "calme" to "🌙 Calme",
        "epique" to "🎬 Épique", "ambiance" to "🌧️ Ambiance")
    private var lib: List<LibTrack>? = null
    private var bases: List<String> = emptyList()

    fun library(ctx: Context): List<LibTrack> {
        lib?.let { return it }
        val j = JSONObject(ctx.assets.open("musique/catalogue.json").bufferedReader().use { it.readText() })
        bases = (0 until j.getJSONArray("base").length()).map { j.getJSONArray("base").getString(it) }
        val arr = j.getJSONArray("tracks")
        return (0 until arr.length()).map { i ->
            val t = arr.getJSONObject(i)
            val pk = t.getJSONArray("peaks")
            LibTrack(Track("selection", t.getString("id"), t.getString("title"), t.getString("artist"),
                bases.first() + t.getString("file"), t.getString("page"), "", t.getString("license")),
                t.getString("category"), t.getString("file"), t.optInt("bytes"), (0 until pk.length()).map { pk.getInt(it) })
        }.also { lib = it }
    }

    fun selection(ctx: Context, q: String, category: String): List<Track> {
        val words = q.lowercase().split(' ').filter { it.isNotBlank() }
        return library(ctx).filter { (category.isEmpty() || it.category == category) &&
            words.all { w -> "${it.track.title} ${it.track.artist}".lowercase().contains(w) } }.map { it.track }
    }

    /**
     * Fichier de l'extrait sur le téléphone : téléchargé une seule fois (≈ 210 Ko),
     * puis réécouté sans données. Plusieurs adresses de secours.
     */
    suspend fun localFile(ctx: Context, t: Track): String? = withContext(Dispatchers.IO) {
        val item = library(ctx).firstOrNull { it.track.id == t.id } ?: return@withContext null
        val dir = java.io.File(ctx.cacheDir, "musique").apply { mkdirs() }
        val f = java.io.File(dir, item.file)
        if (f.length() > 0) return@withContext f.absolutePath
        for (b in bases) {
            val ok = runCatching {
                val c = URL(b + item.file).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                c.setRequestProperty("User-Agent", "SocialFeed-Android")
                try {
                    if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                    val tmp = java.io.File(dir, item.file + ".part")
                    c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                    tmp.renameTo(f)
                } finally { c.disconnect() }
            }.onFailure { android.util.Log.w(TAG, "extrait ${item.file} via $b : $it") }.getOrDefault(false)
            if (ok && f.length() > 0) return@withContext f.absolutePath
        }
        null
    }

    /** Crédits de la sélection : titre, auteur, licence, lien vers la page de la licence. */
    fun credits(activity: AppCompatActivity) {
        val ctx: Context = activity
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(d(20), d(4), d(20), d(8)) }
        list.addView(TextView(ctx).apply {
            text = "Ces sons sont libres de droits ou sous licence Creative Commons. Merci à leurs auteurs. Touchez un titre pour voir sa licence."
            textSize = 13f; setTextColor(ctx.getColor(R.color.text_secondary)); setPadding(0, 0, 0, d(8))
        })
        library(ctx).forEach { l ->
            list.addView(TextView(ctx).apply {
                text = "${l.track.title} — ${l.track.artist}\n${l.track.license} · Wikimedia Commons"
                textSize = 14f; setTextColor(ctx.getColor(R.color.text_primary)); minHeight = d(48)
                gravity = Gravity.CENTER_VERTICAL; setPadding(0, d(6), 0, d(6))
                background = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a -> a.getDrawable(0).also { a.recycle() } }
                setOnClickListener { openLink(ctx, l.track) }
            })
        }
        AlertDialog.Builder(ctx).setTitle("Crédits musicaux")
            .setView(ScrollView(ctx).apply { addView(list) })
            .setPositiveButton("Fermer", null).show()
    }

    /** Licences libres acceptées pour « Plus de sons » (ni NC, ni ND). */
    private fun allowedLicense(l: String): Boolean {
        val u = l.uppercase()
        if ("NC" in u || "ND" in u) return false
        return u.startsWith("CC0") || u.startsWith("PDM") || u.contains("PUBLIC DOMAIN") || u.startsWith("CC BY")
    }

    private suspend fun getJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "SocialFeed-Android")
        c.setRequestProperty("Accept", "application/json")
        try { JSONObject(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() }
    }

    private fun enc(q: String) = URLEncoder.encode(q, "UTF-8")

    /** Deezer : recherche, ou titres du moment si la recherche est vide. */
    suspend fun deezer(q: String): List<Track> {
        val j = getJson(if (q.isBlank()) "https://api.deezer.com/chart/0/tracks?limit=25"
                        else "https://api.deezer.com/search?q=${enc(q)}&limit=25")
        val arr = j.optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val t = arr.getJSONObject(i)
            val preview = t.optString("preview")
            if (preview.isBlank()) return@mapNotNull null
            Track("deezer", t.optLong("id").toString(), t.optString("title"),
                t.optJSONObject("artist")?.optString("name").orEmpty(), preview, t.optString("link"),
                t.optJSONObject("album")?.optString("cover_small").orEmpty(), "")
        }
    }

    /** Sons et musiques libres : Openverse, puis Wikimedia Commons si Openverse ne répond pas. */
    suspend fun free(q: String): List<Track> {
        val a = runCatching { openverse(q) }.onFailure { android.util.Log.w(TAG, "Openverse : $it") }.getOrNull()
        if (!a.isNullOrEmpty()) return a.filter { allowedLicense(it.license) }
        return runCatching { commons(q) }.onFailure { android.util.Log.w(TAG, "Commons : $it") }.getOrThrow()
            .filter { allowedLicense(it.license) }
    }

    /** Wikimedia Commons : enregistrements audio libres (ogg, mp3, wav). */
    private suspend fun commons(q: String): List<Track> {
        val query = "filetype:audio " + q.ifBlank { "music africa" }
        val j = getJson("https://commons.wikimedia.org/w/api.php?action=query&format=json&formatversion=2" +
            "&generator=search&gsrnamespace=6&gsrlimit=25&gsrsearch=${enc(query)}" +
            "&prop=imageinfo&iiprop=url%7Cmime%7Cextmetadata&iiextmetadatafilter=Artist%7CLicenseShortName%7CObjectName")
        val pages = j.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        fun strip(h: String) = android.text.Html.fromHtml(h, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        return (0 until pages.length()).mapNotNull { i ->
            val p = pages.getJSONObject(i)
            val info = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
            val url = info.optString("url")
            if (!url.startsWith("https://") || !info.optString("mime").startsWith("audio")) return@mapNotNull null
            val meta = info.optJSONObject("extmetadata")
            fun m(k: String) = meta?.optJSONObject(k)?.optString("value").orEmpty()
            val title = strip(m("ObjectName")).ifBlank { p.optString("title").removePrefix("File:").substringBeforeLast('.') }
            Track("openverse", p.optLong("pageid").toString(), title.take(120), strip(m("Artist")).ifBlank { "Wikimedia Commons" }.take(120),
                url, info.optString("descriptionurl"), "", m("LicenseShortName").ifBlank { "Licence libre" }.take(60))
        }
    }

    /** Openverse : sons et musiques sous licence libre. */
    private suspend fun openverse(q: String): List<Track> {
        val query = q.ifBlank { "africa music" }
        val j = getJson("https://api.openverse.org/v1/audio/?q=${enc(query)}&page_size=25&mature=false&license=cc0,pdm,by,by-sa")
        val arr = j.optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val t = arr.getJSONObject(i)
            val url = t.optString("url")
            if (!url.startsWith("https://")) return@mapNotNull null
            val lic = (t.optString("license").uppercase().let { if (it == "CC0" || it == "PDM") it else "CC $it" } +
                " " + t.optString("license_version")).trim()
            Track("openverse", t.optString("id"), t.optString("title").ifBlank { "Son sans titre" },
                t.optString("creator").ifBlank { t.optString("source") }, url,
                t.optString("foreign_landing_url"), t.optString("thumbnail").takeIf { it.startsWith("https://") }.orEmpty(), lic)
        }
    }

    /** Les extraits Deezer expirent : on redemande l'adresse au moment d'écouter. */
    suspend fun playableUrl(ctx: Context, t: Track): String =
        if (t.source == "selection") localFile(ctx, t) ?: t.url
        else if (t.source != "deezer") t.url
        else runCatching { getJson("https://api.deezer.com/track/${t.id}").optString("preview") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: t.url

    // ── Lecteur (un seul son à la fois) ─────────────────────────────────────────
    // ── Autocollant musique ─────────────────────────────────────────────────────
    val STYLE_NAMES = listOf("carte blanche", "verre sombre", "couleur")

    /** L'autocollant : note animée, titre et artiste, en 3 styles (toucher pour changer dans l'éditeur). */
    fun sticker(ctx: Context, t: Track, big: Boolean): LinearLayout {
        val d = { v: Int -> (v * ctx.resources.displayMetrics.density * (if (big) 1f else 0.8f)).toInt() }
        val (bg, fg, sub) = when (t.style) {
            1 -> Triple(0xB3000000.toInt(), 0xFFFFFFFF.toInt(), 0xCCFFFFFF.toInt())
            2 -> Triple(0xFFFF6F3C.toInt(), 0xFFFFFFFF.toInt(), 0xE6FFFFFF.toInt())
            else -> Triple(0xFFFFFFFF.toInt(), 0xFF16201B.toInt(), 0xFF5D6B64.toInt())
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(d(10), d(8), d(16), d(8))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = d(16).toFloat(); setColor(bg) }
            elevation = d(6).toFloat()
            val note = TextView(ctx).apply {
                text = "🎵"; textSize = if (big) 22f else 18f; gravity = android.view.Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = d(10).toFloat()
                    setColor(if (t.style == 0) 0xFFFFE3D6.toInt() else 0x33FFFFFF) }
            }
            addView(note, LinearLayout.LayoutParams(d(40), d(40)).apply { marginEnd = d(10) })
            // Petite animation : la note bat au rythme
            android.animation.ObjectAnimator.ofPropertyValuesHolder(note,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f)).apply {
                duration = 450; repeatCount = 7 // quelques battements seulement (batterie, accessibilité)
                repeatMode = android.animation.ValueAnimator.REVERSE; start()
            }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply { text = t.title; textSize = if (big) 15f else 13f; setTextColor(fg)
                    setTypeface(typeface, android.graphics.Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = d(190) })
                addView(TextView(ctx).apply { text = t.artist; textSize = if (big) 13f else 11f; setTextColor(sub)
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = d(190) })
            })
            contentDescription = "Autocollant musique : ${t.label}"
        }
    }

    /**
     * Pose l'autocollant de [holder] sur [area] (aperçu de l'éditeur) : on le fait glisser,
     * un toucher change son style. La position est gardée en millièmes.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun placeSticker(area: android.widget.FrameLayout, holder: Array<Track?>) {
        area.findViewWithTag<View>("sticker")?.let { area.removeView(it) }
        val t0 = holder[0] ?: return
        val t = if (t0.x < 0) t0.copy(x = 500, y = 750).also { holder[0] = it } else t0
        val v = sticker(area.context, t, big = false).apply { tag = "sticker" }
        area.addView(v, android.widget.FrameLayout.LayoutParams(-2, -2))
        fun put() {
            val cur = holder[0] ?: return
            v.translationX = (cur.x / 1000f * area.width - v.width / 2f).coerceIn(0f, (area.width - v.width).toFloat().coerceAtLeast(0f))
            v.translationY = (cur.y / 1000f * area.height - v.height / 2f).coerceIn(0f, (area.height - v.height).toFloat().coerceAtLeast(0f))
        }
        v.post { put() }
        val slop = android.view.ViewConfiguration.get(area.context).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startTx = 0f; var startTy = 0f; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startTx = v.translationX; startTy = v.translationY; moved = false
                    area.parent?.requestDisallowInterceptTouchEvent(true)
                    v.animate().scaleX(1.06f).scaleY(1.06f).setDuration(120).start()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && Math.hypot(dx.toDouble(), dy.toDouble()) > slop) moved = true
                    if (moved) {
                        v.translationX = (startTx + dx).coerceIn(0f, (area.width - v.width).toFloat().coerceAtLeast(0f))
                        v.translationY = (startTy + dy).coerceIn(0f, (area.height - v.height).toFloat().coerceAtLeast(0f))
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    val cur = holder[0]
                    if (cur != null && area.width > 0 && area.height > 0) {
                        if (moved) holder[0] = cur.copy(
                            x = (((v.translationX + v.width / 2f) / area.width) * 1000).toInt().coerceIn(0, 1000),
                            y = (((v.translationY + v.height / 2f) / area.height) * 1000).toInt().coerceIn(0, 1000))
                        else if (e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                            holder[0] = cur.copy(style = (cur.style + 1) % 3)
                            placeSticker(area, holder)
                            com.socialfeed.app.groups.GroupUi.toast(area.context, "Style : " + STYLE_NAMES[holder[0]!!.style])
                        }
                    }
                }
            }
            true
        }
    }

    /** Une story dure 15 s : le passage commence au plus à 15 s dans l'extrait de 30 s. */
    const val MAX_START_MS = 15000

    /**
     * Réglage de la musique : choisir le passage (début, sur 15 s) et le volume,
     * avec écoute du passage. [onDone] reçoit la musique réglée, ou null si on la retire.
     */
    fun adjust(activity: AppCompatActivity, track: Track, onDone: (Track?) -> Unit) {
        val d = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        var start = track.startMs; var vol = track.volume
        var url: String? = null
        fun fmt(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        fun listen() {
            val u = url ?: return
            Player.play(u, "réglage", start, vol)
        }
        val startLabel = TextView(activity).apply { textSize = 14f; setTextColor(activity.getColor(R.color.text_primary)) }
        val volLabel = TextView(activity).apply { textSize = 14f; setTextColor(activity.getColor(R.color.text_primary)); setPadding(0, d(18), 0, 0) }
        fun labels() {
            startLabel.text = "▶  Passage : de ${fmt(start)} à ${fmt(start + 15000)}"
            volLabel.text = "🔊  Volume : $vol %"
        }
        labels()
        val startBar = android.widget.SeekBar(activity).apply {
            max = MAX_START_MS / 500; progress = start / 500
            contentDescription = "Début du passage"
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, v: Int, user: Boolean) { start = v * 500; labels() }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar) { listen() }
            })
        }
        val volBar = android.widget.SeekBar(activity).apply {
            max = 100; progress = vol
            contentDescription = "Volume de la musique"
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: android.widget.SeekBar, v: Int, user: Boolean) { vol = v; labels(); Player.setVolume(v) }
                override fun onStartTrackingTouch(b: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(b: android.widget.SeekBar) {}
            })
        }
        val box = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(d(22), d(8), d(22), 0)
            addView(TextView(activity).apply { text = "🎵  ${track.label}"; textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(activity.getColor(R.color.text_primary)); setPadding(0, 0, 0, d(14)) })
            addView(startLabel); addView(startBar); addView(volLabel); addView(volBar)
            addView(TextView(activity).apply { text = "Faites glisser : le passage choisi se joue tout de suite."; textSize = 12f
                setTextColor(activity.getColor(R.color.text_secondary)); setPadding(0, d(12), 0, 0) })
        }
        androidx.appcompat.app.AlertDialog.Builder(activity)
            .setTitle("Régler la musique")
            .setView(box)
            .setPositiveButton("OK") { _, _ -> onDone(track.copy(startMs = start, volume = vol)) }
            .setNeutralButton("Retirer") { _, _ -> onDone(null) }
            .setNegativeButton("Annuler") { _, _ -> onDone(track) }
            .setOnDismissListener { Player.stop() }
            .show()
        activity.lifecycleScope.launch { url = playableUrl(activity, track); listen() }
    }

    object Player {
        private var mp: MediaPlayer? = null
        private var token = 0
        var playingId: String? = null; private set

        fun setVolume(v: Int) { runCatching { mp?.setVolume(v / 100f, v / 100f) } }
        fun play(url: String, id: String, startMs: Int = 0, volume: Int = 100,
                 onStart: (() -> Unit)? = null, onError: (() -> Unit)? = null) {
            stop()
            val my = ++token
            playingId = id
            mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setOnPreparedListener { if (my == token) {
                    it.setVolume(volume / 100f, volume / 100f)
                    if (startMs > 0) runCatching { it.seekTo(startMs) }
                    it.start(); android.util.Log.i(TAG, "lecture : $id"); onStart?.invoke() } }
                setOnErrorListener { _, w, e -> android.util.Log.w(TAG, "erreur de lecture $w/$e"); if (my == token) { stop(); onError?.invoke() }; true }
                setOnCompletionListener { if (my == token) playingId = null }
                runCatching { setDataSource(url); prepareAsync() }.onFailure { stop(); onError?.invoke() }
            }
        }
        fun pause() { runCatching { mp?.takeIf { it.isPlaying }?.pause() } }
        fun resume() { runCatching { mp?.start() } }
        fun stop() {
            token++
            playingId = null
            mp?.let { runCatching { it.stop() }; it.release() }
            mp = null
        }
    }

    // ── Choisir une musique ─────────────────────────────────────────────────────
    fun pick(activity: AppCompatActivity, onPicked: (Track) -> Unit) {
        val ctx: Context = activity
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        var source = "deezer"
        var category = ""
        var job: Job? = null
        val search = EditText(ctx).apply {
            hint = "Titre, artiste, son…"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine()
        }
        val status = TextView(ctx).apply { textSize = 13f; setTextColor(ctx.getColor(R.color.text_secondary)); setPadding(0, d(6), 0, d(6)) }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun tab(label: String) = TextView(ctx).apply {
            text = label; textSize = 14f; gravity = Gravity.CENTER; minHeight = d(40)
            setTypeface(typeface, Typeface.BOLD); setPadding(d(14), 0, d(14), 0)
        }
        val tabSel = tab("⭐ Sélection")
        val tabFree = tab("🔊 Plus de sons")
        val tabDeezer = tab("🎵 Deezer")
        val catRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, d(6), 0, 0) }
        val catScroll = android.widget.HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(catRow) }
        val creditsBtn = TextView(ctx).apply {
            text = "ⓘ Crédits"; textSize = 13f; minHeight = d(40); gravity = Gravity.CENTER_VERTICAL
            setTextColor(ctx.getColor(R.color.primary_text)); setPadding(d(8), 0, 0, 0)
            contentDescription = "Crédits musicaux"
            setOnClickListener { credits(activity) }
        }
        fun styleTabs() {
            catScroll.visibility = if (source == "selection") View.VISIBLE else View.GONE
            listOf(tabSel to "selection", tabFree to "openverse", tabDeezer to "deezer").forEach { (v, src) ->
                val on = src == source
                v.background = GradientDrawable().apply { cornerRadius = d(20).toFloat(); setColor(ctx.getColor(if (on) R.color.primary_fill else R.color.chip)) }
                v.setTextColor(if (on) 0xFFFFFFFF.toInt() else ctx.getColor(R.color.text_primary))
                v.isSelected = on
            }
        }
        lateinit var dialog: AlertDialog
        fun row(t: Track): View {
            val r = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = d(60); setPadding(0, d(4), 0, d(4))
                background = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a -> a.getDrawable(0).also { a.recycle() } }
                isClickable = true
                contentDescription = "Choisir ${t.title}, ${t.artist}"
                setOnClickListener { Player.stop(); dialog.dismiss(); onPicked(t) }
            }
            val cover = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(ctx.getColor(R.color.chip)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            r.addView(cover, LinearLayout.LayoutParams(d(48), d(48)))
            if (t.cover.isNotBlank() && !DataSaver.isOn(ctx)) Glide.with(activity).load(t.cover).into(cover)
            else if (t.source == "selection") { cover.setImageResource(R.drawable.ic_l_volume); cover.setColorFilter(ctx.getColor(R.color.primary_text)); cover.scaleType = ImageView.ScaleType.CENTER }
            else cover.setImageResource(R.drawable.ic_l_volume)
            r.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; setPadding(d(12), 0, d(8), 0)
                addView(TextView(ctx).apply { text = t.title; textSize = 15f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(ctx.getColor(R.color.text_primary)) })
                addView(TextView(ctx).apply { text = "${t.artist} · ${t.credit}"; textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(ctx.getColor(R.color.text_secondary)) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val playBtn = TextView(ctx).apply {
                text = "▶"; textSize = 18f; gravity = Gravity.CENTER
                setTextColor(ctx.getColor(R.color.primary_text))
                contentDescription = "Écouter ${t.title}"
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ctx.getColor(R.color.chip)) }
            }
            playBtn.setOnClickListener {
                if (Player.playingId == t.source + t.id) { Player.stop(); playBtn.text = "▶"; return@setOnClickListener }
                playBtn.text = "…"
                activity.lifecycleScope.launch {
                    val url = playableUrl(ctx, t)
                    Player.play(url, t.source + t.id,
                        onStart = { playBtn.text = "■"; playBtn.contentDescription = "Arrêter" },
                        onError = { playBtn.text = "▶"; GroupUi.toast(activity, "Lecture impossible") })
                }
            }
            r.addView(playBtn, LinearLayout.LayoutParams(d(44), d(44)))
            return r
        }
        fun run() {
            job?.cancel()
            list.removeAllViews()
            status.text = "Recherche…"
            val q = search.text.toString().trim()
            job = activity.lifecycleScope.launch {
                val res = runCatching { when (source) { "selection" -> selection(ctx, q, category); "deezer" -> deezer(q); else -> free(q) } }
                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) android.util.Log.w(TAG, "recherche $source : $it") }
                val tracks = res.getOrNull()
                when {
                    tracks == null -> status.text = "Pas de réseau ou service indisponible. Réessayez."
                    tracks.isEmpty() -> status.text = "Aucun résultat pour « $q »."
                    else -> {
                        status.text = when {
                            source == "selection" -> "${tracks.size} sons libres de droits · licences vérifiées"
                            q.isBlank() -> if (source == "deezer") "Titres du moment" else "Suggestions"
                            else -> "${tracks.size} résultats"
                        }
                        tracks.forEach { list.addView(row(it)) }
                    }
                }
            }
        }
        tabSel.setOnClickListener { source = "selection"; styleTabs(); run() }
        tabDeezer.setOnClickListener { source = "deezer"; styleTabs(); run() }
        val catViews = CATEGORIES.map { (id, label) ->
            TextView(ctx).apply {
                text = label; textSize = 13f; gravity = Gravity.CENTER; minHeight = d(36); setPadding(d(12), 0, d(12), 0)
                setOnClickListener { category = id; catRow.children().forEach { v -> styleCat(v as TextView, v.tag == category, ctx, d) }; run() }
                tag = id
            }.also { catRow.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = d(6) }) }
        }
        catViews.forEach { styleCat(it, it.tag == category, ctx, d) }
        tabFree.setOnClickListener { source = "openverse"; styleTabs(); run() }
        search.setOnEditorActionListener { _, a, e ->
            if (a == EditorInfo.IME_ACTION_SEARCH || e?.keyCode == KeyEvent.KEYCODE_ENTER) { run(); true } else false
        }
        styleTabs()
        val tabs = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, d(8), 0, 0)
            addView(tabDeezer); addView(View(ctx), LinearLayout.LayoutParams(d(6), 1)); addView(tabSel)
            addView(View(ctx), LinearLayout.LayoutParams(d(6), 1)); addView(tabFree)
        }
        val tabsScroll = android.widget.HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(tabs) }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(d(20), d(4), d(20), 0)
            addView(search); addView(tabsScroll); addView(catScroll)
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, -2, 1f)); addView(creditsBtn)
            })
            addView(ScrollView(ctx).apply { addView(list) }, LinearLayout.LayoutParams(-1, d(340)))
        }
        dialog = AlertDialog.Builder(ctx)
            .setTitle("Ajouter une musique")
            .setView(box)
            .setNegativeButton("Annuler", null)
            .setOnDismissListener { Player.stop(); job?.cancel() }
            .create()
        dialog.show()
        run()
    }

    private fun LinearLayout.children() = (0 until childCount).map { getChildAt(it) }

    private fun styleCat(v: TextView, on: Boolean, ctx: Context, d: (Int) -> Int) {
        v.background = GradientDrawable().apply {
            cornerRadius = d(18).toFloat()
            if (on) setColor(ctx.getColor(R.color.primary_text)) else { setColor(0); setStroke(d(1), ctx.getColor(R.color.line)) }
        }
        v.setTextColor(if (on) 0xFFFFFFFF.toInt() else ctx.getColor(R.color.text_primary))
        v.isSelected = on
    }

    /** Ouvrir le morceau en entier (Deezer) ou la page de la licence (son libre). */
    fun openLink(ctx: Context, t: Track) {
        // Liens web uniquement : un lien « intent: » ou autre pourrait ouvrir un écran d'une autre appli
        val uri = runCatching { Uri.parse(t.link.trim()) }.getOrNull() ?: return
        if (uri.scheme?.lowercase() !in setOf("https", "http") || uri.host.isNullOrBlank()) return
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
    }
}
