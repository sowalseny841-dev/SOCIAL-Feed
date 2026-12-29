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

    /** Affiche la photo [url] de [uid] (repère « fs: » ou adresse web) en rond dans [view]. */
    fun load(view: ImageView, uid: String, url: String, placeholder: Int, onMissing: (() -> Unit)? = null) {
        if (!url.startsWith(PREFIX)) {
            Glide.with(view).load(url).diskCacheStrategy(DiskCacheStrategy.ALL).circleCrop()
                .placeholder(placeholder).error(placeholder).into(view)
            return
        }
        val key = "$uid/$url"
        view.tag = key
        cache.get(key)?.let { show(view, it, placeholder); return }
        view.setImageResource(placeholder)
        doc(uid).get().addOnSuccessListener { d ->
            val bytes = d.getBlob("data")?.toBytes()
            if (bytes == null) { if (view.tag == key) onMissing?.invoke(); return@addOnSuccessListener }
            cache.put(key, bytes)
            if (view.tag == key) show(view, bytes, placeholder)
        }.addOnFailureListener { if (view.tag == key) onMissing?.invoke() }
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
