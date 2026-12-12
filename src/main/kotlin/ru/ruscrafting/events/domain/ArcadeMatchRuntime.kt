package ru.ruscrafting.events.domain

import java.util.UUID
import ru.arc.network.BackendServerId
import ru.arc.network.NetworkPlayerName
import kotlin.math.ceil

enum class EventMode(val id: String, val primaryArenaId: String, val usesSharedArenas: Boolean = false) {
    TTT("ttt", "riot-in-prison", usesSharedArenas = true),
    GUN_GAME("gungame", "deadwood", usesSharedArenas = true),
    CROWN("crown", "deadwood", usesSharedArenas = true),
    BREACH("breach", "deadwood"),
    DISASTERS("disasters", "disasters"),
    FISHING("fishing", "fishing"),
    ZOMBIES("zombies", "zombies");

    val isRespawningPvp: Boolean get() = this == GUN_GAME || this == CROWN
    val isArcadePvp: Boolean get() = isRespawningPvp || this == BREACH

    fun acceptsArena(arenaId: String): Boolean = arenaId == primaryArenaId ||
        (usesSharedArenas && arenaId !in primaryArenaIds)

    fun defaultArenaId(readyIds: Collection<String>, configuredId: String): String? =
        primaryArenaId.takeIf(readyIds::contains) ?: configuredId.takeIf { acceptsArena(it) && it in readyIds }

    companion object {
        private val primaryArenaIds = entries.mapTo(hashSetOf(), EventMode::primaryArenaId)

        fun fromId(id: String): EventMode? = entries.firstOrNull { it.id == id.lowercase() }
    }
}

data class ArcadeRules(
    val minimumPlayers: Int = 3,
    val maximumPlayers: Int = 16,
    val countdownSeconds: Int = 5,
    val roundSeconds: Int = 360,
    val postRoundSeconds: Int = 8,
    val respawnSeconds: Int = 3,
    val spawnProtectionSeconds: Int = 2,
    val disasterSeconds: Int = 25,
    val intermissionSeconds: Int = 5,
    val disasterRounds: Int = 6,
) {
    fun validated(allowSolo: Boolean = false, cooperative: Boolean = false, extendedZombiesRound: Boolean = false): ArcadeRules = apply {
        if (cooperative) require(minimumPlayers in 1..maximumPlayers && maximumPlayers in 1..4)
        else if (allowSolo) require(minimumPlayers == 1 && maximumPlayers == 1)
        else require(minimumPlayers in 2..maximumPlayers && maximumPlayers in 2..16)
        require(countdownSeconds in 0..60)
        val roundLimit = if (cooperative && extendedZombiesRound) 7200 else 1800
        require(roundSeconds in 30..roundLimit && postRoundSeconds in 0..60)
        require(respawnSeconds in 1..15 && spawnProtectionSeconds in 0..5)
        require(disasterSeconds in 5..120 && intermissionSeconds in 3..30)
        require(disasterRounds in 1..20)
    }
}

data class ArcadePlayer(
    val playerId: UUID,
    val playerName: String,
    val originServer: String,
    val status: ParticipantStatus = ParticipantStatus.RESERVED,
    val kills: Int = 0,
    val deaths: Int = 0,
    val score: Int = 0,
    val stage: Int = 0,
    val respawnAtMs: Long? = null,
    val protectedUntilMs: Long? = null,
)

data class ArcadeMatch(
    val matchId: UUID,
    val revision: Long,
    val mode: EventMode,
    val phase: MatchPhase,
    val participants: Map<UUID, ArcadePlayer>,
    val rules: ArcadeRules,
    val createdAtMs: Long,
    val activeAtMs: Long? = null,
    val deadlineMs: Long? = null,
    val winners: Set<UUID> = emptySet(),
    val endReason: MatchEndReason? = null,
    val disasterRound: Int = 0,
    val disasterActive: Boolean = false,
    val crownHolder: UUID? = null,
    val breach: BreachState? = null,
)

