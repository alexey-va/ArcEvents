package ru.ruscrafting.events.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class BreachTest : StringSpec({
    "only Deadwood supports Breach and solo practice supplies a single opponent" {
        val mode = EventMode.BREACH
        EventMode.fromId("BREACH") shouldBe mode
        mode.isRespawningPvp shouldBe false
        mode.isArcadePvp shouldBe true
        mode.defaultArenaId(listOf("deadwood", "custom"), "custom") shouldBe "deadwood"
        mode.defaultArenaId(listOf("custom", "zombies"), "custom") shouldBe null
        val matchId = UUID(0, 1)
        val owner = breachPlayers(1).single()
        val practice = PracticeRoster.create(matchId, owner, mode, tttPlayers = 4)
        val bot = practice.bots.single()
        val match = ArcadeMatchRuntime().start(matchId, mode, listOf(owner, bot))
        val state = requireNotNull(match.breach)
        state.team(owner.playerId) shouldBe BreachTeam.AMBER
        state.side(owner.playerId) shouldBe BreachSide.ATTACK
        state.side(bot.playerId) shouldBe BreachSide.DEFENSE
        state.side(UUID(0, 999)) shouldBe null
        match.rules.roundSeconds shouldBe 90
    }

    "the initial roster is balanced at every supported size and never exceeds five per team" {
        for (size in 2..10) {
            val game = BreachGame(size)
            game.ids.count { game.state.team(it) == BreachTeam.AMBER } shouldBe (size + 1) / 2
            game.ids.count { game.state.team(it) == BreachTeam.AZURE } shouldBe size / 2
        }
        for (size in listOf(1, 11)) shouldThrow<IllegalArgumentException> { BreachGame(size) }
        shouldThrow<IllegalArgumentException> { BreachGame(10, ArcadeRules(2, 11)) }
    }

    "the opening countdown and later ready stages consume no damage or hold time" {
        val g = BreachGame(start = false)
        val (a, b) = g.ids
        val ready = g.runtime.beginCountdown()
        g.runtime.eliminate(b, a) shouldBe ready
        g.tick(4_999, a to BreachSite.A) shouldBe ready
        g.tick(5_000, a to BreachSite.A).phase shouldBe MatchPhase.ACTIVE
        g.state.stage shouldBe BreachStage.LIVE
        g.state.holds.size shouldBe 0
        g.runtime.phaseSecondsRemaining() shouldBe 90
        val next = g.runtime.eliminate(b, a)
        next.phase shouldBe MatchPhase.ACTIVE
        next.participants.values.all { it.status == ParticipantStatus.ALIVE } shouldBe true
        g.state.round shouldBe 2
        g.state.stage shouldBe BreachStage.READY
        g.state.side(a) shouldBe BreachSide.DEFENSE
        g.state.side(b) shouldBe BreachSide.ATTACK
        g.state.score(BreachTeam.AMBER) shouldBe 1
        g.runtime.phaseSecondsRemaining() shouldBe 5
        g.tick(9_999, b to BreachSite.A) shouldBe next
        g.runtime.eliminate(a, b) shouldBe next
        g.tick(10_000, b to BreachSite.A).deadlineMs shouldBe 100_000L
        g.state.holds.size shouldBe 0
        g.match.canBreachDamage(b, a, g.now) shouldBe true
    }

    "one life forbids friendly fire, outsiders, self kills, dead shooters and repeat deaths" {
        val g = BreachGame(4)
        val (a, b, c, d) = g.ids
        for (id in listOf(a, c, UUID(0, 77))) {
            val before = g.match
            before.canBreachDamage(id, a, g.now) shouldBe false
            g.runtime.eliminate(a, id) shouldBe before
        }
        g.tick(5_500, a to BreachSite.A)
        val dead = g.runtime.eliminate(a, b)
        dead.participants.getValue(a).status shouldBe ParticipantStatus.DEAD
        dead.participants.getValue(a).respawnAtMs shouldBe null
        dead.participants.getValue(b).kills shouldBe 1
        g.state.holds.size shouldBe 0
        g.runtime.eliminate(a, d) shouldBe dead
        g.runtime.eliminate(d, a) shouldBe dead
        g.tick(9_000, a to BreachSite.A) shouldBe dead
        shouldThrow<IllegalArgumentException> { g.runtime.respawn(a) }
        g.runtime.eliminate(c, null)
        g.state.lastWinner shouldBe BreachTeam.AZURE
        g.state.lastReason shouldBe BreachReason.ELIMINATION
        g.match.participants.getValue(a).deaths shouldBe 1
        g.match.participants.getValue(b).score shouldBe 1
    }

    "a hold resets on moving, releasing or dying and never combines teammates' time" {
        val g = BreachGame(4)
        val (a, b, c) = g.ids
        g.tick(6_000, a to BreachSite.A, b to BreachSite.A, UUID(7, 7) to BreachSite.A)
        g.state.holds.keys shouldBe setOf(a)
        g.state.holds.getValue(a).progress(7_500) shouldBe 0.5
        g.tick(8_500, a to BreachSite.B, c to BreachSite.B)
        g.state.holds.getValue(a).startedAtMs shouldBe 8_500L
        g.tick(10_500)
        g.state.holds.size shouldBe 0
        g.tick(10_600, a to BreachSite.A)
        g.tick(12_000, c to BreachSite.B, a to BreachSite.A)
        g.runtime.eliminate(a, b)
        g.tick(14_999, a to BreachSite.A, c to BreachSite.B)
        g.state.stage shouldBe BreachStage.LIVE
        g.tick(15_000, c to BreachSite.B)
        g.state.stage shouldBe BreachStage.ARMED
        g.state.site shouldBe BreachSite.B
        g.match.deadlineMs shouldBe 40_000L
    }

    "simultaneous activations are deterministic and only a defender at the active site can disable" {
        val g = BreachGame(4)
        val (a, b, c, d) = g.ids
        g.tick(6_000, c to BreachSite.B, a to BreachSite.A)
        g.tick(9_000, c to BreachSite.B, a to BreachSite.A)
        g.state.site shouldBe BreachSite.A
        g.runtime.eliminate(a, b)
        g.runtime.eliminate(c, b)
        g.tick(10_000, b to BreachSite.B, d to BreachSite.A)
        g.state.holds.keys shouldBe setOf(d)
        g.tick(13_999, d to BreachSite.A)
        g.state.stage shouldBe BreachStage.ARMED
        g.tick(14_000, d to BreachSite.A)
        g.state.lastReason shouldBe BreachReason.DISABLED
        g.state.lastWinner shouldBe BreachTeam.AZURE
        g.state.site shouldBe null
    }

    "the round clock beats a simultaneous activation or elimination, including between ticks" {
        val g = BreachGame()
        val (a, b) = g.ids
        g.tick(92_000, a to BreachSite.A)
        g.tick(95_000, a to BreachSite.A)
        g.state.lastReason shouldBe BreachReason.TIMEOUT
        g.state.lastWinner shouldBe BreachTeam.AZURE
        g.tick(100_000)
        g.now = 190_000
        g.match.canBreachDamage(b, a, g.now) shouldBe false
        g.runtime.eliminate(a, b)
        g.state.lastWinner shouldBe BreachTeam.AMBER
        g.state.round shouldBe 3
        g.match.participants.getValue(b).kills shouldBe 0
        g.match.participants.getValue(a).deaths shouldBe 0
    }

    "an activation just before timeout grants all 25 seconds even with no attackers alive" {
        val g = BreachGame()
        val (a, b) = g.ids
        g.tick(91_999, a to BreachSite.B)
        g.tick(94_999, a to BreachSite.B)
        g.runtime.eliminate(a, b)
        g.tick(115_999, b to BreachSite.B)
        g.tick(119_999, b to BreachSite.B)
        g.state.lastReason shouldBe BreachReason.ACTIVATED
        g.state.lastWinner shouldBe BreachTeam.AMBER
        g.tick(124_999)
        g.tick(125_000, b to BreachSite.A)
        g.tick(128_000, b to BreachSite.A)
        g.runtime.eliminate(a, b)
        g.state.lastReason shouldBe BreachReason.ELIMINATION
        g.state.lastWinner shouldBe BreachTeam.AZURE
    }

    "a fifth round decides the match once and dead teammates share the win" {
        val g = BreachGame(4)
        val (a, b, c, d) = g.ids
        repeat(4) {
            g.tick(requireNotNull(g.match.deadlineMs))
            g.tick(requireNotNull(g.match.deadlineMs))
        }
        g.state.round shouldBe 5
        g.state.score(BreachTeam.AMBER) shouldBe 2
        g.state.score(BreachTeam.AZURE) shouldBe 2
        g.runtime.eliminate(a, b)
        g.runtime.eliminate(b, c)
        val result = g.runtime.eliminate(d, c)
        result.phase shouldBe MatchPhase.RESOLVING
        result.winners shouldBe setOf(a, c)
        g.state.score(BreachTeam.AMBER) shouldBe 3
        g.state.round shouldBe 5
        g.runtime.tick() shouldBe result
        g.runtime.eliminate(c, a) shouldBe result
        g.runtime.beginRestoring()
        g.ids.forEach(g.runtime::markRecoveryApplied)
        g.match.phase shouldBe MatchPhase.COMPLETED
        g.runtime.release()
        g.runtime.current shouldBe null
    }

    "a quit or recovery on the decisive beacon deadline cannot erase the dead attacker's victory" {
        for (recovery in listOf(false, true)) {
            val g = BreachGame()
            val (a, b) = g.ids
            repeat(2) {
                g.runtime.eliminate(b, a)
                g.tick(requireNotNull(g.match.deadlineMs))
            }
            g.tick(15_000, a to BreachSite.A)
            g.tick(18_000, a to BreachSite.A)
            g.runtime.eliminate(a, b)
            g.now = 43_000
            val finish = if (recovery) g.runtime.markRecoveryApplied(a) else g.runtime.disconnect(a)
            finish.phase shouldBe MatchPhase.RESOLVING
            finish.winners shouldBe setOf(a)
            g.state.lastReason shouldBe BreachReason.ACTIVATED
            g.state.site shouldBe BreachSite.A
            g.runtime.beginRestoring()
            g.runtime.markRecoveryApplied(a)
            g.runtime.markRecoveryApplied(b).phase shouldBe MatchPhase.COMPLETED
        }
    }

    "departures remove holds permanently and a restored player cannot score or rejoin next round" {
        val g = BreachGame(5)
        val (a, b, c, d, e) = g.ids
        g.tick(6_000, a to BreachSite.A, c to BreachSite.B)
        g.runtime.disconnect(a)
        val restored = g.runtime.markRecoveryApplied(c)
        g.runtime.markRecoveryApplied(c) shouldBe restored
        g.runtime.disconnect(c) shouldBe restored
        g.state.holds.size shouldBe 0
        repeat(3) {
            g.runtime.eliminate(b, e)
            g.runtime.eliminate(d, e)
            if (it < 2) g.tick(requireNotNull(g.match.deadlineMs))
        }
        g.match.participants.getValue(a).status shouldBe ParticipantStatus.DISCONNECTED
        g.match.participants.getValue(c).status shouldBe ParticipantStatus.RESTORED
        g.match.winners shouldBe setOf(e)
        g.runtime.beginRestoring()
        listOf(b, d, e).forEach(g.runtime::markRecoveryApplied)
        g.match.phase shouldBe MatchPhase.COMPLETED
        g.runtime.markRecoveryApplied(a).phase shouldBe MatchPhase.COMPLETED
    }

    "losing the last connected member of a team cancels even with two opponents remaining" {
        for (phase in listOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE)) {
            val g = BreachGame(3, start = phase == MatchPhase.ACTIVE)
            if (phase == MatchPhase.COUNTDOWN) g.runtime.beginCountdown()
            val cancelled = g.runtime.disconnect(g.ids[1])
            cancelled.phase shouldBe MatchPhase.CANCELLED
            cancelled.endReason shouldBe MatchEndReason.INSUFFICIENT_PLAYERS
            cancelled.winners.size shouldBe 0
            g.state.lastWinner shouldBe null
        }
        val g = BreachGame()
        g.runtime.eliminate(g.ids[1], g.ids[0])
        g.runtime.markRecoveryApplied(g.ids[0]).phase shouldBe MatchPhase.CANCELLED
    }
})

private fun breachPlayers(size: Int) = (1..size).map { QueuedPlayer(UUID(1, it.toLong()), "P$it", "spawn", 0) }

private class BreachGame(size: Int = 2, rules: ArcadeRules = BreachState.DEFAULT_RULES, start: Boolean = true) {
    var now = 0L
    val runtime = ArcadeMatchRuntime { now }
    val match: ArcadeMatch get() = requireNotNull(runtime.current)
    val state: BreachState get() = requireNotNull(match.breach)
    val ids = runtime.start(UUID(0, 1), EventMode.BREACH, breachPlayers(size), rules).participants.keys.toList()

    init {
        if (start) {
            runtime.beginCountdown()
            tick(rules.countdownSeconds * 1_000L)
        }
    }

    fun tick(at: Long, vararg sites: Pair<UUID, BreachSite>): ArcadeMatch {
        now = at
        return runtime.tick(mapOf(*sites))
    }
}
