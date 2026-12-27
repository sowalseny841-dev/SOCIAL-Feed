package com.socialfeed.app.tournament

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.socialfeed.app.groups.GroupRepository
import com.socialfeed.app.groups.UserLite
import kotlinx.coroutines.tasks.await

/**
 * Tournois (football 5×5 des quartiers…).
 *
 * tournaments/{tid}                    le tournoi (organisateurs, dates, statut)
 *   ├─ entries/{uid}                   LA place d'une personne dans ce tournoi : {teamId, role}
 *   │                                  → une seule équipe par tournoi (garanti par les règles)
 *   └─ teams/{teamId}                  l'équipe : coach, effectif (comptes), invitations, statut
 */
data class Tournament(
    val id: String,
    val name: String,
    val place: String,
    val startAt: Timestamp?,
    val regDeadline: Timestamp?,
    val status: String,
    val ownerId: String,
    val organizerIds: List<String>,
    val minPlayers: Int,
    val maxPlayers: Int,
    /** Poules après le tirage : « A » → ids des équipes */
    val pools: Map<String, List<String>> = emptyMap(),
    /** Arbitres : saisissent score, buteurs et cartons */
    val refereeIds: List<String> = emptyList()
) {
    fun isRef(uid: String) = uid in refereeIds
    fun canScore(uid: String) = isOrg(uid) || isRef(uid)
    val drawn get() = pools.isNotEmpty()
    val regOpen get() = status == "inscriptions" && (regDeadline?.let { it > Timestamp.now() } ?: false)
    fun isOrg(uid: String) = uid in organizerIds
    val statusLabel get() = when {
        status == "termine" -> "Terminé"
        status == "en_cours" -> "En cours"
        regOpen -> "Inscriptions ouvertes"
        else -> "Inscriptions closes"
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(d: DocumentSnapshot) = Tournament(
            id = d.id,
            name = d.getString("name") ?: "Tournoi",
            place = d.getString("place") ?: "",
            startAt = d.getTimestamp("startAt"),
            regDeadline = d.getTimestamp("regDeadline"),
            status = d.getString("status") ?: "inscriptions",
            ownerId = d.getString("ownerId") ?: "",
            organizerIds = (d.get("organizerIds") as? List<String>) ?: emptyList(),
            minPlayers = (d.getLong("minPlayers") ?: 5).toInt(),
            maxPlayers = (d.getLong("maxPlayers") ?: 10).toInt(),
            pools = ((d.get("pools") as? Map<String, List<String>>) ?: emptyMap()).toSortedMap(),
            refereeIds = (d.get("refereeIds") as? List<String>) ?: emptyList()
        )
    }
}

data class Player(val uid: String, val name: String, val number: Int, val pos: String)

data class Team(
    val id: String,
    val name: String,
    val quartier: String,
    val color: String,
    val coachId: String,
    val coachName: String,
    val status: String,
    val playerIds: List<String>,
    val players: Map<String, Player>,
    val invited: List<String>,
    val captainId: String,
    /** Discussion de l'équipe (groupe créé par le coach) */
    val groupId: String = ""
) {
    fun isCoach(uid: String) = uid == coachId
    fun roster() = playerIds.mapNotNull { players[it] }.sortedWith(compareBy({ if (it.pos == "gardien") 0 else 1 }, { if (it.number == 0) 99 else it.number }, { it.name }))
    val statusLabel get() = when (status) { "validated" -> "✅ Validée"; "refused" -> "⛔ Refusée"; else -> "⏳ En attente" }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(d: DocumentSnapshot): Team {
            val raw = (d.get("players") as? Map<String, Map<String, Any?>>) ?: emptyMap()
            return Team(
                id = d.id,
                name = d.getString("name") ?: "Équipe",
                quartier = d.getString("quartier") ?: "",
                color = d.getString("color") ?: TeamColors.ALL[0],
                coachId = d.getString("coachId") ?: "",
                coachName = d.getString("coachName") ?: "Coach",
                status = d.getString("status") ?: "pending",
                playerIds = (d.get("playerIds") as? List<String>) ?: emptyList(),
                players = raw.mapValues { (uid, m) ->
                    Player(uid, m["name"] as? String ?: "Joueur", (m["number"] as? Number)?.toInt() ?: 0, m["pos"] as? String ?: "joueur")
                },
                invited = (d.get("invited") as? List<String>) ?: emptyList(),
                captainId = d.getString("captainId") ?: "",
                groupId = d.getString("groupId") ?: ""
            )
        }
    }
}

