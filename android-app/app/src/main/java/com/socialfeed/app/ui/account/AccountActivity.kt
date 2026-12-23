package com.socialfeed.app.ui.account

import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.firestore.FirebaseFirestore
import com.socialfeed.app.databinding.ActivityAccountBinding
import com.socialfeed.app.databinding.ItemMemberBinding
import com.socialfeed.app.social.Social
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.safety.BlockedUser
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.services.Push
import com.socialfeed.app.ui.auth.AuthActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/** Profil et compte : notifications, personnes bloquées, déconnexion, suppression du compte. */
class AccountActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAccountBinding
    private val auth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val user = auth.currentUser ?: run { finish(); return }
        binding = ActivityAccountBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "Mon compte"

        binding.tvEmail.text = user.email.orEmpty()
        showProfile(user.displayName ?: "", "")
        lifecycleScope.launch {
            runCatching { GroupRepository.me() }.onSuccess { showProfile(it.displayName, it.username) }
        }

        binding.btnNotifSettings.setOnClickListener { openNotificationSettings() }
        // Notifications d'activité (lu par les Cloud Functions : users/{uid}.notifyActivity)
        lifecycleScope.launch {
            binding.swActivity.isChecked = runCatching { Social.notifyActivity() }.getOrDefault(true)
            binding.swActivity.setOnCheckedChangeListener { sw, on ->
                lifecycleScope.launch {
                    runCatching { Social.setNotifyActivity(on) }.onFailure {
                        sw.isChecked = !on
                        GroupUi.toast(this@AccountActivity, GroupUi.errorText(it))
                    }
                }
            }
        }
        binding.btnLogout.setOnClickListener { logout() }
        binding.btnDeleteAccount.setOnClickListener { confirmDelete() }
        binding.tvVersion.text = runCatching {
            "SocialFeed " + packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("SocialFeed")

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Safety.blocked().collect { renderBlocked(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Mis à jour au retour des réglages Android
        val enabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        binding.tvNotifStatus.text = if (enabled)
            "✅ Activées. Pour couper un seul groupe : Infos du groupe → « Notifications »."
        else "❌ Désactivées sur ce téléphone : vous ne serez pas prévenu(e) des nouveaux messages."
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun showProfile(name: String, username: String) {
        val shown = name.ifBlank { "Moi" }
        binding.tvDisplayName.text = shown
        binding.tvUsername.text = if (username.isNotEmpty()) "@$username" else ""
        binding.tvInitials.text = GroupUi.initials(shown)
        binding.tvInitials.background = GroupUi.circle(GroupUi.colorFor(auth.currentUser?.uid ?: shown))
    }

    private fun renderBlocked(list: List<BlockedUser>) {
        binding.tvBlockedTitle.text = if (list.isEmpty()) "⛔ Personnes bloquées" else "⛔ Personnes bloquées (${list.size})"
        binding.tvBlockedEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.blockedContainer.removeAllViews()
        list.forEach { u ->
            val row = ItemMemberBinding.inflate(layoutInflater, binding.blockedContainer, false)
            row.tvInitials.text = GroupUi.initials(u.name)
            row.tvInitials.background = GroupUi.circle(GroupUi.colorFor(u.uid))
            row.tvMemberName.text = u.name
            row.tvRole.visibility = View.VISIBLE
            row.tvRole.text = "Débloquer"
            row.root.setOnClickListener {
                AlertDialog.Builder(this)
                    .setMessage("Débloquer ${u.name} ? Vous verrez à nouveau ses publications et ses messages.")
                    .setPositiveButton("Débloquer") { _, _ ->
                        lifecycleScope.launch {
                            runCatching { Safety.unblock(u.uid) }
                                .onSuccess { GroupUi.toast(this@AccountActivity, "${u.name} est débloqué(e)") }
                                .onFailure { GroupUi.toast(this@AccountActivity, GroupUi.errorText(it)) }
                        }
                    }
                    .setNegativeButton("Annuler", null).show()
            }
            binding.blockedContainer.addView(row.root)
        }
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }
    }

    private fun goToLogin() {
        startActivity(Intent(this, AuthActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    private fun logout() {
        lifecycleScope.launch {
            Push.unregister()
            GroupRepository.clearCache()
            auth.signOut()
            goToLogin()
        }
    }

    // ── Suppression du compte (obligation Google Play) ───────────────────────
    private fun confirmDelete() {
        val pad = GroupUi.dp(this, 20)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, GroupUi.dp(this@AccountActivity, 8), pad, 0) }
        box.addView(TextView(this).apply {
            text = "Seront supprimés définitivement :\n" +
                    "• votre profil et vos publications\n" +
                    "• vos commentaires et vos « J'aime »\n" +
                    "• le contenu de vos messages dans les groupes\n\n" +
                    "Vous quitterez tous vos groupes. Cette action est irréversible.\n\n" +
                    "Pour confirmer, entrez votre mot de passe :"
            textSize = 14f
        })
        val pwd = EditText(this).apply {
            hint = "Mot de passe"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(pwd)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Supprimer mon compte ?")
            .setView(box)
            .setPositiveButton("Supprimer définitivement", null)
            .setNegativeButton("Annuler", null)
            .create()
        dialog.setOnShowListener {
            val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            btn.setTextColor(0xFFC0392B.toInt())
            btn.setOnClickListener {
                val p = pwd.text.toString()
                if (p.isEmpty()) { pwd.error = "Mot de passe requis"; return@setOnClickListener }
                btn.isEnabled = false
                dialog.setCancelable(false)
                lifecycleScope.launch {
                    try {
                        deleteAccount(p)
                        dialog.dismiss()
                        GroupUi.toast(this@AccountActivity, "Votre compte a été supprimé")
                        goToLogin()
                    } catch (e: FirebaseAuthInvalidCredentialsException) {
                        pwd.error = "Mot de passe incorrect"
                        btn.isEnabled = true; dialog.setCancelable(true)
                    } catch (e: Exception) {
                        GroupUi.toast(this@AccountActivity, "Suppression impossible : vérifiez votre connexion et réessayez")
                        btn.isEnabled = true; dialog.setCancelable(true)
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * 1. Confirmation du mot de passe (Firebase l'exige pour supprimer un compte)
     * 2. Nettoyage côté appli : appareils, groupes quittés, publications, profil
     * 3. Suppression du compte Firebase
     * La fonction serveur cleanupDeletedUser termine le ménage (commentaires, « J'aime »,
     * contenu des anciens messages de groupe).
     */
    private suspend fun deleteAccount(password: String) {
        val user = auth.currentUser ?: return
        val email = user.email ?: throw IllegalStateException("Compte sans e-mail")
        user.reauthenticate(EmailAuthProvider.getCredential(email, password)).await()
        val uid = user.uid

        Push.unregister()
        // Les conversations privées sont effacées par la fonction serveur cleanupDeletedUser
        runCatching { GroupRepository.myGroups().first() }.getOrDefault(emptyList()).filter { !it.direct }.forEach { g ->
            runCatching { GroupRepository.leave(g) }
        }
        Social.deleteMyData()
        val userRef = db.collection("users").document(uid)
        for (sub in listOf("devices", "blocked")) {
            runCatching { userRef.collection(sub).get().await().documents.forEach { it.reference.delete().await() } }
        }
        runCatching {
            db.collection("posts").whereEqualTo("userId", uid).get().await()
                .documents.forEach { it.reference.delete().await() }
        }
        runCatching { userRef.delete().await() }
        GroupRepository.clearCache()
        user.delete().await()
    }
}
