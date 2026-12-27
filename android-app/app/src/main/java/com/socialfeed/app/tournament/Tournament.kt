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
    val maxPlayers: Int
) {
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
            maxPlayers = (d.getLong("maxPlayers") ?: 10).toInt()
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
    val captainId: String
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
                captainId = d.getString("captainId") ?: ""
            )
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

    suspend fun list(): List<Tournament> =
        db.collection("tournaments").orderBy("startAt", Query.Direction.DESCENDING).limit(30).get().await()
            .documents.map { Tournament.from(it) }

    suspend fun get(tid: String) = Tournament.from(ref(tid).get().await())

    suspend fun create(name: String, place: String, startAt: Timestamp, regDeadline: Timestamp): String {
        val doc = db.collection("tournaments").document()
        doc.set(mapOf(
            "name" to name.trim(), "place" to place.trim(), "startAt" to startAt, "regDeadline" to regDeadline,
            "status" to "inscriptions", "ownerId" to uid, "organizerIds" to listOf(uid), "refereeIds" to emptyList<String>(),
            "minPlayers" to 5, "maxPlayers" to 10, "createdAt" to FieldValue.serverTimestamp()
        )).await()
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

    /** Noms des comptes invités (pour le coach). */
    suspend fun names(uids: List<String>): Map<String, String> = uids.associateWith { u ->
        runCatching { db.collection("users").document(u).get().await().getString("displayName") }.getOrNull() ?: "Compte"
    }

    private suspend fun commit(b: com.google.firebase.firestore.WriteBatch, error: String) {
        try { b.commit().await() } catch (e: FirebaseFirestoreException) { throw TournamentException(error) }
    }
}
