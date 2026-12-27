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
        button(body, "＋ Créer un tournoi", outlined = true) { create() }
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
        if (t.isOrg(me)) text(info, "Vous êtes organisateur : touchez une équipe pour la valider ou la refuser.", 13f, secondary = true)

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
