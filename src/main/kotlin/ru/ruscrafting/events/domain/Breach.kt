package ru.ruscrafting.events.domain

import java.util.UUID

enum class BreachTeam { AMBER, AZURE }
enum class BreachSide { ATTACK, DEFENSE }
enum class BreachSite { A, B }
enum class BreachStage { READY, LIVE, ARMED }
enum class BreachReason { ELIMINATION, TIMEOUT, ACTIVATED, DISABLED }

data class BreachHold(val site: BreachSite, val startedAtMs: Long, val requiredMs: Long) {
    fun progress(nowMs: Long): Double = ((nowMs - startedAtMs).toDouble() / requiredMs).coerceIn(0.0, 1.0)
}

data class BreachState internal constructor(
    private val teams: Map<UUID, BreachTeam>,
    internal val scores: Map<BreachTeam, Int> = emptyMap(),
    val round: Int = 1,
    val stage: BreachStage = BreachStage.READY,
    val site: BreachSite? = null,
    val holds: Map<UUID, BreachHold> = emptyMap(),
    val lastWinner: BreachTeam? = null,
    val lastReason: BreachReason? = null,
) {
    val attackingTeam: BreachTeam get() = if (round % 2 == 1) BreachTeam.AMBER else BreachTeam.AZURE
    val defendingTeam: BreachTeam get() = if (round % 2 == 1) BreachTeam.AZURE else BreachTeam.AMBER
    fun team(id: UUID): BreachTeam? = teams[id]
    fun side(id: UUID): BreachSide? = teams[id]?.let { if (it == attackingTeam) BreachSide.ATTACK else BreachSide.DEFENSE }
    fun score(team: BreachTeam): Int = scores[team] ?: 0

    companion object {
        const val TARGET = 3
        const val ACTIVATE_SECONDS = 3
        const val ARMED_SECONDS = 25
        const val DISABLE_SECONDS = 4
        val DEFAULT_RULES = ArcadeRules(2, 10, roundSeconds = 90)

        internal fun initial(players: List<QueuedPlayer>) = BreachState(players.withIndex().associate { (index, player) ->
            player.playerId to if (index % 2 == 0) BreachTeam.AMBER else BreachTeam.AZURE
        })
    }
}

fun ArcadeMatch.canBreachDamage(attackerId: UUID?, victimId: UUID, nowMs: Long): Boolean {
    val state = breach ?: return false
    if (phase != MatchPhase.ACTIVE || state.stage == BreachStage.READY || nowMs >= requireNotNull(deadlineMs)) return false
    if (participants[victimId]?.status != ParticipantStatus.ALIVE) return false
    return attackerId == null || participants[attackerId]?.status == ParticipantStatus.ALIVE &&
        state.team(attackerId) != state.team(victimId)
}

/** A tick supplies the complete set of crouching players on sites. A missing player loses their hold. */
internal fun ArcadeMatch.tickBreach(now: Long, sites: Map<UUID, BreachSite>): ArcadeMatch {
    val state = requireNotNull(breach)
    if (state.stage == BreachStage.READY) {
        if (now < requireNotNull(deadlineMs)) return this
        return copy(breach = state.copy(stage = BreachStage.LIVE), deadlineMs = now + rules.roundSeconds * 1_000L)
    }
    if (now >= requireNotNull(deadlineMs)) return expireBreachRound(now)
    if (sites.isEmpty() && state.holds.isEmpty()) return this
    val armed = state.stage == BreachStage.ARMED
    val actingTeam = if (armed) state.defendingTeam else state.attackingTeam
    val duration = if (armed) BreachState.DISABLE_SECONDS else BreachState.ACTIVATE_SECONDS
    // Roster order breaks ties between simultaneous activations at different sites.
    val holds = buildMap {
        for ((id, player) in participants) {
            val site = sites[id] ?: continue
            if (player.status != ParticipantStatus.ALIVE || state.team(id) != actingTeam || armed && site != state.site) continue
            put(id, state.holds[id]?.takeIf { it.site == site } ?: BreachHold(site, now, duration * 1_000L))
        }
    }
    val first = holds.values.minByOrNull(BreachHold::startedAtMs)
    if (first != null && now - first.startedAtMs >= first.requiredMs) {
        if (armed) return winBreachRound(state.defendingTeam, BreachReason.DISABLED, now)
        return copy(breach = state.copy(stage = BreachStage.ARMED, site = first.site, holds = emptyMap()),
            deadlineMs = now + BreachState.ARMED_SECONDS * 1_000L)
    }
    return if (holds == state.holds) this else copy(breach = state.copy(holds = holds))
}

