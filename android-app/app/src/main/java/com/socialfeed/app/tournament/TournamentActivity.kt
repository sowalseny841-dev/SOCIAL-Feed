package com.socialfeed.app.tournament

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.firebase.Timestamp
import com.google.firebase.firestore.ListenerRegistration
import com.socialfeed.app.R
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.GroupUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Petits éléments d'interface communs aux écrans des tournois. */
abstract class TournamentBase : AppCompatActivity() {
    protected lateinit var body: LinearLayout
    protected lateinit var titleView: TextView
    protected lateinit var top: LinearLayout
    /** Zone fixe sous la barre du haut (onglets) : ne défile pas */
    protected lateinit var sticky: LinearLayout
    protected fun dp(v: Int) = GroupUi.dp(this, v)

    protected fun page(title: String) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(getColor(R.color.background)) }
        top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.primary)); setPadding(dp(4), dp(6), dp(12), dp(6))
        }
        top.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_l_back); setColorFilter(getColor(R.color.white)); background = null
            contentDescription = "Retour"; setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        titleView = TextView(this).apply {
            text = title; textSize = 18f; setTextColor(getColor(R.color.white)); typeface = Typeface.DEFAULT_BOLD; maxLines = 2
        }
        top.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(32)) }
        root.addView(top)
        sticky = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), 0) }
        root.addView(sticky)
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // Ces écrans n'ont pas de champ : au retour d'une fenêtre de recherche, le clavier se ferme
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        window.statusBarColor = getColor(R.color.primary_dark)
    }

    protected fun card(parent: LinearLayout = body): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(getColor(R.color.surface)) }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    protected fun text(parent: LinearLayout, s: String, size: Float = 14f, bold: Boolean = false, secondary: Boolean = false): TextView =
        TextView(this).apply {
            text = s; textSize = size
            setTextColor(getColor(if (secondary) R.color.text_secondary else R.color.text_primary))
            if (bold) typeface = Typeface.DEFAULT_BOLD
            parent.addView(this)
        }

    protected fun section(s: String) = TextView(this).apply {
        text = s; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.06f
        setTextColor(getColor(R.color.text_secondary)); setPadding(dp(4), dp(12), 0, dp(6))
        body.addView(this)
    }

    protected fun button(parent: LinearLayout, label: String, outlined: Boolean = false, icon: Int = 0, f: () -> Unit): TextView =
        TextView(this).apply {
            text = label; textSize = 15f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(48); setPadding(dp(16), 0, dp(16), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                if (outlined) { setColor(Color.TRANSPARENT); setStroke(dp(1), getColor(R.color.primary_text)) } else setColor(getColor(R.color.primary_fill))
            }
            val fg = if (outlined) getColor(R.color.primary_text) else getColor(R.color.white)
            setTextColor(fg)
            if (icon != 0) {
                // Icône Material (pas d'émoji) à gauche du libellé, centrée avec lui
                val d = getDrawable(icon)?.mutate()?.apply { setTint(fg); setBounds(0, 0, dp(20), dp(20)) }
                setCompoundDrawablesRelative(d, null, null, null); compoundDrawablePadding = dp(8)
            }
            setOnClickListener { f() }
            parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }

    protected fun input(hint: String, value: String = "", max: Int = 60) = EditText(this).apply {
        this.hint = hint; setText(value); setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(max))
    }

    protected fun form(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); views.forEach { addView(it) }
    }

    protected fun fail(e: Throwable) =
        GroupUi.toast(this, if (e is TournamentException) e.message ?: "Erreur" else GroupUi.errorText(e))

    protected fun go(done: String? = null, f: suspend () -> Unit) {
        lifecycleScope.launch { runCatching { f() }.onSuccess { done?.let { GroupUi.toast(this@TournamentBase, it) } }.onFailure(::fail) }
    }

    /** Ferme le clavier tant que la fenêtre de recherche est encore ouverte (après, Android l'ignore) */
    protected fun hideKeyboard(field: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    protected fun hideKeyboardAfter(dialog: AlertDialog, field: View) {
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { hideKeyboard(field); dialog.dismiss() }
        dialog.setOnCancelListener { hideKeyboard(field) }
    }

    protected fun day(ts: Timestamp?) = ts?.let { SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRENCH).format(it.toDate()) } ?: "—"
}

