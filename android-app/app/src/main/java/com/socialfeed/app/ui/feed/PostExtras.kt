package com.socialfeed.app.ui.feed

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Sondages et événements dans les publications.
 * Votes : posts/{id}/votes/{uid} {option} ; participants : posts/{id}/going/{uid} {name}.
 * Les totaux sont comptés par le serveur (requêtes de comptage, très peu de données).
 */
object PostExtras {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val db get() = FirebaseFirestore.getInstance()
    private val me get() = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
    private val dateFmt = SimpleDateFormat("EEEE d MMMM 'à' HH'h'mm", Locale.FRENCH)

    private fun post(id: String) = db.collection("posts").document(id)

    // Résultats gardés 3 min par publication : revenir sur la carte en défilant ne relit rien
    private const val TTL_MS = 180_000L
    private val memo = HashMap<String, Pair<Long, Any>>()
    @Suppress("UNCHECKED_CAST")
    private fun <T> fresh(key: String): T? = memo[key]?.takeIf { System.currentTimeMillis() - it.first < TTL_MS }?.second as? T
    private fun keep(key: String, v: Any) { memo[key] = System.currentTimeMillis() to v }

    fun bind(box: LinearLayout, p: Post) {
        box.removeAllViews()
        box.tag = p.id
        when (p.kind) {
            "poll" -> if (p.pollOptions.size >= 2) poll(box, p) else box.visibility = View.GONE
            "event" -> event(box, p)
            else -> { box.visibility = View.GONE; return }
        }
        box.visibility = View.VISIBLE
    }

