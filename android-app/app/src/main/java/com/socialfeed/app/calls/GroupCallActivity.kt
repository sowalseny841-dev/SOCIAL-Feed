package com.socialfeed.app.calls

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Appel de groupe (jusqu'à 6) sans serveur d'appel : chaque participant est relié directement
 * à chacun des autres. Celui qui arrive envoie une offre à ceux déjà présents (links/), qui répondent.
 */
class GroupCallActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_GROUP = "group_id"
        private const val EXTRA_VIDEO = "video"
        private const val GATHER_MS = 3_000L
        private var webrtcReady = false

        fun intent(ctx: Context, groupId: String, video: Boolean): Intent =
            Intent(ctx, GroupCallActivity::class.java).putExtra(EXTRA_GROUP, groupId).putExtra(EXTRA_VIDEO, video)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun start(ctx: Context, groupId: String, video: Boolean) {
            if (Calls.activeCallId != null) { GroupUi.toast(ctx, "Un appel est déjà en cours"); return }
            ctx.startActivity(intent(ctx, groupId, video))
        }
    }

    private class Peer(val uid: String, val pc: PeerConnection) {
        val gathered = CompletableDeferred<Unit>()
        var tile: FrameLayout? = null
        var renderer: SurfaceViewRenderer? = null
        var state: TextView? = null
        var track: VideoTrack? = null
        var linkReg: ListenerRegistration? = null
        /** Liaison fermée : plus aucun appel natif dessus (sinon plantage de WebRTC). */
        @Volatile var disposed = false
    }

    /** Offres déjà traitées (une même offre peut être signalée deux fois). */
    private val answered = HashSet<String>()

    private val me get() = GroupRepository.uid
    private var gid = ""
    private var video = false
    private var session = ""
    private var names = mapOf<String, String>()
    private var groupName = ""
    private val peers = mutableMapOf<String, Peer>()
    private var finished = false
    private var muted = false
    private var camOff = false
    private var speaker = false
    private var startedAt = 0L
    private var joinedAt = 0L
    private var regs = mutableListOf<ListenerRegistration>()
    private var tick: Job? = null

    // WebRTC partagé entre toutes les liaisons
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var ice: List<PeerConnection.IceServer> = emptyList()
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var localView: SurfaceViewRenderer? = null

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var previousAudioMode = AudioManager.MODE_NORMAL

    // Écran
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var grid: LinearLayout
    private lateinit var btnMute: TextView
    private lateinit var btnSpeaker: TextView
    private var btnCam: TextView? = null
    private val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
        else finishWith("Le micro est nécessaire pour l'appel")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gid = intent.getStringExtra(EXTRA_GROUP).orEmpty()
        video = intent.getBooleanExtra(EXTRA_VIDEO, false)
        if (gid.isEmpty()) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        buildUi()
        Calls.activeCallId = "group:$gid"
        val needed = buildList { add(Manifest.permission.RECORD_AUDIO); if (video) add(Manifest.permission.CAMERA) }
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) begin() else askPermissions.launch(needed.toTypedArray())
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { leave() }
        })
    }

    // ── Écran ────────────────────────────────────────────────────────────────
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1F18.toInt())
            setPadding(dp(12), dp(28), dp(12), dp(20))
        }
        title = TextView(this).apply { textSize = 20f; setTextColor(0xFFFFFFFF.toInt()); setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER; text = if (video) "Appel vidéo de groupe" else "Appel de groupe" }
        status = TextView(this).apply { textSize = 14f; setTextColor(0xFFB9D3C6.toInt()); gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(14)); text = "Connexion…" }
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(title); root.addView(status)
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) }
        fun round(label: String, desc: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label; textSize = 22f; gravity = Gravity.CENTER; contentDescription = desc
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            setOnClickListener { onClick() }
        }.also { bar.addView(it, LinearLayout.LayoutParams(dp(60), dp(60)).apply { setMargins(dp(10), 0, dp(10), 0) }) }
        btnMute = round("🎙", "Couper le micro", 0x33FFFFFF) { toggleMute() }
        btnSpeaker = round("🔈", "Haut-parleur", 0x33FFFFFF) { setSpeaker(!speaker) }
        if (video) btnCam = round("📷", "Couper la caméra", 0x33FFFFFF) { toggleCamera() }
        round("✆", "Quitter l'appel", 0xFFE53935.toInt()) { leave() }
        root.addView(bar)
        setContentView(root)
    }

    /** Une case par personne (moi compris) : 1 colonne jusqu'à 2, puis 2 colonnes. */
    private fun layoutTiles() {
        val tiles = buildList {
            localTile?.let { add(it) }
            peers.values.mapNotNull { it.tile }.forEach { add(it) }
        }
        tiles.forEach { (it.parent as? LinearLayout)?.removeView(it) }
        grid.removeAllViews()
        val cols = if (tiles.size <= 2) 1 else 2
        tiles.chunked(cols).forEach { row ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.forEach { r.addView(it, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
            if (row.size < cols) r.addView(View(this), LinearLayout.LayoutParams(0, -1, 1f))
            grid.addView(r, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        showStatus()
    }

    /** Seul le texte change chaque seconde (les cases ne sont refaites qu'à une arrivée ou un départ). */
    private fun showStatus() {
        val others = peers.size
        status.text = when {
            others == 0 -> "En attente des autres membres…"
            else -> "${others + 1} participants · ${clock()}"
        }
    }

    private var localTile: FrameLayout? = null

    private fun tile(name: String, renderer: SurfaceViewRenderer?): Pair<FrameLayout, TextView> {
        val f = FrameLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xFF1C3529.toInt()) }
            clipToOutline = true
        }
        if (renderer != null) f.addView(renderer, FrameLayout.LayoutParams(-1, -1))
        f.addView(TextView(this).apply {
            text = GroupUi.initials(name); textSize = 26f; gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt()); setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(GroupUi.colorFor(name)) }
            visibility = if (renderer == null) View.VISIBLE else View.GONE
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        val label = TextView(this).apply {
            text = name; textSize = 13f; setTextColor(0xFFFFFFFF.toInt()); setPadding(dp(10), dp(4), dp(10), dp(6))
            maxLines = 1; setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt())
        }
        f.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        return f to label
    }

    // ── Déroulé ──────────────────────────────────────────────────────────────
    private fun begin() = lifecycleScope.launch {
        try {
            val g = com.google.firebase.firestore.FirebaseFirestore.getInstance().collection("groups").document(gid).get().await()
                .let { com.socialfeed.app.groups.Group.from(it) } ?: return@launch finishWith("Groupe introuvable")
            groupName = g.name
            title.text = "${if (video) "📹" else "📞"}  ${g.name}"
            setupMedia()
            CallService.startOngoing(this@GroupCallActivity, g.name, video, gid)   // le micro reste actif hors de l'écran
            val call = GroupCalls.startOrJoin(g, video)
            if (call.participants.size >= GROUP_CALL_MAX && me !in call.participants)
                return@launch finishWith("L'appel est complet ($GROUP_CALL_MAX personnes)")
            if (call.video != video) { video = call.video }
            session = call.session
            joinedAt = System.currentTimeMillis()
            startedAt = joinedAt
            names = call.names
            layoutTiles()
            tick = lifecycleScope.launch { while (true) { delay(1000); showStatus() } }
            listenCall()
            listenOffers()
            // J'arrive : je propose une liaison à chacun de ceux déjà là
            call.participants.filter { it != me }.forEach { other -> launch { offerTo(other) } }
        } catch (e: Exception) {
            com.socialfeed.app.services.Crash.log("groupcall:start", e)
            finishWith(GroupUi.errorText(e))
        }
    }

    private suspend fun setupMedia() {
        if (!webrtcReady) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
            webrtcReady = true
        }
        val e = EglBase.create().also { egl = it }
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
            .setAudioDeviceModule(JavaAudioDeviceModule.builder(applicationContext)
                .setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true).createAudioDeviceModule())
            .createPeerConnectionFactory().also { factory = it }
        previousAudioMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        callAudio.start()
        setSpeaker(!callAudio.headset) // appel à plusieurs : haut-parleur par défaut, sauf casque ou oreillette
        ice = Calls.iceServers()
        audioSource = f.createAudioSource(MediaConstraints())
        audioTrack = f.createAudioTrack("audio0", audioSource)
        var renderer: SurfaceViewRenderer? = null
        if (video) {
            val en = Camera2Enumerator(this)
            val name = en.deviceNames.firstOrNull { en.isFrontFacing(it) } ?: en.deviceNames.firstOrNull()
            val cap = name?.let { en.createCapturer(it, null) }
            if (cap != null) {
                capturer = cap
                textureHelper = SurfaceTextureHelper.create("CaptureThread", e.eglBaseContext)
                val src = f.createVideoSource(false).also { videoSource = it }
                cap.initialize(textureHelper, applicationContext, src.capturerObserver)
                cap.startCapture(480, 360, 15) // léger : plusieurs personnes reçoivent cette image
                renderer = SurfaceViewRenderer(this).apply {
                    init(e.eglBaseContext, null); setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                    setMirror(true); setZOrderMediaOverlay(true)
                }
                localView = renderer
                videoTrack = f.createVideoTrack("video0", src).also { it.addSink(renderer) }
            }
        }
        localTile = tile("Vous", renderer).first
    }

    private fun newPeer(uid: String): Peer {
        peers.remove(uid)?.let { dispose(it) }
        val holder = arrayOfNulls<Peer>(1)
        val config = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            if (Calls.relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }
        val pc = factory!!.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(r: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) holder[0]?.gathered?.complete(Unit)
            }
            override fun onIceCandidate(c: IceCandidate?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onTrack(t: RtpTransceiver?) {
                val track = t?.receiver?.track() as? VideoTrack ?: return
                runOnUiThread {
                    val p = holder[0] ?: return@runOnUiThread
                    if (finished || peers[uid] !== p) return@runOnUiThread
                    p.track = track
                    p.renderer?.let { track.addSink(it) }
                }
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
                if (s == PeerConnection.PeerConnectionState.CONNECTED) android.util.Log.i("Calls", "appel de groupe connecté avec $uid")
                runOnUiThread {
                    val p = holder[0] ?: return@runOnUiThread
                    p.state?.text = nameOf(uid) + when (s) {
                        PeerConnection.PeerConnectionState.CONNECTED -> ""
                        PeerConnection.PeerConnectionState.FAILED -> " · connexion impossible"
                        PeerConnection.PeerConnectionState.DISCONNECTED -> " · reconnexion…"
                        else -> " · connexion…"
                    }
                }
            }
        }) ?: throw IllegalStateException("WebRTC indisponible")
        audioTrack?.let { pc.addTrack(it, listOf("stream0")) }
        videoTrack?.let { pc.addTrack(it, listOf("stream0")) }
        val renderer = if (video) SurfaceViewRenderer(this).apply {
            init(egl!!.eglBaseContext, null); setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        } else null
        val p = Peer(uid, pc).also { holder[0] = it }
        val (t, label) = tile(nameOf(uid), renderer)
        label.text = nameOf(uid) + " · connexion…"
        p.tile = t; p.renderer = renderer; p.state = label
        peers[uid] = p
        layoutTiles()
        return p
    }

    private fun nameOf(uid: String) = names[uid]?.takeIf { it.isNotBlank() } ?: "Membre"

    private suspend fun gather(p: Peer) { withTimeoutOrNull(GATHER_MS) { p.gathered.await() } }

    /** Je propose une liaison à [other] (déjà dans l'appel) et j'attends sa réponse. */
    private suspend fun offerTo(other: String) {
        val p = newPeer(other)
        val offer = p.pc.awaitCreate(true)
        if (p.disposed) return
        p.pc.awaitSet(true, offer)
        if (p.disposed) return
        gather(p)
        if (p.disposed) return
        val sdp = p.pc.localDescription?.description ?: offer.description
        val link = GroupCalls.links(gid).document("${me}_${other}_$session")
        link.set(mapOf("from" to me, "to" to other, "session" to session,
            "offer" to mapOf("type" to "offer", "sdp" to sdp), "answer" to null,
            "at" to FieldValue.serverTimestamp())).await()
        p.linkReg = link.addSnapshotListener { snap, _ ->
            @Suppress("UNCHECKED_CAST")
            val ans = (snap?.get("answer") as? Map<String, Any?>)?.get("sdp") as? String ?: return@addSnapshotListener
            if (p.disposed || peers[other] !== p || p.pc.remoteDescription != null) return@addSnapshotListener
            lifecycleScope.launch { runCatching { if (!p.disposed) p.pc.awaitSet(false, SessionDescription(SessionDescription.Type.ANSWER, ans)) } }
        }
    }

    /** Les nouveaux arrivants m'envoient une offre : je réponds. */
    private fun listenOffers() {
        regs += GroupCalls.links(gid).whereEqualTo("to", me).addSnapshotListener { snap, _ ->
            snap?.documentChanges?.forEach { ch ->
                if (ch.type != DocumentChange.Type.ADDED) return@forEach
                val d = ch.document
                if (d.getString("session") != session || d.get("answer") != null) return@forEach
                val from = d.getString("from") ?: return@forEach
                if (!answered.add(d.id)) return@forEach
                // Deux arrivées en même temps : chacun a proposé à l'autre ; on garde une seule liaison
                val pending = peers[from]
                if (pending != null && !pending.disposed && pending.pc.remoteDescription == null && pending.linkReg != null && from > me) return@forEach
                @Suppress("UNCHECKED_CAST")
                val sdp = (d.get("offer") as? Map<String, Any?>)?.get("sdp") as? String ?: return@forEach
                android.util.Log.i("Calls", "offre reçue de $from")
                lifecycleScope.launch {
                    runCatching {
                        if (finished) return@runCatching
                        val p = newPeer(from)
                        p.pc.awaitSet(false, SessionDescription(SessionDescription.Type.OFFER, sdp))
                        if (p.disposed) return@runCatching
                        val ans = p.pc.awaitCreate(false)
                        if (p.disposed) return@runCatching
                        p.pc.awaitSet(true, ans)
                        if (p.disposed) return@runCatching
                        gather(p)
                        if (p.disposed) return@runCatching
                        d.reference.update("answer", mapOf("type" to "answer",
                            "sdp" to (p.pc.localDescription?.description ?: ans.description))).await()
                        android.util.Log.i("Calls", "réponse envoyée à $from")
                    }.onFailure { android.util.Log.w("Calls", "réponse impossible à $from", it); com.socialfeed.app.services.Crash.log("groupcall:answer", it) }
                }
            }
        }
    }

    /** Qui est là : ceux qui partent sont retirés ; fin de l'appel. */
    private fun listenCall() {
        regs += GroupCalls.ref(gid).addSnapshotListener { snap, _ ->
            val c = snap?.let { GroupCallDoc.from(it) } ?: return@addSnapshotListener
            if (c.session != session) return@addSnapshotListener
            android.util.Log.i("Calls", "appel de groupe : ${c.status}, participants ${c.participants}")
            names = c.names
            if (!c.active) { finishWith("Appel terminé"); return@addSnapshotListener }
            (peers.keys - c.participants.toSet()).forEach { uid -> peers.remove(uid)?.let { dispose(it) } }
            peers.values.forEach { p -> if (p.state?.text?.contains("·") != true) p.state?.text = nameOf(p.uid) }
            layoutTiles()
        }
    }

    private fun clock(): String {
        val s = (System.currentTimeMillis() - startedAt) / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    // ── Boutons ──────────────────────────────────────────────────────────────
    private fun toggleMute() {
        muted = !muted
        audioTrack?.setEnabled(!muted)
        btnMute.text = if (muted) "🔇" else "🎙"
        btnMute.contentDescription = if (muted) "Réactiver le micro" else "Couper le micro"
        (btnMute.background as? GradientDrawable)?.setColor(if (muted) 0xFFFFFFFF.toInt() else 0x33FFFFFF)
        btnMute.setTextColor(if (muted) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    }

    @Suppress("DEPRECATION")
    private fun setSpeaker(on: Boolean) {
        speaker = on
        callAudio.route(on)
        if (::btnSpeaker.isInitialized) {
            btnSpeaker.text = if (on) "🔊" else "🔈"
            btnSpeaker.contentDescription = if (on) "Couper le haut-parleur" else "Haut-parleur"
        }
    }

    private fun toggleCamera() {
        camOff = !camOff
        videoTrack?.setEnabled(!camOff)
        btnCam?.text = if (camOff) "🚫" else "📷"
        btnCam?.contentDescription = if (camOff) "Rallumer la caméra" else "Couper la caméra"
    }

    private fun leave() {
        if (finished) return
        Calls.bg.launch { GroupCalls.leave(gid) }
        finishWith(null)
    }

    private fun finishWith(message: String?) {
        android.util.Log.i("Calls", "fin de l'appel de groupe : ${message ?: "quitté"}")
        if (finished) return
        finished = true
        if (message != null) GroupUi.toast(this, message)
        if (message != null && message != "Appel terminé") Calls.bg.launch { GroupCalls.leave(gid) }
        release()
        finish()
    }

    private fun dispose(p: Peer) {
        if (p.disposed) return
        p.disposed = true
        p.gathered.complete(Unit)
        p.linkReg?.remove()
        p.track?.let { t -> p.renderer?.let { runCatching { t.removeSink(it) } } }
        runCatching { p.pc.dispose() }
        p.renderer?.release()
        (p.tile?.parent as? LinearLayout)?.removeView(p.tile)
    }

    private val callAudio by lazy { CallAudio(this) }

    private fun release() {
        callAudio.stop()
        CallService.stop(this)
        tick?.cancel()
        regs.forEach { it.remove() }; regs.clear()
        peers.values.forEach { dispose(it) }; peers.clear()
        if (Calls.activeCallId == "group:$gid") Calls.activeCallId = null
        videoTrack?.let { t -> localView?.let { runCatching { t.removeSink(it) } } }
        runCatching { capturer?.stopCapture() }
        capturer?.dispose(); capturer = null
        audioSource?.dispose(); audioSource = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        localView?.release(); localView = null
        audioTrack = null; videoTrack = null
        factory?.dispose(); factory = null
        egl?.release(); egl = null
        @Suppress("DEPRECATION")
        if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) { audio.isSpeakerphoneOn = false; audio.mode = previousAudioMode }
    }

    override fun onDestroy() {
        if (!finished) { finished = true; Calls.bg.launch { GroupCalls.leave(gid) }; release() }
        super.onDestroy()
    }

    // ── Outils WebRTC ────────────────────────────────────────────────────────
    private suspend fun PeerConnection.awaitCreate(offer: Boolean): SessionDescription = suspendCancellableCoroutine { cont ->
        val obs = object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) { cont.resume(desc) }
            override fun onCreateFailure(error: String?) { cont.resumeWithException(IllegalStateException(error)) }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }
        if (offer) createOffer(obs, MediaConstraints()) else createAnswer(obs, MediaConstraints())
    }

    private suspend fun PeerConnection.awaitSet(local: Boolean, desc: SessionDescription): Unit = suspendCancellableCoroutine { cont ->
        val obs = object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetSuccess() { cont.resume(Unit) }
            override fun onSetFailure(error: String?) { cont.resumeWithException(IllegalStateException(error)) }
        }
        if (local) setLocalDescription(obs, desc) else setRemoteDescription(obs, desc)
    }
}