class ArcadeMatchRuntime(
    private val clock: () -> Long = System::currentTimeMillis,
) : EventGameRuntime<ArcadeMatch> {
    @Volatile override var current: ArcadeMatch? = null
        private set
    override val matchId: UUID? get() = current?.matchId
    override val phase: MatchPhase? get() = current?.phase
    private val crownHeldMs = mutableMapOf<UUID, Long>()
    private var crownScoredAtMs = 0L

    fun start(matchId: UUID, mode: EventMode, players: List<QueuedPlayer>,
              rules: ArcadeRules = if (mode == EventMode.BREACH) BreachState.DEFAULT_RULES else ArcadeRules(),
              extendedZombiesRound: Boolean = false): ArcadeMatch {
        check(current == null) { "A match is already active" }
        require(mode != EventMode.TTT) { "Arcade runtime does not own TTT" }
        rules.validated(allowSolo = mode == EventMode.FISHING, cooperative = mode == EventMode.ZOMBIES,
            extendedZombiesRound = extendedZombiesRound)
        if (mode == EventMode.BREACH) require(rules.maximumPlayers <= BreachState.DEFAULT_RULES.maximumPlayers)
        require(players.size in rules.minimumPlayers..rules.maximumPlayers)
        require(players.map { it.playerId }.distinct().size == players.size)
        players.forEach {
            NetworkPlayerName.of(it.playerName)
            BackendServerId.of(it.originServer)
        }
        val now = clock()
        return ArcadeMatch(
            matchId, 0, mode, MatchPhase.PREPARING,
            players.associate { it.playerId to ArcadePlayer(it.playerId, it.playerName, it.originServer) },
            rules, now,
            breach = if (mode == EventMode.BREACH) BreachState.initial(players) else null,
        ).also { current = it }
    }

    /** Starts the sole opening clock after the host confirms player state, arena and roster readiness. */
    fun beginCountdown(): ArcadeMatch {
        val match = requireCurrent()
        check(match.phase == MatchPhase.PREPARING)
        return change(match, phase = MatchPhase.COUNTDOWN, deadlineMs = clock() + match.rules.countdownSeconds * 1000L)
    }

    fun interruptBreachHold(playerId: UUID) {
        val match = current ?: return
        val state = match.breach ?: return
        if (playerId in state.holds) change(match, breach = state.copy(holds = state.holds - playerId))
    }

    fun tick(breachSites: Map<UUID, BreachSite> = emptyMap()): ArcadeMatch {
        var match = requireCurrent()
        val now = clock()
        if (match.phase == MatchPhase.COUNTDOWN && now >= requireNotNull(match.deadlineMs)) {
            val protection = if (match.mode.isRespawningPvp) now + match.rules.spawnProtectionSeconds * 1000L else null
            val participants = match.participants.mapValues { (_, p) ->
                if (p.status == ParticipantStatus.RESERVED) p.copy(status = ParticipantStatus.ALIVE, protectedUntilMs = protection) else p
            }
            if (match.mode == EventMode.CROWN) crownScoredAtMs = now
            match = change(match, phase = MatchPhase.ACTIVE, participants = participants,
                activeAtMs = now, deadlineMs = now + match.rules.roundSeconds * 1000L,
                breach = match.breach?.copy(stage = BreachStage.LIVE))
            if (match.mode == EventMode.BREACH) return match
        }
        if (match.mode == EventMode.BREACH && match.phase == MatchPhase.ACTIVE)
            return commitBreach(match.tickBreach(now, breachSites))
        if (match.phase == MatchPhase.ACTIVE && match.mode == EventMode.GUN_GAME && now >= requireNotNull(match.deadlineMs)) {
            match = resolveGunGameTimeout(match)
        }
        if (match.phase == MatchPhase.ACTIVE && match.mode in setOf(EventMode.FISHING, EventMode.ZOMBIES) && now >= requireNotNull(match.deadlineMs)) {
            match = finish(match, match.participants, emptySet(), MatchEndReason.TIMEOUT)
        }
        return advanceCrown(match, now)
    }

    fun eliminate(victimId: UUID, killerId: UUID?, knifeKill: Boolean = false, firearmId: FirearmId? = null,
        crownGadget: Boolean = false): ArcadeMatch {
        val before = requireCurrent()
        if (before.mode == EventMode.BREACH) return commitBreach(before.eliminateBreach(victimId, killerId, clock()))
        require(before.phase == MatchPhase.ACTIVE)
        require(before.mode != EventMode.TTT)
        require(victimId in before.participants)
        val now = clock()
        val match = advanceCrown(before, now)
        if (match.phase != MatchPhase.ACTIVE) return match
        val victim = match.participants.getValue(victimId)
        if (victim.status != ParticipantStatus.ALIVE) return match
        if (victim.protectedUntilMs?.let { now < it } == true) return match
        val players = match.participants.toMutableMap()
        players[victimId] = victim.copy(status = ParticipantStatus.DEAD, deaths = victim.deaths + 1, respawnAtMs = now + match.rules.respawnSeconds * 1000L, protectedUntilMs = null)
        if (match.mode == EventMode.FISHING) return finish(match, players, emptySet(), MatchEndReason.ELIMINATION)
        if (match.mode == EventMode.ZOMBIES) return update(match, players)
        if (match.mode == EventMode.DISASTERS) return update(match, players)
        val killer = killerId?.let(players::get)?.takeIf { it.status == ParticipantStatus.ALIVE }
        if (match.mode == EventMode.CROWN) {
            val scorer = killer?.takeIf {
                !knifeKill && (crownGadget || firearmId != null && firearmId in GunGameProgression.firearms) &&
                    (it.protectedUntilMs ?: now) <= now
            }
            if (scorer != null) players[scorer.playerId] = scorer.copy(kills = scorer.kills + 1)
            val holder = match.crownHolder?.takeUnless { it == victimId } ?: scorer?.playerId
            return change(match, participants = players, crownHolder = holder)
        }
        if (killer != null) {
            val knifeWins = knifeKill && killer.stage == GunGameProgression.knifeStage
            if (firearmId != null || knifeWins) {
                val advances = firearmId != null && GunGameProgression.firearmAt(killer.stage) == firearmId
                val nextStage = if (advances) killer.stage + 1 else killer.stage
                players[killer.playerId] = killer.copy(kills = killer.kills + 1, stage = nextStage)
                if (knifeWins) return finish(match, players, setOf(killer.playerId), MatchEndReason.ELIMINATION)
            }
        }
        return update(match, players)
    }

    fun respawn(playerId: UUID): ArcadeMatch {
        val before = requireCurrent()
        require(before.phase == MatchPhase.ACTIVE)
        val player = requireNotNull(before.participants[playerId])
        require(player.status == ParticipantStatus.DEAD)
        val now = clock()
        require(player.respawnAtMs?.let { now >= it } == true) { "Respawn is not due" }
        val match = advanceCrown(before, now)
        if (match.phase != MatchPhase.ACTIVE) return match
        val until = now + match.rules.spawnProtectionSeconds * 1000L
        return update(match, match.participants + (playerId to player.copy(status = ParticipantStatus.ALIVE, respawnAtMs = null, protectedUntilMs = until)))
    }

    fun disconnect(playerId: UUID): ArcadeMatch {
        val before = requireCurrent()
        if (before.phase !in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE)) return before
        if (before.mode == EventMode.BREACH)
            return commitBreach(before.leaveBreach(playerId, ParticipantStatus.DISCONNECTED, clock()))
        val match = if (before.mode == EventMode.CROWN) advanceCrown(before, clock()) else before
        if (match.phase == MatchPhase.RESOLVING) return match
        val player = requireNotNull(match.participants[playerId])
        if (player.status !in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE, ParticipantStatus.DEAD)) return match
        val changed = change(match, participants = match.participants + (playerId to player.copy(status = ParticipantStatus.DISCONNECTED)),
            crownHolder = match.crownHolder?.takeUnless { it == playerId })
        return if (changed.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN) && connected(changed) < changed.rules.minimumPlayers)
            cancel(MatchEndReason.INSUFFICIENT_PLAYERS) else if (changed.phase == MatchPhase.ACTIVE && connected(changed) < if (changed.mode in setOf(EventMode.FISHING, EventMode.ZOMBIES)) 1 else 2)
            cancel(MatchEndReason.INSUFFICIENT_PLAYERS) else changed
    }

    fun completeFishing(playerId: UUID): ArcadeMatch {
        val match = requireCurrent()
        require(match.mode == EventMode.FISHING && match.phase == MatchPhase.ACTIVE)
        require(match.participants[playerId]?.status == ParticipantStatus.ALIVE)
        return finish(match, match.participants, setOf(playerId), MatchEndReason.ELIMINATION)
    }

    fun reviveZombies(playerId: UUID): ArcadeMatch {
        val match = requireCurrent()
        require(match.mode == EventMode.ZOMBIES && match.phase == MatchPhase.ACTIVE)
        val player = requireNotNull(match.participants[playerId])
        require(player.status in setOf(ParticipantStatus.ALIVE, ParticipantStatus.DEAD))
        if (player.status == ParticipantStatus.ALIVE) return match
        return update(match, match.participants + (playerId to player.copy(status = ParticipantStatus.ALIVE, respawnAtMs = null)))
    }

    fun recordZombieKill(playerId: UUID) {
        val match = requireCurrent()
        require(match.mode == EventMode.ZOMBIES && match.phase == MatchPhase.ACTIVE)
        val player = requireNotNull(match.participants[playerId])
        require(player.status == ParticipantStatus.ALIVE)
        update(match, match.participants + (playerId to player.copy(kills = player.kills + 1)))
    }

    fun completeZombies(won: Boolean, waves: Int): ArcadeMatch {
        val match = requireCurrent()
        require(match.mode == EventMode.ZOMBIES && match.phase == MatchPhase.ACTIVE && waves >= 0)
        val eligible = match.participants.filterValues { it.status !in setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED) }.keys
        val players = match.participants.mapValues { (_, player) -> player.copy(score = waves) }
        return finish(match, players, if (won) eligible else emptySet(), MatchEndReason.ELIMINATION)
    }

    fun beginDisaster(): ArcadeMatch {
        val match = requireCurrent()
        require(match.mode == EventMode.DISASTERS && match.phase == MatchPhase.ACTIVE)
        require(!match.disasterActive && match.disasterRound < match.rules.disasterRounds)
        return change(match, disasterActive = true, participants = match.participants.mapValues { (_, p) ->
            if (p.status == ParticipantStatus.RESERVED) p.copy(status = ParticipantStatus.ALIVE) else p
        })
    }

    fun completeDisaster(): ArcadeMatch {
        val match = requireCurrent()
        require(match.mode == EventMode.DISASTERS && match.phase == MatchPhase.ACTIVE && match.disasterActive)
        val nextRound = match.disasterRound + 1
        val players = match.participants.mapValues { (_, p) ->
            when (p.status) {
                ParticipantStatus.ALIVE -> p.copy(score = p.score + 1, status = ParticipantStatus.RESERVED)
                ParticipantStatus.DEAD -> p.copy(status = ParticipantStatus.RESERVED)
                else -> p
            }
        }
        val changed = change(match, participants = players, disasterRound = nextRound, disasterActive = false)
        return if (nextRound >= match.rules.disasterRounds) resolveDisasters(changed) else changed
    }

    fun cancel(reason: MatchEndReason): ArcadeMatch {
        val match = requireCurrent()
        require(reason in setOf(MatchEndReason.ADMIN, MatchEndReason.SHUTDOWN, MatchEndReason.INSUFFICIENT_PLAYERS))
        require(match.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE))
        return change(match, phase = MatchPhase.CANCELLED, deadlineMs = null, endReason = reason,
            breach = match.breach?.copy(holds = emptyMap()))
    }
    fun beginRestoring(): ArcadeMatch {
        val match = requireCurrent()
        require(match.phase in setOf(MatchPhase.RESOLVING, MatchPhase.CANCELLED))
        return change(match, phase = MatchPhase.RESTORING, deadlineMs = null)
    }
    fun markRecoveryApplied(playerId: UUID): ArcadeMatch {
        val before = requireCurrent()
        if (before.mode == EventMode.BREACH && before.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE))
            return commitBreach(before.leaveBreach(playerId, ParticipantStatus.RESTORED, clock()))
        val match = if (before.mode == EventMode.CROWN && before.phase == MatchPhase.ACTIVE) advanceCrown(before, clock()) else before
        val player = requireNotNull(match.participants[playerId])
        if (player.status == ParticipantStatus.RESTORED) return match
        require(match.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE, MatchPhase.RESOLVING, MatchPhase.CANCELLED, MatchPhase.RESTORING, MatchPhase.COMPLETED))
        val players = match.participants + (playerId to player.copy(status = ParticipantStatus.RESTORED))
        val complete = match.phase == MatchPhase.RESTORING && players.values.all { it.status in setOf(ParticipantStatus.RESTORED, ParticipantStatus.DISCONNECTED) }
        return change(match, participants = players, phase = if (complete) MatchPhase.COMPLETED else match.phase,
            crownHolder = match.crownHolder?.takeUnless { it == playerId })
    }

    fun phaseSecondsRemaining(): Int = current?.takeIf { it.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE) }?.let {
        maxOf(0, ceil(((it.deadlineMs ?: return@let 0) - clock()) / 1000.0).toInt())
    } ?: 0
    override fun diagnostics() = EventRuntimeDiagnostics(matchId, phase, phaseSecondsRemaining(), mapOf("players" to (current?.participants?.size ?: 0), "round" to (current?.breach?.round ?: current?.disasterRound ?: 0)))
    override fun release() {
        require(current?.phase in setOf(null, MatchPhase.RESTORING, MatchPhase.COMPLETED))
        crownHeldMs.clear()
        current = null
    }

    private fun advanceCrown(match: ArcadeMatch, now: Long): ArcadeMatch {
        if (match.mode != EventMode.CROWN || match.phase != MatchPhase.ACTIVE) return match
        val deadline = requireNotNull(match.deadlineMs)
        val through = minOf(now, deadline).coerceAtLeast(crownScoredAtMs)
        val elapsedMs = through - crownScoredAtMs
        crownScoredAtMs = through
        val holder = match.crownHolder?.let(match.participants::getValue)
        var players = match.participants
        if (holder != null && elapsedMs > 0) {
            val heldMs = (crownHeldMs.getOrDefault(holder.playerId, 0) + elapsedMs).coerceAtMost(CrownHunt.TARGET * 1000L)
            crownHeldMs[holder.playerId] = heldMs
            val score = (heldMs / 1000L).toInt()
            if (score != holder.score) players = players + (holder.playerId to holder.copy(score = score))
            if (score == CrownHunt.TARGET) return finish(match, players, setOf(holder.playerId), MatchEndReason.ELIMINATION)
        }
        if (now >= deadline) {
            val eligible = players.values.filter { it.status == ParticipantStatus.ALIVE || it.status == ParticipantStatus.DEAD }
            val best = eligible.maxOfOrNull(ArcadePlayer::score) ?: 0
            val winners = eligible.filter { best > 0 && it.score == best }.map { it.playerId }.toSet()
            return finish(match, players, winners, MatchEndReason.TIMEOUT)
        }
        return if (players === match.participants) match else update(match, players)
    }

    private fun resolveGunGameTimeout(match: ArcadeMatch): ArcadeMatch {
        val eligible = match.participants.values.filter { it.status !in setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED) }
        val best = eligible.maxWithOrNull(compareBy<ArcadePlayer> { it.stage }.thenBy { it.kills })
        val winners = if (best == null) emptySet() else eligible.filter { it.stage == best.stage && it.kills == best.kills }.map { it.playerId }.toSet()
        return finish(match, match.participants, winners, MatchEndReason.TIMEOUT)
    }
    private fun resolveDisasters(match: ArcadeMatch): ArcadeMatch {
        val eligible = match.participants.values.filter { it.status !in setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED) }
        val top = eligible.maxOfOrNull { it.score } ?: 0
        return finish(match, match.participants, eligible.filter { it.score == top }.map { it.playerId }.toSet(), MatchEndReason.ELIMINATION)
    }
    private fun finish(match: ArcadeMatch, players: Map<UUID, ArcadePlayer>, winners: Set<UUID>, reason: MatchEndReason) = change(match, phase = MatchPhase.RESOLVING, participants = players, deadlineMs = null, winners = winners, endReason = reason)
    private fun connected(match: ArcadeMatch) = match.participants.values.count { it.status != ParticipantStatus.DISCONNECTED && it.status != ParticipantStatus.RESTORED }
    private fun update(match: ArcadeMatch, participants: Map<UUID, ArcadePlayer>) = change(match, participants = participants)
    private fun commitBreach(next: ArcadeMatch): ArcadeMatch = if (next === current) next else change(next)
    private fun change(
        match: ArcadeMatch,
        phase: MatchPhase = match.phase,
        participants: Map<UUID, ArcadePlayer> = match.participants,
        activeAtMs: Long? = match.activeAtMs,
        deadlineMs: Long? = match.deadlineMs,
        winners: Set<UUID> = match.winners,
        endReason: MatchEndReason? = match.endReason,
        disasterRound: Int = match.disasterRound,
        disasterActive: Boolean = match.disasterActive,
        crownHolder: UUID? = match.crownHolder,
        breach: BreachState? = match.breach,
    ) = match.copy(
        revision = match.revision + 1, phase = phase, participants = participants, activeAtMs = activeAtMs,
        deadlineMs = deadlineMs, winners = winners, endReason = endReason, disasterRound = disasterRound,
        disasterActive = disasterActive, crownHolder = crownHolder.takeIf { phase == MatchPhase.ACTIVE },
        breach = breach,
    ).also { current = it }
    private fun requireCurrent() = checkNotNull(current) { "No match is active" }
}