/** Un match du calendrier. */
data class Match(
    val id: String,
    val phase: String,
    val pool: String,
    val round: Int,
    val homeId: String,
    val awayId: String,
    val homeName: String,
    val awayName: String,
    val at: Timestamp?,
    val field: String,
    val status: String,
    val homeScore: Int?,
    val awayScore: Int?,
    val events: List<MatchEvent> = emptyList(),
    val startedAt: Timestamp? = null
) {
    val live get() = status == "en_direct"
    val done get() = status == "termine"
    /** Minute de jeu (depuis le coup d'envoi) */
    fun minuteNow() = startedAt?.let { ((System.currentTimeMillis() - it.toDate().time) / 60_000).toInt().coerceIn(0, 99) } ?: 0

    companion object {
        fun from(d: DocumentSnapshot) = Match(
            id = d.id,
            phase = d.getString("phase") ?: "poule",
            pool = d.getString("pool") ?: "",
            round = (d.getLong("round") ?: 1).toInt(),
            homeId = d.getString("homeId") ?: "",
            awayId = d.getString("awayId") ?: "",
            homeName = d.getString("homeName") ?: "Équipe",
            awayName = d.getString("awayName") ?: "Équipe",
            at = d.getTimestamp("at"),
            field = d.getString("field") ?: "",
            status = d.getString("status") ?: "prevu",
            homeScore = d.getLong("homeScore")?.toInt(),
            awayScore = d.getLong("awayScore")?.toInt(),
            events = ((d.get("events") as? List<*>) ?: emptyList<Any>()).mapNotNull { MatchEvent.from(it) },
            startedAt = d.getTimestamp("startedAt")
        )
    }
}

/** But ou carton. [raw] = le document tel qu'enregistré (pour l'annuler avec arrayRemove). */
data class MatchEvent(val id: String, val type: String, val teamId: String, val playerId: String, val playerName: String, val minute: Int, val raw: Map<String, Any?>) {
    val icon get() = when (type) { "but" -> "⚽"; "jaune" -> "🟨"; "rouge" -> "🟥"; else -> "•" }
    companion object {
        @Suppress("UNCHECKED_CAST")
        fun from(o: Any?): MatchEvent? {
            val m = o as? Map<String, Any?> ?: return null
            return MatchEvent(m["id"] as? String ?: "", m["type"] as? String ?: "", m["teamId"] as? String ?: "",
                m["playerId"] as? String ?: "", m["playerName"] as? String ?: "Inconnu", (m["minute"] as? Number)?.toInt() ?: 0, m)
        }
    }
}

/** Ligne du classement d'une poule. */
data class Standing(val teamId: String, val name: String, var played: Int = 0, var won: Int = 0, var drawn: Int = 0, var lost: Int = 0,
                    var goalsFor: Int = 0, var goalsAgainst: Int = 0) {
    val points get() = won * 3 + drawn
    val diff get() = goalsFor - goalsAgainst
}

/** Classements calculés dans l'appli à partir des matchs terminés (3 pts victoire, 1 nul, 0 défaite). */
object Rankings {
    fun pool(teamIds: List<String>, names: Map<String, String>, matches: List<Match>): List<Standing> {
        val table = teamIds.associateWith { Standing(it, names[it] ?: "Équipe") }
        matches.filter { it.done && it.homeScore != null && it.awayScore != null }.forEach { m ->
            val h = table[m.homeId] ?: return@forEach; val a = table[m.awayId] ?: return@forEach
            val hs = m.homeScore!!; val ab = m.awayScore!!
            h.played++; a.played++
            h.goalsFor += hs; h.goalsAgainst += ab; a.goalsFor += ab; a.goalsAgainst += hs
            when { hs > ab -> { h.won++; a.lost++ }; hs < ab -> { a.won++; h.lost++ }; else -> { h.drawn++; a.drawn++ } }
        }
        return table.values.sortedWith(compareByDescending<Standing> { it.points }.thenByDescending { it.diff }
            .thenByDescending { it.goalsFor }.thenBy { it.name.lowercase() })
    }

    data class Scorer(val playerId: String, val name: String, val teamId: String, val goals: Int)

