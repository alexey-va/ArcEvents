package ru.ruscrafting.events.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CrownHuntTest : StringSpec({
    "crown shares Deadwood and practice adds a single opponent" {
        val mode = EventMode.CROWN
        EventMode.fromId("CROWN") shouldBe mode
        mode.isRespawningPvp shouldBe true
        mode.defaultArenaId(listOf("deadwood", "custom"), "custom") shouldBe "deadwood"
        mode.acceptsArena("custom") shouldBe true
        mode.acceptsArena("zombies") shouldBe false

        val matchId = UUID(0, 1)
        val owner = QueuedPlayer(UUID(0, 2), "Owner", "spawn", 0)
        val practice = PracticeRoster.create(matchId, owner, mode, tttPlayers = 4)
        practice.ownerId shouldBe owner.playerId
        practice.bots.single().originServer shouldBe owner.originServer
        val runtime = ArcadeMatchRuntime { 0L }
        runtime.start(matchId, mode, listOf(owner) + practice.bots, ArcadeRules(2, 12)).participants.size shouldBe 2
    }

    "the first firearm frag claims the crown and only the carrier's killer takes it" {
        val round = CrownRound(playerCount = 4)
        val (a, b, c, d) = round.ids
        round.match.crownHolder shouldBe null
        round.now = 2_000
        round.shoot(d, a).crownHolder shouldBe a
        round.now = 4_100
        round.shoot(c, b).crownHolder shouldBe a
        round.match.participants.getValue(b).kills shouldBe 1
        round.match.participants.getValue(b).stage shouldBe 0
        round.now = 4_900
        round.shoot(a, b).crownHolder shouldBe b
        round.match.participants.getValue(a).score shouldBe 2
        round.match.participants.getValue(b).kills shouldBe 2
        round.now = 5_300
        round.runtime.eliminate(b, null).crownHolder shouldBe null
        round.now = 50_000
        round.runtime.tick().participants.getValue(b).score shouldBe 0
    }

    "only an accepted gadget hit can claim and transfer a crown without a firearm" {
        val round = CrownRound(playerCount = 4)
        val (a, b, c, d) = round.ids
        round.now = 2_000
        round.runtime.eliminate(d, a).crownHolder shouldBe null
        round.runtime.eliminate(c, a, crownGadget = true).crownHolder shouldBe a
        round.now += 3_000
        val result = round.runtime.eliminate(a, b, crownGadget = true)
        result.crownHolder shouldBe b
        result.participants.getValue(a).score shouldBe 3
        result.participants.getValue(b).kills shouldBe 1
    }

    "knife kills, dead shooters, outsiders and self kills cannot claim a crown" {
        val round = CrownRound(playerCount = 4)
        val (a, b, c, d) = round.ids
        round.now = 2_000
        round.runtime.eliminate(c, a, knifeKill = true).crownHolder shouldBe null
        round.shoot(d, c).crownHolder shouldBe null
        round.shoot(b, UUID(0, 7)).crownHolder shouldBe null
        round.shoot(a, a).crownHolder shouldBe null
        round.match.participants.values.map(ArcadePlayer::kills).toSet() shouldBe setOf(0)
    }

    "crown protects new spawns and respawns three seconds after elimination" {
        val round = CrownRound()
        val (a, b) = round.ids
        round.now = 1_999
        round.shoot(b, a).participants.getValue(b).status shouldBe ParticipantStatus.ALIVE
        round.now = 2_000
        round.shoot(b, a).participants.getValue(b).respawnAtMs shouldBe 5_000L
        round.now = 4_999
        shouldThrow<IllegalArgumentException> { round.runtime.respawn(b) }
        round.now = 5_000
        round.runtime.respawn(b).participants.getValue(b).protectedUntilMs shouldBe 7_000L
        round.now = 6_999
        round.shoot(b, a).participants.getValue(b).status shouldBe ParticipantStatus.ALIVE
        round.now = 7_000
        round.shoot(b, a).participants.getValue(b).deaths shouldBe 2
    }

    "subsecond crown time survives transfer and adds up during later ownership" {
        val round = CrownRound()
        val (a, b, c) = round.ids
        round.now = 2_000
        round.shoot(c, a)
        round.now = 2_600
        round.shoot(a, b).participants.getValue(a).score shouldBe 0
        round.now = 5_600
        round.runtime.respawn(a)
        round.now = 7_650
        round.shoot(b, a).participants.getValue(b).score shouldBe 5
        round.now = 8_049
        round.runtime.tick().participants.getValue(a).score shouldBe 0
        round.now = 8_050
        round.runtime.tick().participants.getValue(a).score shouldBe 1
        round.runtime.tick().participants.getValue(a).score shouldBe 1
    }

    "a frag arriving between ticks cannot steal a crown that has already reached 60 seconds" {
        val round = CrownRound()
        val (a, b, c) = round.ids
        round.now = 2_000
        round.shoot(c, a)
        round.now = 61_999
        round.runtime.tick().participants.getValue(a).score shouldBe 59
        round.now = 62_000
        val result = round.shoot(a, b)
        result.endReason shouldBe MatchEndReason.ELIMINATION
        result.crownHolder shouldBe null
        result.winners shouldBe setOf(a)
        result.participants.getValue(a).score shouldBe CrownHunt.TARGET
        result.participants.getValue(a).status shouldBe ParticipantStatus.ALIVE
        result.participants.getValue(b).kills shouldBe 0
        round.now = 70_000
        round.runtime.tick() shouldBe result
    }

    "a late tick counts the deadline exactly before resolving the result" {
        for (limit in listOf(61, 62)) {
            val round = CrownRound(roundSeconds = limit)
            val (a, b) = round.ids
            round.now = 2_000
            round.shoot(b, a)
            round.now = 80_000
            val result = round.runtime.tick()
            result.phase shouldBe MatchPhase.RESOLVING
            result.winners shouldBe setOf(a)
            result.participants.getValue(a).score shouldBe limit - 2
            result.endReason shouldBe if (limit == 62) MatchEndReason.ELIMINATION else MatchEndReason.TIMEOUT
        }
    }

    "crown timeout shares first place among remaining players on equal whole seconds" {
        val round = CrownRound(playerCount = 4, roundSeconds = 30)
        val (a, b, c, d) = round.ids
        round.now = 2_000
        round.shoot(d, a)
        round.now = 4_250
        round.shoot(a, b)
        round.now = 6_950
        round.shoot(b, c)
        round.now = 12_050
        round.runtime.disconnect(c).crownHolder shouldBe null
        round.match.participants.getValue(c).score shouldBe 5
        round.now = 30_000
        val result = round.runtime.tick()
        result.endReason shouldBe MatchEndReason.TIMEOUT
        result.winners shouldBe setOf(a, b)
    }

    "crown timeout awards no victory when nobody earns a whole second" {
        val round = CrownRound(roundSeconds = 30)
        round.now = 29_100
        round.shoot(round.ids[1], round.ids[0])
        round.now = 31_000
        round.runtime.tick().winners shouldBe emptySet()
        round.match.endReason shouldBe MatchEndReason.TIMEOUT
    }

    "a departing crown holder at 60 seconds wins and recovery still completes" {
        val round = CrownRound(playerCount = 2)
        val (a, b) = round.ids
        round.now = 2_000
        round.shoot(b, a)
        round.now = 62_000
        round.runtime.disconnect(a).winners shouldBe setOf(a)
        round.match.phase shouldBe MatchPhase.RESOLVING
        round.runtime.markRecoveryApplied(a).participants.getValue(a).status shouldBe ParticipantStatus.RESTORED
        round.runtime.beginRestoring()
        round.runtime.markRecoveryApplied(b).phase shouldBe MatchPhase.COMPLETED
        round.runtime.release()
        round.runtime.current shouldBe null
    }

    "the shared firearm cycles through the catalog every 20 active seconds" {
        val round = CrownRound(countdownSeconds = 5, matchId = UUID(0, Long.MIN_VALUE))
        val match = round.match
        fun weaponAt(elapsedMs: Long) = CrownHunt.firearm(match, round.now + elapsedMs)
        fun swapIn(elapsedMs: Long) = CrownHunt.secondsUntilSwap(match, round.now + elapsedMs)

        weaponAt(19_999) shouldBe weaponAt(0)
        swapIn(0) shouldBe 20
        swapIn(19_999) shouldBe 1
        swapIn(20_000) shouldBe 20
        val catalog = GunGameProgression.firearms
        catalog.indices.map { weaponAt(it * 20_000L) }.toSet() shouldBe catalog.toSet()
        weaponAt(catalog.size * 20_000L) shouldBe weaponAt(0)
        val nextMatch = match.copy(matchId = UUID(0, Long.MIN_VALUE + 1))
        (CrownHunt.firearm(nextMatch, round.now) != weaponAt(0)) shouldBe true
    }
})

private class CrownRound(
    playerCount: Int = 3,
    roundSeconds: Int = 240,
    countdownSeconds: Int = 0,
    matchId: UUID = UUID(0, 1),
) {
    var now = 0L
    val ids = (1..playerCount).map { UUID(1, it.toLong()) }
    val runtime = ArcadeMatchRuntime { now }
    val match: ArcadeMatch get() = requireNotNull(runtime.current)

    init {
        val players = ids.mapIndexed { index, id -> QueuedPlayer(id, "P$index", "spawn", 0) }
        runtime.start(matchId, EventMode.CROWN, players, ArcadeRules(2, 12, countdownSeconds = countdownSeconds, roundSeconds = roundSeconds))
        runtime.beginCountdown()
        now = countdownSeconds * 1_000L
        runtime.tick()
    }

    fun shoot(victim: UUID, attacker: UUID): ArcadeMatch =
        runtime.eliminate(victim, attacker, firearmId = CrownHunt.firearm(match, now))
}
