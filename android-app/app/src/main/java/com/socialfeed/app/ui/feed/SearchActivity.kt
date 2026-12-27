package com.socialfeed.app.ui.feed

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupChatActivity
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.text.Normalizer

/** Mots-clés de recherche (minuscules, sans accents), enregistrés avec les profils et les publications. */
object SearchKeys {
    fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** Mots de 2 lettres et plus, sans doublon (40 au maximum). */
    fun words(text: String): List<String> =
        normalize(text).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.distinct().take(40)

    /** Profil : débuts des mots du nom (dès 2 lettres) et identifiant, pour trouver « abd » → Abdourahamane. */
    fun forUser(displayName: String, username: String) =
        (words(displayName).take(4).flatMap { w -> (2..minOf(w.length, 12)).map { w.take(it) } } + username.lowercase()).distinct().take(60)

    /** Une fois par installation : rend son profil et ses publications trouvables. */
    suspend fun backfill(ctx: Context) {
        val prefs = ctx.getSharedPreferences("sf_prefs", Context.MODE_PRIVATE)
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        if (prefs.getString("keysDone", "") == uid) return
        val db = FirebaseFirestore.getInstance()
        val me = db.collection("users").document(uid).get().await()
        db.collection("users").document(uid)
            .update("nameKeys", forUser(me.getString("displayName").orEmpty(), me.getString("username").orEmpty())).await()
        db.collection("posts").whereEqualTo("userId", uid).limit(100).get().await().documents
            .filter { it.get("keywords") == null }
            .chunked(400).forEach { part ->
                val batch = db.batch()
                part.forEach { batch.update(it.reference, "keywords", words(it.getString("content").orEmpty())) }
                batch.commit().await()
            }
        prefs.edit().putString("keysDone", uid).apply()
    }
}

