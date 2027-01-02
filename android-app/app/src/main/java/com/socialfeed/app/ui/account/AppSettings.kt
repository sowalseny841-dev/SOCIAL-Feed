package com.socialfeed.app.ui.account

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Apparence, aide, invitation et recherche de mise à jour (écran Réglages). */
object AppSettings {
    private const val REPO = "sowalseny841-dev/SocialFeed-telechargements"
    const val LATEST = "https://github.com/$REPO/releases/latest"

    private val THEMES = arrayOf("Comme le téléphone", "Clair", "Sombre")
    private val MODES = intArrayOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    fun themeIndex(ctx: Context) = prefs(ctx).getInt("theme", 0).coerceIn(0, 2)
    fun themeLabel(ctx: Context) = THEMES[themeIndex(ctx)]

    /** Au démarrage de l'appli. */
    fun applyTheme(ctx: Context) = AppCompatDelegate.setDefaultNightMode(MODES[themeIndex(ctx)])

    fun chooseTheme(activity: Activity, onChanged: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Apparence")
            .setSingleChoiceItems(THEMES, themeIndex(activity)) { d, i ->
                prefs(activity).edit().putInt("theme", i).apply()
                d.dismiss()
                onChanged()
                AppCompatDelegate.setDefaultNightMode(MODES[i])
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    fun help(activity: Activity) {
        val faq = listOf(
            "Publier" to "Touchez « Quoi de neuf ? » en haut de l'accueil. Vous pouvez ajouter une photo, un sondage ou un événement.",
            "Économiser les données" to "Réglages → Économie de données : les photos ne se chargent que lorsque vous les touchez. Les messages écrits sans réseau partent dès son retour.",
            "Bloquer ou signaler" to "Touchez ⋮ sur une publication, ou faites un appui long sur un message. Débloquer : Réglages → Confidentialité.",
            "Groupes et appels" to "Onglet Discussions : créez un groupe, rejoignez-le avec un code, ou appelez un membre depuis son profil.",
            "Tournois" to "Coupe en haut de l'accueil : inscrivez votre équipe, suivez les matchs en direct et partagez le lien du suivi.",
            "Photo de profil et bio" to "Ouvrez votre profil et touchez la photo, ou « Ajouter une bio »."
        )
        val text = faq.joinToString("\n\n") { (q, a) -> "• $q\n$a" }
        AlertDialog.Builder(activity)
            .setTitle("Aide")
            .setMessage(text)
            .setPositiveButton("Fermer", null)
            .show()
    }

    fun invite(activity: Activity) {
        activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Rejoins-moi sur SocialFeed : fil d'actualité, groupes, appels et tournois, même avec peu de réseau.\n$LATEST")
        }, "Inviter des amis"))
    }

    /** « 1.36.0 » > « 1.35.2 » ? */
    fun isNewer(latest: String, current: String): Boolean {
        val a = latest.trimStart('v').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.trimStart('v').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Dernière version publiée : (numéro, lien de l'APK) ; quelques Ko seulement. */
    suspend fun latest(): Pair<String, String>? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name").trimStart('v')
            val assets = j.optJSONArray("assets")
            var apk = LATEST
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) apk = a.getString("browser_download_url")
            }
            tag to apk
        }.getOrNull()
    }

    fun open(activity: Activity, url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
}