    fun scorers(matches: List<Match>): List<Scorer> =
        matches.flatMap { m -> m.events.filter { it.type == "but" && it.playerId.isNotEmpty() } }
            .groupBy { it.playerId }
            .map { (id, evs) -> Scorer(id, evs.first().playerName, evs.first().teamId, evs.size) }
            .sortedWith(compareByDescending<Scorer> { it.goals }.thenBy { it.name.lowercase() })
}

/**
 * Tirage au sort et calendrier (calculés dans l'appli : pas de Cloud Functions sur le plan gratuit).
 * Poules de 3 à 5 équipes (de 4 autant que possible), chacun rencontre chacun une fois.
 */
object Draw {
    const val MATCH_MINUTES = 25

    fun poolCount(n: Int) = maxOf(1, (n + 2) / 4)

    fun pools(teamIds: List<String>, random: kotlin.random.Random = kotlin.random.Random.Default): Map<String, List<String>> {
        val p = poolCount(teamIds.size)
        val shuffled = teamIds.shuffled(random)
        return (0 until p).associate { i -> ('A' + i).toString() to shuffled.filterIndexed { k, _ -> k % p == i } }
    }

    /** Rencontres par journée (méthode du cercle) : liste de journées, chacune une liste de paires. */
    fun rounds(ids: List<String>): List<List<Pair<String, String>>> {
        val list = ids.toMutableList<String?>()
        if (list.size % 2 == 1) list.add(null) // équipe au repos
        val n = list.size
        return (0 until n - 1).map { r ->
            val round = (0 until n / 2).mapNotNull { i ->
                val a = list[i]; val b = list[n - 1 - i]
                if (a == null || b == null) null else if (r % 2 == 0) a to b else b to a
            }
            list.add(1, list.removeAt(n - 1)) // rotation, la première reste fixe
            round
        }
    }
}

object TeamColors {
    val ALL = listOf("#0B6E4F", "#C62828", "#1565C0", "#F9A825", "#6A1B9A", "#EF6C00", "#212121", "#00838F")
}

class TournamentException(message: String) : Exception(message)

object TournamentRepository {
    private val db get() = FirebaseFirestore.getInstance()
    val uid get() = GroupRepository.uid
    fun ref(tid: String) = db.collection("tournaments").document(tid)
    fun teams(tid: String) = ref(tid).collection("teams")
    private fun entry(tid: String, who: String) = ref(tid).collection("entries").document(who)

    // ── Droit de créer un tournoi ──
    suspend fun isAppAdmin(): Boolean = runCatching { db.collection("admins").document(uid).get().await().exists() }.getOrDefault(false)
    suspend fun canCreate(): Boolean = isAppAdmin() ||
        runCatching { db.collection("tournamentCreators").document(uid).get().await().exists() }.getOrDefault(false)
    suspend fun creators(): List<Pair<String, String>> =
        db.collection("tournamentCreators").get().await().documents.map { it.id to (it.getString("name") ?: "Compte") }
    suspend fun addCreator(user: UserLite) {
        db.collection("tournamentCreators").document(user.uid)
            .set(mapOf("name" to user.displayName.take(60), "at" to FieldValue.serverTimestamp())).await()
    }
    suspend fun removeCreator(who: String) { db.collection("tournamentCreators").document(who).delete().await() }

    fun matches(tid: String) = ref(tid).collection("matches")

    suspend fun list(): List<Tournament> =
        db.collection("tournaments").orderBy("startAt", Query.Direction.DESCENDING).limit(30).get().await()
            .documents.map { Tournament.from(it) }

    suspend fun get(tid: String) = Tournament.from(ref(tid).get().await())

