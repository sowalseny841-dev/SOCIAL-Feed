package com.socialfeed.app.calls

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupChatActivity
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Journal des appels : entrants, sortants, manqués, avec « Rappeler ».
 * Lit au plus 2 × 25 appels (les plus récents), une fois par ouverture de l'écran.
 */
class CallLogActivity : AppCompatActivity() {

    private data class Entry(
        val id: String, val outgoing: Boolean, val otherId: String, val otherName: String,
        val groupId: String, val video: Boolean, val status: String,
        val at: Timestamp?, val answeredAt: Timestamp?, val endedAt: Timestamp?
    ) {
        val answered get() = answeredAt != null
        val missed get() = !outgoing && !answered && status in setOf("missed", "ended")
        val label get() = when {
            outgoing && answered -> "Appel sortant"
            outgoing -> when (status) { "declined" -> "Refusé"; "busy" -> "Occupé"; "ringing" -> "Appel sortant"; else -> "Sans réponse" }
            answered -> "Appel entrant"
            status == "declined" -> "Refusé"
            status == "busy" -> "Manqué (vous étiez en ligne)"
            else -> "Manqué"
        }
        val duration: String get() {
            val a = answeredAt ?: return ""
            val e = endedAt ?: return ""
            val s = ((e.toDate().time - a.toDate().time) / 1000).coerceAtLeast(0)
            return if (s < 60) "$s s" else "${s / 60} min ${"%02d".format(s % 60)}"
        }
    }

    private lateinit var list: LinearLayout
    private val db get() = FirebaseFirestore.getInstance()
    private fun dp(v: Int) = GroupUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = Toolbar(androidx.appcompat.view.ContextThemeWrapper(this, com.google.android.material.R.style.ThemeOverlay_MaterialComponents_Dark_ActionBar)).apply {
            setBackgroundColor(ContextCompat.getColor(this@CallLogActivity, R.color.primary))
            title = "Appels"
            setTitleTextColor(Color.WHITE)
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(24)) }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        setSupportActionBar(bar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        bar.setNavigationOnClickListener { finish() }
        load()
    }

    private fun load() {
        list.removeAllViews()
        list.addView(ProgressBar(this).apply { isIndeterminate = true }, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(32)
        })
        val me = GroupRepository.uid
        lifecycleScope.launch {
            val entries = runCatching {
                val out = async { query("callerId", me) }
                val inc = async { query("calleeId", me) }
                (out.await() + inc.await()).mapNotNull { toEntry(it, me) }
                    .distinctBy { it.id }
                    .sortedByDescending { it.at?.seconds ?: 0 }
                    .take(50)
            }.getOrElse { Log.w("Calls", "journal des appels : ${it.message}"); null }
            Log.i("Calls", "journal des appels : ${entries?.size ?: -1} appel(s)")
            show(entries)
        }
    }

    /** Les plus récents d'abord ; sans l'index Firestore (pas encore publié), tri sur le téléphone. */
    private suspend fun query(field: String, me: String): List<DocumentSnapshot> = try {
        db.collection("calls").whereEqualTo(field, me).orderBy("createdAt", Query.Direction.DESCENDING).limit(25).get().await().documents
    } catch (e: Exception) {
        db.collection("calls").whereEqualTo(field, me).limit(25).get().await().documents
    }

    private fun toEntry(d: DocumentSnapshot, me: String): Entry? {
        val caller = d.getString("callerId") ?: return null
        val outgoing = caller == me
        return Entry(
            id = d.id, outgoing = outgoing,
            otherId = if (outgoing) d.getString("calleeId").orEmpty() else caller,
            otherName = (if (outgoing) d.getString("calleeName") else d.getString("callerName")).orEmpty().ifBlank { "Quelqu'un" },
            groupId = d.getString("groupId").orEmpty(), video = d.getBoolean("video") == true,
            status = d.getString("status").orEmpty(),
            at = d.getTimestamp("createdAt"), answeredAt = d.getTimestamp("answeredAt"), endedAt = d.getTimestamp("endedAt")
        )
    }

    private fun show(entries: List<Entry>?) {
        list.removeAllViews()
        if (entries == null || entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = if (entries == null) "Impossible de charger les appels.\nVérifiez votre connexion." else "Aucun appel pour le moment.\nAppelez un ami depuis une conversation privée."
                gravity = Gravity.CENTER; textSize = 15f; setPadding(dp(24), dp(48), dp(24), dp(24)); alpha = 0.75f
            })
            if (entries == null) list.addView(TextView(this).apply {
                text = "Réessayer"; gravity = Gravity.CENTER; textSize = 15f; setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@CallLogActivity, R.color.primary)); setPadding(dp(24), dp(12), dp(24), dp(12))
                setOnClickListener { load() }
            })
            return
        }
        entries.forEach { list.addView(row(it)) }
    }

    private fun row(e: Entry): View {
        val red = Color.parseColor("#D93025")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(8), dp(10))
            isClickable = true
            background = ContextCompat.getDrawable(context, android.R.drawable.list_selector_background)
            contentDescription = "${e.otherName}, ${e.label}, ${whenText(e.at)}"
            setOnClickListener { if (e.groupId.isNotEmpty()) startActivity(Intent(context, GroupChatActivity::class.java).putExtra(GroupChatActivity.EXTRA_GROUP_ID, e.groupId)) }
        }
        row.addView(TextView(this).apply {
            text = GroupUi.initials(e.otherName); gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 16f
            setTypeface(typeface, Typeface.BOLD); background = GroupUi.circle(GroupUi.colorFor(e.otherId.ifEmpty { e.otherName }))
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0) }
        texts.addView(TextView(this).apply {
            text = e.otherName; textSize = 16f; setTypeface(typeface, Typeface.BOLD); maxLines = 1
            if (e.missed) setTextColor(red)
        })
        texts.addView(TextView(this).apply {
            val arrow = if (e.outgoing) "↗" else if (e.missed) "↙" else "↙"
            val kind = if (e.video) "vidéo" else "vocal"
            text = listOf("$arrow ${e.label}", kind, whenText(e.at), e.duration).filter { it.isNotBlank() }.joinToString(" · ")
            textSize = 13f; maxLines = 1; alpha = 0.75f
            if (e.missed) { setTextColor(red); alpha = 1f }
        })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ImageView(this).apply {
            setImageResource(if (e.video) R.drawable.ic_l_video else R.drawable.ic_l_phone)
            setColorFilter(ContextCompat.getColor(context, R.color.primary))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "Rappeler ${e.otherName}"
            isClickable = true
            background = ContextCompat.getDrawable(context, android.R.drawable.list_selector_background)
            setOnClickListener {
                if (e.groupId.isEmpty() || e.otherId.isEmpty()) return@setOnClickListener
                CallActivity.startFor(this@CallLogActivity, e.groupId, e.otherId, e.otherName, e.video)
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        return row
    }

    private fun whenText(ts: Timestamp?): String {
        val d = ts?.toDate() ?: return ""
        val c = Calendar.getInstance().apply { time = d }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        val hour = SimpleDateFormat("HH:mm", Locale.FRANCE).format(d)
        return when {
            same(c, today) -> "aujourd'hui $hour"
            same(c, yesterday) -> "hier $hour"
            else -> SimpleDateFormat("d MMM HH:mm", Locale.FRANCE).format(d)
        }
    }
}
