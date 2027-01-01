package com.socialfeed.app.calls

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.socialfeed.app.databinding.ActivityCallBinding
import com.socialfeed.app.groups.Group
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Appel vocal ou vidéo en tête-à-tête (WebRTC), compatible avec le site.
 *  - J'appelle : offre WebRTC → document calls/{id} « ringing » → l'autre décroche (réponse) → connexion.
 *  - On m'appelle : ouvert par la notification (sonnerie) → Répondre / Refuser.
 * Le son et l'image passent directement d'un appareil à l'autre (ou par le relais TURN si configuré).
 */
class CallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_OTHER_ID = "other_id"
        const val EXTRA_OTHER_NAME = "other_name"
        const val EXTRA_VIDEO = "video"
        const val EXTRA_ACCEPT = "accept"
        private const val GATHER_MS = 3_000L
        private var webrtcReady = false

        /** Appeler l'autre personne d'une conversation privée. */
        fun start(context: Context, g: Group, video: Boolean) {
            val me = GroupRepository.uid
            if (!g.direct) return
            startFor(context, g.id, g.otherOf(me), g.titleFor(me), video)
        }

        fun startFor(context: Context, groupId: String, otherId: String, otherName: String, video: Boolean) {
            if (Calls.activeCallId != null) { GroupUi.toast(context, "Un appel est déjà en cours"); return }
            context.startActivity(Intent(context, CallActivity::class.java)
                .putExtra(EXTRA_GROUP_ID, groupId).putExtra(EXTRA_OTHER_ID, otherId)
                .putExtra(EXTRA_OTHER_NAME, otherName).putExtra(EXTRA_VIDEO, video))
        }

        /** Ouvert depuis la notification d'appel entrant (accept = bouton « Répondre »). */
        fun incomingIntent(context: Context, callId: String, accept: Boolean): Intent =
            Intent(context, CallActivity::class.java)
                .putExtra(EXTRA_CALL_ID, callId).putExtra(EXTRA_ACCEPT, accept)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private lateinit var b: ActivityCallBinding
    private val me get() = GroupRepository.uid

    private var callId: String? = null
    private var isCaller = true
    private var groupId = ""
    private var otherId = ""
    private var otherName = ""
    private var video = false
    private var offerSdp = ""

    // WebRTC
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var remoteVideo: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var renderersReady = false
    private val gathered = CompletableDeferred<Unit>()

    // État
    private var accepting = false
    private var remoteSet = false
    private var connected = false
    /** Sortie du son : oreillette Bluetooth / casque dès qu'ils sont branchés */
    private val callAudio by lazy { CallAudio(this) { runOnUiThread { updateProximity() } } }
    /** Économie de données (réglage de l'appli, ou réseau lent type 2G/3G) : image et son allégés */
    private val lowData by lazy {
        com.socialfeed.app.ui.feed.DataSaver.isOn(this) || runCatching {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.linkDownstreamBandwidthKbps in 1..1500
        }.getOrDefault(false)
    }
    @Volatile private var weak = false
    private var statsJob: Job? = null
    private var lastLost = 0L
    private var lastRecv = 0L
    private var finished = false
    private var muted = false
    private var camOff = false
    private var frontCam = true
    private var speaker = false
    private var startedAt = 0L
    private var watchJob: Job? = null
    private var ringTimeout: Job? = null
    private var tickJob: Job? = null
    private var dropJob: Job? = null
    private var ringback: ToneGenerator? = null

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var previousAudioMode = AudioManager.MODE_NORMAL

    private var afterPermission: (() -> Unit)? = null
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val micOk = res[Manifest.permission.RECORD_AUDIO] ?: hasPermission(Manifest.permission.RECORD_AUDIO)
        val camOk = !video || (res[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA))
        val next = afterPermission
        afterPermission = null
        if (micOk && camOk) next?.invoke()
        else hangup(if (video) "Autorisez le micro et la caméra pour les appels" else "Autorisez le micro pour les appels")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        b = ActivityCallBinding.inflate(layoutInflater)
        setContentView(b.root)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        if (me.isEmpty()) { finish(); return }

        styleButtons()
        b.btnHangup.setOnClickListener { hangup(if (connected) "Appel terminé" else if (isCaller) "Appel annulé" else "Appel refusé") }
        b.btnDecline.setOnClickListener { hangup("Appel refusé") }
        b.btnDeclineMessage.setOnClickListener { declineWithMessage() }
        b.btnAccept.setOnClickListener { accept() }
        b.btnMute.setOnClickListener { toggleMute() }
        b.btnSpeaker.setOnClickListener { setSpeaker(!speaker) }
        b.btnCam.setOnClickListener { toggleCamera() }
        b.btnSwitch.setOnClickListener { switchCamera() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                AlertDialog.Builder(this@CallActivity)
                    .setMessage("Raccrocher ?")
                    .setPositiveButton("Raccrocher") { _, _ -> b.btnHangup.performClick() }
                    .setNegativeButton("Continuer l'appel", null)
                    .show()
            }
        })

        val incomingId = intent.getStringExtra(EXTRA_CALL_ID)
        if (incomingId != null) openIncoming(incomingId, intent.getBooleanExtra(EXTRA_ACCEPT, false))
        else startOutgoing()
    }

    /** « Répondre » touché dans la notification alors que l'écran d'appel est déjà ouvert */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(EXTRA_CALL_ID) == callId && intent.getBooleanExtra(EXTRA_ACCEPT, false)) accept()
    }

    // ── J'appelle ────────────────────────────────────────────────────────────
    private fun startOutgoing() {
        isCaller = true
        groupId = intent.getStringExtra(EXTRA_GROUP_ID).orEmpty()
        otherId = intent.getStringExtra(EXTRA_OTHER_ID).orEmpty()
        otherName = intent.getStringExtra(EXTRA_OTHER_NAME).orEmpty()
        video = intent.getBooleanExtra(EXTRA_VIDEO, false)
        if (groupId.isEmpty() || otherId.isEmpty()) { finish(); return }
        Calls.activeCallId = "pending"
        showWho()
        status("Préparation…")
        showControls()
        withPermissions {
            CallService.startOngoing(this, otherName, video)
            updateProximity()
            lifecycleScope.launch {
                try {
                    createPeer()
                    addLocalTracks()
                    showControls()
                    val offer = pc!!.awaitCreate(offer = true)
                    pc!!.awaitSet(local = true, offer)
                    withTimeoutOrNull(GATHER_MS) { gathered.await() }
                    val sdp = pc?.localDescription?.description ?: return@launch
                    if (finished) return@launch
                    val id = try {
                        Calls.create(groupId, otherId, otherName, video, sdp)
                    } catch (e: Exception) {
                        hangup("Impossible d'appeler cette personne.", remote = false); return@launch
                    }
                    callId = id
                    Calls.activeCallId = id
                    if (finished) { Calls.bg.launch { runCatching { Calls.hangup(id) } }; return@launch }
                    status("Ça sonne…")
                    startRingback()
                    ringTimeout = lifecycleScope.launch { delay(CALL_RING_MS); hangup("Pas de réponse", reason = "timeout") }
                    watch(id)
                } catch (e: Exception) {
                    hangup("Appel impossible", remote = false)
                }
            }
        }
    }

    // ── On m'appelle ─────────────────────────────────────────────────────────
    private fun openIncoming(id: String, acceptNow: Boolean) {
        isCaller = false
        callId = id
        Calls.activeCallId = id
        status("Appel entrant…")
        lifecycleScope.launch {
            val c = runCatching { Calls.get(id) }.getOrNull()
            if (c == null || c.status != "ringing" || c.stale) {
                IncomingCalls.cancel(this@CallActivity, id)
                showWho()
                finishWith("Appel terminé")
                return@launch
            }
            groupId = c.groupId
            otherId = c.callerId
            otherName = c.callerName
            video = c.video
            offerSdp = c.offerSdp
            showWho()
            status(if (video) "Appel vidéo entrant…" else "Appel vocal entrant…")
            b.incomingRow.visibility = View.VISIBLE
            watch(id)
            if (acceptNow) accept()
        }
    }

    private fun accept() {
        val id = callId ?: return
        if (isCaller || accepting || finished || offerSdp.isEmpty()) return
        accepting = true
        withPermissions {
            IncomingCalls.cancel(this, id)
            CallService.startOngoing(this, otherName, video)
            b.incomingRow.visibility = View.GONE
            showControls()
            updateProximity()
            status("Connexion…")
            lifecycleScope.launch {
                try {
                    createPeer()
                    pc!!.awaitSet(local = false, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                    addLocalTracks()
                    showControls()
                    val answer = pc!!.awaitCreate(offer = false)
                    pc!!.awaitSet(local = true, answer)
                    withTimeoutOrNull(GATHER_MS) { gathered.await() }
                    val sdp = pc?.localDescription?.description ?: return@launch
                    if (finished) return@launch
                    Calls.answer(id, sdp)
                    remoteSet = true
                } catch (e: Exception) {
                    // Déjà raccroché par l'appelant, ou réseau coupé
                    hangup("Appel terminé")
                }
            }
        }
    }

    // ── Suivi de l'appel (Firestore) ─────────────────────────────────────────
    private fun watch(id: String) {
        watchJob?.cancel()
        watchJob = lifecycleScope.launch {
            Calls.watch(id).collect { c ->
                if (c == null || finished) return@collect
                when (c.status) {
                    "accepted" -> if (isCaller && !remoteSet && c.answerSdp.isNotEmpty()) {
                        remoteSet = true
                        ringTimeout?.cancel()
                        stopRingback()
                        status("Connexion…")
                        runCatching { pc?.awaitSet(local = false, SessionDescription(SessionDescription.Type.ANSWER, c.answerSdp)) }
                            .onFailure { hangup("Connexion impossible") }
                    }
                    "declined" -> finishWith("Appel refusé")
                    "busy" -> finishWith("Votre correspondant est déjà en ligne")
                    "missed" -> finishWith(if (isCaller) "Pas de réponse" else "Appel manqué")
                    "ended" -> finishWith(when {
                        connected || remoteSet -> "Appel terminé"
                        isCaller -> "Appel annulé"
                        else -> "Appel manqué"
                    })
                }
            }
        }
    }

    // ── WebRTC ───────────────────────────────────────────────────────────────
    private suspend fun createPeer() {
        if (!webrtcReady) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
            webrtcReady = true
        }
        val eglBase = EglBase.create().also { egl = it }
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .setAudioDeviceModule(JavaAudioDeviceModule.builder(applicationContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule())
            .createPeerConnectionFactory()

        run {   // aussi pour un appel vocal : on peut passer en vidéo pendant l'appel
            b.remoteView.init(eglBase.eglBaseContext, null)
            b.remoteView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            b.localView.init(eglBase.eglBaseContext, null)
            b.localView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            b.localView.setMirror(true)
            b.localView.setZOrderMediaOverlay(true)
            renderersReady = true
        }

        previousAudioMode = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        callAudio.start()
        setSpeaker(video && !callAudio.headset)   // vidéo : haut-parleur, sauf casque ou oreillette
        android.util.Log.i("Calls", if (lowData) "économie de données : appel allégé" else "appel en qualité normale")

        val config = PeerConnection.RTCConfiguration(Calls.iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            if (Calls.relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }
        pc = factory!!.createPeerConnection(config, observer) ?: throw IllegalStateException("WebRTC indisponible")
    }

    private fun addLocalTracks() {
        val f = factory ?: return
        val peer = pc ?: return
        audioSource = f.createAudioSource(MediaConstraints())
        audioTrack = f.createAudioTrack("audio0", audioSource).also { limit(peer.addTrack(it, listOf("stream0")), if (lowData) 20_000 else 40_000) }
        if (!video) {
            // Appel vocal : canal vidéo prévu mais vide, pour passer en vidéo sans renégocier l'appel
            videoSender = runCatching {
                peer.transceivers.firstOrNull { it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                    ?.also { it.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV }?.sender
                    ?: if (isCaller) peer.addTransceiver(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)).sender else null
            }.getOrNull()
            return
        }
        val cam = startCamera(f) ?: return
        videoTrack = cam
        videoSender = peer.addTrack(cam, listOf("stream0")).also { limit(it, if (lowData) 200_000 else 700_000) }
    }

    /** Ouvre la caméra (avant de préférence) et renvoie la piste vidéo, affichée en petit. */
    private fun startCamera(f: PeerConnectionFactory): VideoTrack? {
        val enumerator = Camera2Enumerator(this)
        val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) } ?: enumerator.deviceNames.firstOrNull() ?: return null
        frontCam = enumerator.isFrontFacing(name)
        val cap = enumerator.createCapturer(name, null) ?: return null
        capturer = cap
        textureHelper = SurfaceTextureHelper.create("CaptureThread", egl!!.eglBaseContext)
        val source = f.createVideoSource(false).also { videoSource = it }
        cap.initialize(textureHelper, applicationContext, source.capturerObserver)
        if (lowData) cap.startCapture(320, 240, 15) else cap.startCapture(640, 480, 24)
        val track = f.createVideoTrack("video0", source).also { it.addSink(b.localView) }
        b.localView.setMirror(frontCam)
        b.localView.visibility = View.VISIBLE
        return track
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track() as? VideoTrack ?: return
            runOnUiThread {
                if (finished || !renderersReady) return@runOnUiThread
                remoteVideo = track
                track.addSink(remoteSink)
            }
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
            runOnUiThread {
                if (finished) return@runOnUiThread
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> { android.util.Log.i("Calls", "appel connecté"); dropJob?.cancel(); dropJob = null; onConnected() }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> {
                        status("Reconnexion…")
                        if (dropJob == null) dropJob = lifecycleScope.launch { delay(10_000); hangup("Appel interrompu") }
                    }
                    PeerConnection.PeerConnectionState.FAILED ->
                        hangup(if (connected) "Appel interrompu" else "Connexion impossible avec ce réseau")
                    else -> {}
                }
            }
        }
    }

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

    // ── Pendant l'appel ──────────────────────────────────────────────────────
    private fun onConnected() {
        if (connected) { status(clock()); return }
        connected = true
        stopRingback()
        startedAt = System.currentTimeMillis()
        if (video) {
            b.remoteView.visibility = View.VISIBLE
            b.tvAvatar.visibility = View.GONE
            b.whoBox.setPadding(b.whoBox.paddingLeft, 0, b.whoBox.paddingRight, 0)
        }
        tickJob = lifecycleScope.launch {
            while (true) { status(clock() + if (weak) "  ·  Connexion faible" else ""); delay(1000) }
        }
        statsJob = lifecycleScope.launch { while (true) { delay(4000); checkQuality() } }
    }

    /** Débit maximal envoyé (moins de données, appel plus stable sur un réseau faible). */
    private fun limit(sender: org.webrtc.RtpSender?, bps: Int) {
        val s = sender ?: return
        runCatching {
            val p = s.parameters
            p.encodings.forEach { it.maxBitrateBps = bps }
            s.setParameters(p)
        }
    }

    /** « Connexion faible » : aller-retour lent ou paquets perdus (mesuré toutes les 4 s). */
    private fun checkQuality() {
        val peer = pc ?: return
        peer.getStats { report ->
            var rtt = 0.0; var lost = 0L; var recv = 0L
            report.statsMap.values.forEach { st ->
                val m = st.members
                when (st.type) {
                    "candidate-pair" -> if (m["nominated"] == true && m["state"] == "succeeded")
                        (m["currentRoundTripTime"] as? Number)?.let { rtt = it.toDouble() }
                    "inbound-rtp" -> if (m["kind"] == "audio") {
                        lost += (m["packetsLost"] as? Number)?.toLong() ?: 0
                        recv += (m["packetsReceived"] as? Number)?.toLong() ?: 0
                    }
                }
            }
            val dl = lost - lastLost; val dr = recv - lastRecv
            lastLost = lost; lastRecv = recv
            val loss = if (dl + dr > 0) dl.toDouble() / (dl + dr) else 0.0
            val now = rtt > 0.7 || loss > 0.08
            if (now != weak) android.util.Log.i("Calls", "qualité : ${if (now) "connexion faible" else "bonne"} (rtt ${"%.2f".format(rtt)} s, pertes ${"%.0f".format(loss * 100)} %)")
            weak = now
        }
    }

    private fun clock(): String {
        val s = (System.currentTimeMillis() - startedAt) / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun toggleMute() {
        val t = audioTrack ?: return
        muted = !muted
        t.setEnabled(!muted)
        b.btnMute.setImageResource(if (muted) com.socialfeed.app.R.drawable.ic_l_mic_off else com.socialfeed.app.R.drawable.ic_l_mic)
        b.btnMute.contentDescription = if (muted) "Réactiver le micro" else "Couper le micro"
        tint(b.btnMute, muted)
    }

    @Suppress("DEPRECATION")
    private fun setSpeaker(on: Boolean) {
        speaker = on
        callAudio.route(on)
        updateProximity()
        b.btnSpeaker.alpha = 1f
        b.btnSpeaker.contentDescription = if (on) "Haut-parleur activé" else "Haut-parleur"
        tint(b.btnSpeaker, on)
    }

    private fun toggleCamera() {
        val t = videoTrack ?: return switchToVideo()
        camOff = !camOff
        t.setEnabled(!camOff)
        b.localView.visibility = if (camOff) View.INVISIBLE else View.VISIBLE
        b.btnCam.contentDescription = if (camOff) "Rallumer la caméra" else "Couper la caméra"
        tint(b.btnCam, camOff)
    }

    private fun switchCamera() {
        val cap = capturer ?: return
        cap.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) { runOnUiThread { frontCam = isFront; b.localView.setMirror(isFront) } }
            override fun onCameraSwitchError(error: String?) {}
        })
    }

    // ── Fin d'appel ──────────────────────────────────────────────────────────
    /** Raccroche (prévient l'autre personne) puis ferme l'écran. */
    private fun hangup(message: String, reason: String = "", remote: Boolean = true) {
        if (finished) return
        val id = callId
        if (remote && id != null) Calls.bg.launch { runCatching { Calls.hangup(id, reason) } }
        if (!isCaller && id != null) IncomingCalls.cancel(this, id)
        finishWith(message)
    }

    private fun finishWith(message: String) {
        if (finished) return
        finished = true
        callId?.let { IncomingCalls.cancel(this, it) }
        status(message)
        b.controls.visibility = View.GONE
        b.incomingRow.visibility = View.GONE
        b.tvAvatar.visibility = View.VISIBLE
        release()
        b.root.postDelayed({ if (!isFinishing) finish() }, 1600)
    }

    private fun release() {
        stopRingback()
        proximity?.let { runCatching { if (it.isHeld) it.release() } }; proximity = null
        statsJob?.cancel()
        callAudio.stop()
        CallService.stop(this)
        ringTimeout?.cancel(); tickJob?.cancel(); dropJob?.cancel(); watchJob?.cancel()
        if (Calls.activeCallId == callId || Calls.activeCallId == "pending") Calls.activeCallId = null
        remoteWatch?.cancel()
        remoteVideo?.let { runCatching { it.removeSink(remoteSink) } }
        videoTrack?.let { runCatching { it.removeSink(b.localView) } }
        remoteVideo = null
        runCatching { capturer?.stopCapture() }
        capturer?.dispose(); capturer = null
        pc?.dispose(); pc = null
        audioSource?.dispose(); audioSource = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        audioTrack = null; videoTrack = null
        if (renderersReady) {
            b.remoteView.release(); b.localView.release()
            renderersReady = false
        }
        b.remoteView.visibility = View.GONE
        b.localView.visibility = View.GONE
        factory?.dispose(); factory = null
        egl?.release(); egl = null
        @Suppress("DEPRECATION")
        if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
            audio.isSpeakerphoneOn = false
            audio.mode = previousAudioMode
        }
    }

    // ── Écran éteint contre l'oreille (appel vocal, sans haut-parleur) ───────
    private var proximity: android.os.PowerManager.WakeLock? = null

    private fun updateProximity() {
        val want = !finished && !video && !speaker && !callAudio.headset && (isCaller || accepting)
        if (want) {
            if (proximity == null) proximity = runCatching {
                val pm = getSystemService(android.os.PowerManager::class.java)
                if (pm?.isWakeLockLevelSupported(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) == true)
                    pm.newWakeLock(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "SocialFeed:appel") else null
            }.getOrNull()
            proximity?.let { if (!it.isHeld) runCatching { it.acquire(3 * 60 * 60 * 1000L) } }
        } else proximity?.let { runCatching { if (it.isHeld) it.release() } }
    }

    // ── Refuser avec un message ──────────────────────────────────────────────
    private fun declineWithMessage() {
        if (isCaller || finished) return
        val choices = arrayOf("Je te rappelle tout de suite.", "Je ne peux pas parler maintenant.",
            "Je suis occupé(e), écris-moi.", "Écrire un autre message…")
        AlertDialog.Builder(this)
            .setTitle("Refuser avec un message")
            .setItems(choices) { _, which ->
                if (which == choices.lastIndex) {
                    val field = android.widget.EditText(this).apply { hint = "Votre message"; maxLines = 3 }
                    AlertDialog.Builder(this).setTitle("Refuser avec un message").setView(field)
                        .setPositiveButton("Envoyer") { _, _ -> sendAndDecline(field.text.toString()) }
                        .setNegativeButton("Annuler", null).show()
                } else sendAndDecline(choices[which])
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun sendAndDecline(text: String) {
        val gid = groupId
        val clean = text.trim()
        hangup("Appel refusé")
        if (clean.isEmpty() || gid.isEmpty()) return
        Calls.bg.launch {
            runCatching {
                val g = withTimeoutOrNull(8_000) { GroupRepository.group(gid).first { it != null } } ?: return@runCatching
                GroupRepository.send(g, clean, null)
                android.util.Log.i("Calls", "refus avec message envoyé")
            }
        }
    }

    // ── Vidéo en petite fenêtre quand on quitte l'appli ──────────────────────
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if ((video || remoteShown) && connected && !finished && Build.VERSION.SDK_INT >= 26 &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            runCatching {
                enterPictureInPictureMode(android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(9, 16)).build())
                android.util.Log.i("Calls", "vidéo en petite fenêtre")
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val v = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        b.controls.visibility = if (finished) View.GONE else v
        b.whoBox.visibility = v
        if (!camOff && videoTrack != null) b.localView.visibility = v
    }

    // ── Passer de vocal à vidéo pendant l'appel ──────────────────────────────
    private var videoSender: org.webrtc.RtpSender? = null
    @Volatile private var lastRemoteFrame = 0L
    @Volatile private var remoteShown = false
    private var remoteWatch: Job? = null

    /** Vidéo de l'autre personne : affichée dès qu'elle arrive, retirée si elle s'arrête. */
    private val remoteSink = org.webrtc.VideoSink { frame ->
        lastRemoteFrame = System.currentTimeMillis()
        if (!remoteShown) { remoteShown = true; runOnUiThread { showRemoteVideo(true) } }
        b.remoteView.onFrame(frame)
    }

    private fun showRemoteVideo(on: Boolean) {
        if (finished) return
        b.remoteView.visibility = if (on) View.VISIBLE else View.GONE
        b.tvAvatar.visibility = if (on) View.GONE else View.VISIBLE
        if (on && !video) {
            android.util.Log.i("Calls", "l'autre personne a activé sa caméra")
            GroupUi.toast(this, "${otherName.ifBlank { "Votre correspondant" }} a activé sa caméra")
            updateProximity()
        }
        if (on && remoteWatch == null) remoteWatch = lifecycleScope.launch {
            while (true) {
                delay(1000)
                if (remoteShown && !video && System.currentTimeMillis() - lastRemoteFrame > 3000) {
                    remoteShown = false; showRemoteVideo(false)
                }
            }
        }
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) switchToVideo() else GroupUi.toast(this, "Autorisez la caméra pour passer en vidéo")
    }

    private fun switchToVideo() {
        android.util.Log.i("Calls", "demande de passage en vidéo")
        val sender = videoSender ?: run { android.util.Log.w("Calls", "vidéo : pas de canal vidéo"); return GroupUi.toast(this, "Passage en vidéo impossible avec l'appli de votre correspondant") }
        val f = factory ?: run { android.util.Log.w("Calls", "vidéo : pas de WebRTC"); return }
        if (finished || videoTrack != null) { android.util.Log.w("Calls", "vidéo : déjà active ou appel fini"); return }
        if (!hasPermission(Manifest.permission.CAMERA)) { android.util.Log.i("Calls", "vidéo : autorisation caméra demandée"); askCamera.launch(Manifest.permission.CAMERA); return }
        val track = runCatching { startCamera(f) }
            .onFailure { android.util.Log.w("Calls", "vidéo : caméra en erreur : $it") }
            .getOrNull() ?: run { android.util.Log.w("Calls", "vidéo : aucune caméra"); return GroupUi.toast(this, "Caméra indisponible") }
        videoTrack = track
        runCatching { sender.setTrack(track, false) }
        limit(sender, if (lowData) 200_000 else 700_000)
        video = true
        camOff = false
        android.util.Log.i("Calls", "passage en vidéo")
        b.btnCam.contentDescription = "Couper la caméra"
        tint(b.btnCam, false)
        b.btnSwitch.visibility = View.VISIBLE
        b.tvAvatar.visibility = if (remoteShown) View.GONE else View.VISIBLE
        if (!callAudio.headset) setSpeaker(true)
        updateProximity()
        CallService.startOngoing(this, otherName, true)
    }

    override fun onDestroy() {
        // Écran fermé autrement (tâche balayée…) : l'autre personne est prévenue
        if (!finished) {
            callId?.let { id -> Calls.bg.launch { runCatching { Calls.hangup(id) } } }
            finished = true
            release()
        }
        super.onDestroy()
    }

    // ── Affichage ────────────────────────────────────────────────────────────
    private fun showWho() {
        b.tvName.text = otherName.ifBlank { "Appel" }
        b.tvAvatar.text = GroupUi.initials(otherName.ifBlank { "?" })
        b.tvAvatar.background = GroupUi.circle(GroupUi.colorFor(otherId.ifEmpty { otherName }))
    }

    private fun showControls() {
        b.controls.visibility = View.VISIBLE
        // Appel vocal : le bouton caméra sert à passer en vidéo (si l'autre appli le permet)
        b.btnCam.visibility = if (video || videoSender != null) View.VISIBLE else View.GONE
        if (!video) b.btnCam.contentDescription = "Passer en vidéo"
        b.btnSwitch.visibility = if (videoTrack != null) View.VISIBLE else View.GONE
    }

    private fun status(text: String) { b.tvStatus.text = text }

    private fun styleButtons() {
        listOf(b.btnMute, b.btnSpeaker, b.btnCam, b.btnSwitch).forEach { tint(it, false) }
        b.btnHangup.background = GroupUi.circle(0xFFC4342D.toInt())
        b.btnHangup.rotation = 135f
        b.btnDecline.background = GroupUi.circle(0xFFC4342D.toInt())
        b.btnAccept.background = GroupUi.circle(0xFF1F8A5B.toInt())
    }

    private fun tint(v: android.widget.ImageView, on: Boolean) {
        v.imageTintList = android.content.res.ColorStateList.valueOf(if (on) 0xFF1C1C1A.toInt() else 0xFFFFFFFF.toInt())
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (on) 0xFFFFFFFF.toInt() else 0x33FFFFFF)
        }
    }

    private fun startRingback() {
        if (ringback != null) return
        ringback = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) } }.getOrNull()
    }

    private fun stopRingback() {
        ringback?.let { runCatching { it.stopTone(); it.release() } }
        ringback = null
    }

    private fun hasPermission(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun withPermissions(then: () -> Unit) {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
        }.filter { !hasPermission(it) }
        if (needed.isEmpty()) { then(); return }
        afterPermission = then
        askPermissions.launch(needed.toTypedArray())
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }
    }
}
