package com.socialfeed.app.services

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * État du réseau, pour tout l'appli.
 * Les messages texte partent même hors connexion (Firestore les garde et les envoie au retour du réseau) ;
 * les photos, messages vocaux et publications demandent le réseau : on prévient tout de suite au lieu d'attendre.
 */
/**
 * Firebase Storage n'est disponible qu'avec le plan Blaze. Tant qu'il est à false :
 * photos et vocaux (≤ 30 s) sont compressés et rangés dans le message lui-même (Firestore),
 * vidéos, documents, photos de publication et de profil sont masqués.
 * Passer à true après activation de Storage (plan Blaze) et déploiement de storage.rules.
 */
object Features {
    const val STORAGE = false
}

/**
 * Rapport de plantage visible : la trace est gardée sur le téléphone, puis affichée
 * à l'ouverture suivante avec un bouton « Copier » (en attendant les rapports Crashlytics).
 */
object CrashReport {
    private const val PREFS = "sf_crash"

    private fun fromCoroutine(e: Throwable) =
        e.suppressed.any { it.javaClass.name.contains("DiagnosticCoroutineContextException") }

    private fun transient(e: Throwable): Boolean = generateSequence(e) { it.cause }.any { x ->
        (x is com.google.firebase.firestore.FirebaseFirestoreException && x.code in setOf(
            com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE,
            com.google.firebase.firestore.FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
            com.google.firebase.firestore.FirebaseFirestoreException.Code.ABORTED,
            com.google.firebase.firestore.FirebaseFirestoreException.Code.CANCELLED)) ||
        x is java.io.IOException ||
        x is com.google.firebase.FirebaseNetworkException ||
        (x is IllegalArgumentException && x.message?.contains("destroyed activity") == true) ||
        (x is IllegalStateException && x.message?.contains("destroyed") == true)
    }

    fun install(app: Application) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // Erreur passagère dans une tâche de fond (réseau coupé, écran déjà fermé) : on la note,
            // sans fermer l'appli. Les coroutines appellent ce gestionnaire sans arrêter le fil.
            if (fromCoroutine(e) && transient(e)) {
                android.util.Log.w("CrashReport", "erreur passagère ignorée", e)
                runCatching { Crash.log("transitoire", e) }
                return@setDefaultUncaughtExceptionHandler
            }
            runCatching {
                val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName
                val where = generateSequence(e) { it.cause }.flatMap { it.stackTrace.asSequence() }
                    .firstOrNull { it.className.startsWith("com.socialfeed") }?.let { "${it.fileName}:${it.lineNumber}" } ?: "?"
                prefs.edit().putString("trace", "SocialFeed $version · Android ${android.os.Build.VERSION.RELEASE}\n" +
                    "Lieu : $where\n\n" + e.stackTraceToString().take(6000)).commit()
            }
            previous?.uncaughtException(t, e)
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                val trace = prefs.getString("trace", null) ?: return
                prefs.edit().remove("trace").apply()
                val text = TextView(a).apply {
                    this.text = trace
                    setTextIsSelectable(true)
                    textSize = 11f
                    typeface = android.graphics.Typeface.MONOSPACE
                    val p = (16 * a.resources.displayMetrics.density).toInt()
                    setPadding(p, p / 2, p, 0)
                }
                android.app.AlertDialog.Builder(a)
                    .setTitle("L'appli s'est fermée la dernière fois")
                    .setMessage("Copiez ce rapport et envoyez-le au développeur :")
                    .setView(android.widget.ScrollView(a).apply { addView(text) })
                    .setPositiveButton("Copier") { _, _ ->
                        a.getSystemService(android.content.ClipboardManager::class.java)
                            ?.setPrimaryClip(android.content.ClipData.newPlainText("Rapport SocialFeed", trace))
                        android.widget.Toast.makeText(a, "Rapport copié", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Fermer", null)
                    .show()
            }
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}

object Net {
    private val _online = MutableStateFlow(true)
    val online: StateFlow<Boolean> = _online
    val isOnline get() = _online.value

    fun start(app: Application) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        _online.value = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false
        val networks = mutableSetOf<Network>()
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { synchronized(networks) { networks += network; _online.value = true } }
            override fun onLost(network: Network) { synchronized(networks) { networks -= network; _online.value = networks.isNotEmpty() } }
        })
        OfflineBanner.install(app)
    }
}

/** Bandeau « Hors connexion » posé en haut de chaque écran, sans code dans les activités. */
private object OfflineBanner {
    private const val TAG = "sf-offline-banner"
    private val main = Handler(Looper.getMainLooper())
    private var current: Activity? = null

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { current = a; update() }
            override fun onActivityPaused(a: Activity) { if (current === a) current = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        // Pas de coroutine ici : on regarde l'état à chaque changement via un petit sondage léger
        val tick = object : Runnable {
            var last: Boolean? = null
            override fun run() {
                val now = Net.isOnline
                if (now != last) { last = now; update() }
                main.postDelayed(this, 1000)
            }
        }
        main.post(tick)
    }

    private fun update() {
        val a = current ?: return
        val root = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        var banner = root.findViewWithTag<TextView>(TAG)
        if (Net.isOnline) { banner?.visibility = View.GONE; return }
        if (banner == null) banner = create(a).also { root.addView(it) }
        banner.visibility = View.VISIBLE
        banner.bringToFront()
    }

    private fun create(ctx: Context): TextView {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()
        return TextView(ctx).apply {
            tag = TAG
            text = "Hors connexion · vos messages partiront au retour du réseau"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xE61C1C1A.toInt()) }
            elevation = dp(6).toFloat()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                // En haut, sous la barre de titre : en bas, il cachait le dernier message écrit
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(64) }
        }
    }
}

/**
 * Rapports de plantage (Firebase Crashlytics).
 * Seul l'identifiant technique du compte est joint (jamais l'e-mail ni le nom), pour regrouper les rapports.
 * Désactivé dans les versions de développement.
 */
object Crash {
    fun start(app: Application) {
        val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val c = FirebaseCrashlytics.getInstance()
        c.setCrashlyticsCollectionEnabled(!debug)
        FirebaseAuth.getInstance().addAuthStateListener { c.setUserId(it.currentUser?.uid ?: "") }
    }

    /** Erreur rattrapée mais anormale (les coupures réseau et refus d'accès ne sont pas envoyés : ce ne sont pas des bugs). */
    fun log(where: String, e: Throwable) {
        val msg = e.message.orEmpty()
        val expected = !Net.isOnline || msg.contains("UNAVAILABLE") || msg.contains("network", true) ||
            msg.contains("PERMISSION_DENIED") || msg.contains("offline", true)
        if (expected) return
        runCatching {
            FirebaseCrashlytics.getInstance().apply { log(where); recordException(e) }
        }
    }
}
