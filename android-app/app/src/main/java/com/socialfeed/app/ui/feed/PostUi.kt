package com.socialfeed.app.ui.feed

import android.app.AlertDialog
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.socialfeed.app.databinding.ItemMemberBinding
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.safety.Safety
import com.socialfeed.app.safety.SafetyUi
import com.socialfeed.app.social.Social
import com.socialfeed.app.social.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Actions sur une publication, partagées par le fil et les profils. */
object PostUi {

    /** Menu ⋮ : voir le profil, supprimer sa publication, ou signaler / bloquer l'auteur. */
    fun menu(activity: AppCompatActivity, vm: FeedViewModel, post: Post, anchor: View) {
        val name = post.displayName.ifEmpty { "@${post.username}" }
        val menu = androidx.appcompat.widget.PopupMenu(activity, anchor)
        if (activity !is ProfileActivity) {
            menu.menu.add("Voir le profil").setOnMenuItemClickListener {
                ProfileActivity.open(activity, post.userId); true
            }
        }
        if (post.userId == vm.currentUserId) {
            menu.menu.add("Modifier").setOnMenuItemClickListener {
                val input = android.widget.EditText(activity).apply {
                    setText(post.content)
                    setSelection(text.length)
                    setPadding(48, 32, 48, 32)
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                AlertDialog.Builder(activity)
                    .setTitle("Modifier la publication")
                    .setView(input)
                    .setPositiveButton("Enregistrer") { _, _ ->
                        val text = input.text.toString().trim()
                        when {
                            text.isEmpty() -> GroupUi.toast(activity, "La publication ne peut pas être vide")
                            text.length > 5000 -> GroupUi.toast(activity, "5000 caractères au maximum")
                            text != post.content -> vm.editPost(post.id, text) { ok ->
                                GroupUi.toast(activity, if (ok) "Publication modifiée" else "Modification impossible, vérifiez la connexion")
                            }
                        }
                    }
                    .setNegativeButton("Annuler", null).show()
                true
            }
            menu.menu.add("Supprimer").setOnMenuItemClickListener {
                AlertDialog.Builder(activity)
                    .setMessage("Supprimer cette publication ?")
                    .setPositiveButton("Supprimer") { _, _ ->
                        vm.deletePost(post.id) {
                            Toast.makeText(activity, "Publication supprimée", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Annuler", null).show()
                true
            }
        } else {
            menu.menu.add("Signaler la publication").setOnMenuItemClickListener {
                SafetyUi.report(activity, activity.lifecycleScope, "post", post.id, post.userId, name, post.content); true
            }
            menu.menu.add("Bloquer $name").setOnMenuItemClickListener {
                SafetyUi.confirmBlock(activity, activity.lifecycleScope, post.userId, name); true
            }
        }
        menu.show()
    }

    /** Commentaires et réponses (feuille du bas, en direct). */
    fun commentDialog(activity: AppCompatActivity, vm: FeedViewModel, post: Post) = Comments.open(activity, vm, post)

    /** Personnes à suivre (membres de mes groupes, auteurs récents), avec bouton S'abonner. */
    fun suggestions(activity: AppCompatActivity) {
        activity.lifecycleScope.launch {
            val following = runCatching { Social.followingIds() }.getOrDefault(emptyList())
            val blocked = runCatching { Safety.blocked().first().map { it.uid } }.getOrDefault(emptyList())
            val list = runCatching { Social.suggestions((following + blocked).toSet()) }.getOrDefault(emptyList())
            if (list.isEmpty()) {
                GroupUi.toast(activity, "Pas de suggestion pour l'instant")
                return@launch
            }
            val box = android.widget.LinearLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                val p = (8 * resources.displayMetrics.density).toInt()
                setPadding(p, p, p, 0)
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle("Personnes à suivre")
                .setView(android.widget.ScrollView(activity).apply { addView(box) })
                .setPositiveButton("Fermer", null)
                .create()
            list.forEach { (person, reason) ->
                val row = ItemMemberBinding.inflate(activity.layoutInflater, box, false)
                row.tvInitials.text = GroupUi.initials(person.shownName)
                row.tvInitials.background = GroupUi.circle(GroupUi.colorFor(person.uid))
                row.tvMemberName.text = "${person.shownName}\n$reason"
                row.tvMemberName.maxLines = 2
                row.tvRole.visibility = View.VISIBLE
                row.tvRole.text = "+ Suivre"
                row.tvRole.textSize = 14f
                row.tvRole.minHeight = (40 * activity.resources.displayMetrics.density).toInt()
                row.tvRole.gravity = android.view.Gravity.CENTER
                row.tvRole.setPadding(row.tvRole.paddingLeft * 2, 0, row.tvRole.paddingRight * 2, 0)
                row.tvRole.setTextColor(activity.getColor(com.socialfeed.app.R.color.primary))
                row.tvRole.setOnClickListener {
                    row.tvRole.isEnabled = false
                    activity.lifecycleScope.launch {
                        runCatching { Social.follow(person) }
                            .onSuccess { row.tvRole.text = "Abonné"; Track.event(activity, "follow", "source" to "suggestions") }
                            .onFailure { row.tvRole.isEnabled = true; GroupUi.toast(activity, "Impossible de suivre ce membre") }
                    }
                }
                row.root.setOnClickListener { dialog.dismiss(); ProfileActivity.open(activity, person.uid) }
                box.addView(row.root)
            }
            dialog.show()
        }
    }
}
