package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.potion.PotionEffectType
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.MatchEndReason
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ParticipantStatus
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.network.QueueState
import java.util.UUID
import java.util.concurrent.CompletableFuture

class ArcadeRoundLifecycleMockBukkitTest : FunSpec({
    test("Crown Hunt rotates the shared kit, transfers glow on accepted hits and restores all players") {
        failOnUnsupportedMockBukkitOperation {
            val shots = mockk<FirearmShots>(relaxed = true)
            val impact = slot<(Entity, FirearmHit, Double) -> Boolean>()
            every { shots.fire(any(), any(), any(), any(), any(), any(), any(), capture(impact)) } returns true
            every { shots.fireBurst(any(), any(), any(), any(), any(), any(), any(), any(), capture(impact)) } returns true
            TttRoundFixture(shots = shots).use { fixture ->
                fixture.reloadRuntime { it.replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
                fixture.startActiveArcade(EventMode.CROWN)
                val (first, next, victim) = fixture.players
                val service = fixture.service
                fun sharedKit(): FirearmId {
                    val equipped = fixture.players.map { player ->
                        fixture.items.kind(player.inventory.getItem(1)) shouldBe EventItemKind.CROWN_GRENADE
                        fixture.items.kind(player.inventory.getItem(2)) shouldBe EventItemKind.CROWN_MINE
                        requireNotNull(fixture.firearms.state(player.inventory.itemInMainHand)).id
                    }
                    return equipped.distinct().single()
                }
                fun eliminate(shooter: Player, opponent: Player) {
                    service.useFirearm(shooter) shouldBe true
                    val target = mockk<Player>(relaxed = true)
                    every { target.uniqueId } returns opponent.uniqueId
                    every { target.location } returns opponent.location
                    every { target.inventory } returns opponent.inventory
                    every { target.health } returns opponent.health
                    every { target.isOnline } returns true
                    every { target.damage(any<Double>(), shooter) } answers {
                        fixture.meleeHit(shooter, target, firstArg()).isCancelled shouldBe true
                    }
                    impact.captured(target, FirearmHit(opponent.eyeLocation.toVector(), false), 40.0) shouldBe true
                    service.arcadeSnapshot()?.crownHolder shouldBe shooter.uniqueId
                    fixture.paper.performTicks(1)
                    shooter.hasPotionEffect(PotionEffectType.GLOWING) shouldBe true
                }
                val original = sharedKit()
                first.inventory.heldItemSlot = 1
                service.useSpecialItem(first, EventItemKind.CROWN_GRENADE) shouldBe false
                fixture.items.kind(first.inventory.itemInMainHand) shouldBe EventItemKind.CROWN_GRENADE
                first.inventory.heldItemSlot = 0
                fixture.advanceTime(2_000)
                fixture.meleeHit(first, victim, 40.0).isCancelled shouldBe true
                service.arcadeSnapshot()?.crownHolder shouldBe null
                eliminate(first, victim)
                fixture.advanceTime(18_000)
                (sharedKit() != original) shouldBe true
                service.arcadeSnapshot()?.participants?.get(first.uniqueId)?.score shouldBe 18
                eliminate(next, first)
                first.hasPotionEffect(PotionEffectType.GLOWING) shouldBe false
                fixture.advanceTime(60_000)
                service.arcadeSnapshot()?.winners shouldBe setOf(next.uniqueId)
                next.hasPotionEffect(PotionEffectType.GLOWING) shouldBe false
                fixture.advanceTime(9_000)
                service.arcadeSnapshot() shouldBe null
                fixture.escrow.pendingCount() shouldBe 0
                fixture.assertOriginalPlayerStateRestored()
            }
        }
    }

    test("Gun Game starts on distinct configured spawns and respawns away from the living roster") {
        failOnUnsupportedMockBukkitOperation {
            val spawns = (0..7).map { 8 * it + 0.5 }
            TttRoundFixture(spawnXs = spawns).use { fixture ->
                fixture.startActiveArcade(EventMode.GUN_GAME)
                fixture.players.map { it.location.x } shouldBe listOf(0.5, 16.5, 32.5, 48.5)
                fixture.advanceTime(2_000)

                val victim = fixture.players.last()
                fixture.service.eliminate(victim)
                fixture.service.arcadeSnapshot()?.participants?.get(victim.uniqueId)?.status shouldBe ParticipantStatus.DEAD
                fixture.advanceTime(3_000)

                fixture.service.arcadeSnapshot()?.participants?.get(victim.uniqueId)?.status shouldBe ParticipantStatus.ALIVE
                victim.location.x shouldBe 56.5
            }
        }
    }

    test("delayed final recovery releases the completed arcade arena and admits the next match") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                val completions = linkedMapOf<UUID, (Result<PlayerRecovery?>) -> Unit>()
                val session = fixture.arcadeWithRecovery { player, complete -> completions[player.uniqueId] = complete }
                val id = UUID.randomUUID()
                requireNotNull(fixture.arenaPool.reserve(id, "test", EventMode.GUN_GAME))
                val entries = fixture.players.map { player ->
                    QueueEntry(player.uniqueId.toString(), player.name, "parkour", EventMode.GUN_GAME.id,
                        joinedAtMs = 1L, expiresAtMs = 60_001L)
                }
                session.start(id, EventMode.GUN_GAME, entries, fixture.players,
                    fixture.currentSettings().arcade.rules(EventMode.GUN_GAME)).join()
                session.cancel(MatchEndReason.ADMIN)
                session.current?.phase shouldBe MatchPhase.RESTORING
                completions.size shouldBe fixture.players.size
                fixture.arenaPool.reserve(UUID.randomUUID(), "test") shouldBe null

                fixture.players.dropLast(1).forEach { player ->
                    completions.remove(player.uniqueId)!!.invoke(Result.success(fixture.escrow.recover(player)))
                }
                session.tick()
                session.current?.phase shouldBe MatchPhase.RESTORING
                fixture.escrow.pendingCount(id) shouldBe 1
                fixture.arenaPool.inUse("test") shouldBe true

                val last = fixture.players.last()
                completions.remove(last.uniqueId)!!.invoke(Result.success(fixture.escrow.recover(last)))
                session.current?.phase shouldBe MatchPhase.COMPLETED
                fixture.escrow.pendingCount(id) shouldBe 0
                session.tick()
                session.current shouldBe null
                fixture.arenaPool.active() shouldBe null
                fixture.assertOriginalPlayerStateRestored()

                fixture.startReservation()
                fixture.service.matchState().first shouldBe fixture.reservationMatchId()
            }
        }
    }

    test("fishing owns one player and restores original state after defeat") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.FISHING)
                val player = fixture.players.first()
                fixture.service.arcadeSnapshot()?.participants?.size shouldBe 1
                fixture.escrow.pendingCount() shouldBe 1
                fixture.items.kind(player.inventory.itemInMainHand) shouldBe EventItemKind.FISHING_ROD
                fixture.service.shouldCancelDamage(player.uniqueId, fixture.players[1].uniqueId, false, null) shouldBe true
                fixture.service.eliminate(player)
                fixture.service.arcadeSnapshot()?.phase shouldBe MatchPhase.RESOLVING
                fixture.service.arcadeSnapshot()?.winners shouldBe emptySet()
                fixture.advanceTime(9_000)
                fixture.service.arcadeSnapshot() shouldBe null
                fixture.escrow.pendingCount() shouldBe 0
                fixture.assertOriginalPlayerStateRestored(fixture.players.take(1))
            }
        }
    }

    test("fishing shutdown restores its sole player without touching outsiders") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.FISHING)
                fixture.service.close()
                fixture.escrow.pendingCount() shouldBe 0
                fixture.assertOriginalPlayerStateRestored(fixture.players.take(1))
            }
        }
    }

    test("a lost place still starts a viable Gun Game roster and rejects its late arrival") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                f.startReservation(EventMode.GUN_GAME)
                val batch = requireNotNull(f.service.currentReservation())
                val lost = batch.entries.last().copy(state = QueueState.RETURN_PENDING)
                val roster = f.players.dropLast(1)
                f.arrive(roster.first()) shouldBe true
                f.service.reconcileReservation(batch, batch.entries.dropLast(1) + lost)
                f.service.reservationLost(lost)
                f.arrive(f.players.last()) shouldBe false
                f.service.currentReservation() shouldBe batch
                roster.drop(1).forEach { f.arrive(it) shouldBe true }
                f.service.currentReservation() shouldBe null
                f.service.arcadeSnapshot()?.participants?.keys shouldBe roster.map { it.uniqueId }.toSet()
                verify(exactly = 1) { f.network.completeReservation(batch.matchId, roster.map { it.uniqueId }) }
                verify { f.network.releaseReservation(batch, match { it.toSet() == setOf(f.players.last().uniqueId) }) }
            }
        }
    }

    test("solo disconnect releases the arena and retains escrow until the next join") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.FISHING)
                val player = fixture.players.first() as org.mockbukkit.mockbukkit.entity.PlayerMock
                player.disconnect() shouldBe true
                fixture.escrow.pendingCount() shouldBe 1
                fixture.service.arcadeSnapshot()?.phase shouldBe MatchPhase.CANCELLED
                fixture.paper.performTicks(2)
                fixture.service.matchState().first shouldBe null
                fixture.arenaPool.active() shouldBe null
                fixture.escrow.pendingCount() shouldBe 1
                player.reconnect() shouldBe true
                fixture.paper.performTicks(2)
                fixture.escrow.pendingCount() shouldBe 0
                player.inventory.itemInMainHand.type shouldBe org.bukkit.Material.DIAMOND
            }
        }
    }

    test("GunGame debug bootstrap activates the real arcade session") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.GUN_GAME)

                fixture.service.arcadeSnapshot()?.mode shouldBe EventMode.GUN_GAME
                fixture.service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
                fixture.service.arcadeSnapshot()?.participants?.values
                    ?.all { it.status == ParticipantStatus.ALIVE } shouldBe true
                fixture.players.all { player ->
                    fixture.firearms.state(player.inventory.itemInMainHand)?.id == FirearmId.FIVE_SEVEN
                } shouldBe true
                fixture.escrow.pendingCount() shouldBe fixture.players.size
                fixture.service.close()
                fixture.assertOriginalPlayerStateRestored()
            }
        }
    }

    test("two delayed hits from one GunGame weapon cannot skip the next weapon") {
        failOnUnsupportedMockBukkitOperation {
            val shots = mockk<FirearmShots>(relaxed = true)
            val impact = slot<(Entity, FirearmHit, Double) -> Boolean>()
            every { shots.fire(any(), any(), any(), any(), any(), any(), any(), capture(impact)) } returns true
            TttRoundFixture(shots = shots).use { fixture ->
                fixture.reloadRuntime { it.replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
                fixture.startActiveArcade(EventMode.GUN_GAME)
                fixture.advanceTime(3_000)
                val shooter = fixture.players.first()
                fixture.service.useFirearm(shooter) shouldBe true
                for (opponent in fixture.players.drop(1).take(2)) {
                    val target = mockk<Player>(relaxed = true)
                    every { target.uniqueId } returns opponent.uniqueId
                    every { target.location } returns opponent.location
                    every { target.inventory } returns opponent.inventory
                    every { target.health } returns opponent.health
                    every { target.isOnline } returns true
                    every { target.damage(any<Double>(), shooter) } answers {
                        fixture.meleeHit(shooter, target, firstArg()).isCancelled shouldBe true
                    }
                    impact.captured(target, FirearmHit(opponent.eyeLocation.toVector(), false), 40.0) shouldBe true
                }

                fixture.paper.performTicks(1)
                val attacker = requireNotNull(fixture.service.arcadeSnapshot()?.participants?.get(shooter.uniqueId))
                attacker.kills shouldBe 2
                attacker.stage shouldBe 1
                fixture.firearms.state(shooter.inventory.itemInMainHand)?.id shouldBe FirearmId.REVOLVER
            }
        }
    }

    test("a restored Disasters player can take ordinary damage while the match continues") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.DISASTERS)
                val player = fixture.players.first()
                fixture.service.leave(player)

                fixture.service.phase() shouldBe MatchPhase.ACTIVE
                fixture.service.arcadeSnapshot()?.participants?.get(player.uniqueId)?.status shouldBe ParticipantStatus.RESTORED
                fixture.service.shouldCancelDamage(player.uniqueId, null, false, null) shouldBe false
                fixture.service.shouldCancelDamage(player.uniqueId, fixture.players[1].uniqueId, false, null) shouldBe true
            }
        }
    }

    test("Disasters activation skips a disconnected participant whose recovery is pending") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startPreparingRound(EventMode.DISASTERS).join() shouldBe DebugMutationResult.APPLIED
                val departing = fixture.players.first()
                fixture.service.handleQuit(departing)
                departing.health = 7.0

                fixture.advanceTime(1_000)

                fixture.service.phase() shouldBe MatchPhase.ACTIVE
                fixture.service.arcadeSnapshot()?.participants?.get(departing.uniqueId)?.status shouldBe ParticipantStatus.DISCONNECTED
                fixture.escrow.pendingCount() shouldBe fixture.players.size
                departing.health shouldBe 7.0
            }
        }
    }

    test("Disasters host runs six hazard cycles and restores the roster") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveArcade(EventMode.DISASTERS)

                fixture.advanceTime(3_000)
                repeat(6) {
                    fixture.advanceTime(5_000)
                    if (it < 5) fixture.advanceTime(3_000)
                }

                fixture.service.arcadeSnapshot()?.disasterRound shouldBe 6
                fixture.service.arcadeSnapshot()?.phase shouldBe MatchPhase.RESOLVING
                fixture.advanceTime(9_000)
                fixture.service.arcadeSnapshot() shouldBe null
                fixture.assertOriginalPlayerStateRestored()
            }
        }
    }
})