    suspend fun create(name: String, place: String, startAt: Timestamp, regDeadline: Timestamp): String {
        val doc = db.collection("tournaments").document()
        if (!canCreate()) throw TournamentException("Vous n'êtes pas autorisé à créer un tournoi. Demandez l'autorisation à l'administrateur.")
        try { doc.set(mapOf(
            "name" to name.trim(), "place" to place.trim(), "startAt" to startAt, "regDeadline" to regDeadline,
            "status" to "inscriptions", "ownerId" to uid, "organizerIds" to listOf(uid), "refereeIds" to emptyList<String>(),
            "minPlayers" to 5, "maxPlayers" to 10, "createdAt" to FieldValue.serverTimestamp()
        )).await() } catch (e: FirebaseFirestoreException) {
            throw TournamentException(if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED)
                "Vous n'êtes pas autorisé à créer un tournoi. Demandez l'autorisation à l'administrateur."
                else "Création impossible, vérifiez la connexion.")
        }
        return doc.id
    }

    /** Ma place dans ce tournoi : id de l'équipe (ou null). */
    suspend fun myTeamId(tid: String): String? = entry(tid, uid).get().await().getString("teamId")

    /** Équipes où je suis invité (dans ce tournoi). */
    suspend fun myInvites(tid: String): List<Team> =
        teams(tid).whereArrayContains("invited", uid).get().await().documents.map { Team.from(it) }

    /** Fonder une équipe : j'en deviens le coach et je prends ma place dans le tournoi. */
    suspend fun foundTeam(t: Tournament, name: String, quartier: String, color: String): String {
        myTeamId(t.id)?.let { throw TournamentException("Vous êtes déjà inscrit dans une équipe de ce tournoi.") }
        val me = GroupRepository.me()
        val team = teams(t.id).document()
        val b = db.batch()
        b.set(team, mapOf(
            "name" to name.trim(), "quartier" to quartier.trim(), "color" to color,
            "coachId" to me.uid, "coachName" to me.displayName, "status" to "pending",
            "playerIds" to emptyList<String>(), "players" to emptyMap<String, Any>(), "invited" to emptyList<String>(),
            "captainId" to "", "createdAt" to FieldValue.serverTimestamp()
        ))
        b.set(entry(t.id, me.uid), mapOf("teamId" to team.id, "role" to "coach", "at" to FieldValue.serverTimestamp()))
        commit(b, "Inscription impossible (inscriptions closes ou déjà inscrit).")
        return team.id
    }

    suspend fun editTeam(t: Tournament, team: Team, name: String, quartier: String, color: String) {
        teams(t.id).document(team.id).update(mapOf("name" to name.trim(), "quartier" to quartier.trim(), "color" to color)).await()
    }

    /** Le coach invite un compte ; le joueur doit accepter. */
    suspend fun invite(t: Tournament, team: Team, user: UserLite) {
        if (user.uid in team.playerIds) throw TournamentException("${user.displayName} est déjà dans l'équipe.")
        val other = entry(t.id, user.uid).get().await()
        if (other.exists()) throw TournamentException("${user.displayName} est déjà inscrit dans une autre équipe de ce tournoi.")
        if (team.invited.size >= 20) throw TournamentException("20 invitations en attente au maximum.")
        teams(t.id).document(team.id).update("invited", FieldValue.arrayUnion(user.uid)).await()
    }

    suspend fun cancelInvite(t: Tournament, team: Team, who: String) {
        teams(t.id).document(team.id).update("invited", FieldValue.arrayRemove(who)).await()
    }

    suspend fun accept(t: Tournament, team: Team) {
        val me = GroupRepository.me()
        val b = db.batch()
        b.update(teams(t.id).document(team.id), mapOf(
            "playerIds" to FieldValue.arrayUnion(me.uid),
            "invited" to FieldValue.arrayRemove(me.uid),
            "players.${me.uid}" to mapOf("name" to me.displayName, "number" to 0, "pos" to "joueur")
        ))
        b.set(entry(t.id, me.uid), mapOf("teamId" to team.id, "role" to "player", "at" to FieldValue.serverTimestamp()))
        commit(b, "Impossible d'accepter : vous êtes peut-être déjà dans une autre équipe de ce tournoi, ou l'effectif est complet (${t.maxPlayers} joueurs).")
    }

    suspend fun decline(t: Tournament, team: Team) {
        teams(t.id).document(team.id).update("invited", FieldValue.arrayRemove(uid)).await()
    }

    /** Le coach joue aussi : il s'ajoute à l'effectif (sa place dans le tournoi est déjà prise). */
    suspend fun coachPlays(t: Tournament, team: Team) {
        val me = GroupRepository.me()
        teams(t.id).document(team.id).update(mapOf(
            "playerIds" to FieldValue.arrayUnion(me.uid),
            "players.${me.uid}" to mapOf("name" to me.displayName, "number" to 0, "pos" to "joueur")
        )).await()
    }

    suspend fun setPlayer(t: Tournament, team: Team, who: String, number: Int, pos: String) {
        teams(t.id).document(team.id).update(mapOf("players.$who.number" to number, "players.$who.pos" to pos)).await()
    }

    suspend fun setCaptain(t: Tournament, team: Team, who: String) {
        teams(t.id).document(team.id).update("captainId", if (team.captainId == who) "" else who).await()
    }

    /** Le coach retire un joueur, qui récupère sa place dans le tournoi. */
    suspend fun removePlayer(t: Tournament, team: Team, who: String) {
        val b = db.batch()
        val m = mutableMapOf<String, Any>("playerIds" to FieldValue.arrayRemove(who), "players.$who" to FieldValue.delete())
        if (team.captainId == who) m["captainId"] = ""
        b.update(teams(t.id).document(team.id), m)
        if (who != team.coachId) b.delete(entry(t.id, who))
        commit(b, "Impossible de retirer ce joueur (une équipe validée garde au moins ${t.minPlayers} joueurs).")
    }

    /** Un joueur quitte l'équipe et récupère sa place. */
    suspend fun leave(t: Tournament, team: Team) {
        val b = db.batch()
        val m = mutableMapOf<String, Any>("playerIds" to FieldValue.arrayRemove(uid), "players.$uid" to FieldValue.delete())
        if (team.captainId == uid) m["captainId"] = ""
        b.update(teams(t.id).document(team.id), m)
        b.delete(entry(t.id, uid))
        commit(b, "Impossible de quitter l'équipe maintenant.")
    }

    /** Le coach supprime son équipe : chacun récupère sa place. */
    suspend fun deleteTeam(t: Tournament, team: Team) {
        val b = db.batch()
        b.delete(teams(t.id).document(team.id))
        (team.playerIds + team.coachId).distinct().forEach { b.delete(entry(t.id, it)) }
        commit(b, "Impossible de supprimer l'équipe.")
    }

    /** Organisateur : valider / refuser / remettre en attente. */
    suspend fun setStatus(t: Tournament, team: Team, status: String) {
        if (status == "validated" && team.playerIds.size < t.minPlayers)
            throw TournamentException("Il faut au moins ${t.minPlayers} joueurs pour valider l'équipe (${team.playerIds.size} pour l'instant).")
        teams(t.id).document(team.id).update("status", status).await()
    }

    /**
     * Tirage au sort : clôt les inscriptions, répartit les équipes VALIDÉES en poules et crée le calendrier.
     * Peut être refait tant qu'aucun match n'a commencé.
     */
    suspend fun draw(t: Tournament, teams: List<Team>, existing: List<Match>) {
        if (existing.any { it.status != "prevu" }) throw TournamentException("Un match a déjà commencé : le tirage ne peut plus être refait.")
        val ok = teams.filter { it.status == "validated" }
        if (ok.size < 2) throw TournamentException("Il faut au moins 2 équipes validées pour le tirage (${ok.size} pour l'instant).")
        val names = ok.associate { it.id to it.name }
        val pools = Draw.pools(ok.map { it.id })
        val b = db.batch()
        existing.forEach { b.delete(matches(t.id).document(it.id)) }
        // Journée 1 de toutes les poules, puis journée 2…, sur un terrain, un match toutes les 25 minutes
        // Premier match le jour du début, à 9 h
        val start = java.util.Calendar.getInstance().apply {
            time = (t.startAt ?: Timestamp.now()).toDate()
            set(java.util.Calendar.HOUR_OF_DAY, 9); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        var slot = 0
        val byPool = pools.mapValues { Draw.rounds(it.value) }
        val maxRounds = byPool.values.maxOf { it.size }
        for (r in 0 until maxRounds) for ((pool, rounds) in byPool) {
            rounds.getOrNull(r)?.forEach { (h, a) ->
                b.set(matches(t.id).document(), mapOf(
                    "phase" to "poule", "pool" to pool, "round" to r + 1, "order" to slot,
                    "homeId" to h, "awayId" to a, "homeName" to names[h], "awayName" to names[a],
                    "at" to Timestamp(java.util.Date(start + slot * Draw.MATCH_MINUTES * 60_000L)), "field" to "Terrain 1",
                    "status" to "prevu"
                ))
                slot++
            }
        }
        b.update(ref(t.id), mapOf("status" to "en_cours", "pools" to pools, "drawAt" to FieldValue.serverTimestamp()))
        commit(b, "Tirage impossible : seuls les organisateurs peuvent le lancer.")
    }

    suspend fun setMatchTime(t: Tournament, m: Match, at: Timestamp, field: String) {
        matches(t.id).document(m.id).update(mapOf("at" to at, "field" to field.trim().take(40))).await()
    }

    // ── Arbitres et matchs en direct ──
    suspend fun addReferee(t: Tournament, user: UserLite) { ref(t.id).update("refereeIds", FieldValue.arrayUnion(user.uid)).await() }
    suspend fun removeReferee(t: Tournament, who: String) { ref(t.id).update("refereeIds", FieldValue.arrayRemove(who)).await() }

    private suspend fun scoreUpdate(t: Tournament, m: Match, data: Map<String, Any>) {
        try { matches(t.id).document(m.id).update(data + ("updatedAt" to FieldValue.serverTimestamp())).await() }
        catch (e: FirebaseFirestoreException) {
            throw TournamentException(if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) "Seuls les organisateurs et les arbitres peuvent saisir le score." else "Enregistrement impossible, réessayez.")
        }
    }

    suspend fun kickoff(t: Tournament, m: Match) = scoreUpdate(t, m, mapOf("status" to "en_direct", "startedAt" to FieldValue.serverTimestamp(),
        "homeScore" to (m.homeScore ?: 0), "awayScore" to (m.awayScore ?: 0)))

    /** But (type « but ») ou carton (« jaune », « rouge »). Fonctionne aussi sans réseau (envoyé au retour). */
    suspend fun addEvent(t: Tournament, m: Match, type: String, teamId: String, player: Player?, minute: Int) {
        val ev = mapOf("id" to java.util.UUID.randomUUID().toString().take(8), "type" to type, "teamId" to teamId,
            "playerId" to (player?.uid ?: ""), "playerName" to (player?.name ?: "Inconnu"), "minute" to minute)
        val data = mutableMapOf<String, Any>("events" to FieldValue.arrayUnion(ev))
        if (type == "but") data[if (teamId == m.homeId) "homeScore" else "awayScore"] = FieldValue.increment(1)
        scoreUpdate(t, m, data)
    }

    suspend fun undoEvent(t: Tournament, m: Match, ev: MatchEvent) {
        val data = mutableMapOf<String, Any>("events" to FieldValue.arrayRemove(ev.raw))
        if (ev.type == "but") {
            val home = ev.teamId == m.homeId
            if ((if (home) m.homeScore else m.awayScore) ?: 0 > 0) data[if (home) "homeScore" else "awayScore"] = FieldValue.increment(-1)
        }
        scoreUpdate(t, m, data)
    }

    suspend fun finish(t: Tournament, m: Match) = scoreUpdate(t, m, mapOf("status" to "termine", "endedAt" to FieldValue.serverTimestamp()))
    suspend fun reopen(t: Tournament, m: Match) = scoreUpdate(t, m, mapOf("status" to "en_direct"))

    /** Discussion de l'équipe : le coach la crée (une fois) et y ajoute les joueurs qui n'y sont pas encore. */
    suspend fun syncTeamChat(t: Tournament, team: Team): String {
        var gid = team.groupId
        if (gid.isEmpty()) {
            gid = GroupRepository.createGroup("${team.name}".take(50), "⚽", "Équipe du ${t.name}")
            teams(t.id).document(team.id).update("groupId", gid).await()
        }
        val snap = db.collection("groups").document(gid).get().await()
        val group = com.socialfeed.app.groups.Group.from(snap) ?: throw TournamentException("Discussion introuvable.")
        team.roster().filter { it.uid !in group.memberIds }.forEach { p ->
            GroupRepository.addMember(group, UserLite(p.uid, "", p.name))
        }
        return gid
    }

    /** Noms des comptes invités (pour le coach). */
    suspend fun names(uids: List<String>): Map<String, String> = uids.associateWith { u ->
        runCatching { db.collection("users").document(u).get().await().getString("displayName") }.getOrNull() ?: "Compte"
    }

    private suspend fun commit(b: com.google.firebase.firestore.WriteBatch, error: String) {
        try { b.commit().await() } catch (e: FirebaseFirestoreException) { throw TournamentException(error) }
    }
}
