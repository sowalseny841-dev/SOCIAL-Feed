package com.socialfeed.app.groups

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Photos et messages vocaux : préparation, envoi dans Firebase Storage.
 * Mêmes emplacements et formats que le site web (règles : android-app/storage.rules).
 */
object Media {
    private const val MAX_SIDE = 1600

    /**
     * Photo choisie → JPEG réduit (côté le plus long ≤ 1600 px, orientation corrigée).
     * Une photo de 4 Mo devient ~300 Ko : envoi rapide même en 3G, moins de données consommées.
     */
    suspend fun compressImage(ctx: Context, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        val bmp: Bitmap = Glide.with(ctx.applicationContext).asBitmap().load(uri)
            .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true)
            .fitCenter().submit(MAX_SIDE, MAX_SIDE).get()
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        out.toByteArray()
    }

    /** Photo de profil : recadrée au centre en carré de 512 px, JPEG. */
    suspend fun compressAvatar(ctx: Context, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        val bmp: Bitmap = Glide.with(ctx.applicationContext).asBitmap().load(uri)
            .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true)
            .centerCrop().submit(512, 512).get()
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        out.toByteArray()
    }

    /** Envoie un fichier et renvoie son adresse de téléchargement. */
    suspend fun upload(path: String, bytes: ByteArray, contentType: String): String {
        val ref = FirebaseStorage.getInstance().reference.child(path)
        ref.putBytes(bytes, StorageMetadata.Builder().setContentType(contentType).build()).await()
        return ref.downloadUrl.await().toString()
    }

    suspend fun delete(path: String) {
        runCatching { FirebaseStorage.getInstance().reference.child(path).delete().await() }
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }
}

/** Enregistrement d'un message vocal (AAC/m4a, lisible partout : Android, Chrome, Safari). */
class VoiceRecorder(private val ctx: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    val elapsedMs get() = if (recorder == null) 0L else System.currentTimeMillis() - startedAt
    val isRecording get() = recorder != null

    fun start(onMaxReached: () -> Unit) {
        val f = File.createTempFile("vocal", ".m4a", ctx.cacheDir)
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(64_000)
            r.setAudioSamplingRate(44_100)
            r.setAudioChannels(1)
            r.setMaxDuration(MAX_VOICE_MS.toInt())
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onMaxReached()
            }
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release(); f.delete()
            throw e
        }
        recorder = r; file = f; startedAt = System.currentTimeMillis()
    }

    /** Arrête et renvoie le fichier et sa durée, ou null si trop court / en échec. */
    fun stop(): Pair<File, Long>? {
        val r = recorder ?: return null
        val f = file
        val duration = elapsedMs
        recorder = null; file = null
        val ok = try { r.stop(); true } catch (e: Exception) { false } finally { r.release() }
        if (!ok || f == null || duration < 800) { f?.delete(); return null }
        return f to duration
    }

    fun cancel() {
        val r = recorder ?: return
        recorder = null
        try { r.stop() } catch (_: Exception) {} finally { r.release() }
        file?.delete(); file = null
    }
}

/**
 * Lecteur unique pour les messages vocaux d'une discussion : un seul vocal joue à la fois.
 * onChange(messageId) est appelé à chaque changement (lecture, pause, progression, fin).
 */
class VoicePlayer(private val onChange: (String) -> Unit) {
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    var currentId: String? = null; private set
    var isPlaying = false; private set
    var isLoading = false; private set
    val positionMs get() = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
    val durationMs get() = runCatching { player?.duration?.toLong()?.takeIf { it > 0 } ?: 0L }.getOrDefault(0L)

    private val tick = object : Runnable {
        override fun run() {
            currentId?.let(onChange)
            if (isPlaying) handler.postDelayed(this, 250)
        }
    }

    fun toggle(id: String, url: String) {
        if (id == currentId && player != null && !isLoading) {
            val p = player!!
            if (p.isPlaying) { p.pause(); isPlaying = false } else { p.start(); isPlaying = true; handler.post(tick) }
            onChange(id); return
        }
        stop()
        currentId = id; isLoading = true; onChange(id)
        val p = MediaPlayer()
        player = p
        try {
            p.setDataSource(url)
            p.setOnPreparedListener { if (player === it) { isLoading = false; it.start(); isPlaying = true; handler.post(tick) } }
            p.setOnCompletionListener { stop() }
            p.setOnErrorListener { _, _, _ -> stop(); true }
            p.prepareAsync()
        } catch (e: Exception) {
            stop()
        }
    }

    fun seekTo(id: String, fraction: Float) {
        val p = player ?: return
        if (id != currentId || isLoading) return
        p.seekTo((durationMs * fraction).toInt())
        onChange(id)
    }

    fun stop() {
        val id = currentId
        handler.removeCallbacks(tick)
        player?.let { runCatching { it.stop() }; it.release() }
        player = null; currentId = null; isPlaying = false; isLoading = false
        id?.let(onChange)
    }
}
