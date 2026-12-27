package com.socialfeed.app.groups

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.GridLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.firebase.Timestamp
import com.socialfeed.app.R
import com.socialfeed.app.databinding.DialogGroupFormBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Petits utilitaires d'affichage partagés par les écrans de groupes. */
object GroupUi {

    private val COLORS = intArrayOf(
        0xFF1877F2.toInt(), 0xFFE91E63.toInt(), 0xFF9C27B0.toInt(), 0xFFFF5722.toInt(),
        0xFF2E7D32.toInt(), 0xFF00838F.toInt(), 0xFFEF6C00.toInt(), 0xFF3F51B5.toInt()
    )

    fun colorFor(key: String): Int {
        var h = 0
        for (c in key) h = h * 31 + c.code
        return COLORS[Math.floorMod(h, COLORS.size)]
    }

    fun initials(name: String) =
        name.split(" ").filter { it.isNotBlank() }.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

    /** Rond coloré avec les initiales (avatar sans photo). */
    fun initialsDrawable(ctx: Context, name: String, key: String): android.graphics.drawable.Drawable {
        val size = dp(ctx, 88)
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.color = colorFor(key)
        c.drawCircle(size / 2f, size / 2f, size / 2f, p)
        p.color = 0xFFFFFFFF.toInt()
        p.textSize = size * 0.38f
        p.typeface = android.graphics.Typeface.DEFAULT_BOLD
        p.textAlign = android.graphics.Paint.Align.CENTER
        c.drawText(initials(name.ifBlank { "?" }), size / 2f, size / 2f - (p.descent() + p.ascent()) / 2, p)
        return android.graphics.drawable.BitmapDrawable(ctx.resources, bmp)
    }

    fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    fun dp(ctx: Context, v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    private val timeFmt get() = SimpleDateFormat("HH:mm", Locale.FRENCH)

    fun time(ts: Timestamp?): String = ts?.let { timeFmt.format(it.toDate()) } ?: ""

    /** Heure pour la liste : « 14:05 », « Hier », « lun. », « 12/03 » */
    fun shortWhen(ts: Timestamp?): String {
        val d = ts?.toDate() ?: return ""
        val ms = d.time
        return when {
            DateUtils.isToday(ms) -> timeFmt.format(d)
            DateUtils.isToday(ms + DateUtils.DAY_IN_MILLIS) -> "Hier"
            System.currentTimeMillis() - ms < 6 * DateUtils.DAY_IN_MILLIS -> SimpleDateFormat("EEE", Locale.FRENCH).format(d)
            else -> SimpleDateFormat("dd/MM", Locale.FRENCH).format(d)
        }
    }

    fun dayKey(ts: Timestamp?): Int {
        val c = Calendar.getInstance().apply { time = ts?.toDate() ?: java.util.Date() }
        return c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    }

    fun dayLabel(ts: Timestamp?): String {
        val d = ts?.toDate() ?: return "Aujourd'hui"
        return when {
            DateUtils.isToday(d.time) -> "Aujourd'hui"
            DateUtils.isToday(d.time + DateUtils.DAY_IN_MILLIS) -> "Hier"
            else -> SimpleDateFormat("EEEE d MMMM", Locale.FRENCH).format(d).replaceFirstChar { it.uppercase() }
        }
    }

    fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    fun errorText(e: Throwable) = when (e) {
        is GroupRepository.GroupException -> e.message ?: "Erreur"
        else -> if (e.message?.contains("network", true) == true || e.message?.contains("UNAVAILABLE") == true)
            "Pas de connexion internet" else "Une erreur est survenue, réessayez"
    }

    // ── Invitation ───────────────────────────────────────────────────────────
    fun inviteText(group: Group) = buildString {
        append("Rejoins mon groupe « ${group.name} » sur SocialFeed !\n\n")
        append("1. Ouvre l'appli SocialFeed\n")
        append("2. Onglet Discussions, puis « Code »\n")
        append("3. Code : ${InviteCodes.pretty(group.inviteCode)}\n\n")
        append("Astuce : copie ce message avant d'ouvrir l'appli, le code se remplit tout seul.")
    }

    fun shareInvite(activity: Activity, group: Group) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Invitation au groupe ${group.name}")
            putExtra(Intent.EXTRA_TEXT, inviteText(group))
        }
        activity.startActivity(Intent.createChooser(send, "Inviter dans « ${group.name} »"))
    }

    fun copy(ctx: Context, label: String, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast(ctx, "Copié")
    }

    fun clipboardText(ctx: Context): String? = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
    } catch (e: Exception) {
        null
    }

    // ── Formulaire création / paramètres ────────────────────────────────────
    class FormResult(val name: String, val emoji: String, val description: String, val onlyAdminsPost: Boolean)

    /**
     * Affiche le formulaire de groupe. Le bouton de validation ne ferme la fenêtre
     * que si le nom est valide.
     */
    fun showGroupForm(
        activity: Activity,
        title: String,
        confirm: String,
        initial: Group? = null,
        onSubmit: (FormResult, AlertDialog) -> Unit
    ) {
        val b = DialogGroupFormBinding.inflate(LayoutInflater.from(activity))
        var selected = initial?.emoji ?: GROUP_EMOJIS.first()
        val cells = mutableListOf<TextView>()
        val size = dp(activity, 46)
        GROUP_EMOJIS.forEach { e ->
            val tv = TextView(activity).apply {
                text = e
                textSize = 24f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_emoji_choice)
                isSelected = e == selected
                contentDescription = "Icône $e"
                setOnClickListener {
                    selected = e
                    cells.forEach { c -> c.isSelected = c.text == e }
                }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = size
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(activity, 3), dp(activity, 3), dp(activity, 3), dp(activity, 3))
            }
            b.gridEmojis.addView(tv, lp)
            cells += tv
        }
        initial?.let {
            b.etName.setText(it.name)
            b.etDescription.setText(it.description)
            b.switchAnnouncements.visibility = android.view.View.VISIBLE
            b.switchAnnouncements.isChecked = it.onlyAdminsPost
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(b.root)
            .setPositiveButton(confirm, null)
            .setNegativeButton("Annuler", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = b.etName.text.toString().trim()
                if (name.isEmpty()) { b.etName.error = "Le nom est obligatoire"; return@setOnClickListener }
                onSubmit(FormResult(name, selected, b.etDescription.text.toString().trim(), b.switchAnnouncements.isChecked), dialog)
            }
        }
        dialog.show()
        if (initial == null) b.etName.requestFocus()
    }
}