/** Liste des tournois, invitations reçues, création. */
class TournamentsActivity : TournamentBase() {
    companion object { fun open(ctx: Context) = ctx.startActivity(Intent(ctx, TournamentsActivity::class.java)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page("🏆 Tournois")
    }

    override fun onResume() { super.onResume(); load() }

    private fun load(): Job = lifecycleScope.launch {
        val list = runCatching { TournamentRepository.list() }.getOrElse { body.removeAllViews(); fail(it); return@launch }
        // Invitations en attente (tournois aux inscriptions ouvertes)
        val invites = list.filter { it.regOpen }.flatMap { t ->
            runCatching { TournamentRepository.myInvites(t.id) }.getOrDefault(emptyList()).map { t to it }
        }
        body.removeAllViews()
        if (invites.isNotEmpty()) {
            section("INVITATIONS")
            invites.forEach { (t, team) ->
                val c = card()
                text(c, "⚽ ${team.name}", 16f, bold = true)
                text(c, "Le coach ${team.coachName} vous invite dans son équipe · ${t.name}", 13.5f, secondary = true)
                button(c, "Accepter") { go("Bienvenue dans ${team.name} !") { TournamentRepository.accept(t, team); load() } }
                button(c, "Refuser", outlined = true) { go("Invitation refusée") { TournamentRepository.decline(t, team); load() } }
            }
        }
        section("TOURNOIS")
        if (list.isEmpty()) text(card(), "Aucun tournoi pour l'instant. Créez le premier !", secondary = true)
        list.forEach { t ->
            val c = card()
            text(c, t.name, 17f, bold = true)
            text(c, "📍 ${t.place.ifBlank { "Lieu à préciser" }}  ·  📅 ${day(t.startAt)}", 13.5f, secondary = true)
            text(c, t.statusLabel + if (t.regOpen) " jusqu'au ${day(t.regDeadline)}" else "", 13.5f).setTextColor(getColor(R.color.primary_text))
            c.setOnClickListener { TournamentActivity.open(this@TournamentsActivity, t.id) }
            c.contentDescription = "Ouvrir le tournoi ${t.name}"
        }
        val admin = TournamentRepository.isAppAdmin()
        if (admin || TournamentRepository.canCreate()) button(body, "Créer un tournoi", outlined = true, icon = R.drawable.ic_l_plus) { create() }
        else {
            val c = card()
            text(c, "Pour organiser un tournoi, demandez l'autorisation à l'administrateur de SocialFeed. Donnez-lui votre identifiant :", 13.5f, secondary = true)
            val id = TournamentRepository.uid
            text(c, id, 13f, bold = true).apply { setTextIsSelectable(true); setPadding(0, dp(8), 0, 0) }
            button(c, "Copier mon identifiant", outlined = true) {
                (getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Identifiant SocialFeed", id))
                GroupUi.toast(this@TournamentsActivity, "Identifiant copié")
            }
        }
        if (admin) button(body, "Qui peut créer des tournois ?", outlined = true, icon = R.drawable.ic_l_shield) { manageCreators() }
    }

    /** Administrateur : autoriser / retirer des créateurs de tournois. */
    private fun manageCreators() = lifecycleScope.launch {
        val list = runCatching { TournamentRepository.creators() }.getOrElse { fail(it); return@launch }
        val box = LinearLayout(this@TournamentsActivity).apply { orientation = LinearLayout.VERTICAL }
        if (list.isEmpty()) text(box, "Personne pour l'instant (à part vous).", secondary = true)
        val dialog = AlertDialog.Builder(this@TournamentsActivity).setTitle("Créateurs de tournois")
            .setView(form(box, TextView(this@TournamentsActivity).apply {
                text = "Touchez un nom pour lui retirer le droit."; textSize = 13f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(10), 0, 0)
            }))
            .setPositiveButton("＋ Autoriser quelqu'un") { _, _ -> addCreator() }
            .setNegativeButton("Fermer", null).create()
        list.forEach { (who, name) ->
            text(box, "✅ $name", 16f).apply {
                setPadding(0, dp(9), 0, dp(9))
                setOnClickListener {
                    AlertDialog.Builder(this@TournamentsActivity).setMessage("Retirer à $name le droit de créer des tournois ?")
                        .setPositiveButton("Retirer") { _, _ -> go("$name ne peut plus créer de tournoi") { TournamentRepository.removeCreator(who); dialog.dismiss() } }
                        .setNegativeButton("Annuler", null).show()
                }
            }
        }
        dialog.show()
    }

    private fun addCreator() {
        val q = input("Nom ou identifiant")
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val dialog = AlertDialog.Builder(this).setTitle("Autoriser à créer des tournois").setView(form(q, results))
            .setNegativeButton("Fermer", null).show()
        hideKeyboardAfter(dialog, q)
        var job: Job? = null
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                job?.cancel()
                val qs = s?.toString().orEmpty()
                job = lifecycleScope.launch {
                    delay(300)
                    val users = runCatching { GroupRepository.searchUsers(qs) }.getOrDefault(emptyList())
                    results.removeAllViews()
                    users.forEach { u ->
                        text(results, "${u.displayName}  @${u.username}", 16f).apply {
                            setPadding(0, dp(9), 0, dp(9))
                            setOnClickListener { hideKeyboard(q); go("${u.displayName} peut maintenant créer des tournois") { TournamentRepository.addCreator(u); dialog.dismiss() } }
                        }
                    }
                }
            }
        })
    }

    private fun create() {
        val name = input("Nom (ex. : Tournoi 5×5 des quartiers)", max = 80)
        val place = input("Lieu (ex. : Terrain de Kaloum)", max = 120)
        var start: Calendar? = null
        var deadline: Calendar? = null
        val startBtn = TextView(this).apply { text = "📅 Date de début : à choisir"; textSize = 15f; setPadding(0, dp(14), 0, dp(10)) }
        val dlBtn = TextView(this).apply { text = "⏳ Fin des inscriptions : à choisir"; textSize = 15f; setPadding(0, dp(10), 0, dp(10)) }
        fun pick(onPick: (Calendar) -> Unit) {
            val c = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d -> onPick(Calendar.getInstance().apply { set(y, m, d, 23, 59, 0) }) },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply { datePicker.minDate = c.timeInMillis }.show()
        }
        startBtn.setOnClickListener { pick { start = it.apply { set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0) }; startBtn.text = "📅 Début : " + day(Timestamp(it.time)) } }
        dlBtn.setOnClickListener { pick { deadline = it; dlBtn.text = "⏳ Inscriptions jusqu'au " + day(Timestamp(it.time)) } }
        val dialog = AlertDialog.Builder(this).setTitle("Créer un tournoi")
            .setView(form(name, place, startBtn, dlBtn, TextView(this).apply {
                text = "Équipes de 5 à 10 joueurs, chacun avec son compte. Vous serez l'organisateur."
                textSize = 13f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(8), 0, 0)
            }))
            .setPositiveButton("Créer", null).setNegativeButton("Annuler", null).create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString().trim()
            val s = start; val d = deadline
            when {
                n.length < 3 -> name.error = "3 caractères au minimum"
                s == null -> GroupUi.toast(this, "Choisissez la date de début")
                d == null -> GroupUi.toast(this, "Choisissez la fin des inscriptions")
                d.after(s) -> GroupUi.toast(this, "Les inscriptions doivent finir avant le début du tournoi")
                else -> go {
                    val id = TournamentRepository.create(n, place.text.toString(), Timestamp(s.time), Timestamp(d.time))
                    dialog.dismiss(); TournamentActivity.open(this, id)
                }
            }
        }
    }
}

/** Un tournoi : informations, mon équipe, équipes inscrites. Mise à jour en direct. */
class TournamentActivity : TournamentBase() {
    companion object {
        private const val EXTRA = "tid"
        fun open(ctx: Context, tid: String) = ctx.startActivity(Intent(ctx, TournamentActivity::class.java).putExtra(EXTRA, tid))
    }

