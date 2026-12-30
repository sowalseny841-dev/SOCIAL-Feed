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
        val url: String, val link: String, val cover: String, val license: String
    ) {
        fun toMap() = mapOf("source" to source, "id" to id, "title" to title.take(120), "artist" to artist.take(120),
            "url" to url.take(500), "link" to link.take(500), "cover" to cover.take(500), "license" to license.take(60))
        /** Ligne affichée sur la story. */
        val label get() = "$title · $artist"
        val credit get() = if (source == "deezer") "Extrait 30 s · Deezer" else "Son libre · $license"

        companion object {
            fun from(m: Any?): Track? {
                val map = m as? Map<*, *> ?: return null
                fun s(k: String) = map[k] as? String ?: ""
                if (s("source") !in listOf("deezer", "openverse") || s("title").isBlank()) return null
                return Track(s("source"), s("id"), s("title"), s("artist"), s("url"), s("link"), s("cover"), s("license"))
            }
        }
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
        if (!a.isNullOrEmpty()) return a
        return runCatching { commons(q) }.onFailure { android.util.Log.w(TAG, "Commons : $it") }.getOrThrow()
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
        val j = getJson("https://api.openverse.org/v1/audio/?q=${enc(query)}&page_size=25&mature=false")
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
    suspend fun playableUrl(t: Track): String =
        if (t.source != "deezer") t.url
        else runCatching { getJson("https://api.deezer.com/track/${t.id}").optString("preview") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: t.url

    // ── Lecteur (un seul son à la fois) ─────────────────────────────────────────
    object Player {
        private var mp: MediaPlayer? = null
        private var token = 0
        var playingId: String? = null; private set

        fun play(url: String, id: String, onStart: (() -> Unit)? = null, onError: (() -> Unit)? = null) {
            stop()
            val my = ++token
            playingId = id
            mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setOnPreparedListener { if (my == token) { it.start(); android.util.Log.i(TAG, "lecture : $id"); onStart?.invoke() } }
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
        val tabDeezer = tab("🎵 Musique (Deezer)")
        val tabFree = tab("🔊 Sons libres")
        fun styleTabs() {
            listOf(tabDeezer to "deezer", tabFree to "openverse").forEach { (v, src) ->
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
                    val url = playableUrl(t)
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
                val res = runCatching { if (source == "deezer") deezer(q) else free(q) }
                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) android.util.Log.w(TAG, "recherche $source : $it") }
                val tracks = res.getOrNull()
                when {
                    tracks == null -> status.text = "Pas de réseau ou service indisponible. Réessayez."
                    tracks.isEmpty() -> status.text = "Aucun résultat pour « $q »."
                    else -> {
                        status.text = if (q.isBlank()) (if (source == "deezer") "Titres du moment" else "Suggestions") else "${tracks.size} résultats"
                        tracks.forEach { list.addView(row(it)) }
                    }
                }
            }
        }
        tabDeezer.setOnClickListener { source = "deezer"; styleTabs(); run() }
        tabFree.setOnClickListener { source = "openverse"; styleTabs(); run() }
        search.setOnEditorActionListener { _, a, e ->
            if (a == EditorInfo.IME_ACTION_SEARCH || e?.keyCode == KeyEvent.KEYCODE_ENTER) { run(); true } else false
        }
        styleTabs()
        val tabs = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, d(8), 0, 0)
            addView(tabDeezer); addView(View(ctx), LinearLayout.LayoutParams(d(8), 1)); addView(tabFree)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(d(20), d(4), d(20), 0)
            addView(search); addView(tabs); addView(status)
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

    /** Ouvrir le morceau en entier (Deezer) ou la page de la licence (son libre). */
    fun openLink(ctx: Context, t: Track) {
        if (t.link.isBlank()) return
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.link))) }
    }
}
