package com.socialfeed.app.tournament

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** Affiche du tournoi (image 1080×1350) à partager sur WhatsApp, Facebook… pour la publicité. */
object Poster {
    private const val LINK = "https://github.com/sowalseny841-dev/SOCIAL-Feed/releases/latest"

    /** Page publique de suivi (Firebase Hosting) : s'ouvre sans compte ni appli */
    fun liveLink(tid: String) = "https://social-feed-60bab.web.app/t/$tid"

    fun shareLive(activity: Activity, t: Tournament) {
        val text = "⚽ ${t.name} : scores en direct, classements et buteurs\n${liveLink(t.id)}"
        activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
        }, "Partager le suivi en direct"))
    }

    fun share(activity: Activity, t: Tournament, teams: List<Team>, matches: List<Match>) {
        val file = File(activity.cacheDir, "affiche-tournoi.png")
        file.outputStream().use { draw(t, teams, matches).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
        val text = caption(t, teams)
        activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Partager l'affiche"))
    }

    private fun day(ts: com.google.firebase.Timestamp?) =
        ts?.let { SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRENCH).format(it.toDate()) } ?: "date à venir"

    fun caption(t: Tournament, teams: List<Team>): String = buildString {
        append("🏆 ${t.name}\n📍 ${t.place.ifBlank { "Conakry" }} · 📅 ${day(t.startAt)}\n")
        when {
            t.status == "termine" && t.championName.isNotEmpty() -> append("\n🥇 Champion : ${t.championName} !\n")
            t.regOpen -> append("\n⚽ Football 5×5 · Inscris ton équipe avant le ${day(t.regDeadline)} !\n")
            else -> append("\n🔴 Suis les matchs, les scores et le classement en direct.\n")
        }
        append("${teams.size} équipe${if (teams.size > 1) "s" else ""} inscrite${if (teams.size > 1) "s" else ""}.\n\n")
        append("Suivre en direct : ${liveLink(t.id)}\n")
        append("Télécharge SocialFeed : $LINK")
    }

    private fun draw(t: Tournament, teams: List<Team>, matches: List<Match>): Bitmap {
        val w = 1080; val h = 1350
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = Paint().apply { shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(11, 110, 79), Color.rgb(4, 52, 38), Shader.TileMode.CLAMP) }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)
        // Lignes de terrain
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 6f }
        c.drawCircle(w / 2f, h * 0.62f, 230f, line); c.drawLine(0f, h * 0.62f, w.toFloat(), h * 0.62f, line)
        fun txt(s: String, size: Float, y: Float, bold: Boolean = false, color: Int = Color.WHITE): Float {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; this.color = color; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT }
            val l = StaticLayout.Builder.obtain(s, 0, s.length, p, w - 140).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
            c.save(); c.translate(70f, y); l.draw(c); c.restore()
            return y + l.height
        }
        var y = txt("🏆", 150f, 70f)
        y = txt(t.name, 84f, y + 20f, bold = true)
        y = txt("Football 5×5 des quartiers", 44f, y + 16f, color = Color.rgb(249, 168, 37))
        y = txt("📍 ${t.place.ifBlank { "Conakry" }}\n📅 ${day(t.startAt)}", 46f, y + 50f)
        val status = when {
            t.status == "termine" && t.championName.isNotEmpty() -> "🥇 Champion : ${t.championName}"
            t.regOpen -> "Inscriptions ouvertes jusqu'au ${day(t.regDeadline)}"
            matches.any { it.live } -> "🔴 Matchs en direct"
            else -> "Scores et classement en direct"
        }
        // Bandeau
        val band = RectF(70f, y + 60f, w - 70f, y + 230f)
        c.drawRoundRect(band, 40f, 40f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(249, 168, 37) })
        txt(status, 46f, y + 100f, bold = true, color = Color.rgb(33, 33, 33))
        val infoEnd = txt("${teams.size} équipe${if (teams.size > 1) "s" else ""} · poules puis élimination directe", 38f, y + 280f)
        // Le bas de l'affiche ne chevauche jamais le texte au-dessus
        val bottom = maxOf(h - 270f, infoEnd + 50f)
        val next = txt("Inscris ton équipe et suis tout en direct sur", 40f, bottom)
        txt("SocialFeed", 76f, next + 6f, bold = true, color = Color.rgb(249, 168, 37))
        return bmp
    }
}
