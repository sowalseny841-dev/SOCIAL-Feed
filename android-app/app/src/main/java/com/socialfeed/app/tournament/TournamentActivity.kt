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
    protected fun dp(v: Int) = GroupUi.dp(this, v)

    protected fun page(title: String) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(getColor(R.color.background)) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.primary)); setPadding(dp(4), dp(6), dp(12), dp(6))
        }
        top.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_l_back); setColorFilter(getColor(R.color.white)); background = null
            contentDescription = "Retour"; setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        titleView = TextView(this).apply {
            text = title; textSize = 19f; setTextColor(getColor(R.color.white)); typeface = Typeface.DEFAULT_BOLD; maxLines = 1
        }
        top.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(32)) }
        root.addView(top)
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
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

    protected fun button(parent: LinearLayout, label: String, outlined: Boolean = false, f: () -> Unit): TextView =
        TextView(this).apply {
            text = label; textSize = 15f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(46); setPadding(dp(16), 0, dp(16), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(23).toFloat()
                if (outlined) { setColor(Color.TRANSPARENT); setStroke(dp(1), getColor(R.color.primary)) } else setColor(getColor(R.color.primary))
            }
            setTextColor(if (outlined) getColor(R.color.primary) else getColor(R.color.white))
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
            text(c, t.statusLabel + if (t.regOpen) " jusqu'au ${day(t.regDeadline)}" else "", 13.5f).setTextColor(getColor(R.color.primary))
            c.setOnClickListener { TournamentActivity.open(this@TournamentsActivity, t.id) }
            c.contentDescription = "Ouvrir le tournoi ${t.name}"
        }
        val admin = TournamentRepository.isAppAdmin()
        if (admin || TournamentRepository.canCreate()) button(body, "＋ Créer un tournoi", outlined = true) { create() }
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
        if (admin) button(body, "👑 Qui peut créer des tournois ?", outlined = true) { manageCreators() }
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
                            setOnClickListener { go("${u.displayName} peut maintenant créer des tournois") { TournamentRepository.addCreator(u); dialog.dismiss() } }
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
    private var tab = 0 // 0 équipes, 1 poules, 2 matchs
    private val subs = mutableListOf<ListenerRegistration>()
    private var openTeam: AlertDialog? = null
    private var openTeamId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tid = intent.getStringExtra(EXTRA) ?: return finish()
        page("Tournoi")
        subs += TournamentRepository.ref(tid).addSnapshotListener { s, _ -> if (s != null && s.exists()) { t = Tournament.from(s); render() } }
        subs += TournamentRepository.teams(tid).addSnapshotListener { s, _ ->
            if (s != null) { teams = s.documents.map { Team.from(it) }.sortedBy { it.name.lowercase() }; render() }
        }
        subs += TournamentRepository.matches(tid).addSnapshotListener { s, _ ->
            if (s != null) { matches = s.documents.map { Match.from(it) }.sortedWith(compareBy({ it.at?.seconds ?: Long.MAX_VALUE }, { it.pool })); render() }
        }
    }

    override fun onDestroy() { subs.forEach { it.remove() }; super.onDestroy() }

    private fun render() {
        val t = t ?: return
        if (isFinishing || isDestroyed) return
        val me = TournamentRepository.uid
        titleView.text = t.name
        body.removeAllViews()

        val info = card()
        text(info, t.name, 19f, bold = true)
        text(info, "📍 ${t.place.ifBlank { "Lieu à préciser" }}", 14f, secondary = true)
        text(info, "📅 Début : ${day(t.startAt)}", 14f, secondary = true)
        text(info, "⏳ Inscriptions jusqu'au ${day(t.regDeadline)}", 14f, secondary = true)
        text(info, "⚽ Football 5×5 · ${t.minPlayers} à ${t.maxPlayers} joueurs par équipe · poules puis élimination directe", 13.5f, secondary = true)
        text(info, t.statusLabel, 14f, bold = true).setTextColor(getColor(R.color.primary))
        if (t.isOrg(me)) {
            text(info, if (t.status == "inscriptions") "Vous êtes organisateur : touchez une équipe pour la valider ou la refuser."
                       else "Vous êtes organisateur : touchez un match pour changer son horaire ou son terrain.", 13f, secondary = true)
            val started = matches.any { it.status != "prevu" }
            if (t.status == "inscriptions") button(info, "🎲 Clore les inscriptions et tirer au sort") { askDraw() }
            else if (t.drawn && !started) button(info, "🔁 Refaire le tirage au sort", outlined = true) { askDraw() }
        }

        if (t.drawn) {
            val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, dp(4)) }
            listOf("Équipes", "Poules", "Matchs").forEachIndexed { i, label ->
                tabs.addView(TextView(this).apply {
                    text = label; textSize = 14f; gravity = Gravity.CENTER; minHeight = dp(38); setPadding(dp(16), 0, dp(16), 0)
                    typeface = if (i == tab) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (i == tab) Color.WHITE else getColor(R.color.text_primary))
                    background = GradientDrawable().apply { cornerRadius = dp(19).toFloat(); setColor(if (i == tab) getColor(R.color.primary) else getColor(R.color.surface)) }
                    contentDescription = "Onglet $label"
                    setOnClickListener { tab = i; render() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            }
            body.addView(tabs)
            if (tab == 1) { renderPools(t); return }
            if (tab == 2) { renderMatches(t); return }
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

    private fun teamName(id: String) = teams.firstOrNull { it.id == id }?.name ?: "Équipe"

    private fun renderPools(t: Tournament) {
        t.pools.forEach { (pool, ids) ->
            section("POULE $pool")
            val c = card()
            ids.mapNotNull { id -> teams.firstOrNull { it.id == id } }.forEach { team ->
                teamHeader(c, team)
                c.addView(View(this), LinearLayout.LayoutParams(1, dp(8)))
            }
            val n = matches.count { it.pool == pool && it.phase == "poule" }
            text(c, "$n matchs · chaque équipe rencontre toutes les autres · les 2 premières se qualifient", 13f, secondary = true)
        }
    }

    private fun renderMatches(t: Tournament) {
        val me = TournamentRepository.uid
        val myTeam = teams.firstOrNull { me in it.playerIds || it.coachId == me }?.id
        if (matches.isEmpty()) { text(card(), "Pas encore de calendrier.", secondary = true); return }
        if (t.isOrg(me)) text(body, "Touchez un match pour changer l'horaire ou le terrain.", 13f, secondary = true).setPadding(dp(4), dp(4), 0, dp(4))
        val dayFmt = SimpleDateFormat("EEEE d MMMM", Locale.FRENCH)
        val hour = SimpleDateFormat("HH:mm", Locale.FRENCH)
        var lastDay = ""
        matches.forEach { m ->
            val d = m.at?.toDate()?.let { dayFmt.format(it) } ?: "Date à fixer"
            if (d != lastDay) { section(d.uppercase(Locale.FRENCH)); lastDay = d }
            val c = card()
            val mine = myTeam != null && (m.homeId == myTeam || m.awayId == myTeam)
            text(c, "${m.at?.toDate()?.let { hour.format(it) } ?: "--:--"} · Poule ${m.pool} · journée ${m.round}" +
                (if (m.field.isNotBlank()) " · ${m.field}" else "") + (if (mine) " · ⭐ votre équipe" else ""), 13f, secondary = true)
            val score = if (m.homeScore != null && m.awayScore != null) "  ${m.homeScore} – ${m.awayScore}  " else "  –  "
            text(c, teamName(m.homeId) + score + teamName(m.awayId), 16.5f, bold = true)
            c.contentDescription = "${teamName(m.homeId)} contre ${teamName(m.awayId)}"
            if (t.isOrg(me)) c.setOnClickListener { editMatch(t, m) }
        }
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