    private lateinit var tid: String
    private var t: Tournament? = null
    private var teams: List<Team> = emptyList()
    private var matches: List<Match> = emptyList()
    private var tab = 0 // 0 équipes, 1 poules, 2 matchs, 3 buteurs
    private var openMatch: AlertDialog? = null
    private var openMatchId: String? = null
    private val subs = mutableListOf<ListenerRegistration>()
    private var openTeam: AlertDialog? = null
    private var openTeamId: String? = null
    /** Matchs dont une saisie attend le réseau */
    private var pendingIds: Set<String> = emptySet()
    private var autoTab = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tid = intent.getStringExtra(EXTRA) ?: return finish()
        page("Tournoi")
        top.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_l_more); setColorFilter(getColor(R.color.white)); background = null
            contentDescription = "Plus d'actions"; setOnClickListener { v -> actionsMenu(v) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    // Écoute seulement quand l'écran est visible (avant : jusqu'à sa fermeture, même appli en arrière-plan)
    override fun onStart() {
        super.onStart()
        if (subs.isNotEmpty() || !::tid.isInitialized) return
        subs += TournamentRepository.ref(tid).addSnapshotListener { s, _ -> if (s != null && s.exists()) { t = Tournament.from(s); render() } }
        subs += TournamentRepository.teams(tid).addSnapshotListener { s, _ ->
            if (s != null) { teams = s.documents.map { Team.from(it) }.sortedBy { it.name.lowercase() }; render() }
        }
        subs += TournamentRepository.matches(tid).addSnapshotListener(com.google.firebase.firestore.MetadataChanges.INCLUDE) { s, _ ->
            if (s != null) {
                matches = s.documents.map { Match.from(it) }.sortedWith(compareBy({ it.at?.seconds ?: Long.MAX_VALUE }, { it.pool }))
                pendingIds = s.documents.filter { it.metadata.hasPendingWrites() }.map { it.id }.toSet()
                render()
            }
        }
    }

    override fun onStop() { subs.forEach { it.remove() }; subs.clear(); super.onStop() }

    private fun render() {
        val t = t ?: return
        if (isFinishing || isDestroyed) return
        val me = TournamentRepository.uid
        titleView.text = t.name
        body.removeAllViews()
        // La feuille de match ouverte suit le direct (buts saisis par l'arbitre)
        openMatchId?.let { id -> if (openMatch?.isShowing == true) matches.firstOrNull { it.id == id }?.let { showMatch(t, it) } }

        // Palmarès
        if (t.status == "termine" && t.championName.isNotEmpty()) {
            val p = card()
            p.background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(getColor(R.color.primary_fill)) }
            text(p, "🏆 Champion : ${t.championName}", 19f, bold = true).setTextColor(Color.WHITE)
            if (t.finalistName.isNotEmpty()) text(p, "🥈 Finaliste : ${t.finalistName}", 15f).setTextColor(Color.WHITE)
            if (t.topScorer.isNotEmpty()) text(p, "⚽ Meilleur buteur : ${t.topScorer}", 15f).setTextColor(Color.WHITE)
        }

        val role = when { t.isOrg(me) -> "organisateur"; t.isRef(me) -> "arbitre"; else -> "" }
        val info = card()
        if (!t.drawn) {
            // Inscriptions : la fiche complète, utile pour décider de s'inscrire
            text(info, "📍 ${t.place.ifBlank { "Lieu à préciser" }}", 14f, secondary = true)
            text(info, "📅 Début : ${day(t.startAt)}", 14f, secondary = true)
            text(info, "⏳ Inscriptions jusqu'au ${day(t.regDeadline)}", 14f, secondary = true)
            text(info, "⚽ Football 5×5 · ${t.minPlayers} à ${t.maxPlayers} joueurs par équipe · poules puis élimination directe", 13.5f, secondary = true)
            text(info, t.statusLabel, 14f, bold = true).setTextColor(getColor(R.color.primary_text))
            if (t.isOrg(me)) text(info, "Vous êtes organisateur : touchez une équipe pour la valider ou la refuser.", 13f, secondary = true)
        } else {
            // Tournoi lancé : une seule ligne, les matchs passent devant
            text(info, "📍 ${t.place.ifBlank { "Lieu à préciser" }} · ${shortDay(t.startAt)}", 14f, secondary = true).maxLines = 2
            text(info, t.statusLabel + if (role.isNotEmpty()) " · vous êtes $role" else "", 14f, bold = true).setTextColor(getColor(R.color.primary_text))
        }
        if (t.isOrg(me)) {
            if (t.status == "inscriptions") button(info, "Clore les inscriptions et tirer au sort", icon = R.drawable.ic_l_check) { askDraw() }
            // Phase finale : l'action du moment reste visible
            val ko = matches.filter { it.knockout }
            val poolDone = matches.any { !it.knockout } && matches.filter { !it.knockout }.all { it.done }
            val current = Knockout.ORDER.lastOrNull { ph -> ko.any { it.phase == ph } }
            val roundDone = current != null && ko.filter { it.phase == current }.all { it.done && it.winnerId.isNotEmpty() }
            when {
                t.status == "termine" -> {}
                poolDone && ko.isEmpty() -> button(info, "Lancer la phase finale", icon = R.drawable.ic_l_trophy) {
                    go("Phase finale programmée !") { TournamentRepository.startKnockout(t, teams, matches); tab = 2; render() }
                }
                roundDone && current != "finale" -> {
                    val next = Knockout.ORDER[Knockout.ORDER.indexOf(current) + 1]
                    button(info, "Programmer : ${Knockout.phaseLabel(next).removePrefix("🏆 ")}", icon = R.drawable.ic_l_play) { go("${Knockout.phaseLabel(next)} programmée") { TournamentRepository.nextRound(t, teams, matches); tab = 2; render() } }
                }
                roundDone && current == "finale" -> button(info, "Clôturer et annoncer le champion", icon = R.drawable.ic_l_trophy) { closeTournament(t) }
            }
        }

        sticky.removeAllViews()
        if (t.drawn && autoTab && matches.isNotEmpty()) { autoTab = false; if (matches.any { it.live }) tab = 2 }
        if (t.drawn) {
            val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(2)) }
            listOf("Équipes", "Poules", "Matchs", "Buteurs").forEachIndexed { i, label ->
                tabs.addView(TextView(this).apply {
                    text = label; textSize = 13.5f; gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(4), 0, dp(4), 0); maxLines = 1
                    typeface = if (i == tab) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (i == tab) Color.WHITE else getColor(R.color.text_primary))
                    background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(if (i == tab) getColor(R.color.primary_fill) else getColor(R.color.surface)) }
                    contentDescription = "Onglet $label"
                    isSelected = i == tab // TalkBack annonce l'onglet ouvert
                    setOnClickListener { tab = i; render() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i < 3) marginEnd = dp(6) })
            }
            sticky.addView(tabs)
            if (tab == 1) { renderPools(t); return }
            if (tab == 2) { renderMatches(t); return }
            if (tab == 3) { renderScorers(); return }
        }

        // Ma situation dans ce tournoi
        val mine = teams.firstOrNull { me in it.playerIds || it.coachId == me }
        val invited = teams.filter { me in it.invited }
        section("MON ÉQUIPE")
        when {
            mine != null -> {
                val c = card()
                teamHeader(c, mine)
                text(c, if (mine.isCoach(me)) "Vous êtes le coach" else "Vous êtes joueur", 13.5f, secondary = true)
                button(c, if (mine.isCoach(me)) "Gérer mon équipe" else "Voir mon équipe") { showTeam(mine) }
            }
            invited.isNotEmpty() -> invited.forEach { team ->
                val c = card()
                teamHeader(c, team)
                text(c, "Le coach ${team.coachName} vous invite. En acceptant, vous jouerez pour cette équipe dans tout le tournoi.", 13.5f, secondary = true)
                button(c, "Accepter") { go("Bienvenue dans ${team.name} !") { TournamentRepository.accept(t, team) } }
                button(c, "Refuser", outlined = true) { go("Invitation refusée") { TournamentRepository.decline(t, team) } }
            }
            t.regOpen -> {
                val c = card()
                text(c, "Vous êtes coach ? Inscrivez votre équipe, puis invitez vos joueurs (chacun doit avoir un compte).", 14f)
                button(c, "Inscrire mon équipe") { teamForm(null) }
            }
            else -> text(card(), "Les inscriptions sont closes.", secondary = true)
        }

        val validated = teams.count { it.status == "validated" }
        section("ÉQUIPES INSCRITES (${teams.size}) · $validated VALIDÉE${if (validated > 1) "S" else ""}")
        if (teams.isEmpty()) text(card(), "Aucune équipe pour l'instant.", secondary = true)
        teams.forEach { team ->
            val c = card()
            teamHeader(c, team)
            text(c, "Coach : ${team.coachName} · ${team.playerIds.size}/${t.maxPlayers} joueurs · ${team.statusLabel}", 13.5f, secondary = true)
            c.setOnClickListener { showTeam(team) }
            c.contentDescription = "Équipe ${team.name}, ${team.statusLabel}"
        }
        // La fiche d'équipe ouverte suit les changements
        openTeamId?.let { id -> if (openTeam?.isShowing == true) teams.firstOrNull { it.id == id }?.let { showTeam(it) } ?: openTeam?.dismiss() }
    }

    /** Message après une saisie : sans réseau, on dit qu'elle partira au retour de la connexion */
    private fun sent(msg: String) = if (com.socialfeed.app.services.Net.isOnline) msg else "$msg · envoi au retour du réseau"
    private fun teamName(id: String) = teams.firstOrNull { it.id == id }?.name ?: "Équipe"
    private fun teamColor(id: String) = runCatching { Color.parseColor(teams.firstOrNull { it.id == id }?.color) }.getOrDefault(getColor(R.color.primary_fill))
    private fun shortDay(ts: Timestamp?) = ts?.let { SimpleDateFormat("EEE d MMM", Locale.FRENCH).format(it.toDate()) } ?: "date à venir"

    /** Texte lisible sur un fond de couleur d'équipe : blanc ou presque noir selon le contraste. */
    private fun onColor(bg: Int): Int {
        fun lum(c: Int) = listOf(Color.red(c), Color.green(c), Color.blue(c)).map { v -> val x = v / 255.0; if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
            .let { 0.2126 * it[0] + 0.7152 * it[1] + 0.0722 * it[2] }
        return if ((1.05) / (lum(bg) + 0.05) >= 4.5) Color.WHITE else Color.rgb(33, 33, 33)
    }

    /** Actions secondaires, dans le menu de la barre du haut. */
    private fun actionsMenu(anchor: View) {
        val t = t ?: return
        val me = TournamentRepository.uid
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (t.isOrg(me)) {
            items += "Arbitres (${t.refereeIds.size})" to { manageReferees(t) }
            if (t.drawn && matches.none { it.status != "prevu" }) items += "Refaire le tirage au sort" to { askDraw() }
        }
        items += "Partager le suivi en direct" to { Poster.shareLive(this, t) }
        items += "Partager l'affiche du tournoi" to { Poster.share(this, t, teams, matches) }
        android.widget.PopupMenu(this, anchor).apply {
            items.forEachIndexed { i, (label, _) -> menu.add(0, i, i, label) }
            setOnMenuItemClickListener { items[it.itemId].second(); true }
        }.show()
    }

    private fun renderPools(t: Tournament) {
        t.pools.forEach { (pool, ids) ->
            section("POULE $pool")
            val c = card()
            val names = teams.associate { it.id to it.name }
            val poolMatches = matches.filter { it.pool == pool && it.phase == "poule" }
            fun row(cells: List<String>, bold: Boolean, highlight: Boolean = false) {
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(6)) }
                if (highlight) r.setBackgroundColor(getColor(R.color.primary_soft))
                cells.forEachIndexed { i, v ->
                    r.addView(TextView(this).apply {
                        text = v; textSize = 13.5f; maxLines = 1
                        gravity = if (i == 0) Gravity.START else Gravity.CENTER
                        setTextColor(getColor(if (bold) R.color.text_primary else R.color.text_secondary)); if (bold || i == cells.lastIndex) typeface = Typeface.DEFAULT_BOLD
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, if (i == 0) 4f else 1f))
                }
                c.addView(r)
            }
            val played = poolMatches.count { it.done }
            row(listOf("Équipe", "J", "G", "N", "P", "Diff", "Pts"), bold = false)
            Rankings.pool(ids, names, poolMatches).forEachIndexed { i, st ->
                row(listOf("${i + 1}. ${st.name}", "${st.played}", "${st.won}", "${st.drawn}", "${st.lost}",
                    (if (st.diff > 0) "+" else "") + st.diff, "${st.points} pts"), bold = true, highlight = i < 2 && played > 0)
            }
            text(c, when {
                played == 0 -> "Aucun match joué · les 2 premières se qualifient"
                played < poolMatches.size -> "$played/${poolMatches.size} matchs joués · en vert : en position de qualification"
                else -> "Poule terminée · en vert : qualifiées"
            }, 12.5f, secondary = true).setPadding(0, dp(6), 0, 0)
        }
    }

    private fun renderMatches(t: Tournament) {
        val me = TournamentRepository.uid
        val myTeam = teams.firstOrNull { me in it.playerIds || it.coachId == me }?.id
        if (matches.isEmpty()) { text(card(), "Pas encore de calendrier.", secondary = true); return }
        text(body, if (t.canScore(me)) "Touchez un match pour saisir le score, les buteurs et les cartons." else "Touchez un match pour voir les buts et les cartons.", 13f, secondary = true).setPadding(dp(4), dp(4), 0, dp(4))
        val dayFmt = SimpleDateFormat("EEEE d MMMM", Locale.FRENCH)
        val hour = SimpleDateFormat("HH:mm", Locale.FRENCH)
        // Le jour J : le direct (ou le prochain match) passe en tête
        val live = matches.filter { it.live }
        val featured = live.ifEmpty { listOfNotNull(matches.firstOrNull { it.status == "prevu" }.takeIf { t.status == "en_cours" }) }
        if (featured.isNotEmpty()) {
            section(if (live.isNotEmpty()) "🔴 EN DIRECT" else "PROCHAIN MATCH")
            featured.forEach { matchCard(t, it, myTeam, hour) }
            section("TOUT LE CALENDRIER")
        }
        var lastDay = ""
        matches.forEach { m ->
            val d = m.at?.toDate()?.let { dayFmt.format(it) } ?: "Date à fixer"
            if (d != lastDay) { section(d.uppercase(Locale.FRENCH)); lastDay = d }
            matchCard(t, m, myTeam, hour)
        }
    }

    private fun matchCard(t: Tournament, m: Match, myTeam: String?, hour: SimpleDateFormat) {
            val c = card()
            val mine = myTeam != null && (m.homeId == myTeam || m.awayId == myTeam)
            text(c, "${m.at?.toDate()?.let { hour.format(it) } ?: "--:--"} · ${m.label()}" +
                (if (m.field.isNotBlank()) " · ${m.field}" else "") + (if (mine) " · ⭐ votre équipe" else ""), 13f, secondary = true)
            val score = if (m.homeScore != null && m.awayScore != null) "  ${m.homeScore} – ${m.awayScore}  " else "  –  "
            text(c, teamName(m.homeId) + score + teamName(m.awayId), 16.5f, bold = true)
            if (m.live) text(c, "🔴 EN DIRECT · ${m.minuteNow()}'", 13f, bold = true).setTextColor(getColor(R.color.live))
            else if (m.done) text(c, "Terminé", 13f, secondary = true)
            else text(c, "À jouer", 13f, secondary = true)
            if (m.done && m.penalties) text(c, "Qualifié aux tirs au but : ${teamName(m.winnerId)}", 13f, secondary = true)
            if (m.id in pendingIds) text(c, "⏳ En attente de réseau", 13f, bold = true)
            c.contentDescription = "${teamName(m.homeId)} contre ${teamName(m.awayId)}, " + when { m.done -> "terminé"; m.live -> "en direct"; else -> "à jouer" }
            c.setOnClickListener { showMatch(t, m) }
    }

    private fun renderScorers() {
        val list = Rankings.scorers(matches)
        section("MEILLEURS BUTEURS")
        val c = card()
        if (list.isEmpty()) text(c, "Aucun but pour l'instant.", secondary = true)
        list.take(30).forEachIndexed { i, sc ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6))
                contentDescription = "${i + 1}. ${sc.name}, ${teamName(sc.teamId)}, ${sc.goals} but${if (sc.goals > 1) "s" else ""}" }
            val who = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            text(who, "${i + 1}. ${sc.name}", 15f, bold = i < 3)
            text(who, teamName(sc.teamId), 13f, secondary = true)
            r.addView(who, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(TextView(this).apply { text = "${sc.goals} ⚽"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.text_primary)) })
            c.addView(r)
        }
        val cards = matches.flatMap { it.events }.filter { it.type != "but" }
        if (cards.isNotEmpty()) {
            section("CARTONS")
            val k = card()
            cards.groupBy { it.playerId to it.playerName }.toList().sortedByDescending { it.second.size }.forEach { (who, evs) ->
                text(k, "${evs.joinToString("") { it.icon }}  ${who.second} · ${teamName(evs.first().teamId)}", 14.5f).setPadding(0, dp(5), 0, dp(5))
            }
        }
    }

    /** Feuille de match : tableau d'affichage, déroulement ; saisie par les organisateurs et arbitres. */
    private fun showMatch(t: Tournament, m: Match) {
        val me = TournamentRepository.uid
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(8)) }
        val home = teamName(m.homeId); val away = teamName(m.awayId)
        val hs = m.homeScore ?: 0; val aws = m.awayScore ?: 0
        // Tableau d'affichage : chaque score au-dessus du nom de son équipe
        val board = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES; isFocusable = true
            contentDescription = "Score $hs à $aws : $home $hs, $away $aws"
        }
        fun side(score: Int, name: String, teamId: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(TextView(this@TournamentActivity).apply { text = "$score"; textSize = 40f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.text_primary)); gravity = Gravity.CENTER })
            addView(View(this@TournamentActivity).apply { background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(teamColor(teamId)) } },
                LinearLayout.LayoutParams(dp(28), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(4) })
            addView(TextView(this@TournamentActivity).apply { text = name; textSize = 14.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.text_primary)); gravity = Gravity.CENTER; maxLines = 2 })
        }
        board.addView(side(hs, home, m.homeId), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        board.addView(TextView(this).apply { text = "–"; textSize = 32f; setTextColor(getColor(R.color.text_secondary)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        board.addView(side(aws, away, m.awayId), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(board)
        text(box, when { m.live -> "🔴 EN DIRECT · ${m.minuteNow()}'"; m.done -> "Match terminé"; else -> "À jouer · ${m.at?.toDate()?.let { SimpleDateFormat("HH:mm", Locale.FRENCH).format(it) } ?: "--:--"} · ${m.field}" }, 14f, bold = true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0); if (m.live) setTextColor(getColor(R.color.live))
        }
        if (m.done && m.penalties) text(box, "Qualifié aux tirs au but : ${teamName(m.winnerId)}", 13f, secondary = true).gravity = Gravity.CENTER
        if (m.id in pendingIds) text(box, "⏳ En attente de réseau : la saisie sera envoyée au retour de la connexion", 13f, bold = true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0)
        }

        val canScore = t.canScore(me)
        if (m.events.isNotEmpty()) text(box, "DÉROULEMENT", 12.5f, bold = true).setPadding(0, dp(12), 0, dp(4))
        val last = m.events.lastOrNull()
        m.events.sortedBy { it.minute }.forEach { e ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply { text = "${e.minute}'  ${e.icon}  ${e.playerName} (${teamName(e.teamId)})"; textSize = 15f; setTextColor(getColor(R.color.text_primary)); setPadding(0, dp(5), 0, dp(5)) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // Annuler : à côté de l'événement concerné
            if (canScore && m.live && e == last) row.addView(TextView(this).apply {
                text = "Annuler"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.primary_text))
                gravity = Gravity.CENTER; minHeight = dp(48); minWidth = dp(48); setPadding(dp(10), 0, dp(4), 0)
                contentDescription = "Annuler : ${e.icon} ${e.playerName}"
                setOnClickListener { go(sent("Annulé")) { TournamentRepository.undoEvent(t, m, e) } }
            })
            box.addView(row)
        }

        fun row(vararg views: TextView) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { i, v ->
                (v.parent as? ViewGroup)?.removeView(v)
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(8); if (i < views.size - 1) marginEnd = dp(8) })
            }
            box.addView(this)
        }
        if (canScore) when {
            m.status == "prevu" -> button(box, "Coup d'envoi", icon = R.drawable.ic_l_play) { go(sent("Match commencé")) { TournamentRepository.kickoff(t, m) } }
            m.live -> {
                // Les deux gestes du terrain, en grand, aux couleurs des équipes
                fun goal(teamId: String, name: String) = button(box, "⚽ But pour\n$name") { pickPlayer(t, m, teamId, "but") }.apply {
                    val bg = teamColor(teamId)
                    background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(bg) }
                    setTextColor(onColor(bg)); minHeight = dp(72); maxLines = 3
                }
                row(goal(m.homeId, home), goal(m.awayId, away))
                row(button(box, "🟨 Carton jaune", outlined = true) { pickTeamThenPlayer(t, m, "jaune") },
                    button(box, "🟥 Carton rouge", outlined = true) { pickTeamThenPlayer(t, m, "rouge") })
                box.addView(View(this).apply { setBackgroundColor(getColor(R.color.line)) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(20) })
                button(box, "Fin du match", outlined = true, icon = R.drawable.ic_l_flag) {
                    AlertDialog.Builder(this).setMessage("Terminer le match sur le score de $hs – $aws ?")
                        .setPositiveButton("Terminer") { _, _ -> endMatch(t, m) }
                        .setNegativeButton("Annuler", null).show()
                }
            }
            m.done -> {
                button(box, "Publier le résultat dans le fil", outlined = true, icon = R.drawable.ic_l_send) { publish(resultText(t, m)) }
                button(box, "Rouvrir pour corriger", outlined = true, icon = R.drawable.ic_l_edit) { go { TournamentRepository.reopen(t, m) } }
            }
        }
        // L'horaire ne se change pas pendant le match
        if (t.isOrg(me) && !m.live) button(box, "Horaire et terrain", outlined = true, icon = R.drawable.ic_l_settings) { editMatch(t, m) }
        openMatch?.dismiss()
        openMatchId = m.id
        openMatch = AlertDialog.Builder(this).setTitle(m.label().removePrefix("🏆 ")).setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Fermer", null).show()
    }

    /** Fin du match ; en phase finale, un nul se décide aux tirs au but. */
    private fun endMatch(t: Tournament, m: Match) {
        val h = m.homeScore ?: 0; val a = m.awayScore ?: 0
        if (!m.knockout) { go(sent("Match terminé, classement mis à jour")) { TournamentRepository.finish(t, m) }; return }
        if (h != a) { go(sent("Match terminé")) { TournamentRepository.finish(t, m, if (h > a) m.homeId else m.awayId) }; return }
        AlertDialog.Builder(this).setTitle("Égalité : qui gagne aux tirs au but ?")
            .setItems(arrayOf(teamName(m.homeId), teamName(m.awayId))) { _, i ->
                go(sent("Match terminé (tirs au but)")) { TournamentRepository.finish(t, m, if (i == 0) m.homeId else m.awayId, penalties = true) }
            }.show()
    }

    private fun resultText(t: Tournament, m: Match): String {
        val goals = m.events.filter { it.type == "but" }.sortedBy { it.minute }
        return "⚽ ${t.name} · ${m.label().removePrefix("🏆 ")}\n\n${teamName(m.homeId)} ${m.homeScore ?: 0} – ${m.awayScore ?: 0} ${teamName(m.awayId)}" +
            (if (m.penalties) "\n(${teamName(m.winnerId)} qualifié aux tirs au but)" else "") +
            (if (goals.isNotEmpty()) "\n\nButeurs : " + goals.joinToString(", ") { "${it.playerName} ${it.minute}'" } else "") +
            "\n\nSuivez le tournoi en direct : ${Poster.liveLink(t.id)}"
    }

    /** Publie dans le fil (avec les mots-clés de recherche). */
    private fun publish(text: String) {
        androidx.lifecycle.ViewModelProvider(this)[com.socialfeed.app.ui.feed.FeedViewModel::class.java].createPost(text) { ok ->
            runOnUiThread { GroupUi.toast(this, if (ok) "Publié dans le fil 📣" else "Publication impossible, vérifiez la connexion") }
        }
    }

    private fun closeTournament(t: Tournament) {
        val final = matches.firstOrNull { it.phase == "finale" && it.done } ?: return
        val champion = teamName(final.winnerId)
        val finalist = teamName(if (final.winnerId == final.homeId) final.awayId else final.homeId)
        val best = Rankings.scorers(matches).firstOrNull()
        val scorer = best?.let { "${it.name} (${teamName(it.teamId)}, ${it.goals} but${if (it.goals > 1) "s" else ""})" } ?: ""
        AlertDialog.Builder(this).setTitle("Clôturer le tournoi")
            .setMessage("🏆 Champion : $champion\n🥈 Finaliste : $finalist" + (if (scorer.isNotEmpty()) "\n⚽ Meilleur buteur : $scorer" else "") +
                "\n\nLe palmarès sera publié dans le fil.")
            .setPositiveButton("Clôturer et publier") { _, _ ->
                go("Tournoi terminé, bravo à $champion !") {
                    TournamentRepository.close(t, champion, finalist, scorer)
                    publish("🏆 $champion remporte le ${t.name} !\n\n🥈 Finaliste : $finalist" +
                        (if (scorer.isNotEmpty()) "\n⚽ Meilleur buteur : $scorer" else "") +
                        "\n\nBravo à toutes les équipes et merci aux supporters. Rendez-vous au prochain tournoi sur SocialFeed !" +
                        "\nRésultats complets : ${Poster.liveLink(t.id)}")
                }
            }.setNegativeButton("Annuler", null).show()
    }

    private fun pickTeamThenPlayer(t: Tournament, m: Match, type: String) {
        AlertDialog.Builder(this).setTitle(if (type == "jaune") "🟨 Carton jaune pour" else "🟥 Carton rouge pour")
            .setItems(arrayOf(teamName(m.homeId), teamName(m.awayId))) { _, i -> pickPlayer(t, m, if (i == 0) m.homeId else m.awayId, type) }.show()
    }

    private fun pickPlayer(t: Tournament, m: Match, teamId: String, type: String) {
        val roster = teams.firstOrNull { it.id == teamId }?.roster().orEmpty()
        val labels = roster.map { (if (it.number > 0) "${it.number}. " else "") + it.name } + "Joueur inconnu"
        AlertDialog.Builder(this).setTitle(if (type == "but") "Qui a marqué ? (${m.minuteNow()}')" else "Quel joueur ?")
            .setItems(labels.toTypedArray()) { _, i ->
                go(sent(if (type == "but") "But enregistré ⚽" else "Carton enregistré")) {
                    TournamentRepository.addEvent(t, m, type, teamId, roster.getOrNull(i), m.minuteNow())
                }
            }.show()
    }

    private fun manageReferees(t: Tournament) = lifecycleScope.launch {
        val names = TournamentRepository.names(t.refereeIds)
        val box = LinearLayout(this@TournamentActivity).apply { orientation = LinearLayout.VERTICAL }
        if (names.isEmpty()) text(box, "Aucun arbitre. Les organisateurs peuvent aussi saisir les scores.", secondary = true)
        val dialog = AlertDialog.Builder(this@TournamentActivity).setTitle("Arbitres")
            .setView(form(box, TextView(this@TournamentActivity).apply {
                text = "Les arbitres saisissent le score, les buteurs et les cartons de tous les matchs."
                textSize = 13f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(10), 0, 0)
            }))
            .setPositiveButton("＋ Nommer un arbitre") { _, _ -> addReferee(t) }
            .setNegativeButton("Fermer", null).create()
        names.forEach { (uid, name) ->
            val row = LinearLayout(this@TournamentActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this@TournamentActivity).apply { text = name; textSize = 16f; setTextColor(getColor(R.color.text_primary)) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this@TournamentActivity).apply {
                text = "Retirer"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.red))
                gravity = Gravity.CENTER; minHeight = dp(48); setPadding(dp(12), 0, 0, 0); contentDescription = "Retirer $name des arbitres"
                setOnClickListener {
                    AlertDialog.Builder(this@TournamentActivity).setMessage("Retirer $name des arbitres ? Il ne pourra plus saisir les scores.")
                        .setPositiveButton("Retirer") { _, _ -> go("$name n'est plus arbitre") { TournamentRepository.removeReferee(t, uid); dialog.dismiss() } }
                        .setNegativeButton("Annuler", null).show()
                }
            })
            box.addView(row)
        }
        dialog.show()
    }

    private fun addReferee(t: Tournament) {
        val q = input("Nom ou identifiant")
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val dialog = AlertDialog.Builder(this).setTitle("Nommer un arbitre").setView(form(q, results)).setNegativeButton("Fermer", null).show()
        hideKeyboardAfter(dialog, q)
        var job: Job? = null
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                job?.cancel()
                val qs = s?.toString().orEmpty()
                job = lifecycleScope.launch {
                    delay(300)
                    val users = runCatching { GroupRepository.searchUsers(qs) }.getOrDefault(emptyList())
                    results.removeAllViews()
                    users.forEach { u ->
                        text(results, "${u.displayName}  @${u.username}", 16f).apply {
                            setPadding(0, dp(9), 0, dp(9))
                            setOnClickListener { hideKeyboard(q); go("${u.displayName} est arbitre du tournoi") { TournamentRepository.addReferee(t, u); dialog.dismiss() } }
                        }
                    }
                }
            }
        })
    }

    private fun askDraw() {
        val t = t ?: return
        val ok = teams.filter { it.status == "validated" }
        val left = teams.size - ok.size
        val p = Draw.poolCount(ok.size)
        AlertDialog.Builder(this)
            .setTitle("Tirage au sort")
            .setMessage("${ok.size} équipes validées → $p poule${if (p > 1) "s" else ""}, calendrier créé automatiquement (un match toutes les ${Draw.MATCH_MINUTES} min à partir du ${day(t.startAt)} à 9 h)." +
                (if (left > 0) "\n\n⚠️ $left équipe(s) non validée(s) ne participeront pas." else "") +
                (if (t.status == "inscriptions") "\n\nLes inscriptions seront closes." else "\n\nLe calendrier actuel sera remplacé."))
            .setPositiveButton("Lancer le tirage") { _, _ ->
                go("Tirage effectué ! Les poules et le calendrier sont prêts.") { TournamentRepository.draw(t, teams, matches); tab = 1 }
            }
            .setNegativeButton("Annuler", null).show()
    }

    private fun editMatch(t: Tournament, m: Match) {
        val cal = Calendar.getInstance().apply { m.at?.let { time = it.toDate() } }
        val field = input("Terrain", m.field, 40)
        val whenBtn = TextView(this).apply { textSize = 15f; setPadding(0, dp(14), 0, dp(8)) }
        fun paint() { whenBtn.text = "🕘 " + SimpleDateFormat("EEEE d MMMM 'à' HH:mm", Locale.FRENCH).format(cal.time) + "  (touchez pour changer)" }
        paint()
        whenBtn.setOnClickListener {
            DatePickerDialog(this, { _, y, mo, d ->
                cal.set(y, mo, d)
                android.app.TimePickerDialog(this, { _, h, mi -> cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, mi); paint() },
                    cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }
        AlertDialog.Builder(this).setTitle("${teamName(m.homeId)} – ${teamName(m.awayId)}").setView(form(whenBtn, field))
            .setPositiveButton("Enregistrer") { _, _ -> go("Match modifié") { TournamentRepository.setMatchTime(t, m, Timestamp(cal.time), field.text.toString()) } }
            .setNegativeButton("Annuler", null).show()
    }

    private fun openTeamChat(t: Tournament, team: Team) {
        val me = TournamentRepository.uid
        lifecycleScope.launch {
            runCatching {
                if (team.isCoach(me)) TournamentRepository.syncTeamChat(t, team)
                else team.groupId.ifEmpty { throw TournamentException("Le coach n'a pas encore créé la discussion de l'équipe.") }
            }.onSuccess { gid ->
                startActivity(Intent(this@TournamentActivity, com.socialfeed.app.groups.GroupChatActivity::class.java)
                    .putExtra(com.socialfeed.app.groups.GroupChatActivity.EXTRA_GROUP_ID, gid))
            }.onFailure(::fail)
        }
    }

    private fun teamHeader(c: LinearLayout, team: Team) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply {
            text = GroupUi.initials(team.name); gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            background = GroupUi.circle(runCatching { Color.parseColor(team.color) }.getOrDefault(getColor(R.color.primary)))
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text(col, team.name, 16.5f, bold = true)
        if (team.quartier.isNotBlank()) text(col, team.quartier, 13f, secondary = true)
        row.addView(col)
        c.addView(row)
    }

    /** Fiche d'équipe : effectif ; actions selon le rôle (coach, joueur, organisateur). */
    private fun showTeam(team: Team) {
        val t = t ?: return
        val me = TournamentRepository.uid
        val coach = team.isCoach(me) && t.regOpen
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(6), dp(20), dp(8)) }
        text(box, "${team.statusLabel} · coach : ${team.coachName}", 13.5f, secondary = true)
        text(box, "EFFECTIF ${team.playerIds.size}/${t.maxPlayers}" + if (team.playerIds.size < t.minPlayers) " · il manque ${t.minPlayers - team.playerIds.size} joueur(s)" else "", 12.5f, bold = true)
            .setPadding(0, dp(12), 0, dp(4))
        val roster = team.roster()
        if (roster.isEmpty()) text(box, "Aucun joueur pour l'instant.", secondary = true)
        roster.forEach { p ->
            val line = text(box, (if (p.number > 0) "${p.number}. " else "• ") + p.name +
                (if (p.pos == "gardien") "  🧤 gardien" else "") + (if (team.captainId == p.uid) "  ⭐ capitaine" else "") +
                (if (p.uid == team.coachId) "  (coach)" else ""), 15.5f)
            line.setPadding(0, dp(7), 0, dp(7))
            if (coach) line.setOnClickListener { playerOptions(team, p) }
        }
        if (coach && team.invited.isNotEmpty()) {
            text(box, "INVITATIONS EN ATTENTE", 12.5f, bold = true).setPadding(0, dp(12), 0, dp(4))
            val pending = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            box.addView(pending)
            lifecycleScope.launch {
                TournamentRepository.names(team.invited).forEach { (uid, name) ->
                    text(pending, "✉️ $name · touchez pour annuler", 14.5f, secondary = true).apply {
                        setPadding(0, dp(6), 0, dp(6))
                        setOnClickListener { go("Invitation annulée") { TournamentRepository.cancelInvite(t, team, uid) } }
                    }
                }
            }
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (team.isCoach(me) || me in team.playerIds)
            actions += (if (team.isCoach(me)) "💬 Discussion de l'équipe (ajoute les joueurs)" else "💬 Discussion de l'équipe") to { openTeamChat(t, team) }
        if (coach) {
            actions += "➕ Inviter un joueur" to { invite(team) }
            if (me !in team.playerIds) actions += "🏃 Je joue aussi" to { go("Vous êtes dans l'effectif") { TournamentRepository.coachPlays(t, team) } }
            actions += "✏️ Modifier l'équipe" to { teamForm(team) }
            actions += "🗑 Supprimer l'équipe" to {
                AlertDialog.Builder(this).setMessage("Supprimer ${team.name} ? Les joueurs pourront rejoindre une autre équipe.")
                    .setPositiveButton("Supprimer") { _, _ -> go("Équipe supprimée") { TournamentRepository.deleteTeam(t, team) } }
                    .setNegativeButton("Annuler", null).show()
            }
        }
        if (me in team.playerIds && !team.isCoach(me) && t.status == "inscriptions") actions += "🚪 Quitter l'équipe" to {
            AlertDialog.Builder(this).setMessage("Quitter ${team.name} ?")
                .setPositiveButton("Quitter") { _, _ -> go("Vous avez quitté l'équipe") { TournamentRepository.leave(t, team) } }
                .setNegativeButton("Annuler", null).show()
        }
        if (t.isOrg(me)) {
            if (team.status != "validated") actions += "✅ Valider l'équipe" to { go("${team.name} est validée") { TournamentRepository.setStatus(t, team, "validated") } }
            if (team.status != "refused") actions += "⛔ Refuser l'équipe" to { go("${team.name} est refusée") { TournamentRepository.setStatus(t, team, "refused") } }
            if (team.status != "pending") actions += "⏳ Remettre en attente" to { go { TournamentRepository.setStatus(t, team, "pending") } }
        }
        actions.forEach { (label, f) -> button(box, label, outlined = true) { openTeam?.dismiss(); f() } }
        openTeam?.dismiss()
        openTeamId = team.id
        openTeam = AlertDialog.Builder(this).setTitle(team.name).setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Fermer", null).setOnDismissListener { }.show()
    }

    private fun playerOptions(team: Team, p: Player) {
        val t = t ?: return
        val items = arrayOf("Numéro et poste", if (team.captainId == p.uid) "Retirer le brassard de capitaine" else "Nommer capitaine", "Retirer de l'équipe")
        AlertDialog.Builder(this).setTitle(p.name).setItems(items) { _, i ->
            when (i) {
                0 -> {
                    val num = input("Numéro (1 à 99)", if (p.number > 0) p.number.toString() else "", 2).apply { inputType = InputType.TYPE_CLASS_NUMBER }
                    val positions = arrayOf("joueur", "gardien")
                    var pos = positions.indexOf(p.pos).coerceAtLeast(0)
                    val posBtn = TextView(this).apply { textSize = 15f; setPadding(0, dp(14), 0, dp(8)) }
                    fun paint() { posBtn.text = "Poste : " + (if (pos == 1) "🧤 gardien" else "joueur de champ") + "  (touchez pour changer)" }
                    paint(); posBtn.setOnClickListener { pos = 1 - pos; paint() }
                    AlertDialog.Builder(this).setTitle(p.name).setView(form(num, posBtn))
                        .setPositiveButton("Enregistrer") { _, _ ->
                            val n = num.text.toString().toIntOrNull()?.coerceIn(0, 99) ?: 0
                            go { TournamentRepository.setPlayer(t, team, p.uid, n, positions[pos]) }
                        }.setNegativeButton("Annuler", null).show()
                }
                1 -> go { TournamentRepository.setCaptain(t, team, p.uid) }
                2 -> AlertDialog.Builder(this).setMessage("Retirer ${p.name} de l'équipe ?")
                    .setPositiveButton("Retirer") { _, _ -> go("${p.name} a été retiré(e)") { TournamentRepository.removePlayer(t, team, p.uid) } }
                    .setNegativeButton("Annuler", null).show()
            }
        }.show()
    }

    /** Recherche d'un compte par son nom, puis invitation. */
    private fun invite(team: Team) {
        val t = t ?: return
        val q = input("Nom ou identifiant du joueur")
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tip = TextView(this).apply {
            text = "Le joueur doit avoir un compte SocialFeed. Il reçoit l'invitation dans « Tournois » et doit l'accepter."
            textSize = 13f; setTextColor(getColor(R.color.text_secondary)); setPadding(0, dp(10), 0, 0)
        }
        val dialog = AlertDialog.Builder(this).setTitle("Inviter un joueur").setView(form(q, results, tip))
            .setNegativeButton("Fermer", null).show()
        hideKeyboardAfter(dialog, q)
        var job: Job? = null
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                job?.cancel()
                val qs = s?.toString().orEmpty()
                job = lifecycleScope.launch {
                    delay(300)
                    val users = runCatching { GroupRepository.searchUsers(qs) }.getOrDefault(emptyList())
                    results.removeAllViews()
                    if (qs.isNotBlank() && users.isEmpty()) text(results, "Aucun compte trouvé", secondary = true)
                    users.forEach { u ->
                        val state = when { u.uid in team.playerIds -> " · dans l'équipe"; u.uid in team.invited -> " · déjà invité"; else -> "" }
                        text(results, "${u.displayName}  @${u.username}$state", 16f).apply {
                            setPadding(0, dp(9), 0, dp(9))
                            if (state.isEmpty()) setOnClickListener {
                                hideKeyboard(q)
                                go("Invitation envoyée à ${u.displayName}") { TournamentRepository.invite(t, team, u); dialog.dismiss() }
                            } else alpha = 0.5f
                        }
                    }
                }
            }
        })
    }

    /** Inscrire (team == null) ou modifier une équipe. */
    private fun teamForm(team: Team?) {
        val t = t ?: return
        val name = input("Nom de l'équipe (ex. : Kaloum FC)", team?.name.orEmpty(), 40)
        val quartier = input("Quartier", team?.quartier.orEmpty(), 60)
        var color = team?.color ?: TeamColors.ALL[0]
        val swatches = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(14), 0, dp(4)) }
        fun paint() {
            swatches.removeAllViews()
            TeamColors.ALL.forEach { c ->
                swatches.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL; setColor(Color.parseColor(c))
                        if (c == color) setStroke(dp(3), getColor(R.color.text_primary))
                    }
                    contentDescription = "Couleur" + if (c == color) " choisie" else ""
                    setOnClickListener { color = c; paint() }
                }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) })
            }
        }
        paint()
        val dialog = AlertDialog.Builder(this).setTitle(if (team == null) "Inscrire mon équipe" else "Modifier l'équipe")
            .setView(form(name, quartier, TextView(this).apply { text = "Couleur du maillot"; textSize = 13f; setPadding(0, dp(12), 0, 0) },
                android.widget.HorizontalScrollView(this).apply { addView(swatches) }))
            .setPositiveButton(if (team == null) "Inscrire" else "Enregistrer", null).setNegativeButton("Annuler", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString().trim()
            if (n.length < 2) { name.error = "2 caractères au minimum"; return@setOnClickListener }
            if (team == null) go("Équipe inscrite ! Invitez maintenant vos joueurs.") {
                TournamentRepository.foundTeam(t, n, quartier.text.toString(), color); dialog.dismiss()
            } else go("Équipe modifiée") {
                TournamentRepository.editTeam(t, team, n, quartier.text.toString(), color); dialog.dismiss()
            }
        }
    }
}
