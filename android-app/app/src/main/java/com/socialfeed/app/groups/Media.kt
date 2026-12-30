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
        val inline = !com.socialfeed.app.services.Features.STORAGE
        val side = if (inline) 1024 else MAX_SIDE
        val bmp: Bitmap = Glide.with(ctx.applicationContext).asBitmap().load(uri)
            .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true)
            .fitCenter().submit(side, side).get()
        if (!inline) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            return@withContext out.toByteArray()
        }
        // Sans Storage : la photo est rangée dans le message → ≤ 130 Ko (base64 ≤ 190 000 caractères)
        var b = bmp
        var q = 70
        while (true) {
            val out = ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() <= 135_000) return@withContext out.toByteArray()
            if (q > 40) q -= 10
            else b = Bitmap.createScaledBitmap(b, (b.width * 0.8f).toInt().coerceAtLeast(1), (b.height * 0.8f).toInt().coerceAtLeast(1), true)
        }
        @Suppress("UNREACHABLE_CODE") ByteArray(0)
    }

    /** Adresse « data: » d'un petit fichier (photo / vocal intégrés au message). */
    fun dataUrl(bytes: ByteArray, contentType: String) =
        "data:$contentType;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    /** Photo de profil : recadrée au centre en carré de 512 px, JPEG. */
    /** Sans Storage : 192 px (≈ 10 Ko) pour tenir dans un document Firestore et économiser les données. */
    suspend fun compressAvatar(ctx: Context, uri: Uri): ByteArray = withContext(Dispatchers.IO) {
        val size = if (com.socialfeed.app.services.Features.STORAGE) 512 else 192
        val bmp: Bitmap = Glide.with(ctx.applicationContext).asBitmap().load(uri)
            .diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true)
            .centerCrop().submit(size, size).get()
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, if (size < 512) 75 else 85, out)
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

    /** Fichier choisi (vidéo ou document) : contenu, type, nom affiché. */
    class Picked(val bytes: ByteArray, val mime: String, val name: String) {
        /** Extension sûre pour le nom du fichier stocké (« groups/{gid}/{uid}/{id}.pdf ») */
        val ext: String get() {
            val fromName = name.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }.take(8)
            return fromName.ifEmpty { mime.substringAfter('/').filter { it.isLetterOrDigit() }.take(8).ifEmpty { "bin" } }
        }
    }

    /** Lit un fichier choisi, en refusant d'emblée ce qui dépasse 25 Mo. */
    suspend fun readPicked(ctx: Context, uri: Uri): Picked = withContext(Dispatchers.IO) {
        val cr = ctx.contentResolver
        var name = "document"
        var size = -1L
        cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0) ?: name
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val tooBig = GroupRepository.GroupException("Fichier trop lourd : 25 Mo au maximum")
        if (size > MAX_FILE_BYTES) throw tooBig
        val bytes = cr.openInputStream(uri)?.use { it.readBytes() }
            ?: throw GroupRepository.GroupException("Impossible de lire ce fichier")
        if (bytes.size > MAX_FILE_BYTES) throw tooBig
        Picked(bytes, cr.getType(uri) ?: "application/octet-stream", name)
    }

    /** Vidéo : durée (ms) et miniature JPEG en base64 (~20 Ko, côté le plus long 360 px). */
    suspend fun videoInfo(ctx: Context, uri: Uri): Pair<Long, String> = withContext(Dispatchers.IO) {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val duration = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = r.getFrameAtTime(0)
            val thumb = frame?.let { f ->
                val scale = 360f / maxOf(f.width, f.height)
                val small = if (scale < 1f) Bitmap.createScaledBitmap(f, (f.width * scale).toInt(), (f.height * scale).toInt(), true) else f
                val out = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 60, out)
                android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            } ?: ""
            duration to (if (thumb.length <= 80_000) thumb else "")
        } finally {
            runCatching { r.release() }
        }
    }

    fun size(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f Mo".format(bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} Ko"
        else -> "$bytes o"
    }

    /** Types acceptés (identiques à storage.rules) */
    val VIDEO_TYPES = setOf("video/mp4", "video/3gpp", "video/webm", "video/quicktime")
    val DOC_TYPES = arrayOf(
        "application/pdf", "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
        "application/vnd.oasis.opendocument.text", "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "text/plain"
    )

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
            // Sans Storage, le vocal est rangé dans le message : son plus léger (30 s ≈ 90 Ko)
            val light = !com.socialfeed.app.services.Features.STORAGE
            r.setAudioEncodingBitRate(if (light) 24_000 else 64_000)
            r.setAudioSamplingRate(if (light) 22_050 else 44_100)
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
class VoicePlayer(private val onError: (String) -> Unit = {}, private val onChange: (String) -> Unit) {
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    var currentId: String? = null; private set
    var isPlaying = false; private set
    var isLoading = false; private set
    // Pendant le chargement, ne pas interroger le lecteur : Android répond par l'erreur -38
    // (« opération impossible dans cet état ») et le vocal s'arrête avant de jouer.
    val positionMs get() = if (isLoading) 0L else runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
    val durationMs get() = if (isLoading) 0L else runCatching { player?.duration?.toLong()?.takeIf { it > 0 } ?: 0L }.getOrDefault(0L)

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
            if (url.startsWith("data:")) {
                // Vocal intégré au message : écrit dans un fichier temporaire du cache
                val f = File.createTempFile("vocal", ".m4a")
                f.deleteOnExit()
                f.writeBytes(android.util.Base64.decode(url.substringAfter("base64,"), android.util.Base64.DEFAULT))
                // Le lecteur du système ne peut pas toujours ouvrir un fichier privé par son chemin
                // (Samsung…) : on lui passe le fichier déjà ouvert
                java.io.FileInputStream(f).use { p.setDataSource(it.fd) }
            } else p.setDataSource(url)
            p.setOnPreparedListener { if (player === it) { isLoading = false; it.start(); isPlaying = true; handler.post(tick) } }
            p.setOnCompletionListener { stop() }
            p.setOnErrorListener { mp, what, extra ->
                // -38 seul : simple appel au mauvais moment, sans gravité ; on ne coupe pas la lecture
                if (what == -38 && extra == 0) return@setOnErrorListener true
                if (player === mp) { stop(); onError("Lecture du vocal impossible ($what/$extra)") }
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            com.socialfeed.app.services.Crash.log("voice:play", e)
            stop(); onError("Lecture du vocal impossible : ${e.javaClass.simpleName}")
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
