package com.socialfeed.app.groups

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.socialfeed.app.R
import com.socialfeed.app.databinding.ActivityGroupChatBinding
import com.socialfeed.app.databinding.ItemMessageBinding
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flatMapLatest
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.safety.SafetyUi

class MessageAdapter(
    private val myUid: String,
    private val maxBubbleWidth: Int,
    private val player: VoicePlayer,
    private val onLongPress: (GroupMessage) -> Unit,
    private val onQuoteClick: (String) -> Unit,
    private val onImageClick: (String) -> Unit,
    private val onOpenMedia: (GroupMessage) -> Unit = {}
) : ListAdapter<GroupMessage, MessageAdapter.VH>(DIFF) {

    /** Discussion (pour les accusés de lecture de mes messages). */
    var group: Group? = null
        set(value) {
            val changed = field?.readAt != value?.readAt || field?.memberIds != value?.memberIds
            field = value
            if (changed) notifyDataSetChanged()
        }

    /** Personnes bloquées : leurs messages sont masqués. */
    var blocked: Set<String> = emptySet()
        set(value) { if (field != value) { field = value; notifyDataSetChanged() } }

    class VH(val b: ItemMessageBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int, payloads: MutableList<Any>) {
        // Mise à jour légère pendant la lecture d'un vocal (bouton, progression)
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_VOICE }) bindAudio(h.b, getItem(position))
        else onBindViewHolder(h, position)
    }

    private fun bindAudio(b: ItemMessageBinding, m: GroupMessage) {
        val active = player.currentId == m.id
        b.btnPlay.setImageResource(if (active && player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        b.btnPlay.contentDescription = if (active && player.isPlaying) "Pause" else "Écouter le message vocal"
        b.btnPlay.alpha = if (active && player.isLoading) 0.5f else 1f
        val dur = if (active && player.durationMs > 0) player.durationMs else m.durationMs
        val pos = if (active) player.positionMs else 0L
        b.audioSeek.progress = if (dur > 0) (pos * 1000 / dur).toInt().coerceIn(0, 1000) else 0
        b.tvAudioTime.text = Media.duration(if (active && pos > 0) pos else dur)
        b.btnPlay.setOnClickListener { player.toggle(m.id, m.mediaUrl) }
        b.audioSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) { player.seekTo(m.id, sb.progress / 1000f) }
        })
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val m = getItem(position)
        val prev = if (position > 0) getItem(position - 1) else null
        val b = h.b
        val ctx = b.root.context

        val newDay = prev == null || GroupUi.dayKey(prev.createdAt) != GroupUi.dayKey(m.createdAt)
        b.tvDay.visibility = if (newDay) View.VISIBLE else View.GONE
        b.tvDay.text = GroupUi.dayLabel(m.createdAt)

        if (m.system) {
            b.tvSystem.visibility = View.VISIBLE
            b.tvSystem.text = m.text
            b.bubble.visibility = View.GONE
            b.root.setOnLongClickListener(null)
            return
        }
        b.tvSystem.visibility = View.GONE
        b.bubble.visibility = View.VISIBLE

        val mine = m.senderId == myUid
        val firstOfRun = newDay || prev == null || prev.system || prev.senderId != m.senderId
        val lp = b.bubble.layoutParams as LinearLayout.LayoutParams
        lp.gravity = if (mine) Gravity.END else Gravity.START
        lp.topMargin = GroupUi.dp(ctx, if (firstOfRun) 8 else 2)
        lp.marginStart = if (mine) GroupUi.dp(ctx, 48) else 0
        lp.marginEnd = if (mine) 0 else GroupUi.dp(ctx, 48)
        b.bubble.layoutParams = lp
        b.bubble.setBackgroundResource(if (mine) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)

        b.tvSender.visibility = if (!mine && firstOfRun) View.VISIBLE else View.GONE
        b.tvSender.text = m.senderName
        b.tvSender.setTextColor(GroupUi.colorFor(m.senderId))

        val reply = m.replyTo
        if (reply != null && !m.deleted) {
            b.quote.visibility = View.VISIBLE
            b.tvQuoteName.text = if (reply.name.isEmpty()) "Message" else reply.name
            b.tvQuoteText.text = reply.text
            b.tvQuoteText.maxWidth = maxBubbleWidth
            b.quote.setOnClickListener { onQuoteClick(reply.id) }
        } else {
            b.quote.visibility = View.GONE
        }

        b.tvText.maxWidth = maxBubbleWidth
        val hidden = !m.system && m.senderId in blocked

        // Photo, ou miniature d'une vidéo
        val videoThumb = if (m.isVideo && !hidden && m.thumb.isNotEmpty())
            runCatching { android.util.Base64.decode(m.thumb, android.util.Base64.DEFAULT) }.getOrNull() else null
        if ((m.isImage || videoThumb != null) && !hidden) {
            b.ivImage.visibility = View.VISIBLE
            Glide.with(b.ivImage).load(if (m.isImage) m.mediaUrl else videoThumb)
                .transform(CenterCrop(), RoundedCorners(GroupUi.dp(ctx, 8)))
                .into(b.ivImage)
            b.ivImage.contentDescription = if (m.isImage) "Photo — touchez pour agrandir" else "Vidéo — touchez pour la lire"
            b.ivImage.setOnClickListener { if (m.isImage) onImageClick(m.mediaUrl) else onOpenMedia(m) }
        } else {
            Glide.with(b.ivImage).clear(b.ivImage)
            b.ivImage.visibility = View.GONE
        }
        // Vidéo ou document : ligne « icône · nom · détails », un appui l'ouvre
        if ((m.isVideo || m.isFile) && !hidden) {
            b.fileRow.visibility = View.VISIBLE
            b.ivFileIcon.setImageResource(if (m.isVideo) R.drawable.ic_l_play else R.drawable.ic_l_file)
            b.tvFileName.text = if (m.isVideo) "Vidéo" else m.fileName.ifBlank { "Document" }
            b.tvFileMeta.text = if (m.isVideo) "${Media.duration(m.durationMs)} · touchez pour lire"
                else "${Media.size(m.fileSize)} · touchez pour ouvrir"
            b.fileRow.contentDescription = if (m.isVideo) "Vidéo de ${Media.duration(m.durationMs)}, touchez pour la lire"
                else "Document ${m.fileName}, ${Media.size(m.fileSize)}, touchez pour l'ouvrir"
            b.fileRow.setOnClickListener { onOpenMedia(m) }
            b.fileRow.setOnLongClickListener { onLongPress(m); true }
        } else {
            b.fileRow.visibility = View.GONE
        }
        // Message vocal
        if (m.isAudio && !hidden) {
            b.audioRow.visibility = View.VISIBLE
            bindAudio(b, m)
        } else {
            b.audioRow.visibility = View.GONE
        }
        // Texte (légende d'une photo ; rien pour un vocal)
        b.tvText.visibility = if (!hidden && !m.deleted && (m.isImage || m.isAudio || m.isVideo || m.isFile) && m.text.isBlank()) View.GONE else View.VISIBLE
        if (hidden) {
            b.quote.visibility = View.GONE
            b.tvText.text = "Message masqué (personne bloquée)"
            b.tvText.setTextColor(b.tvText.context.getColor(com.socialfeed.app.R.color.text_hint))
            b.tvText.setTypeface(null, android.graphics.Typeface.ITALIC)
        } else if (m.deleted) {
            b.tvText.text = "Message supprimé"
            b.tvText.setTextColor(b.tvText.context.getColor(com.socialfeed.app.R.color.text_hint))
            b.tvText.setTypeface(null, android.graphics.Typeface.ITALIC)
        } else {
            b.tvText.text = m.text
            b.tvText.setTextColor(b.tvText.context.getColor(com.socialfeed.app.R.color.text_primary))
            b.tvText.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
        b.tvTime.text = timeWithReceipt(m, b.tvTime.context)
        // Réactions : « ❤️ 2  👍 1 »
        val counts = if (hidden || m.deleted) emptyList() else m.reactionCounts()
        b.tvReactions.visibility = if (counts.isEmpty()) View.GONE else View.VISIBLE
        b.tvReactions.text = counts.joinToString("  ") { (e, n) -> if (n > 1) "$e $n" else e }
        b.tvReactions.contentDescription = counts.joinToString(", ") { (e, n) -> "$n réaction${if (n > 1) "s" else ""} $e" }
        b.tvReactions.setOnClickListener { onLongPress(m) }

        val longPress = View.OnLongClickListener {
            if (m.deleted || (m.senderId in blocked)) return@OnLongClickListener false
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress(m); true
        }
        b.bubble.setOnLongClickListener(longPress)
        b.tvText.setOnLongClickListener(longPress)
        b.ivImage.setOnLongClickListener(longPress)
    }

    /**
     * Heure + accusé pour mes messages : ✓ envoyé, ✓✓ gris reçu par une partie du groupe, ✓✓ vert lu par tous.
     * (Rien sur les messages des autres.)
     */
    private fun timeWithReceipt(m: GroupMessage, ctx: android.content.Context): CharSequence {
        if (m.pending) return "envoi…"
        val time = GroupUi.time(m.createdAt)
        val g = group
        if (m.senderId != myUid || m.system || m.deleted || g == null) return time
        val readers = g.readersOf(myUid, m.createdAt).size
        val all = g.readByAll(myUid, m.createdAt)
        val mark = if (readers == 0) "✓" else "✓✓"
        val color = ctx.getColor(com.socialfeed.app.R.color.text_hint).let { if (all) ctx.getColor(com.socialfeed.app.R.color.secondary) else it }
        return android.text.SpannableString("$time  $mark").apply {
            setSpan(android.text.style.ForegroundColorSpan(color), time.length + 2, length, 0)
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), time.length + 2, length, 0)
        }
    }

    companion object {
        const val PAYLOAD_VOICE = "voice"
        val DIFF = object : DiffUtil.ItemCallback<GroupMessage>() {
            override fun areItemsTheSame(a: GroupMessage, b: GroupMessage) = a.id == b.id
            override fun areContentsTheSame(a: GroupMessage, b: GroupMessage) = a == b
        }
    }
}