/** Recherche : personnes, publications (mots-clés) et mes groupes. */
class SearchActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, SearchActivity::class.java))
    }

    private val db get() = FirebaseFirestore.getInstance()
    private lateinit var results: LinearLayout
    private lateinit var input: EditText
    private var filter = 0 // 0 tout, 1 personnes, 2 publications, 3 groupes
    private var job: Job? = null
    private val chips = mutableListOf<TextView>()
    private lateinit var vm: FeedViewModel

    private fun dp(v: Int) = GroupUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm = ViewModelProvider(this)[FeedViewModel::class.java]
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(getColor(R.color.background)) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.primary))
            setPadding(dp(4), dp(8), dp(12), dp(8))
        }
        val back = ImageButton(this).apply {
            setImageResource(R.drawable.ic_l_back)
            setColorFilter(getColor(R.color.white))
            background = null
            contentDescription = "Retour"
            setOnClickListener { finish() }
        }
        input = EditText(this).apply {
            hint = "Rechercher des personnes, publications, groupes…"
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine()
            textSize = 15f
            background = getDrawable(R.drawable.bg_input_round)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_hint))
        }
        top.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.surface))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        listOf("Tout", "Personnes", "Publications", "Groupes").forEachIndexed { i, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13.5f
                gravity = Gravity.CENTER
                minHeight = dp(36)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { filter = i; paintChips(); search() }
            }
            chips += chip
            tabs.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        paintChips()
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(24)) }
        root.addView(top)
        root.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabs) })
        root.addView(ScrollView(this).apply { addView(results) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        window.statusBarColor = getColor(R.color.primary_dark)

        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = search(350)
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        input.setOnEditorActionListener { _, _, _ -> search(); true }
        input.requestFocus()
        hint("Tapez au moins 2 lettres : un nom, un @identifiant, un mot d'une publication ou le nom d'un groupe.")
    }

    private fun paintChips() = chips.forEachIndexed { i, c ->
        val on = i == filter
        c.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        c.setTextColor(getColor(if (on) R.color.white else R.color.text_secondary))
        c.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(getColor(if (on) R.color.primary else R.color.background))
        }
    }

    private fun hint(text: String) {
        results.removeAllViews()
        results.addView(TextView(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text_secondary))
            setPadding(dp(32), dp(48), dp(32), dp(48))
        })
    }

    private fun section(title: String) = results.addView(TextView(this).apply {
        text = title
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(getColor(R.color.primary))
        setPadding(dp(16), dp(16), dp(16), dp(6))
    })

    private fun row(initials: String, colorKey: String, title: String, subtitle: String, onClick: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(getColor(R.color.surface))
            minimumHeight = dp(60)
            isClickable = true
            foreground = getDrawable(android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
        }
        box.addView(TextView(this).apply {
            text = initials
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.white))
            setTypeface(typeface, Typeface.BOLD)
            background = GroupUi.circle(GroupUi.colorFor(colorKey))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            maxLines = 1
        })
        if (subtitle.isNotEmpty()) texts.addView(TextView(this).apply {
            text = subtitle
            textSize = 13.5f
            setTextColor(getColor(R.color.text_secondary))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        box.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        results.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(1) })
    }

    private fun search(wait: Long = 0) {
        job?.cancel()
        val raw = input.text.toString().trim()
        val words = SearchKeys.words(raw.removePrefix("@").removePrefix("#"))
        if (raw.removePrefix("@").length < 2 || words.isEmpty()) {
            hint("Tapez au moins 2 lettres : un nom, un @identifiant, un mot d'une publication ou le nom d'un groupe."); return
        }
        job = lifecycleScope.launch {
            delay(wait)
            hint("Recherche…")
            val me = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
            var found = 0
            val people = if (filter == 0 || filter == 1) runCatching {
                val byUser = GroupRepository.searchUsers(raw).map { Triple(it.uid, it.displayName, it.username) }
                val byName = db.collection("users").whereArrayContains("nameKeys", words.first()).limit(15).get().await()
                    .documents.filter { d -> words.all { w -> (d.get("nameKeys") as? List<*>)?.contains(w) == true } }
                    .map { Triple(it.id, it.getString("displayName").orEmpty(), it.getString("username").orEmpty()) }
                (byUser + byName).distinctBy { it.first }.filter { it.first != me }.take(15)
            }.getOrDefault(emptyList()) else emptyList()
            val posts = if (filter == 0 || filter == 2) runCatching {
                db.collection("posts").whereArrayContains("keywords", words.first()).limit(40).get().await().documents
                    .filter { d -> words.all { w -> (d.get("keywords") as? List<*>)?.contains(w) == true } }
                    .sortedByDescending { it.getTimestamp("createdAt")?.seconds ?: 0 }
                    .take(if (filter == 2) 40 else 10)
            }.getOrDefault(emptyList()) else emptyList()
            val match = { g: com.socialfeed.app.groups.Group ->
                val n = SearchKeys.normalize(g.name + " " + g.description); words.all { n.contains(it) }
            }
            val groups = if (filter == 0 || filter == 3) runCatching { GroupRepository.myGroups().first().filter(match) }
                .getOrDefault(emptyList()) else emptyList()
            // Groupes publics dont je ne suis pas membre
            val publicGroups = if (filter == 0 || filter == 3) runCatching {
                GroupRepository.publicGroups().filter { me !in it.memberIds && match(it) }.take(10)
            }.getOrDefault(emptyList()) else emptyList()

            results.removeAllViews()
            if (people.isNotEmpty()) {
                section("PERSONNES")
                people.forEach { (id, name, user) ->
                    row(GroupUi.initials(name.ifBlank { user }), id, name.ifBlank { "Utilisateur" }, if (user.isNotEmpty()) "@$user" else "") {
                        ProfileActivity.open(this@SearchActivity, id)
                    }
                }
                found += people.size
            }
            if (posts.isNotEmpty()) {
                section("PUBLICATIONS")
                posts.forEach { d ->
                    val post = Post(
                        id = d.id, userId = d.getString("userId").orEmpty(), username = d.getString("username").orEmpty(),
                        displayName = d.getString("displayName").orEmpty(), content = d.getString("content").orEmpty(),
                        likesCount = (d.getLong("likesCount") ?: 0).toInt(), commentsCount = (d.getLong("commentsCount") ?: 0).toInt(),
                        createdAt = d.getTimestamp("createdAt")
                    )
                    val name = post.displayName.ifBlank { "Utilisateur" }
                    row(GroupUi.initials(name), post.userId, name,
                        post.content.ifBlank { "📷 Photo" } + "\n❤ ${post.likesCount}   💬 ${post.commentsCount}") {
                        Comments.open(this@SearchActivity, vm, post)
                    }
                }
                found += posts.size
            }
            if (groups.isNotEmpty()) {
                section("MES GROUPES")
                groups.forEach { g ->
                    row(g.emoji.ifBlank { GroupUi.initials(g.name) }, g.id, g.name, "${g.memberIds.size} membres") {
                        startActivity(Intent(this@SearchActivity, GroupChatActivity::class.java).putExtra(GroupChatActivity.EXTRA_GROUP_ID, g.id))
                    }
                }
                found += groups.size
            }
            if (publicGroups.isNotEmpty()) {
                section("GROUPES PUBLICS")
                publicGroups.forEach { g ->
                    row(g.emoji.ifBlank { GroupUi.initials(g.name) }, g.id, g.name, "🌍 ${g.memberIds.size} membres · touchez pour rejoindre") {
                        androidx.appcompat.app.AlertDialog.Builder(this@SearchActivity)
                            .setTitle("${g.emoji}  ${g.name}")
                            .setMessage((if (g.description.isNotEmpty()) g.description + "\n\n" else "") + "Groupe public · ${g.memberIds.size} membres")
                            .setPositiveButton("Rejoindre") { _, _ ->
                                lifecycleScope.launch {
                                    runCatching { GroupRepository.joinPublic(g) }
                                        .onSuccess { startActivity(Intent(this@SearchActivity, GroupChatActivity::class.java).putExtra(GroupChatActivity.EXTRA_GROUP_ID, it)) }
                                        .onFailure { GroupUi.toast(this@SearchActivity, GroupUi.errorText(it)) }
                                }
                            }
                            .setNegativeButton("Annuler", null).show()
                    }
                }
                found += publicGroups.size
            }
            if (found == 0) hint("Aucun résultat pour « $raw ».\nEssayez un autre mot ou un @identifiant.")
        }
    }
}
