package com.socialfeed.app.groups

import android.content.Intent
import android.graphics.Canvas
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
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.safety.SafetyUi

class MessageAdapter(
    private val myUid: String,
    private val maxBubbleWidth: Int,
    private val onLongPress: (GroupMessage) -> Unit,
    private val onQuoteClick: (String) -> Unit
) : ListAdapter<GroupMessage, MessageAdapter.VH>(DIFF) {

    /** Personnes bloquées : leurs messages sont masqués. */
    var blocked: Set<String> = emptySet()
        set(value) { if (field != value) { field = value; notifyDataSetChanged() } }

    class VH(val b: ItemMessageBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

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
        if (hidden) {
            b.quote.visibility = View.GONE
            b.tvText.text = "🙈 Message masqué (personne bloquée)"
            b.tvText.setTextColor(0xFF8696A0.toInt())
            b.tvText.setTypeface(null, android.graphics.Typeface.ITALIC)
        } else if (m.deleted) {
            b.tvText.text = "🚫 Message supprimé"
            b.tvText.setTextColor(0xFF8696A0.toInt())
            b.tvText.setTypeface(null, android.graphics.Typeface.ITALIC)
        } else {
            b.tvText.text = m.text
            b.tvText.setTextColor(0xFF050505.toInt())
            b.tvText.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
        b.tvTime.text = if (m.pending) "🕓" else GroupUi.time(m.createdAt)

        val longPress = View.OnLongClickListener {
            if (m.deleted || (m.senderId in blocked)) return@OnLongClickListener false
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress(m); true
        }
        b.bubble.setOnLongClickListener(longPress)
        b.tvText.setOnLongClickListener(longPress)
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<GroupMessage>() {
            override fun areItemsTheSame(a: GroupMessage, b: GroupMessage) = a.id == b.id
            override fun areContentsTheSame(a: GroupMessage, b: GroupMessage) = a == b
        }
    }
}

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
    private var sending = false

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
        binding.btnCancelReply.setOnClickListener { cancelReply() }
        binding.btnSend.setOnClickListener { send() }
        binding.btnNewMessages.setOnClickListener { scrollToBottom(smooth = true) }
        binding.btnUnpin.setOnClickListener { lifecycleScope.launch { runCatching { GroupRepository.pin(groupId, null) } } }

        val maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        adapter = MessageAdapter(me, maxWidth, ::showMessageActions, ::jumpTo)
        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvMessages.layoutManager = layoutManager
        binding.rvMessages.adapter = adapter
        binding.rvMessages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isNearBottom()) binding.btnNewMessages.visibility = View.GONE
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
                        render(g)
                        GroupRepository.markRead(g)
                        if (created) {
                            intent.removeExtra(EXTRA_JUST_CREATED)
                            showCreatedInvite(g)
                        }
                    }
                }
                launch { Safety.blocked().collect { list -> adapter.blocked = list.map { it.uid }.toSet() } }
                launch {
                    GroupRepository.messages(groupId).collect { list ->
                        val stick = firstLoad || isNearBottom()
                        val lastIsMine = list.lastOrNull()?.senderId == me
                        val grew = list.size > adapter.itemCount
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

    private fun render(g: Group) {
        binding.tvEmoji.text = g.emoji
        binding.tvName.text = g.name
        val n = g.memberIds.size
        binding.tvSubtitle.text = "$n membre${if (n > 1) "s" else ""} · touchez pour les infos"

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
            binding.btnUnpin.visibility = if (g.isAdmin(me)) View.VISIBLE else View.GONE
        }
    }

    private fun send() {
        val g = group ?: return
        val text = binding.etMessage.text.toString().trim()
        if (text.isEmpty() || sending) return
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
                GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(e))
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
    }

    private fun showMessageActions(m: GroupMessage) {
        val g = group ?: return
        val me = GroupRepository.uid
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun act(label: String, f: () -> Unit) = Pair(label, f)
        if (g.canPost(me)) actions += act("↩  Répondre") { startReply(m) }
        actions += act("📋  Copier le texte") { GroupUi.copy(this, "Message", m.text) }
        if (g.isAdmin(me)) actions += act("📌  Épingler en haut") {
            lifecycleScope.launch { runCatching { GroupRepository.pin(groupId, m) }.onFailure { GroupUi.toast(this@GroupChatActivity, GroupUi.errorText(it)) } }
        }
        if (m.senderId == me || g.isAdmin(me)) actions += act("🗑  Supprimer pour tout le monde") {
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
            actions += act("🚩  Signaler") {
                SafetyUi.report(this, lifecycleScope, "message", m.id, m.senderId, m.senderName, m.text, groupId)
            }
            actions += act("⛔  Bloquer ${m.senderName}") {
                SafetyUi.confirmBlock(this, lifecycleScope, m.senderId, m.senderName)
            }
        }
        AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .show()
    }

    private fun startReply(m: GroupMessage) {
        replyTo = m
        binding.tvReplyName.text = if (m.senderId == GroupRepository.uid) "Vous" else m.senderName
        binding.tvReplyText.text = m.text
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
        startActivity(Intent(this, GroupInfoActivity::class.java).putExtra(EXTRA_GROUP_ID, groupId))
    }

    private fun showCreatedInvite(g: Group) {
        AlertDialog.Builder(this)
            .setTitle("🎉 Groupe créé !")
            .setMessage("Invitez vos proches avec ce code :\n\n${InviteCodes.pretty(g.inviteCode)}\n\nIls touchent « Rejoindre » dans l'onglet Groupes et tapent le code.")
            .setPositiveButton("📤 Partager") { _, _ -> GroupUi.shareInvite(this, g) }
            .setNeutralButton("📋 Copier") { _, _ -> GroupUi.copy(this, "Invitation", GroupUi.inviteText(g)) }
            .setNegativeButton("Plus tard", null)
            .show()
    }
}
