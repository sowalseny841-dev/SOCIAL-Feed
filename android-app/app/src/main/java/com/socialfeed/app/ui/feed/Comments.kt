package com.socialfeed.app.ui.feed

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupUi
import com.socialfeed.app.social.Track

/**
 * Commentaires d'une publication, comme sur Facebook ou TikTok :
 * liste en direct, réponses sous chaque commentaire (repliées au-delà de 2),
 * « Répondre » (aussi à une réponse, rattachée au même fil), suppression par l'auteur
 * ou par l'auteur de la publication.
 *
 * Données : posts/{postId}/comments/{id} — parentId (vide = commentaire), replyToName.
 */
object Comments {

    private data class Item(
        val id: String, val userId: String, val name: String, val content: String,
        val parentId: String, val replyToName: String, val at: Timestamp?
    )

    fun open(activity: AppCompatActivity, vm: FeedViewModel, post: Post) {
        val ctx: Context = activity
        val me = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
        val col = FirebaseFirestore.getInstance().collection("posts").document(post.id).collection("comments")
        fun dp(v: Int) = GroupUi.dp(ctx, v)

        val sheet = BottomSheetDialog(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.getColor(R.color.surface))
        }
        val title = TextView(ctx).apply {
            text = "Commentaires"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        val scroll = ScrollView(ctx).apply { addView(list) }
        val replyBar = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setBackgroundColor(ctx.getColor(R.color.background))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
        }
        val input = EditText(ctx).apply {
            hint = "Ajouter un commentaire…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            background = ctx.getDrawable(R.drawable.bg_input_round)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextColor(ctx.getColor(R.color.text_primary))
            setHintTextColor(ctx.getColor(R.color.text_hint))
        }
        val send = ImageButton(ctx).apply {
            setImageResource(R.drawable.ic_send)
            background = ctx.getDrawable(R.drawable.bg_send_button)
            contentDescription = "Envoyer le commentaire"
        }
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        }
        root.addView(title)
        root.addView(View(ctx).apply { setBackgroundColor(ctx.getColor(R.color.line)) }, ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(replyBar)
        root.addView(bar)
        sheet.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            (ctx.resources.displayMetrics.heightPixels * 0.85).toInt()))
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true

        // Réponse en cours : fil (commentaire racine) et personne à qui l'on répond
        var replyParent = ""
        var replyName = ""
        fun cancelReply() { replyParent = ""; replyName = ""; replyBar.visibility = View.GONE; input.hint = "Ajouter un commentaire…" }
        replyBar.setOnClickListener { cancelReply() }
        fun startReply(c: Item) {
            replyParent = c.parentId.ifEmpty { c.id }
            replyName = c.name
            replyBar.text = "Réponse à ${c.name}   ✕"
            replyBar.contentDescription = "Réponse à ${c.name}, touchez pour annuler"
            replyBar.visibility = View.VISIBLE
            input.hint = "Répondre à ${c.name}…"
            input.requestFocus()
            ctx.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, 0)
        }

        val expanded = mutableSetOf<String>()
        var items = emptyList<Item>()
        // Les 50 derniers seulement (avant : jusqu'à 500 lectures par ouverture) ; « plus anciens » sur demande
        var limit = 50L
        var loadOlder: () -> Unit = {}
        fun partial() = items.size >= limit

        fun delete(c: Item) {
            AlertDialog.Builder(ctx)
                .setMessage("Supprimer ce commentaire ?")
                .setPositiveButton("Supprimer") { _, _ ->
                    col.document(c.id).delete().addOnSuccessListener {
                        FirebaseFirestore.getInstance().collection("posts").document(post.id)
                            .update("commentsCount", FieldValue.increment(-1))
                        vm.adjustComments(post.id, -1)
                    }.addOnFailureListener { GroupUi.toast(ctx, "Suppression impossible") }
                }
                .setNegativeButton("Annuler", null)
                .show()
        }

        fun row(c: Item?, isReply: Boolean, parentForPlaceholder: String = ""): View {
            val size = if (isReply) 30 else 38
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(if (isReply) dp(48) else 0, dp(8), 0, dp(4))
            }
            val avatar = TextView(ctx).apply {
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                textSize = if (isReply) 11f else 13f
                setTypeface(typeface, Typeface.BOLD)
                text = c?.let { GroupUi.initials(it.name) } ?: ""
                background = GroupUi.circle(if (c != null) GroupUi.colorFor(c.userId) else ctx.getColor(R.color.line))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            box.addView(avatar, LinearLayout.LayoutParams(dp(size), dp(size)))
            val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
            box.addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (c == null) {
                body.addView(TextView(ctx).apply {
                    text = if (partial()) "Réponse à un commentaire plus ancien" else "Commentaire supprimé"
                    setTypeface(typeface, Typeface.ITALIC)
                    setTextColor(ctx.getColor(R.color.text_hint))
                })
                return box
            }
            body.addView(TextView(ctx).apply {
                text = c.name + if (c.userId == post.userId) "  · Auteur" else ""
                setTypeface(typeface, Typeface.BOLD)
                textSize = 13.5f
                setTextColor(ctx.getColor(R.color.text_primary))
            })
            body.addView(TextView(ctx).apply {
                val prefix = if (isReply && c.replyToName.isNotEmpty()) "@${c.replyToName} " else ""
                text = android.text.SpannableString(prefix + c.content).apply {
                    if (prefix.isNotEmpty()) setSpan(android.text.style.ForegroundColorSpan(ctx.getColor(R.color.secondary)), 0, prefix.length, 0)
                }
                textSize = 14.5f
                setTextColor(ctx.getColor(R.color.text_primary))
                setTextIsSelectable(true)
            })
            val actions = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, 0) }
            fun action(label: String, color: Int, f: () -> Unit) = TextView(ctx).apply {
                text = label
                textSize = 12.5f
                setTextColor(color)
                setPadding(0, dp(6), dp(16), dp(6))
                minHeight = dp(32)
                setOnClickListener { f() }
            }
            actions.addView(action(ago(c.at), ctx.getColor(R.color.text_hint)) {})
            actions.addView(action("Répondre", ctx.getColor(R.color.text_secondary)) { startReply(c) }.apply { setTypeface(typeface, Typeface.BOLD) })
            if (c.userId == me || post.userId == me)
                actions.addView(action("Supprimer", ctx.getColor(R.color.red)) { delete(c) })
            body.addView(actions)
            return box
        }

        fun render() {
            list.removeAllViews()
            if (partial()) list.addView(TextView(ctx).apply {
                text = "Voir les commentaires précédents"
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ctx.getColor(R.color.primary))
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { loadOlder() }
            })
            val byId = items.associateBy { it.id }
            val replies = items.filter { it.parentId.isNotEmpty() }.groupBy { it.parentId }
            // Fils : commentaires racine, plus les fils dont le commentaire a été supprimé
            val roots = (items.filter { it.parentId.isEmpty() }.map { it.id } +
                replies.keys.filter { it !in byId }).distinct()
                .sortedBy { (byId[it]?.at ?: replies[it]?.firstOrNull()?.at)?.seconds ?: 0 }
            if (roots.isEmpty()) {
                list.addView(TextView(ctx).apply {
                    text = "Aucun commentaire pour l'instant.\nSoyez le premier à réagir !"
                    gravity = Gravity.CENTER
                    setTextColor(ctx.getColor(R.color.text_secondary))
                    setPadding(0, dp(48), 0, dp(48))
                })
            }
            for (id in roots) {
                list.addView(row(byId[id], isReply = false))
                val rs = replies[id].orEmpty()
                val open = id in expanded || rs.size <= 2
                (if (open) rs else rs.take(1)).forEach { list.addView(row(it, isReply = true)) }
                if (!open) list.addView(TextView(ctx).apply {
                    text = "—  Voir les ${rs.size - 1} autres réponses"
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ctx.getColor(R.color.text_secondary))
                    setPadding(dp(88), dp(6), 0, dp(10))
                    minHeight = dp(36)
                    setOnClickListener { expanded += id; render() }
                })
            }
            val shown = if (partial()) maxOf(items.size, post.commentsCount) else items.size
            title.text = if (items.isEmpty()) "Commentaires" else "$shown commentaire${if (shown > 1) "s" else ""}"
        }

        var reg: ListenerRegistration? = null
        fun listen() {
            reg?.remove()
            reg = col.orderBy("createdAt", Query.Direction.ASCENDING).limitToLast(limit)
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                val atBottom = !scroll.canScrollVertically(1)
                items = snap.documents.map { d ->
                    Item(d.id, d.getString("userId").orEmpty(),
                        (d.getString("displayName") ?: d.getString("username")).orEmpty().ifBlank { "Utilisateur" },
                        d.getString("content").orEmpty(), d.getString("parentId").orEmpty(),
                        d.getString("replyToName").orEmpty(), d.getTimestamp("createdAt"))
                }
                render()
                if (atBottom && !snap.metadata.hasPendingWrites()) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        loadOlder = { limit += 50; listen() }
        listen()
        // Appli en arrière-plan : plus d'écoute (reprise au retour)
        val watcher = object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) { reg?.remove(); reg = null }
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) { if (reg == null && sheet.isShowing) listen() }
        }
        activity.lifecycle.addObserver(watcher)
        sheet.setOnDismissListener { reg?.remove(); reg = null; activity.lifecycle.removeObserver(watcher) }

        send.setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            if (text.length > 2000) { GroupUi.toast(ctx, "Commentaire trop long (2000 caractères au maximum)"); return@setOnClickListener }
            val parent = replyParent
            val to = replyName
            send.isEnabled = false
            vm.addComment(post, text, parent, to) { ok ->
                activity.runOnUiThread {
                    send.isEnabled = true
                    if (ok) {
                        Track.event(activity, if (parent.isEmpty()) "comment_post" else "reply_comment")
                        input.setText("")
                        if (parent.isNotEmpty()) expanded += parent
                        cancelReply()
                        if (parent.isEmpty()) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                    } else GroupUi.toast(ctx, "Commentaire non envoyé, vérifiez la connexion")
                }
            }
        }
        sheet.show()
    }

    /** « à l'instant », « 5 min », « 3 h », « 2 j », puis la date. */
    private fun ago(ts: Timestamp?): String {
        val t = ts?.toDate()?.time ?: return "à l'instant"
        val s = (System.currentTimeMillis() - t) / 1000
        return when {
            s < 60 -> "à l'instant"
            s < 3600 -> "${s / 60} min"
            s < 86400 -> "${s / 3600} h"
            s < 7 * 86400 -> "${s / 86400} j"
            else -> java.text.SimpleDateFormat("d MMM", java.util.Locale.FRENCH).format(java.util.Date(t))
        }
    }
}