    // ── Sondage ──────────────────────────────────────────────────────────────
    private fun poll(box: LinearLayout, p: Post) {
        val ctx = box.context
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val rows = p.pollOptions.map { opt ->
            TextView(ctx).apply {
                text = opt
                textSize = 15f
                minHeight = d(44)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(14), d(8), d(14), d(8))
                setTextColor(ctx.getColor(R.color.text_primary))
            }
        }
        val total = TextView(ctx).apply {
            textSize = 12.5f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(d(2), d(4), 0, 0)
            text = "📊 Sondage"
        }
        rows.forEach { box.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = d(6) }) }
        box.addView(total)

        fun paint(counts: List<Long>, mine: Int?) {
            val sum = counts.sum().coerceAtLeast(0)
            rows.forEachIndexed { i, row ->
                val n = counts.getOrElse(i) { 0 }
                val pct = if (sum > 0) (n * 100 / sum).toInt() else 0
                val chosen = mine == i
                row.text = if (mine != null) "${if (chosen) "✓ " else ""}${p.pollOptions[i]}   ·   $pct %" else p.pollOptions[i]
                row.setTypeface(null, if (chosen) Typeface.BOLD else Typeface.NORMAL)
                row.background = bar(ctx, if (mine != null) pct else 0, chosen)
                row.contentDescription = if (mine != null) "${p.pollOptions[i]}, $pct pour cent${if (chosen) ", votre choix" else ""}" else "Voter ${p.pollOptions[i]}"
            }
            total.text = "📊 $sum vote${if (sum > 1) "s" else ""}" + if (mine != null) "  ·  touchez votre choix pour l'annuler" else "  ·  touchez une réponse pour voter"
        }

        fun refresh(force: Boolean = false) = scope.launch {
            if (!force) fresh<Pair<List<Long>, Int?>>("poll:${p.id}")?.let { paint(it.first, it.second); return@launch }
            val votes = post(p.id).collection("votes")
            val result = runCatching {
                val counts = p.pollOptions.indices.map { i ->
                    async { votes.whereEqualTo("option", i).count().get(AggregateSource.SERVER).await().count }
                }.awaitAll()
                val mine = votes.document(me).get().await().getLong("option")?.toInt()
                counts to mine
            }.getOrNull()
            if (result != null) keep("poll:${p.id}", result)
            if (box.tag != p.id) return@launch
            if (result != null) paint(result.first, result.second) else paint(List(p.pollOptions.size) { 0L }, null)
        }

        paint(List(p.pollOptions.size) { 0L }, null)
        rows.forEachIndexed { i, row ->
            row.setOnClickListener {
                rows.forEach { it.isEnabled = false }
                scope.launch {
                    runCatching {
                        val ref = post(p.id).collection("votes").document(me)
                        val current = ref.get().await().getLong("option")?.toInt()
                        if (current == i) ref.delete().await()
                        else ref.set(mapOf("option" to i, "at" to FieldValue.serverTimestamp())).await()
                    }.onFailure { GroupUi.toast(ctx, "Vote non enregistré, vérifiez la connexion") }
                    rows.forEach { it.isEnabled = true }
                    refresh(force = true)
                }
            }
        }
        refresh()
    }

    private fun bar(ctx: android.content.Context, pct: Int, chosen: Boolean): android.graphics.drawable.Drawable {
        val radius = GroupUi.dp(ctx, 10).toFloat()
        val bg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(ctx.getColor(R.color.background))
            setStroke(GroupUi.dp(ctx, 1), ctx.getColor(if (chosen) R.color.primary else R.color.line))
        }
        val fill = GradientDrawable().apply { cornerRadius = radius; setColor(ctx.getColor(R.color.primary_soft)) }
        val clip = android.graphics.drawable.ClipDrawable(fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
        clip.level = pct * 100
        return android.graphics.drawable.LayerDrawable(arrayOf(bg, clip))
    }

    // ── Événement ────────────────────────────────────────────────────────────
    private fun event(box: LinearLayout, p: Post) {
        val ctx = box.context
        val d = { v: Int -> GroupUi.dp(ctx, v) }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(12), d(14), d(12))
            background = GradientDrawable().apply {
                cornerRadius = d(12).toFloat()
                setColor(ctx.getColor(R.color.primary_soft))
            }
        }
        val past = (p.eventAt?.toDate()?.time ?: 0) < System.currentTimeMillis() - 3 * 3600 * 1000
        card.addView(TextView(ctx).apply {
            text = "📅  ${p.eventTitle}"
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ctx.getColor(R.color.text_primary))
        })
        card.addView(TextView(ctx).apply {
            text = (p.eventAt?.toDate()?.let { "🕒  " + dateFmt.format(it).replaceFirstChar { c -> c.uppercase() } } ?: "") +
                (if (past) "  (terminé)" else "") +
                (if (p.eventPlace.isNotEmpty()) "\n📍  ${p.eventPlace}" else "")
            textSize = 14f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(0, d(4), 0, d(8))
        })
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val btn = TextView(ctx).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = d(40)
            setPadding(d(16), 0, d(16), 0)
        }
        val count = TextView(ctx).apply {
            textSize = 13.5f
            setTextColor(ctx.getColor(R.color.text_secondary))
            setPadding(d(12), 0, 0, 0)
            minHeight = d(40)
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(btn); row.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(row)
        box.addView(card, LinearLayout.LayoutParams(-1, -2))
        val going = post(p.id).collection("going")

        fun paint(n: Long, me: Boolean) {
            btn.text = if (me) "✓ Je participe" else "Je participe"
            btn.setTextColor(ctx.getColor(if (me) R.color.white else R.color.primary))
            btn.background = GradientDrawable().apply {
                cornerRadius = d(20).toFloat()
                setColor(ctx.getColor(if (me) R.color.primary else R.color.surface))
                setStroke(d(1), ctx.getColor(R.color.primary))
            }
            count.text = if (n == 0L) "Soyez le premier" else "$n participant${if (n > 1) "s" else ""}  ›"
            btn.isEnabled = !past || me
        }
        fun refresh(force: Boolean = false) = scope.launch {
            if (!force) fresh<Pair<Long, Boolean>>("event:${p.id}")?.let { paint(it.first, it.second); return@launch }
            val r = runCatching {
                going.count().get(AggregateSource.SERVER).await().count to going.document(me).get().await().exists()
            }.getOrNull() ?: return@launch
            keep("event:${p.id}", r)
            if (box.tag == p.id) paint(r.first, r.second)
        }
        paint(0, false)
        btn.setOnClickListener {
            btn.isEnabled = false
            scope.launch {
                runCatching {
                    val ref = going.document(me)
                    if (ref.get().await().exists()) ref.delete().await()
                    else ref.set(mapOf("name" to GroupRepository.me().displayName.take(60), "at" to FieldValue.serverTimestamp())).await()
                }.onFailure { GroupUi.toast(ctx, "Non enregistré, vérifiez la connexion") }
                btn.isEnabled = true
                refresh(force = true)
            }
        }
        count.setOnClickListener {
            scope.launch {
                val names = runCatching { going.limit(200).get().await().documents.map { it.getString("name").orEmpty().ifBlank { "Utilisateur" } } }
                    .getOrDefault(emptyList())
                AlertDialog.Builder(ctx)
                    .setTitle("Participants (${names.size})")
                    .setMessage(if (names.isEmpty()) "Personne pour l'instant." else names.joinToString("\n"))
                    .setPositiveButton("OK", null).show()
            }
        }
        refresh()
    }

    // ── Créer ────────────────────────────────────────────────────────────────
    /** Formulaire de sondage : question + 2 à 4 réponses. */
    fun createPoll(activity: AppCompatActivity, onReady: (question: String, extra: Map<String, Any>) -> Unit) {
        val d = { v: Int -> GroupUi.dp(activity, v) }
        val question = EditText(activity).apply { hint = "Votre question"; filters = arrayOf(InputFilter.LengthFilter(300)) }
        val options = (1..4).map { i ->
            EditText(activity).apply {
                hint = "Réponse $i" + if (i > 2) " (facultatif)" else ""
                setSingleLine()
                filters = arrayOf(InputFilter.LengthFilter(80))
            }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(8), d(20), 0)
            addView(question); options.forEach { addView(it) }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("📊 Créer un sondage")
            .setView(box)
            .setPositiveButton("Publier", null)
            .setNegativeButton("Annuler", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val q = question.text.toString().trim()
                val opts = options.map { it.text.toString().trim() }.filter { it.isNotEmpty() }.distinct()
                when {
                    q.isEmpty() -> question.error = "Écrivez la question"
                    opts.size < 2 -> options[1].error = "Au moins 2 réponses"
                    else -> { dialog.dismiss(); onReady(q, mapOf("kind" to "poll", "pollOptions" to opts)) }
                }
            }
        }
        dialog.show()
    }

    /** Formulaire d'événement : titre, date et heure, lieu, description. */
    fun createEvent(activity: AppCompatActivity, onReady: (description: String, extra: Map<String, Any>) -> Unit) {
        val d = { v: Int -> GroupUi.dp(activity, v) }
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 1); set(Calendar.HOUR_OF_DAY, 17); set(Calendar.MINUTE, 0) }
        val title = EditText(activity).apply { hint = "Titre (ex. : Match de foot)"; setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(100)) }
        val whenBtn = TextView(activity).apply {
            textSize = 15f
            minHeight = d(48)
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(activity.getColor(R.color.primary))
            setTypeface(typeface, Typeface.BOLD)
        }
        fun showWhen() { whenBtn.text = "🕒  " + dateFmt.format(cal.time).replaceFirstChar { it.uppercase() } + "  (changer)" }
        showWhen()
        whenBtn.setOnClickListener {
            DatePickerDialog(activity, { _, y, m, day ->
                cal.set(y, m, day)
                TimePickerDialog(activity, { _, h, min -> cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, min); showWhen() },
                    cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
                datePicker.minDate = System.currentTimeMillis() - 1000
            }.show()
        }
        val place = EditText(activity).apply { hint = "Lieu (ex. : Stade de Kaloum)"; setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(120)) }
        val desc = EditText(activity).apply { hint = "Description (facultatif)"; filters = arrayOf(InputFilter.LengthFilter(2000)) }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(20), d(8), d(20), 0)
            addView(title); addView(whenBtn); addView(place); addView(desc)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("📅 Créer un événement")
            .setView(android.widget.ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Publier", null)
            .setNegativeButton("Annuler", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val t = title.text.toString().trim()
                when {
                    t.isEmpty() -> title.error = "Donnez un titre"
                    cal.timeInMillis < System.currentTimeMillis() -> GroupUi.toast(activity, "Choisissez une date à venir")
                    else -> {
                        dialog.dismiss()
                        onReady(desc.text.toString().trim(), mapOf("kind" to "event", "eventTitle" to t,
                            "eventAt" to Timestamp(cal.time), "eventPlace" to place.text.toString().trim()))
                    }
                }
            }
        }
        dialog.show()
    }
}