internal fun ArcadeMatch.eliminateBreach(victimId: UUID, killerId: UUID?, now: Long): ArcadeMatch {
    val timed = expireBreachRound(now)
    if (timed !== this || !canBreachDamage(killerId, victimId, now)) return timed
    val players = participants.toMutableMap()
    val victim = players.getValue(victimId)
    players[victimId] = victim.copy(status = ParticipantStatus.DEAD, deaths = victim.deaths + 1)
    if (killerId != null) {
        val killer = players.getValue(killerId)
        players[killerId] = killer.copy(kills = killer.kills + 1)
    }
    val state = requireNotNull(breach)
    return copy(participants = players, breach = state.copy(holds = state.holds - victimId)).checkBreachTeams(now)
}

internal fun ArcadeMatch.leaveBreach(id: UUID, status: ParticipantStatus, now: Long): ArcadeMatch {
    val timed = expireBreachRound(now)
    val player = timed.participants.getValue(id)
    if (player.status == ParticipantStatus.RESTORED || player.status == status) return timed
    if (timed.phase == MatchPhase.RESOLVING && status == ParticipantStatus.DISCONNECTED) return timed
    val state = requireNotNull(timed.breach)
    val changed = timed.copy(participants = timed.participants + (id to player.copy(status = status)),
        breach = state.copy(holds = state.holds - id))
    if (changed.phase == MatchPhase.RESOLVING) return changed
    val connected = changed.participants.values.filter { it.inBreach }
    if (connected.map { state.team(it.playerId) }.distinct().size < 2 ||
        changed.phase != MatchPhase.ACTIVE && connected.size < rules.minimumPlayers) {
        return changed.copy(phase = MatchPhase.CANCELLED, deadlineMs = null, endReason = MatchEndReason.INSUFFICIENT_PLAYERS,
            breach = state.copy(holds = emptyMap()))
    }
    return changed.checkBreachTeams(now)
}

private val ArcadePlayer.inBreach: Boolean
    get() = status != ParticipantStatus.DISCONNECTED && status != ParticipantStatus.RESTORED

private fun ArcadeMatch.checkBreachTeams(now: Long): ArcadeMatch {
    val state = requireNotNull(breach)
    if (phase != MatchPhase.ACTIVE || state.stage == BreachStage.READY) return this
    fun alive(team: BreachTeam) = participants.any { (id, player) ->
        player.status == ParticipantStatus.ALIVE && state.team(id) == team
    }
    return when {
        !alive(state.defendingTeam) -> winBreachRound(state.attackingTeam, BreachReason.ELIMINATION, now)
        state.stage == BreachStage.LIVE && !alive(state.attackingTeam) ->
            winBreachRound(state.defendingTeam, BreachReason.ELIMINATION, now)
        else -> this
    }
}

/** Damage, quits and recovery acknowledgements can precede the host's next tick. */
private fun ArcadeMatch.expireBreachRound(now: Long): ArcadeMatch {
    if (phase != MatchPhase.ACTIVE || now < requireNotNull(deadlineMs)) return this
    val state = requireNotNull(breach)
    return when (state.stage) {
        BreachStage.READY -> this
        BreachStage.LIVE -> winBreachRound(state.defendingTeam, BreachReason.TIMEOUT, now)
        BreachStage.ARMED -> winBreachRound(state.attackingTeam, BreachReason.ACTIVATED, now)
    }
}

private fun ArcadeMatch.winBreachRound(winner: BreachTeam, reason: BreachReason, now: Long): ArcadeMatch {
    val state = requireNotNull(breach)
    val points = state.score(winner) + 1
    val finished = points == BreachState.TARGET
    val scored = state.copy(scores = state.scores + (winner to points), lastWinner = winner, lastReason = reason,
        holds = emptyMap())
    val players = participants.mapValues { (id, player) ->
        if (!player.inBreach) player else player.copy(
            status = if (finished) player.status else ParticipantStatus.ALIVE,
            score = scored.score(requireNotNull(state.team(id))),
        )
    }
    if (finished) return copy(
        phase = MatchPhase.RESOLVING, participants = players, breach = scored, deadlineMs = null,
        winners = players.filter { (id, player) -> player.inBreach && state.team(id) == winner }.keys,
        endReason = if (reason == BreachReason.TIMEOUT) MatchEndReason.TIMEOUT else MatchEndReason.ELIMINATION,
    )
    return copy(participants = players, breach = scored.copy(round = state.round + 1, stage = BreachStage.READY, site = null),
        deadlineMs = now + rules.countdownSeconds * 1_000L)
}
