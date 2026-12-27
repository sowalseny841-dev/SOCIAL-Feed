package com.socialfeed.app.groups

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.socialfeed.app.databinding.ActivityGroupInfoBinding
import com.socialfeed.app.databinding.ItemMemberBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.socialfeed.app.safety.SafetyUi

class GroupInfoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGroupInfoBinding
    private lateinit var groupId: String
    private var group: Group? = null
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGroupInfoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        groupId = intent.getStringExtra(GroupChatActivity.EXTRA_GROUP_ID) ?: run { finish(); return }
        // Une conversation privée n'a pas de page d'infos : on montre le profil de l'autre personne
        if (groupId.startsWith("dm_")) {
            groupId.removePrefix("dm_").split("_").firstOrNull { it != GroupRepository.uid }
                ?.let { com.socialfeed.app.ui.feed.ProfileActivity.open(this, it) }
            finish(); return
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Infos du groupe"
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnShare.setOnClickListener { group?.let { GroupUi.shareInvite(this, it) } }
        binding.btnCopy.setOnClickListener { group?.let { GroupUi.copy(this, "Invitation", GroupUi.inviteText(it)) } }
        binding.btnNewCode.setOnClickListener { confirmNewCode() }
        binding.btnAddMember.setOnClickListener { showAddMember() }
        binding.btnSettings.setOnClickListener { showSettings() }
        binding.btnMute.setOnClickListener { toggleMute() }
        binding.btnLeave.setOnClickListener { confirmLeave() }
        binding.btnDelete.setOnClickListener { confirmDelete() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GroupRepository.group(groupId).collect { g ->
                    if (g == null) { if (!leaving) finish(); return@collect }
                    group = g
                    render(g)
                }
            }
        }
    }

    private fun render(g: Group) {
        val me = GroupRepository.uid
        val admin = g.isAdmin(me)
        binding.tvEmoji.text = g.emoji
        binding.tvName.text = g.name
        binding.tvDescription.text = g.description
        binding.tvDescription.visibility = if (g.description.isEmpty()) View.GONE else View.VISIBLE
        val n = g.memberIds.size
        binding.tvCount.text = "$n membre${if (n > 1) "s" else ""}" + (if (g.isPublic) " · 🌍 public" else " · 🔒 privé") +
            if (g.onlyAdminsPost) " · mode annonces" else ""
        // Admins : rendre le groupe public (visible dans « Découvrir ») ou privé
        if (admin && !g.direct) {
            binding.tvCount.text = binding.tvCount.text.toString() + "\n" + if (g.isPublic) "Touchez pour rendre le groupe privé" else "Touchez pour rendre le groupe public"
            binding.tvCount.setOnClickListener { askPublic(g) }
        } else binding.tvCount.setOnClickListener(null)
        binding.tvCode.text = InviteCodes.pretty(g.inviteCode)
        binding.tvCode.contentDescription = "Code d'invitation : " + g.inviteCode.toCharArray().joinToString(" ")
        binding.btnNewCode.visibility = if (admin) View.VISIBLE else View.GONE
        binding.btnSettings.visibility = if (admin) View.VISIBLE else View.GONE
        binding.btnDelete.visibility = if (g.ownerId == me) View.VISIBLE else View.GONE
        val muted = g.isMuted(me)
        binding.btnMute.setCompoundDrawablesRelativeWithIntrinsicBounds(if (muted) com.socialfeed.app.R.drawable.ic_l_bell_off else com.socialfeed.app.R.drawable.ic_l_bell, 0, 0, 0)
        binding.btnMute.text = if (muted) "Notifications coupées · touchez pour réactiver"
                               else "Notifications activées · touchez pour couper"
        binding.tvMembersTitle.text = "Membres ($n)"

        // Admins d'abord, puis ordre alphabétique
        val members = g.memberIds.sortedWith(compareBy<String>({ if (g.isAdmin(it)) 0 else if (g.isMod(it)) 1 else 2 }, { g.nameOf(it).lowercase() }))
        binding.membersContainer.removeAllViews()
        members.forEach { uid ->
            val row = ItemMemberBinding.inflate(layoutInflater, binding.membersContainer, false)
            val name = g.nameOf(uid)
            row.tvInitials.text = GroupUi.initials(name)
            row.tvInitials.background = GroupUi.circle(GroupUi.colorFor(uid))
            row.tvMemberName.text = if (uid == me) "$name (vous)" else name
            row.tvRole.visibility = if (g.canModerate(uid)) View.VISIBLE else View.GONE
            row.tvRole.text = if (uid == g.ownerId) "Créateur" else if (g.isAdmin(uid)) "Admin" else "Modérateur"
            row.root.setOnClickListener { memberOptions(g, uid) }
            binding.membersContainer.addView(row.root)
        }
    }

    private fun memberOptions(g: Group, uid: String) {
        val me = GroupRepository.uid
        val name = g.nameOf(uid)
        val role = when {
            uid == g.ownerId -> "Créateur du groupe"
            g.isAdmin(uid) -> "Administrateur"
            g.isMod(uid) -> "Modérateur"
            else -> "Membre"
        }
        if (uid == me) {
            AlertDialog.Builder(this).setTitle("$name (vous)").setMessage(role).setPositiveButton("OK", null).show()
            return
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun act(label: String, f: () -> Unit) = Pair(label, f)
        if (g.isAdmin(me) && uid != g.ownerId) {
            actions += act(if (g.isAdmin(uid)) "Retirer les droits d'administrateur" else "Nommer administrateur") {
                lifecycleScope.launch { runCatching { GroupRepository.toggleAdmin(g, uid) }.onFailure(::fail) }
            }
            if (!g.isAdmin(uid)) actions += act(if (g.isMod(uid)) "Retirer le rôle de modérateur" else "Nommer modérateur") {
                lifecycleScope.launch {
                    runCatching { GroupRepository.toggleMod(g, uid) }
                        .onSuccess { GroupUi.toast(this@GroupInfoActivity, if (g.isMod(uid)) "$name n'est plus modérateur" else "$name est modérateur : il peut supprimer des messages, épingler et retirer des membres") }
                        .onFailure(::fail)
                }
            }
            actions += act("Retirer du groupe") {
                AlertDialog.Builder(this)
                    .setMessage("Retirer $name du groupe ?")
                    .setPositiveButton("Retirer") { _, _ ->
                        lifecycleScope.launch { runCatching { GroupRepository.removeMember(g, uid) }.onFailure(::fail) }
                    }
                    .setNegativeButton("Annuler", null).show()
            }
        }
        // Modérateur : retirer un simple membre
        if (!g.isAdmin(me) && g.isMod(me) && !g.canModerate(uid) && uid != g.ownerId) actions += act("Retirer du groupe") {
            AlertDialog.Builder(this)
                .setMessage("Retirer $name du groupe ?")
                .setPositiveButton("Retirer") { _, _ ->
                    lifecycleScope.launch { runCatching { GroupRepository.removeMember(g, uid) }.onFailure(::fail) }
                }
                .setNegativeButton("Annuler", null).show()
        }
        actions += act("Signaler $name") { SafetyUi.report(this, lifecycleScope, "user", uid, uid, name, groupId = g.id) }
        actions += act("Bloquer $name") { SafetyUi.confirmBlock(this, lifecycleScope, uid, name) }
        AlertDialog.Builder(this).setTitle("$name · $role")
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .show()
    }

    private fun askPublic(g: Group) {
        val toPublic = !g.isPublic
        AlertDialog.Builder(this)
            .setTitle(if (toPublic) "Rendre le groupe public ?" else "Rendre le groupe privé ?")
            .setMessage(if (toPublic) "Tout le monde pourra le trouver dans « Découvrir » et le rejoindre sans code. Les messages restent visibles uniquement par les membres."
                        else "Le groupe disparaîtra de « Découvrir ». Pour le rejoindre, il faudra le code d'invitation.")
            .setPositiveButton(if (toPublic) "Rendre public" else "Rendre privé") { _, _ ->
                lifecycleScope.launch {
                    runCatching { GroupRepository.setPublic(g, toPublic) }
                        .onSuccess { GroupUi.toast(this@GroupInfoActivity, if (toPublic) "Le groupe est public" else "Le groupe est privé") }
                        .onFailure(::fail)
                }
            }
            .setNegativeButton("Annuler", null).show()
    }

    private fun toggleMute() {
        val g = group ?: return
        val mute = !g.isMuted(GroupRepository.uid)
        lifecycleScope.launch {
            runCatching { GroupRepository.setMuted(g.id, mute) }
                .onSuccess { GroupUi.toast(this@GroupInfoActivity, if (mute) "Notifications coupées pour ce groupe" else "Notifications réactivées") }
                .onFailure(::fail)
        }
    }

    /** Recherche par nom d'utilisateur, ajout en un appui. */
    private fun showAddMember() {
        val g = group ?: return
        val pad = GroupUi.dp(this, 20)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, GroupUi.dp(this@GroupInfoActivity, 8), pad, 0) }
        val input = EditText(this).apply { hint = "Nom d'utilisateur (ex. : bob)"; isSingleLine = true }
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tip = TextView(this).apply {
            text = "Plus simple : partagez le code d'invitation, chacun rejoint tout seul."
            textSize = 13f
            setTextColor(context.getColor(com.socialfeed.app.R.color.text_secondary))
            setPadding(0, GroupUi.dp(this@GroupInfoActivity, 12), 0, 0)
        }
        box.addView(input); box.addView(results); box.addView(tip)
        val dialog = AlertDialog.Builder(this).setTitle("Ajouter un membre").setView(box)
            .setNegativeButton("Fermer", null).create()

        var job: Job? = null
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                job?.cancel()
                val q = s?.toString().orEmpty()
                job = lifecycleScope.launch {
                    delay(300)
                    val users = runCatching { GroupRepository.searchUsers(q) }.getOrDefault(emptyList())
                    results.removeAllViews()
                    if (q.isNotBlank() && users.isEmpty()) results.addView(TextView(this@GroupInfoActivity).apply {
                        text = "Aucun résultat"; setPadding(0, pad / 2, 0, pad / 2); setTextColor(context.getColor(com.socialfeed.app.R.color.text_secondary))
                    })
                    users.forEach { u ->
                        val already = u.uid in (group?.memberIds ?: g.memberIds)
                        results.addView(TextView(this@GroupInfoActivity).apply {
                            text = "${u.displayName}  @${u.username}" + if (already) " · déjà membre" else ""
                            textSize = 16f
                            setPadding(0, pad / 2, 0, pad / 2)
                            isEnabled = !already
                            alpha = if (already) 0.5f else 1f
                            setOnClickListener {
                                lifecycleScope.launch {
                                    runCatching { GroupRepository.addMember(group ?: g, u) }
                                        .onSuccess { GroupUi.toast(this@GroupInfoActivity, "${u.displayName} a été ajouté(e)"); dialog.dismiss() }
                                        .onFailure(::fail)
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

    private fun showSettings() {
        val g = group ?: return
        GroupUi.showGroupForm(this, "Modifier le groupe", "Enregistrer", initial = g) { form, dialog ->
            lifecycleScope.launch {
                runCatching { GroupRepository.updateSettings(g, form.name, form.emoji, form.description, form.onlyAdminsPost) }
                    .onSuccess { dialog.dismiss() }
                    .onFailure(::fail)
            }
        }
    }

    private fun confirmNewCode() {
        val g = group ?: return
        AlertDialog.Builder(this)
            .setTitle("Nouveau code ?")
            .setMessage("L'ancien code ne fonctionnera plus. Les membres actuels restent dans le groupe.")
            .setPositiveButton("Générer") { _, _ ->
                lifecycleScope.launch { runCatching { GroupRepository.regenerateInvite(g) }.onFailure(::fail) }
            }
            .setNegativeButton("Annuler", null).show()
    }

    private fun confirmLeave() {
        val g = group ?: return
        val alone = g.memberIds.size <= 1
        AlertDialog.Builder(this)
            .setTitle("Quitter « ${g.name} » ?")
            .setMessage(if (alone) "Vous êtes le dernier membre : le groupe et ses messages seront supprimés." else "Vous ne recevrez plus les messages de ce groupe.")
            .setPositiveButton("Quitter") { _, _ ->
                leaving = true
                lifecycleScope.launch {
                    runCatching { GroupRepository.leave(g) }
                        .onSuccess { closeToList() }
                        .onFailure { leaving = false; fail(it) }
                }
            }
            .setNegativeButton("Annuler", null).show()
    }

    private fun confirmDelete() {
        val g = group ?: return
        AlertDialog.Builder(this)
            .setTitle("Supprimer « ${g.name} » ?")
            .setMessage("Le groupe et tous ses messages seront supprimés définitivement pour tout le monde.")
            .setPositiveButton("Supprimer") { _, _ ->
                leaving = true
                lifecycleScope.launch {
                    runCatching { GroupRepository.deleteGroup(g) }
                        .onSuccess { closeToList() }
                        .onFailure { leaving = false; fail(it) }
                }
            }
            .setNegativeButton("Annuler", null).show()
    }

    /** Revient à la liste des groupes en fermant la discussion. */
    private fun closeToList() {
        startActivity(android.content.Intent(this, GroupsActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun fail(e: Throwable) = GroupUi.toast(this, GroupUi.errorText(e))
}
