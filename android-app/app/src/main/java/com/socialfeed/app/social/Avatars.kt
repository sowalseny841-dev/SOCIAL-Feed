package com.socialfeed.app.social

import android.util.LruCache
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await

/**
 * Photos de profil sans Firebase Storage (plan Spark) : une petite image JPEG (≈ 10 Ko)
 * rangée dans users/{uid}/media/avatar. Le profil et les publications ne gardent qu'un
 * repère léger « fs:<horodatage> » : la photo n'est téléchargée qu'une fois, puis gardée
 * en mémoire et dans le cache hors ligne de Firestore.
 */
object Avatars {
    const val PREFIX = "fs:"
    private val cache = object : LruCache<String, ByteArray>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }

    private fun doc(uid: String) =
        FirebaseFirestore.getInstance().collection("users").document(uid).collection("media").document("avatar")

    // Photo actuelle de chaque membre (une lecture par auteur, gardée pendant la session) :
    // les anciennes publications et les stories montrent ainsi la photo du moment.
    private val current = HashMap<String, String>()
    private val waiting = HashMap<String, MutableList<(String) -> Unit>>()

    /** Donne l'adresse de la photo actuelle de [uid] (vide s'il n'en a pas). */
    fun currentUrl(uid: String, cb: (String) -> Unit) {
        if (uid.isBlank()) return cb("")
        current[uid]?.let { return cb(it) }
        // Gardée 24 h sur le téléphone : pas de relecture du profil de chaque auteur à chaque démarrage
        com.socialfeed.app.services.DiskCache.getText("avatar_url_$uid", 86_400_000L)?.let { current[uid] = it; return cb(it) }
        val list = waiting[uid]
        if (list != null) { list += cb; return }
        waiting[uid] = mutableListOf(cb)
        FirebaseFirestore.getInstance().collection("users").document(uid).get()
            .addOnCompleteListener { t ->
                val url = if (t.isSuccessful) t.result?.getString("avatarUrl").orEmpty() else null
                if (url != null) { current[uid] = url; com.socialfeed.app.services.DiskCache.putText("avatar_url_$uid", url) }
                waiting.remove(uid)?.forEach { it(url.orEmpty()) }
            }
    }

    /** Oublie la photo connue de [uid] (après un changement de photo). */
    fun forget(uid: String) { current.remove(uid); com.socialfeed.app.services.DiskCache.removeText("avatar_url_$uid") }

    /**
     * Photo actuelle de [uid] dans [view] ; en attendant (ou sans photo), [fallback] reste affiché
     * (initiales en couleur). [hint] : l'adresse connue au moment de la publication.
     */
    fun loadCurrent(view: ImageView, uid: String, hint: String, fallback: android.graphics.drawable.Drawable) {
        val want = "current/$uid"
        view.tag = want
        val known = current[uid] ?: hint
        if (known.isEmpty()) { Glide.with(view).clear(view); view.setImageDrawable(fallback) }
        else load(view, uid, known, com.socialfeed.app.R.drawable.ic_default_avatar, saver = true).also { view.tag = view.tag ?: want }
        if (current.containsKey(uid)) return
        currentUrl(uid) { url ->
            if (url == known) return@currentUrl
            if (view.tag != want && !(view.tag as? String).orEmpty().startsWith("$uid/")) return@currentUrl
            if (url.isEmpty()) { Glide.with(view).clear(view); view.setImageDrawable(fallback) }
            else load(view, uid, url, com.socialfeed.app.R.drawable.ic_default_avatar, saver = true)
        }
    }

    /** Affiche la photo [url] de [uid] (repère « fs: » ou adresse web) en rond dans [view]. */
    fun load(view: ImageView, uid: String, url: String, placeholder: Int, saver: Boolean = false, onMissing: (() -> Unit)? = null) {
        if (!url.startsWith(PREFIX)) {
            view.tag = "$uid/$url"
            Glide.with(view).load(url).diskCacheStrategy(DiskCacheStrategy.ALL).circleCrop()
                .placeholder(placeholder).error(placeholder).into(view)
            return
        }
        val key = "$uid/$url"
        view.tag = key
        cache.get(key)?.let { show(view, it, placeholder); return }
        com.socialfeed.app.services.DiskCache.get("avatar_$key")?.let { cache.put(key, it); show(view, it, placeholder); return }
        view.setImageResource(placeholder)
        // Économie de données (fil, stories) : photo affichée seulement si elle est déjà sur le téléphone
        if (saver && com.socialfeed.app.ui.feed.DataSaver.isOn(view.context)) return
        doc(uid).get().addOnSuccessListener { d ->
            val bytes = d.getBlob("data")?.toBytes()
            if (bytes == null) { if (view.tag == key) onMissing?.invoke(); return@addOnSuccessListener }
            cache.put(key, bytes)
            com.socialfeed.app.services.DiskCache.put("avatar_$key", bytes)
            if (view.tag == key) show(view, bytes, placeholder)
        }.addOnFailureListener { if (view.tag == key) onMissing?.invoke() }
    }

    /** Photo entière (pas en rond), pour l'afficher en grand. */
    fun loadFull(view: ImageView, uid: String, url: String) {
        if (!url.startsWith(PREFIX)) { Glide.with(view).load(url).into(view); return }
        val key = "$uid/$url"
        cache.get(key)?.let { Glide.with(view).load(it).into(view); return }
        doc(uid).get().addOnSuccessListener { d ->
            val bytes = d.getBlob("data")?.toBytes() ?: return@addOnSuccessListener
            cache.put(key, bytes); Glide.with(view).load(bytes).into(view)
        }
    }

    private fun show(view: ImageView, bytes: ByteArray, placeholder: Int) {
        Glide.with(view).load(bytes).circleCrop().placeholder(placeholder).into(view)
    }

    /** Enregistre la photo (déjà compressée) et renvoie le repère à mettre dans le profil. */
    suspend fun save(uid: String, jpeg: ByteArray): String {
        val marker = PREFIX + System.currentTimeMillis()
        doc(uid).set(mapOf("data" to Blob.fromBytes(jpeg))).await()
        cache.put("$uid/$marker", jpeg)
        return marker
    }

    suspend fun delete(uid: String) {
        runCatching { doc(uid).delete().await() }
    }
}
