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
        val title = g.titleFor(myUid)
        if (g.direct) {
            // Conversation privée : initiales colorées de l'autre personne, comme sur son profil
            val other = g.otherOf(myUid)
            b.tvEmoji.text = GroupUi.initials(title)
            b.tvEmoji.textSize = 18f
            b.tvEmoji.setTextColor(0xFFFFFFFF.toInt())
            b.tvEmoji.background = GroupUi.circle(GroupUi.colorFor(other))
        } else {
            b.tvEmoji.text = g.emoji
            b.tvEmoji.textSize = 26f
            b.tvEmoji.background = androidx.core.content.ContextCompat.getDrawable(b.root.context, com.socialfeed.app.R.drawable.bg_emoji_circle)
        }
        b.tvName.text = if (g.isMuted(myUid)) "$title · silencieux" else title
        val lm = g.lastMessage
        b.tvPreview.text = when {
            lm == null || lm.text.isEmpty() -> "Pas encore de message"
            lm.system -> lm.text
            lm.senderId == myUid -> "Vous : ${lm.text}"
            g.direct -> lm.text
            else -> "${lm.senderName.substringBefore(' ')} : ${lm.text}"
        }
        b.tvTime.text = GroupUi.shortWhen(lm?.at ?: g.updatedAt)
        val unread = g.unreadFor(myUid)
        b.tvBadge.visibility = if (unread > 0) View.VISIBLE else View.GONE
        b.tvBadge.text = if (unread > 99) "99+" else unread.toString()
        b.tvTime.setTextColor(b.root.context.getColor(com.socialfeed.app.R.color.text_secondary).let { if (unread > 0) b.root.context.getColor(com.socialfeed.app.R.color.primary) else it })
        b.root.contentDescription = "$title, ${if (unread > 0) "$unread non lus" else "aucun non lu"}"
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
        supportActionBar?.title = "Discussions"
        binding.toolbar.setNavigationOnClickListener { finish() }

        vm = ViewModelProvider(this)[GroupsViewModel::class.java]
        adapter = GroupAdapter(GroupRepository.uid) { openChat(it.id) }
        binding.rvGroups.layoutManager = LinearLayoutManager(this)
        binding.rvGroups.adapter = adapter
        binding.rvGroups.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))

        binding.btnCreateGroup.setOnClickListener { showCreate() }
        binding.btnJoinGroup.setOnClickListener { showJoin() }
        binding.btnNewMessage.setOnClickListener { showNewMessage() }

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

    // « Découvrir » : groupes publics, rejoints sans code
    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menu.add("Appels").apply {
            setIcon(getDrawable(com.socialfeed.app.R.drawable.ic_l_phone)?.mutate()?.apply { setTint(getColor(com.socialfeed.app.R.color.white)) })
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            contentDescription = "Journal des appels"
            setOnMenuItemClickListener { startActivity(android.content.Intent(this@GroupsActivity, com.socialfeed.app.calls.CallLogActivity::class.java)); true }
        }
        menu.add("Découvrir").apply {
            setIcon(getDrawable(com.socialfeed.app.R.drawable.ic_l_users)?.mutate()?.apply { setTint(getColor(com.socialfeed.app.R.color.white)) })
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            contentDescription = "Découvrir les groupes publics"
            setOnMenuItemClickListener { discover(); true }
        }
        return true
    }

    private fun discover() {
        lifecycleScope.launch {
            val list = runCatching { GroupRepository.publicGroups() }.getOrElse {
                GroupUi.toast(this@GroupsActivity, "Impossible de charger les groupes publics"); return@launch
            }
            if (list.isEmpty()) {
                AlertDialog.Builder(this@GroupsActivity).setTitle("Groupes publics")
                    .setMessage("Aucun groupe public pour l'instant.\n\nAdministrateur d'un groupe ? Ouvrez ses infos et touchez « privé » pour le rendre public.")
                    .setPositiveButton("OK", null).show()
                return@launch
            }
            val me = GroupRepository.uid
            AlertDialog.Builder(this@GroupsActivity)
                .setTitle("🌍 Groupes publics")
                .setItems(list.map { g ->
                    "${g.emoji}  ${g.name}\n      ${g.memberIds.size} membres" + if (me in g.memberIds) " · déjà membre" else ""
                }.toTypedArray()) { _, i -> openOrJoin(list[i]) }
                .setNegativeButton("Fermer", null).show()
        }
    }

    private fun openOrJoin(g: Group) {
        if (GroupRepository.uid in g.memberIds) { openChat(g.id); return }
        AlertDialog.Builder(this)
            .setTitle("${g.emoji}  ${g.name}")
            .setMessage((if (g.description.isNotEmpty()) g.description + "\n\n" else "") + "${g.memberIds.size} membres · groupe public")
            .setPositiveButton("Rejoindre") { _, _ ->
                lifecycleScope.launch {
                    runCatching { GroupRepository.joinPublic(g) }
                        .onSuccess { openChat(it) }
                        .onFailure { GroupUi.toast(this@GroupsActivity, GroupUi.errorText(it)) }
                }
            }
            .setNegativeButton("Annuler", null).show()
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

    /** Nouveau message privé : recherche par nom ou @pseudo, puis ouverture de la conversation. */
    private fun showNewMessage() {
        val pad = GroupUi.dp(this, 24)
        val input = EditText(this).apply {
            hint = "Nom ou @pseudo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val results = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, GroupUi.dp(this@GroupsActivity, 8), pad, 0)
            addView(input); addView(results)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Nouveau message")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setNegativeButton("Annuler", null)
            .create()
        var job: kotlinx.coroutines.Job? = null
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                job?.cancel()
                val q = s?.toString().orEmpty()
                job = lifecycleScope.launch {
                    kotlinx.coroutines.delay(300)
                    val users = runCatching { GroupRepository.searchUsers(q) }.getOrDefault(emptyList())
                        .filter { it.uid != GroupRepository.uid }
                    results.removeAllViews()
                    if (q.isNotBlank() && users.isEmpty()) results.addView(android.widget.TextView(this@GroupsActivity).apply {
                        text = "Aucun résultat"; setPadding(0, pad / 2, 0, pad / 2); setTextColor(context.getColor(com.socialfeed.app.R.color.text_secondary))
                    })
                    users.forEach { u ->
                        results.addView(android.widget.TextView(this@GroupsActivity).apply {
                            text = "${u.displayName}  @${u.username}"
                            textSize = 16f
                            setPadding(0, pad / 2, 0, pad / 2)
                            setOnClickListener {
                                lifecycleScope.launch {
                                    runCatching { GroupRepository.openDirect(u.uid, u.displayName) }
                                        .onSuccess { dialog.dismiss(); openChat(it) }
                                        .onFailure { GroupUi.toast(this@GroupsActivity, GroupUi.errorText(it)) }
                                }
                            }
                        })
                    }
                }
            }
        })
        dialog.show()
        input.requestFocus()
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