/** Envois de photos / vocaux : continuent même après la fermeture de la discussion. */
private val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

class GroupChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_JUST_CREATED = "just_created"
    }

    private lateinit var binding: ActivityGroupChatBinding
    private lateinit var adapter: MessageAdapter
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var groupId: String
    private var group: Group? = null
    private var replyTo: GroupMessage? = null
    private var firstLoad = true
    /** Les 40 derniers messages (avant : 300 à chaque ouverture) ; les précédents en remontant tout en haut. */
    private val msgLimit = kotlinx.coroutines.flow.MutableStateFlow(40L)
    private var loadingOlder = false
    private var sending = false

    // Photos et messages vocaux
    private lateinit var player: VoicePlayer
    private val recorder by lazy { VoiceRecorder(applicationContext) }
    private val recHandler = Handler(Looper.getMainLooper())
    private var uploads = 0

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (contentResolver.getType(uri)?.startsWith("video/") == true) prepareVideo(uri) else preparePhoto(uri)
    }
    private val pickDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) prepareDoc(uri)
    }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording()
        else GroupUi.toast(this, "Autorisez le micro pour envoyer des messages vocaux")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGroupChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        groupId = intent.getStringExtra(EXTRA_GROUP_ID) ?: run { finish(); return }
        val me = GroupRepository.uid
        if (me.isEmpty()) { finish(); return }

        binding.btnBack.setOnClickListener { finish() }
        binding.headerInfo.setOnClickListener { openInfo() }
        binding.btnInvite.setOnClickListener { group?.let { GroupUi.shareInvite(this, it) } }
        binding.btnCall.setOnClickListener { group?.let { startCall(it, false) } }
        binding.btnVideo.setOnClickListener { group?.let { startCall(it, true) } }
        binding.btnCancelReply.setOnClickListener { cancelReply() }
        binding.btnSend.setOnClickListener { send() }
        binding.btnNewMessages.setOnClickListener { scrollToBottom(smooth = true) }
        binding.btnUnpin.setOnClickListener { lifecycleScope.launch { runCatching { GroupRepository.pin(groupId, null) } } }

        binding.btnAttach.setOnClickListener {
            if (!com.socialfeed.app.services.Features.STORAGE) {
                pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setItems(arrayOf("Photo ou vidéo", "Document (PDF, Word, Excel…)")) { _, i ->
                    if (i == 0) pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    else pickDoc.launch(Media.DOC_TYPES)
                }
                .show()
        }
        binding.btnMic.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
            else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
        binding.btnRecCancel.setOnClickListener { cancelRecording() }
        binding.btnRecSend.setOnClickListener { sendRecording() }
        binding.etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val has = !s.isNullOrBlank()
                group?.let { GroupRepository.setTyping(it, has) }
                binding.btnSend.visibility = if (has) View.VISIBLE else View.GONE
                binding.btnMic.visibility = if (has) View.GONE else View.VISIBLE
            }
        })

        player = VoicePlayer(onError = { GroupUi.toast(this, it) }) { id ->
            val pos = adapter.currentList.indexOfFirst { it.id == id }
            if (pos >= 0) adapter.notifyItemChanged(pos, MessageAdapter.PAYLOAD_VOICE)
        }
        val maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        adapter = MessageAdapter(me, maxWidth, player, ::showMessageActions, ::jumpTo, ::showFullImage, ::openMedia)
        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvMessages.layoutManager = layoutManager
        binding.rvMessages.adapter = adapter
        binding.rvMessages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isNearBottom()) binding.btnNewMessages.visibility = View.GONE
                if (dy < 0 && !rv.canScrollVertically(-1) && !loadingOlder && adapter.itemCount >= msgLimit.value) {
                    loadingOlder = true
                    android.util.Log.i("Economies", "messages précédents demandés")
                    msgLimit.value += 40
                }
            }
        })
        attachSwipeToReply()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    GroupRepository.group(groupId).collect { g ->
                        if (g == null) {
                            GroupUi.toast(this@GroupChatActivity, "Vous ne faites plus partie de ce groupe")
                            finish(); return@collect
                        }
                        val created = group == null && intent.getBooleanExtra(EXTRA_JUST_CREATED, false)
                        group = g
                        adapter.group = g
                        render(g)
                        GroupRepository.markRead(g)
                        if (created) {
                            intent.removeExtra(EXTRA_JUST_CREATED)
                            showCreatedInvite(g)
                        }
                    }
                }
                launch { Safety.blocked().collect { list -> adapter.blocked = list.map { it.uid }.toSet() } }
                launch { GroupRepository.typing(groupId).collect { onTypingSignals(it) } }
                launch {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    msgLimit.flatMapLatest { GroupRepository.messages(groupId, it) }.collect { list ->
                        val older = loadingOlder && list.size > adapter.itemCount
                        loadingOlder = false
                        val stick = !older && (firstLoad || isNearBottom())
                        val lastIsMine = !older && list.lastOrNull()?.senderId == me
                        val grew = !older && list.size > adapter.itemCount
                        adapter.submitList(list) {
                            if (stick || lastIsMine) scrollToBottom(smooth = !firstLoad)
                            else if (grew) binding.btnNewMessages.visibility = View.VISIBLE
                            firstLoad = false
                        }
                    }
                }
            }
        }
    }

    /** Conversation privée : appel à deux ; groupe : appel de groupe (jusqu'à 6). */
    private fun startCall(g: Group, video: Boolean) {
        if (g.direct) com.socialfeed.app.calls.CallActivity.start(this, g, video)
        else com.socialfeed.app.calls.GroupCallActivity.start(this, g.id, video)
    }

    private fun render(g: Group) {
        val myUid = GroupRepository.uid
        binding.tvName.text = g.titleFor(myUid)
        binding.btnInvite.visibility = if (g.direct) View.GONE else View.VISIBLE
        // Appels pour tous (groupe : appel de groupe) ; « Inviter » devient une simple icône pour laisser la place
        binding.btnCall.visibility = View.VISIBLE
        binding.btnVideo.visibility = View.VISIBLE
        binding.btnCall.contentDescription = if (g.direct) "Appel vocal" else "Appel de groupe"
        binding.btnVideo.contentDescription = if (g.direct) "Appel vidéo" else "Appel vidéo de groupe"
        if (!g.direct) {
            binding.btnInvite.text = ""
            binding.btnInvite.contentDescription = "Inviter"
            binding.btnInvite.compoundDrawablePadding = 0
        }
        if (g.direct) {
            binding.tvEmoji.text = GroupUi.initials(g.titleFor(myUid))
            binding.tvEmoji.textSize = 15f
            binding.tvEmoji.setTextColor(0xFFFFFFFF.toInt())
            binding.tvEmoji.background = GroupUi.circle(GroupUi.colorFor(g.otherOf(myUid)))
            normalSubtitle = "Message privé · voir le profil"
        } else {
            binding.tvEmoji.text = g.emoji
            val n = g.memberIds.size
            normalSubtitle = "$n membre${if (n > 1) "s" else ""} · touchez pour les infos"
        }
        showTyping()

        val me = GroupRepository.uid
        val canPost = g.canPost(me)
        binding.composer.visibility = if (canPost) View.VISIBLE else View.GONE
        binding.tvLocked.visibility = if (canPost) View.GONE else View.VISIBLE
        if (!canPost) cancelReply()

        val pin = g.pinned
        binding.pinnedBar.visibility = if (pin != null) View.VISIBLE else View.GONE
        if (pin != null) {
            binding.tvPinned.text = if (pin.name.isNotEmpty()) "${pin.name} : ${pin.text}" else pin.text
            binding.pinnedBar.setOnClickListener { jumpTo(pin.id) }
            binding.btnUnpin.visibility = if (g.canModerate(me)) View.VISIBLE else View.GONE
        }
    }

    private fun send() {
        val g = group ?: return
        val text = binding.etMessage.text.toString().trim()
        if (text.isEmpty() || sending) return
        GroupRepository.setTyping(g, false)
        sending = true
        binding.btnSend.isEnabled = false
        val reply = replyTo
        // Le champ est vidé tout de suite : le message apparaît instantanément (écriture locale Firestore)
        binding.etMessage.setText("")
        cancelReply()
        lifecycleScope.launch {
            try {
                GroupRepository.send(g, text, reply)
            } catch (e: Exception) {
                binding.etMessage.setText(text)
                binding.etMessage.setSelection(text.length)
                val denied = (e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code ==
                    com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
                if (!denied) com.socialfeed.app.services.Crash.log("chat:send", e)
                GroupUi.toast(this@GroupChatActivity,
                    if (denied && g.direct) "Cette personne ne reçoit pas vos messages." else GroupUi.errorText(e))
            } finally {
                sending = false
                binding.btnSend.isEnabled = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        GroupNotifications.openGroupId = groupId
        GroupNotifications.clear(this, groupId)
    }

    override fun onPause() {
        super.onPause()
        if (GroupNotifications.openGroupId == groupId) GroupNotifications.openGroupId = null
        player.stop()
    }

    // ── « … est en train d'écrire » ─────────────────────────────────────────
    private var normalSubtitle = ""
    /** uid → (prénom, heure locale de réception du dernier signal) : l'heure du téléphone peut être fausse */
    private val typers = mutableMapOf<String, Pair<String, Long>>()
    private val lastSignal = mutableMapOf<String, com.google.firebase.Timestamp>()
    private val typingTick = object : Runnable {
        override fun run() { showTyping(); recHandler.postDelayed(this, 1500) }
    }

    private fun onTypingSignals(map: Map<String, Pair<String, com.google.firebase.Timestamp>>) {
        val now = System.currentTimeMillis()
        typers.keys.retainAll(map.keys)
        for ((uid, v) in map) if (lastSignal[uid] != v.second) {
            lastSignal[uid] = v.second
            typers[uid] = v.first to now
        }
        showTyping()
    }

    /** Sous-titre : « Moussa écrit… » tant qu'un signal a moins de 6 s, sinon le texte habituel. */
    private fun showTyping() {
        val now = System.currentTimeMillis()
        val names = typers.values.filter { now - it.second < 6000 }.map { it.first.substringBefore(' ') }
        val g = group
        val text = when {
            names.isEmpty() -> null
            g?.direct == true -> "écrit…"
            names.size == 1 -> "${names[0]} écrit…"
            names.size == 2 -> "${names[0]} et ${names[1]} écrivent…"
            else -> "${names.size} personnes écrivent…"
        }
        binding.tvSubtitle.text = text ?: normalSubtitle
        // En-tête vert : blanc pendant la frappe, vert très clair sinon
        binding.tvSubtitle.setTextColor(if (text != null) 0xFFFFFFFF.toInt() else 0xFFE3F0EA.toInt())
    }

    override fun onStart() {
        super.onStart()
        recHandler.post(typingTick)
    }

    override fun onStop() {
        super.onStop()
        recHandler.removeCallbacks(typingTick)
        group?.let { GroupRepository.setTyping(it, false) }
        // Appel entrant, écran éteint… : l'enregistrement en cours est abandonné
        if (recorder.isRecording) cancelRecording()
    }

    // ── Photos ───────────────────────────────────────────────────────────────
    private fun preparePhoto(uri: Uri) {
        val g = group ?: return
        lifecycleScope.launch {
            val bytes = try {
                Media.compressImage(this@GroupChatActivity, uri)
            } catch (e: Exception) {
                GroupUi.toast(this@GroupChatActivity, "Impossible d'ouvrir cette photo"); return@launch
            }
            confirmPhoto(g, bytes)
        }
    }

    /** Aperçu + légende avant l'envoi (la légende reprend le texte déjà tapé). */
    private fun confirmPhoto(g: Group, bytes: ByteArray) {
        val pad = GroupUi.dp(this, 16)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }
        val preview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = GroupUi.dp(this@GroupChatActivity, 360)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Photo à envoyer"
        }
        Glide.with(this).load(bytes).into(preview)
        val caption = EditText(this).apply {
            hint = "Ajouter une légende…"
            setText(binding.etMessage.text.toString().trim())
            maxLines = 3
        }
        box.addView(preview); box.addView(caption)
        AlertDialog.Builder(this)
            .setView(box)
            .setPositiveButton("Envoyer") { _, _ ->
                val text = caption.text.toString()
                if (text.isNotBlank() && text.trim() == binding.etMessage.text.toString().trim()) binding.etMessage.setText("")
                upload(g, TYPE_IMAGE, bytes, "image/jpeg", "jpg", text, 0, "Envoi de la photo…")
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun showFullImage(url: String) {
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Photo — touchez pour fermer"
            setOnClickListener { d.dismiss() }
        }
        d.setContentView(iv)
        Glide.with(this).load(url).into(iv)
        d.show()
    }

    // ── Messages vocaux ──────────────────────────────────────────────────────
    private val recTick = object : Runnable {
        override fun run() {
            binding.tvRecTime.text = Media.duration(recorder.elapsedMs)
            if (recorder.isRecording) recHandler.postDelayed(this, 250)
        }
    }

    private fun startRecording() {
        if (group == null || recorder.isRecording) return
        player.stop()
        try {
            recorder.start { runOnUiThread { sendRecording() } }
        } catch (e: Exception) {
            GroupUi.toast(this, "Micro indisponible"); return
        }
        binding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        binding.composer.visibility = View.GONE
        binding.recordBar.visibility = View.VISIBLE
        binding.recDot.startAnimation(AlphaAnimation(1f, 0.2f).apply {
            duration = 500; repeatMode = Animation.REVERSE; repeatCount = Animation.INFINITE
        })
        recHandler.post(recTick)
    }

    private fun hideRecordBar() {
        recHandler.removeCallbacks(recTick)
        binding.recDot.clearAnimation()
        binding.recordBar.visibility = View.GONE
        binding.composer.visibility = if (group?.canPost(GroupRepository.uid) == true) View.VISIBLE else View.GONE
    }

    private fun cancelRecording() {
        recorder.cancel()
        hideRecordBar()
    }

    private fun sendRecording() {
        val g = group
        val result = recorder.stop()
        hideRecordBar()
        if (g == null) { result?.first?.delete(); return }
        if (result == null) { GroupUi.toast(this, "Message trop court : touchez le micro, parlez, puis Envoyer"); return }
        val (file, duration) = result
        val bytes = file.readBytes()
        file.delete()
        upload(g, TYPE_AUDIO, bytes, "audio/mp4", "m4a", "", duration, "Envoi du message vocal…")
    }

    /**
     * L'envoi continue même si l'on quitte la discussion (portée indépendante de l'écran).
     */
    private fun upload(g: Group, type: String, bytes: ByteArray, contentType: String, ext: String,
                       caption: String, durationMs: Long, label: String, extra: Map<String, Any> = emptyMap()) {
        val reply = replyTo
        cancelReply()
        uploads++
        binding.tvUploading.text = "⏫ $label"
        binding.tvUploading.visibility = View.VISIBLE
        val appCtx = applicationContext
        uploadScope.launch {
            try {
                GroupRepository.sendMedia(g, type, bytes, contentType, ext, caption, durationMs, reply, extra)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { GroupUi.toast(appCtx, "Échec de l'envoi : " + GroupUi.errorText(e)) }
            } finally {
                withContext(Dispatchers.Main) {
                    uploads--
                    if (!isDestroyed && uploads <= 0) binding.tvUploading.visibility = View.GONE
                }
            }
        }
    }

    /** Vidéo choisie : vérifications (type, 3 min, 25 Mo), miniature, confirmation puis envoi. */
    private fun prepareVideo(uri: android.net.Uri) {
        val g = group ?: return
        lifecycleScope.launch {
            try {
                val picked = Media.readPicked(this@GroupChatActivity, uri)
                if (picked.mime !in Media.VIDEO_TYPES) throw GroupRepository.GroupException("Format vidéo non pris en charge (MP4 conseillé)")
                val (duration, thumb) = Media.videoInfo(this@GroupChatActivity, uri)
                if (duration > MAX_VIDEO_MS) throw GroupRepository.GroupException("Vidéo trop longue : 3 minutes au maximum")
                AlertDialog.Builder(this@GroupChatActivity)
                    .setMessage("Envoyer cette vidéo (${Media.duration(duration)}, ${Media.size(picked.bytes.size.toLong())}) ?")
                    .setPositiveButton("Envoyer") { _, _ ->
                        upload(g, TYPE_VIDEO, picked.bytes, picked.mime, picked.ext, "", duration, "Envoi de la vidéo…",
                            if (thumb.isNotEmpty()) mapOf("thumb" to thumb) else emptyMap())
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            } catch (e: Exception) {
                GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(e))
            }
        }
    }

    /** Document choisi : confirmation avec nom et taille, puis envoi. */
    private fun prepareDoc(uri: android.net.Uri) {
        val g = group ?: return
        lifecycleScope.launch {
            try {
                val picked = Media.readPicked(this@GroupChatActivity, uri)
                if (picked.mime !in Media.DOC_TYPES) throw GroupRepository.GroupException("Type de document non pris en charge")
                val name = picked.name.take(200)
                AlertDialog.Builder(this@GroupChatActivity)
                    .setMessage("Envoyer « $name » (${Media.size(picked.bytes.size.toLong())}) ?")
                    .setPositiveButton("Envoyer") { _, _ ->
                        upload(g, TYPE_FILE, picked.bytes, picked.mime, picked.ext, "", 0, "Envoi du document…",
                            mapOf("fileName" to name, "fileSize" to picked.bytes.size.toLong(), "mime" to picked.mime))
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            } catch (e: Exception) {
                GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(e))
            }
        }
    }

    /** Vidéo : lecture plein écran ; document : téléchargement (notification pour l'ouvrir). */
    private fun openMedia(m: GroupMessage) {
        if (m.isVideo) playVideo(m.mediaUrl) else if (m.isFile) downloadFile(m)
    }

    private fun playVideo(url: String) {
        val video = android.widget.VideoView(this)
        val box = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(video, android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER))
        }
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(box)
        video.setMediaController(android.widget.MediaController(this).also { it.setAnchorView(video) })
        video.setVideoURI(android.net.Uri.parse(url))
        video.setOnPreparedListener { video.start() }
        video.setOnErrorListener { _, _, _ ->
            GroupUi.toast(this, if (com.socialfeed.app.services.Net.isOnline) "Lecture impossible" else "Pas de connexion")
            dialog.dismiss(); true
        }
        dialog.setOnDismissListener { video.stopPlayback() }
        dialog.show()
    }

    private fun downloadFile(m: GroupMessage) {
        val name = m.fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "document" }
        val dm = getSystemService(android.app.DownloadManager::class.java) ?: return
        runCatching {
            dm.enqueue(android.app.DownloadManager.Request(android.net.Uri.parse(m.mediaUrl))
                .setTitle(name)
                .setMimeType(m.mime.ifBlank { "application/octet-stream" })
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, android.os.Environment.DIRECTORY_DOWNLOADS, name))
        }.onSuccess { GroupUi.toast(this, "Téléchargement de « $name »… touchez la notification pour l'ouvrir") }
            .onFailure { GroupUi.toast(this, "Téléchargement impossible") }
    }

    private fun showMessageActions(m: GroupMessage) {
        val g = group ?: return
        val me = GroupRepository.uid
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun act(label: String, f: () -> Unit) = Pair(label, f)
        if (g.canPost(me)) actions += act("Répondre") { startReply(m) }
        if (m.text.isNotBlank()) actions += act("Copier le texte") { GroupUi.copy(this, "Message", m.text) }
        if (m.isImage) actions += act("Voir la photo") { showFullImage(m.mediaUrl) }
        if (m.senderId == me && !g.direct && !m.pending) actions += act("Lu par…") { showReaders(g, m) }
        if (g.canModerate(me)) actions += act("Épingler en haut") {
            lifecycleScope.launch { runCatching { GroupRepository.pin(groupId, m) }.onFailure { GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(it)) } }
        }
        if (m.senderId == me || g.canModerate(me)) actions += act("Supprimer pour tout le monde") {
            AlertDialog.Builder(this)
                .setMessage("Supprimer ce message pour tout le monde ?")
                .setPositiveButton("Supprimer") { _, _ ->
                    lifecycleScope.launch {
                        runCatching { GroupRepository.deleteMessage(groupId, m.id) }
                            .onFailure { GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(it)) }
                    }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }
        if (m.senderId != me && m.senderId.isNotEmpty()) {
            actions += act("Signaler") {
                SafetyUi.report(this, lifecycleScope, "message", m.id, m.senderId, m.senderName, m.preview(), groupId)
            }
            actions += act("Bloquer ${m.senderName}") {
                SafetyUi.confirmBlock(this, lifecycleScope, m.senderId, m.senderName)
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .create()
        // Ligne de réactions en haut du menu (comme sur WhatsApp) ; toucher sa réaction la retire
        if (!m.system && !m.deleted && !m.pending) dialog.setCustomTitle(reactionRow(m) { dialog.dismiss() })
        dialog.show()
    }

    private fun reactionRow(m: GroupMessage, done: () -> Unit): View {
        val mine = m.reactions[GroupRepository.uid]
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(GroupUi.dp(context, 12), GroupUi.dp(context, 14), GroupUi.dp(context, 12), GroupUi.dp(context, 6))
        }
        for (e in REACTIONS) {
            row.addView(TextView(this).apply {
                text = e
                textSize = 26f
                gravity = android.view.Gravity.CENTER
                val size = GroupUi.dp(context, 46)
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply { marginStart = GroupUi.dp(context, 2); marginEnd = GroupUi.dp(context, 2) }
                if (e == mine) background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(getColor(R.color.primary_soft))
                }
                contentDescription = if (e == mine) "Retirer la réaction $e" else "Réagir $e"
                setOnClickListener {
                    done()
                    lifecycleScope.launch {
                        runCatching { GroupRepository.react(groupId, m.id, if (e == mine) null else e) }
                            .onFailure { GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(it)) }
                    }
                }
            })
        }
        return row
    }

    /** Groupe : qui a lu mon message, qui ne l'a pas encore lu. */
    private fun showReaders(g: Group, m: GroupMessage) {
        val readers = g.readersOf(m.senderId, m.createdAt)
        val others = g.memberIds.filter { it != m.senderId }
        val notYet = others - readers.toSet()
        val text = buildString {
            append("Lu par (${readers.size}/${others.size})\n")
            append(if (readers.isEmpty()) "personne pour l'instant" else readers.joinToString("\n") { "• " + g.nameOf(it) })
            if (notYet.isNotEmpty()) {
                append("\n\nPas encore lu\n")
                append(notYet.joinToString("\n") { "• " + g.nameOf(it) })
            }
        }
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun startReply(m: GroupMessage) {
        replyTo = m
        binding.tvReplyName.text = if (m.senderId == GroupRepository.uid) "Vous" else m.senderName
        binding.tvReplyText.text = m.preview()
        binding.replyBar.visibility = View.VISIBLE
        binding.etMessage.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(binding.etMessage, 0)
    }

    private fun cancelReply() {
        replyTo = null
        binding.replyBar.visibility = View.GONE
    }

    /** Glisser un message vers la droite pour y répondre. */
    private fun attachSwipeToReply() {
        val cb = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder) = false
            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return 0
                val m = adapter.currentList.getOrNull(pos) ?: return 0
                val canPost = group?.canPost(GroupRepository.uid) == true
                return if (m.system || m.deleted || !canPost) 0 else ItemTouchHelper.RIGHT
            }
            override fun getSwipeThreshold(vh: RecyclerView.ViewHolder) = 0.25f
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                adapter.currentList.getOrNull(pos)?.let { startReply(it) }
                adapter.notifyItemChanged(pos) // remet la bulle en place
            }
            override fun onChildDraw(c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float, state: Int, active: Boolean) {
                // Déplacement limité : la bulle glisse légèrement puis revient
                super.onChildDraw(c, rv, vh, dX.coerceAtMost(GroupUi.dp(this@GroupChatActivity, 90).toFloat()), dY, state, active)
            }
        }
        ItemTouchHelper(cb).attachToRecyclerView(binding.rvMessages)
    }

    private fun jumpTo(messageId: String) {
        val pos = adapter.currentList.indexOfFirst { it.id == messageId }
        if (pos < 0) { GroupUi.toast(this, "Message trop ancien ou supprimé"); return }
        binding.rvMessages.smoothScrollToPosition(pos)
        binding.rvMessages.postDelayed({
            layoutManager.findViewByPosition(pos)?.let { v ->
                v.animate().alpha(0.3f).setDuration(200).withEndAction { v.animate().alpha(1f).setDuration(400).start() }.start()
            }
        }, 400)
    }

    private fun isNearBottom(): Boolean {
        val last = layoutManager.findLastVisibleItemPosition()
        return last == RecyclerView.NO_POSITION || last >= adapter.itemCount - 2
    }

    private fun scrollToBottom(smooth: Boolean) {
        val last = adapter.itemCount - 1
        if (last < 0) return
        if (smooth) binding.rvMessages.smoothScrollToPosition(last) else binding.rvMessages.scrollToPosition(last)
        binding.btnNewMessages.visibility = View.GONE
    }

    private fun openInfo() {
        // En privé, les « infos » sont le profil de l'autre personne
        group?.takeIf { it.direct }?.let { com.socialfeed.app.ui.feed.ProfileActivity.open(this, it.otherOf(GroupRepository.uid)); return }
        startActivity(Intent(this, GroupInfoActivity::class.java).putExtra(EXTRA_GROUP_ID, groupId))
    }

    private fun showCreatedInvite(g: Group) {
        AlertDialog.Builder(this)
            .setTitle("Groupe créé")
            .setMessage("Invitez vos proches avec ce code :\n\n${InviteCodes.pretty(g.inviteCode)}\n\nIls touchent « Rejoindre » dans l'onglet Groupes et tapent le code.")
            .setPositiveButton("Partager") { _, _ -> GroupUi.shareInvite(this, g) }
            .setNeutralButton("Copier") { _, _ -> GroupUi.copy(this, "Invitation", GroupUi.inviteText(g)) }
            .setNegativeButton("Plus tard", null)
            .show()
    }
}
