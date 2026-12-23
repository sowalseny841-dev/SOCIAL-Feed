package com.socialfeed.app.groups

import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.socialfeed.app.databinding.ActivityGroupsBinding
import com.socialfeed.app.databinding.ItemGroupBinding
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class GroupsViewModel : ViewModel() {
    /** null = chargement en cours */
    val groups: StateFlow<List<Group>?> =
        GroupRepository.myGroups().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
}

class GroupAdapter(
    private val myUid: String,
    private val onClick: (Group) -> Unit
) : ListAdapter<Group, GroupAdapter.VH>(DIFF) {

    class VH(val b: ItemGroupBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val g = getItem(position)
        val b = h.b
        b.tvEmoji.text = g.emoji
        b.tvName.text = if (g.isMuted(myUid)) "${g.name} 🔕" else g.name
        val lm = g.lastMessage
        b.tvPreview.text = when {
            lm == null || lm.text.isEmpty() -> "Aucun message — dites bonjour 👋"
            lm.system -> lm.text
            lm.senderId == myUid -> "Vous : ${lm.text}"
            else -> "${lm.senderName.substringBefore(' ')} : ${lm.text}"
        }
        b.tvTime.text = GroupUi.shortWhen(lm?.at ?: g.updatedAt)
        val unread = g.unreadFor(myUid)
        b.tvBadge.visibility = if (unread > 0) View.VISIBLE else View.GONE
        b.tvBadge.text = if (unread > 99) "99+" else unread.toString()
        b.tvTime.setTextColor(if (unread > 0) 0xFF1877F2.toInt() else 0xFF65676B.toInt())
        b.root.contentDescription = "${g.name}, ${if (unread > 0) "$unread non lus" else "aucun non lu"}"
        b.root.setOnClickListener { onClick(g) }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<Group>() {
            override fun areItemsTheSame(a: Group, b: Group) = a.id == b.id
            override fun areContentsTheSame(a: Group, b: Group) = a == b
        }
    }
}

class GroupsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGroupsBinding
    private lateinit var vm: GroupsViewModel
    private lateinit var adapter: GroupAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGroupsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (GroupRepository.uid.isEmpty()) { finish(); return }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Groupes"
        binding.toolbar.setNavigationOnClickListener { finish() }

        vm = ViewModelProvider(this)[GroupsViewModel::class.java]
        adapter = GroupAdapter(GroupRepository.uid) { openChat(it.id) }
        binding.rvGroups.layoutManager = LinearLayoutManager(this)
        binding.rvGroups.adapter = adapter
        binding.rvGroups.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))

        binding.btnCreateGroup.setOnClickListener { showCreate() }
        binding.btnJoinGroup.setOnClickListener { showJoin() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.groups.collect { list ->
                    binding.progress.visibility = if (list == null) View.VISIBLE else View.GONE
                    adapter.submitList(list ?: emptyList())
                    binding.emptyState.visibility = if (list != null && list.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun openChat(id: String, justCreated: Boolean = false) {
        startActivity(Intent(this, GroupChatActivity::class.java)
            .putExtra(GroupChatActivity.EXTRA_GROUP_ID, id)
            .putExtra(GroupChatActivity.EXTRA_JUST_CREATED, justCreated))
    }

    private fun showCreate() {
        GroupUi.showGroupForm(this, "Nouveau groupe", "Créer") { form, dialog ->
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            lifecycleScope.launch {
                try {
                    val id = GroupRepository.createGroup(form.name, form.emoji, form.description)
                    dialog.dismiss()
                    openChat(id, justCreated = true)
                } catch (e: Exception) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    GroupUi.toast(this@GroupsActivity, GroupUi.errorText(e))
                }
            }
        }
    }

    /** Rejoindre : le code est pré-rempli s'il se trouve dans le presse-papiers (message d'invitation copié). */
    private fun showJoin() {
        val pad = GroupUi.dp(this, 24)
        val input = EditText(this).apply {
            hint = "ABCD-2345"
            textSize = 24f
            letterSpacing = 0.1f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(40), InputFilter.AllCaps())
            InviteCodes.extract(GroupUi.clipboardText(this@GroupsActivity))?.let { setText(InviteCodes.pretty(it)) }
        }
        val box = FrameLayout(this).apply { setPadding(pad, GroupUi.dp(this@GroupsActivity, 8), pad, 0); addView(input) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Rejoindre un groupe")
            .setMessage("Tapez le code reçu (ou collez tout le message d'invitation).")
            .setView(box)
            .setPositiveButton("Continuer", null)
            .setNegativeButton("Annuler", null)
            .create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ok.setOnClickListener {
                ok.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val invite = GroupRepository.previewInvite(input.text.toString())
                        dialog.dismiss()
                        confirmJoin(invite)
                    } catch (e: Exception) {
                        ok.isEnabled = true
                        input.error = GroupUi.errorText(e)
                    }
                }
            }
        }
        dialog.show()
        input.requestFocus()
    }

    private fun confirmJoin(invite: GroupRepository.InvitePreview) {
        AlertDialog.Builder(this)
            .setTitle("${invite.emoji}  ${invite.name}")
            .setMessage("Vous êtes invité(e) à rejoindre ce groupe.")
            .setPositiveButton("Rejoindre") { _, _ ->
                lifecycleScope.launch {
                    try {
                        openChat(GroupRepository.join(invite))
                    } catch (e: Exception) {
                        GroupUi.toast(this@GroupsActivity, GroupUi.errorText(e))
                    }
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }
}
