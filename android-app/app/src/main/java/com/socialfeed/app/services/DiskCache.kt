package com.socialfeed.app.services

import android.content.Context
import java.io.File

/**
 * Photos déjà vues gardées sur le téléphone (elles ne changent jamais) :
 * pas de nouvelle lecture Firestore ni de données mobiles en revenant sur le fil
 * ou après avoir rouvert l'appli. 80 Mo au plus, les plus anciennes partent d'abord.
 */
object DiskCache {
    private const val MAX_BYTES = 80L * 1024 * 1024
    private var dir: File? = null
    @Volatile private var writes = 0

    fun init(ctx: Context) {
        dir = File(ctx.cacheDir, "photos").apply { mkdirs() }
    }

    private fun file(key: String): File? = dir?.let { File(it, key.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".bin") }

    fun get(key: String): ByteArray? = runCatching {
        val f = file(key)?.takeIf { it.isFile && it.length() > 0 } ?: return null
        f.setLastModified(System.currentTimeMillis())
        f.readBytes()
    }.getOrNull()

    fun put(key: String, bytes: ByteArray) {
        runCatching {
            val f = file(key) ?: return
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(f)
            if (++writes % 20 == 0) trim()
        }
    }

    /** Petit texte avec sa date : null s'il a plus de [maxAgeMs]. */
    fun getText(key: String, maxAgeMs: Long): String? = runCatching {
        val raw = file("t_$key")?.takeIf { it.isFile }?.readText() ?: return null
        val at = raw.substringBefore('\n').toLong()
        if (System.currentTimeMillis() - at > maxAgeMs) null else raw.substringAfter('\n')
    }.getOrNull()

    fun putText(key: String, value: String) {
        runCatching { file("t_$key")?.writeText("${System.currentTimeMillis()}\n$value") }
    }

    fun removeText(key: String) { runCatching { file("t_$key")?.delete() } }

    private fun trim() {
        val files = dir?.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_BYTES) break
            total -= f.length()
            f.delete()
        }
    }
}
