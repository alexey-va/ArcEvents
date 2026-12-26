package ru.ruscrafting.events.paper

import io.papermc.paper.chat.ChatRenderer
import io.papermc.paper.event.player.AsyncChatEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent.DamageCause
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.chat.SignedMessage
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.config.ConfigManager
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchEndReason
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ParticipantStatus
import ru.ruscrafting.events.domain.PlayerEventStats
import ru.ruscrafting.events.domain.TttRole
import ru.ruscrafting.events.domain.TttTeam
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.network.QueueState
import ru.ruscrafting.events.network.ReservationBatch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Host-local integration of [ArcEventsService] with the real [ArcEventsListener].
 *
 * Redis queueing and arena reservation are replaced by the service's debug bootstrap so the test can exercise the
 * Paper event bus, scheduler, escrow, combat, victory, and restoration path deterministically in MockBukkit.
 * Redis/network coordination remains covered by the Redis-backed integration suite. Plugin descriptor loading and
 * [ArcEventsPlugin.onEnable] bootstrap are outside this host-local test and do not currently have MockBukkit coverage.
 */
class TttRoundLifecycleMockBukkitTest : FunSpec({
    test("TTT preparation distributes the roster over the configured spawns") {
        failOnUnsupportedMockBukkitOperation {
            val spawns = (0..7).map { 8 * it + 0.5 }
            TttRoundFixture(spawnXs = spawns).use { fixture ->
                fixture.startPreparingRound().join() shouldBe DebugMutationResult.APPLIED
                fixture.players.map { it.location.x } shouldBe listOf(0.5, 16.5, 32.5, 48.5)
            }
        }
    }

    test("pending weapon preparation accepts an equivalent arena after configuration reload") {
        TttRoundFixture().use { fixture ->
            fixture.reloadRuntime { it.replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
            val current = slot<() -> Boolean>()
            val pending = CompletableFuture<Unit>()
            every { fixture.lootSpawner.spawnAsync(any(), any(), capture(current)) } returns pending
            val preparation = fixture.startPreparingRound()
            preparation.isDone shouldBe false
            val arena = requireNotNull(fixture.arenaPool.active())
            current.captured() shouldBe true

            fixture.reloadRuntime { it }

            (fixture.arenaPool.active() === arena) shouldBe false
            fixture.arenaPool.active() shouldBe arena
            current.captured() shouldBe true
            pending.complete(Unit)
            preparation.join() shouldBe DebugMutationResult.APPLIED
            fixture.service.debugAdvance() shouldBe DebugMutationResult.APPLIED
            fixture.service.debugAdvance() shouldBe DebugMutationResult.APPLIED
            fixture.service.phase() shouldBe MatchPhase.ACTIVE
            verify(exactly = 1) { fixture.lootSpawner.spawnAsync(any(), arena, any()) }
        }
    }

    test("pending weapon preparation rejects its fence after the match is cancelled") {
        TttRoundFixture().use { fixture ->
            fixture.reloadRuntime { it.replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
            val current = slot<() -> Boolean>()
            val pending = CompletableFuture<Unit>()
            every { fixture.lootSpawner.spawnAsync(any(), any(), capture(current)) } returns pending
            val preparation = fixture.startPreparingRound()
            preparation.isDone shouldBe false
            current.captured() shouldBe true

            fixture.service.stopByAdmin() shouldBe AdminStopResult.MATCH

            current.captured() shouldBe false
            pending.complete(Unit)
            preparation.join() shouldBe DebugMutationResult.INTERNAL_ERROR
        }
    }

    test("disposable host runs and completes an event without escrow and returns local participants clean") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { fixture ->
                val player = fixture.players.first()
                player.teleport(Location(player.world, 100.5, 70.0, -5.5, 40f, 0f)) shouldBe true
                val originalLocation = player.location.clone()
                fixture.startActiveRound()
                val matchId = requireNotNull(fixture.service.currentMatch()).matchId
                fixture.escrow.pendingCount(matchId) shouldBe 0
                fixture.escrow.recoveryBacklog() shouldBe 0

                player.inventory.setItem(1, ItemStack.of(Material.DIAMOND, 2))
                player.isInvulnerable = true
                player.allowFlight = true
                player.isFlying = true
                player.addPotionEffect(PotionEffect(PotionEffectType.SPEED, 200, 1))

                fixture.service.stopByAdmin()

                fixture.escrow.pendingCount() shouldBe 0
                player.gameMode shouldBe GameMode.SURVIVAL
                player.isInvulnerable shouldBe false
                player.allowFlight shouldBe false
                player.isFlying shouldBe false
                player.activePotionEffects.isEmpty() shouldBe true
                player.inventory.contents.filterNotNull() shouldBe emptyList()
                player.location.world shouldBe originalLocation.world
                player.location.x shouldBe originalLocation.x
                player.location.y shouldBe originalLocation.y
                player.location.z shouldBe originalLocation.z
                player.location.yaw shouldBe originalLocation.yaw
                player.location.pitch shouldBe originalLocation.pitch
                fixture.paper.playerDataSaveCount(player) shouldBe 0
                verify(exactly = 1) { fixture.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("environmental damage remains allowed during an active round") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()
                val victim = fixture.players.first()

                fixture.service.shouldCancelDamage(victim.uniqueId, null, false, null) shouldBe false
            }
        }
    }

    test("a missing route ends only its own unplayable reservation and restores the admitted player") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.startReservation()
                val batch = requireNotNull(f.service.currentReservation())
                val player = f.players.first()
                f.arrive(player) shouldBe true
                f.service.reservationLost(batch.entries.last().copy(matchId = UUID.randomUUID().toString()))
                f.service.reservationLost(batch.entries.last().copy(playerId = UUID.randomUUID().toString()))
                f.service.reservationLost(batch.entries.first())
                f.service.currentReservation() shouldBe batch
                f.escrow.pendingCount() shouldBe 1

                f.service.reconcileReservation(batch, batch.entries.dropLast(1))
                f.service.matchState().first shouldBe null
                f.arenaPool.active() shouldBe null
                f.escrow.pendingCount() shouldBe 0
                player.inventory.itemInMainHand.type shouldBe Material.DIAMOND
                verify(exactly = 1) { f.network.returnRecoveredPlayer(player, PlayerRecovery(batch.matchId, "spawn")) }

                f.startReservation()
                val fresh = f.reservationMatchId()
                f.service.reconcileReservation(batch, emptyList())
                f.service.reservationLost(batch.entries.last())
                f.service.matchState().first shouldBe fresh
            }
        }
    }

    test("TTT retries blocked restoration after a quit during preparation and keeps the offline journal") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.startPreparingRound().join() shouldBe DebugMutationResult.APPLIED
                val id = requireNotNull(f.service.currentMatch()).matchId
                val player = f.players.first() as org.mockbukkit.mockbukkit.entity.PlayerMock
                f.rejectRecovery = true
                player.disconnect() shouldBe true
                f.service.phase() shouldBe MatchPhase.RESTORING
                f.escrow.pendingCount(id) shouldBe 4
                f.rejectRecovery = false
                f.paper.performTicks(21)
                f.service.matchState().first shouldBe null
                f.arenaPool.active() shouldBe null
                f.escrow.pendingPlayers(id) shouldBe setOf(player.uniqueId)
                f.players[1].inventory.itemInMainHand.type shouldBe Material.EMERALD
                player.reconnect() shouldBe true
                f.paper.performTicks(2)
                player.inventory.itemInMainHand.type shouldBe Material.DIAMOND
                f.escrow.pendingCount() shouldBe 0
            }
        }
    }

    test("departing reserved arrival restores escrow and prepares durable return") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startReservation()
                val player = fixture.players.first()
                fixture.arrive(player) shouldBe true
                fixture.escrow.pendingCount() shouldBe 1
                fixture.service.handleQuit(player)
                fixture.escrow.pendingCount() shouldBe 0
                player.inventory.itemInMainHand.type shouldBe Material.DIAMOND
                fixture.service.isParticipant(player.uniqueId) shouldBe false
                verify(exactly = 1) { fixture.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("disposable reserved arrival clears its quit ownership before the same player arrives again") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { fixture ->
                val player = fixture.players.first()
                fixture.startReservation()
                fixture.arrive(player) shouldBe true
                player.inventory.setItemInMainHand(ItemStack.of(Material.STICK))
                player.isInvulnerable = true
                player.allowFlight = true

                val mockPlayer = player as org.mockbukkit.mockbukkit.entity.PlayerMock
                mockPlayer.disconnect() shouldBe true
                verify(exactly = 0) { fixture.network.returnRecoveredPlayer(player, any()) }

                fixture.service.isParticipant(player.uniqueId) shouldBe false
                player.inventory.contents.filterNotNull() shouldBe emptyList()
                player.isInvulnerable shouldBe false
                player.allowFlight shouldBe false
                verify(exactly = 1) { fixture.network.finishTravel(player, any()) }

                mockPlayer.reconnect() shouldBe true
                fixture.paper.performTicks(2)
                fixture.service.matchState().first shouldBe null
                fixture.arenaPool.active() shouldBe null
                fixture.startReservation()
                val freshMatchId = fixture.reservationMatchId()
                fixture.arrive(player) shouldBe true
                fixture.players.drop(1).forEach { fixture.arrive(it) shouldBe true }

                fixture.service.currentMatch()?.matchId shouldBe freshMatchId
                fixture.service.phase() shouldBe MatchPhase.PREPARING
                verify(exactly = 1) { fixture.network.finishTravel(player, any()) }
            }
        }
    }

    test("disposable live quit releases the participant before an unrelated rejoin") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { fixture ->
                fixture.startActiveRound()
                val player = fixture.playerWithRole(TttRole.DETECTIVE)
                player.inventory.setItemInMainHand(ItemStack.of(Material.STICK))
                player.isInvulnerable = true
                player.allowFlight = true
                val mockPlayer = player as org.mockbukkit.mockbukkit.entity.PlayerMock

                mockPlayer.disconnect() shouldBe true
                verify(exactly = 0) { fixture.network.returnRecoveredPlayer(player, any()) }

                fixture.service.isParticipant(player.uniqueId) shouldBe false
                player.inventory.contents.filterNotNull() shouldBe emptyList()
                player.isInvulnerable shouldBe false
                player.allowFlight shouldBe false
                verify(exactly = 1) { fixture.network.finishTravel(player, any()) }

                fixture.service.stopByAdmin() shouldBe AdminStopResult.MATCH
                fixture.service.currentMatch() shouldBe null
                mockPlayer.reconnect() shouldBe true
                fixture.paper.performTicks(2)
                verify(exactly = 1) { fixture.network.finishTravel(player, any()) }

                fixture.startReservation()
                val freshMatchId = fixture.reservationMatchId()
                fixture.players.forEach { fixture.arrive(it) shouldBe true }
                fixture.service.currentMatch()?.matchId shouldBe freshMatchId
                fixture.service.phase() shouldBe MatchPhase.PREPARING
                verify(exactly = 1) { fixture.network.finishTravel(player, any()) }
            }
        }
    }

    test("arrivals are protected and repeated arrival cannot clear inventory twice") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startReservation()
                val player = fixture.players.first()
                fixture.arrive(player) shouldBe true
                fixture.service.isParticipant(player.uniqueId) shouldBe true
                fixture.service.handlesMatchChat(player.uniqueId) shouldBe true
                fixture.service.phase() shouldBe MatchPhase.RESERVED
                fixture.service.shouldCancelDamage(player.uniqueId, null, false, null) shouldBe true
                fixture.service.shouldCancelDamage(UUID.randomUUID(), player.uniqueId, false, null) shouldBe true
                player.inventory.setItemInMainHand(ItemStack.of(Material.STICK))
                fixture.arrive(player) shouldBe true
                player.inventory.itemInMainHand.type shouldBe Material.STICK
                fixture.service.leave(player)
                player.inventory.itemInMainHand.type shouldBe Material.DIAMOND
                fixture.service.isParticipant(player.uniqueId) shouldBe false
                fixture.service.handlesMatchChat(player.uniqueId) shouldBe false
                fixture.service.currentReservation() shouldBe null
                fixture.arenaPool.active() shouldBe null
            }
        }
    }

    test("failed reservation restoration retains host escrow and never releases that player") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startReservation()
                val player = fixture.players.first()
                fixture.arrive(player) shouldBe true
                fixture.rejectRecovery = true
                fixture.service.stopByAdmin() shouldBe AdminStopResult.RESERVATION
                fixture.escrow.pendingCount() shouldBe 1
                fixture.service.isParticipant(player.uniqueId) shouldBe true
                verify { fixture.network.releaseReservation(any(), match { player.uniqueId !in it }) }
                verify(exactly = 0) { fixture.network.returnRecoveredPlayer(player, any()) }
                fixture.rejectRecovery = false
                fixture.advanceTime(1_000)
                fixture.escrow.pendingCount() shouldBe 0
                player.inventory.itemInMainHand.type shouldBe Material.DIAMOND
                fixture.service.isParticipant(player.uniqueId) shouldBe false
                verify(exactly = 1) { fixture.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("configured arenas remain protected while idle") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                val location = Location(fixture.paper.server.getWorld("ttt_arena"), 0.5, 64.0, 0.5)
                fixture.service.withinArena(location) shouldBe false
                fixture.service.withinProtectedArena(location) shouldBe true
                val event = org.bukkit.event.block.BlockBreakEvent(location.block, fixture.players.first())
                fixture.paper.callEvent(event)
                event.isCancelled shouldBe true

                fun flow(from: Location, to: Location): Boolean {
                    val flow = org.bukkit.event.block.BlockFromToEvent(from.block, to.block)
                    fixture.paper.callEvent(flow)
                    return flow.isCancelled
                }
                val edge = location.clone().apply { x = 60.0 }
                val outside = edge.clone().add(1.0, 0.0, 0.0)
                flow(edge, outside) shouldBe true
                flow(outside, edge) shouldBe true
                flow(outside, outside.clone().add(1.0, 0.0, 0.0)) shouldBe false
                fixture.service.withinProtectedArena(edge.clone().apply { x = Math.nextUp(x) }) shouldBe false
                val other = fixture.paper.addSimpleWorld("ordinary_flow")
                flow(Location(other, 60.0, 64.0, 0.0), Location(other, 59.0, 64.0, 0.0)) shouldBe false
            }
        }
    }

    test("TTT chat isolation belongs only to participants and ends after restoration") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                val outsider = fixture.addOutsider("Uninvolved")
                fixture.service.handlesMatchChat(outsider.uniqueId) shouldBe false
                fixture.startActiveRound()
                fixture.players.forEach { fixture.service.handlesMatchChat(it.uniqueId) shouldBe true }
                fixture.service.handlesMatchChat(outsider.uniqueId) shouldBe false
                fixture.service.handlesMatchChat(UUID.randomUUID()) shouldBe false
                fixture.service.leave(fixture.players.first())
                fixture.service.handlesMatchChat(fixture.players.first().uniqueId) shouldBe false
            }
        }
    }

    test("an arriving player is escrowed and cleared before the reserved roster completes") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startReservation()
                val first = fixture.players.first()

                fixture.arrive(first) shouldBe true

                first.inventory.itemInMainHand.isEmpty shouldBe true
                fixture.escrow.pendingCount() shouldBe 1
                fixture.service.currentMatch() shouldBe null
            }
        }
    }

    test("arrival inventory clearing can be disabled without losing recovery") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.reloadRuntime { it.replace("clear-inventory: true", "clear-inventory: false") }
                fixture.startReservation()
                val first = fixture.players.first()
                val original = first.inventory.itemInMainHand.clone()

                fixture.arrive(first) shouldBe true

                first.inventory.itemInMainHand shouldBe original
                fixture.escrow.pendingCount() shouldBe 1
            }
        }
    }

    test("elimination stays secret until the body is discovered") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()
                fixture.drainAllMessages(fixture.players)
                val victim = fixture.players.first { fixture.service.participant(it.uniqueId)?.role == TttRole.INNOCENT }
                val witnesses = fixture.players.filterNot { it.uniqueId == victim.uniqueId }

                fixture.service.eliminate(victim)

                witnesses.forEach { witness -> fixture.drainMessages(witness) shouldBe emptyList() }

                fixture.service.debugDiscover(witnesses.first(), victim) shouldBe DebugMutationResult.APPLIED
                witnesses.forEach { witness ->
                    fixture.drainMessages(witness).any { victim.name in it } shouldBe true
                }
            }
        }
    }

    test("isolated TTT chat uses live spatial bands and keeps spectator speech away from living players") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()
                val sender = fixture.players[0]
                val close = fixture.players[1]
                val normal = fixture.players[2]
                val far = fixture.players[3]
                val outsider = fixture.addOutsider("Outsider")
                fixture.move(sender, 0.5)
                fixture.move(close, 6.5)
                fixture.move(normal, 18.5)
                fixture.move(far, 34.5)
                fixture.drainAllMessages(fixture.players + outsider)

                fixture.chat(sender, "Идём в центр")

                fixture.drainMessages(sender) shouldContainExactly listOf("вы › Идём в центр")
                fixture.drainMessages(close) shouldContainExactly listOf("рядом  Alpha › Идём в центр")
                fixture.drainMessages(normal) shouldContainExactly listOf("поблизости  Alpha › Идём в центр")
                fixture.drainMessages(far) shouldContainExactly listOf("далеко  Alpha › Идём в центр")
                fixture.drainMessages(outsider) shouldBe emptyList()

                fixture.reloadRuntime { raw -> raw.replace("maximum-distance: 36.0", "maximum-distance: 30.0") }
                fixture.drainAllMessages(fixture.players + outsider)
                fixture.chat(sender, "Слышно только рядом")
                fixture.drainMessages(far) shouldBe emptyList()
                fixture.drainMessages(outsider) shouldBe emptyList()

                val dead = fixture.players
                    .filter { fixture.service.participant(it.uniqueId)?.role != TttRole.TRAITOR }
                    .take(2)
                dead.forEach { player -> fixture.service.eliminate(player) }
                fixture.service.phase() shouldBe MatchPhase.ACTIVE
                dead.forEach { player -> fixture.move(player, 5.5) }
                fixture.drainAllMessages(fixture.players + outsider)

                fixture.chat(dead[0], "Вижу с той стороны")

                fixture.drainMessages(dead[0]) shouldContainExactly listOf("вы › Вижу с той стороны")
                fixture.drainMessages(dead[1]) shouldContainExactly listOf("рядом  ${dead[0].name} › Вижу с той стороны")
                fixture.players.filterNot(dead::contains).forEach { living ->
                    fixture.drainMessages(living) shouldBe emptyList()
                }
                fixture.drainMessages(outsider) shouldBe emptyList()
            }
        }
    }

    test("a host-local Bukkit TTT round keeps parity active, consumes the knife, and restores every player") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()

                val traitor = fixture.playerWithRole(TttRole.TRAITOR)
                val innocentTeam = fixture.players
                    .filterNot { it.uniqueId == traitor.uniqueId }
                    .sortedBy(Player::getName)
                innocentTeam.map { fixture.service.participant(it.uniqueId)?.role }.toSet() shouldBe
                    setOf(TttRole.INNOCENT, TttRole.DETECTIVE)

                innocentTeam.take(2).forEachIndexed { index, victim ->
                    val hit = fixture.meleeHit(traitor, victim, damage = 40.0)

                    hit.isCancelled shouldBe true
                    fixture.service.participant(victim.uniqueId)?.status shouldBe ParticipantStatus.ALIVE
                    fixture.paper.performTicks(1)
                    withClue(fixture.diagnostics()) {
                        fixture.service.participant(victim.uniqueId)?.status shouldBe ParticipantStatus.DEAD
                    }
                    victim.gameMode shouldBe GameMode.SPECTATOR
                    fixture.service.phase() shouldBe MatchPhase.ACTIVE
                    fixture.service.currentMatch()?.winner shouldBe null
                    fixture.service.currentMatch()?.alive()?.size shouldBe 3 - index
                }

                val finalInnocent = innocentTeam.last()
                fixture.service.currentMatch()?.alive()?.map { it.playerId }?.toSet() shouldBe
                    setOf(traitor.uniqueId, finalInnocent.uniqueId)
                fixture.service.phase() shouldBe MatchPhase.ACTIVE
                fixture.service.report() shouldBe null

                val matchId = requireNotNull(fixture.service.currentMatch()).matchId
                val knife = fixture.items.purchasedItem(
                    EventItemKind.TRAITOR_BLADE,
                    traitor,
                    matchId.toString(),
                )
                fixture.items.kind(knife) shouldBe EventItemKind.TRAITOR_BLADE
                fixture.items.belongsTo(knife, matchId.toString()) shouldBe true
                knife.type shouldBe Material.IRON_SWORD
                knife.enchantments shouldBe emptyMap()
                traitor.inventory.setItemInMainHand(knife)

                val finalHit = fixture.meleeHit(traitor, finalInnocent, damage = 1.0)

                finalHit.isCancelled shouldBe true
                traitor.inventory.itemInMainHand.isEmpty shouldBe true
                fixture.service.participant(finalInnocent.uniqueId)?.status shouldBe ParticipantStatus.DEAD
                finalInnocent.gameMode shouldBe GameMode.SPECTATOR
                fixture.service.phase() shouldBe MatchPhase.RESOLVING
                fixture.service.currentMatch()?.winner shouldBe TttTeam.TRAITORS
                fixture.service.currentMatch()?.endReason shouldBe MatchEndReason.ELIMINATION

                val report = requireNotNull(fixture.service.report())
                report.matchId shouldBe matchId
                report.winner shouldBe TttTeam.TRAITORS
                report.reason shouldBe MatchEndReason.ELIMINATION
                report.combat.map { it.weapon } shouldContainExactly listOf("melee", "melee", "traitor-blade")
                report.combat.map { it.lethal } shouldContainExactly listOf(true, true, true)
                report.participants.single { it.playerId == traitor.uniqueId }.kills shouldBe 3
                fixture.service.qaBodies().size shouldBe 3
                fixture.service.qaBodies().any { it.contains("victim=${finalInnocent.name}") } shouldBe true
                verify(exactly = 4) { fixture.network.recordStats(any(), any()) }
                verify(exactly = 1) {
                    fixture.network.announceEnded(matchId, TttTeam.TRAITORS, MatchEndReason.ELIMINATION)
                }

                fixture.paper.performTicks(59)
                fixture.service.phase() shouldBe MatchPhase.RESOLVING
                fixture.escrow.pendingCount(matchId) shouldBe 4

                fixture.paper.performTicks(1)
                fixture.service.currentMatch() shouldBe null
                fixture.arenaPool.active() shouldBe null
                fixture.escrow.pendingCount() shouldBe 0
                fixture.service.qaBodies() shouldBe emptyList()
                fixture.assertOriginalPlayerStateRestored()
                verify(exactly = 4) { fixture.network.returnRecoveredPlayer(any(), any()) }
            }
        }
    }

    test("a knife issued for another match cannot execute or consume against the current roster") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()
                val traitor = fixture.playerWithRole(TttRole.TRAITOR)
                val victim = fixture.players.first { it.uniqueId != traitor.uniqueId }
                val currentMatchId = requireNotNull(fixture.service.currentMatch()).matchId
                val staleKnife = fixture.items.purchasedItem(
                    EventItemKind.TRAITOR_BLADE,
                    traitor,
                    UUID.randomUUID().toString(),
                )
                traitor.inventory.setItemInMainHand(staleKnife)

                fixture.items.belongsTo(staleKnife, currentMatchId.toString()) shouldBe false
                val hit = fixture.meleeHit(traitor, victim, damage = 1.0)

                hit.isCancelled shouldBe false
                traitor.inventory.itemInMainHand shouldBe staleKnife
                fixture.service.participant(victim.uniqueId)?.status shouldBe ParticipantStatus.ALIVE
                fixture.service.phase() shouldBe MatchPhase.ACTIVE
                val qaStatus = fixture.qaStatusFields()
                qaStatus["match"] shouldBe currentMatchId.toString()
                qaStatus["phase"] shouldBe "active"
                qaStatus["participants"] shouldBe "4"
                qaStatus["alive"] shouldBe "4"
                qaStatus["combat"] shouldBe "1"
            }
        }
    }

    test("live reconfigure refreshes safe runtime visuals while the active round keeps its timing snapshot") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { fixture ->
                fixture.startActiveRound()
                val player = fixture.players.first()
                val matchId = requireNotNull(fixture.service.currentMatch()).matchId.toString()
                player.inventory.setItem(2, fixture.firearms.firearmItem(
                    FirearmId.FLINTLOCK,
                    player,
                    matchId,
                    loaded = 1,
                ))
                fixture.service.snapshot().secondsRemaining shouldBe 60L
                player.inventory.getItem(2)?.type shouldBe Material.IRON_HORSE_ARMOR

                fixture.reloadRuntime { raw ->
                    raw.replace("round-seconds: 60", "round-seconds: 120")
                        .replace("body-despawn-seconds: 60", "body-despawn-seconds: 120")
                        .replace(
                            "flintlock: {material: IRON_HORSE_ARMOR, custom-model-data: 0}",
                            "flintlock: {material: BLAZE_ROD, custom-model-data: 0}",
                        )
                }

                fixture.currentSettings().ttt.roundSeconds shouldBe 120
                fixture.service.snapshot().secondsRemaining shouldBe 60L
                val refreshed = requireNotNull(player.inventory.getItem(2))
                refreshed.type shouldBe Material.BLAZE_ROD
                fixture.firearms.state(refreshed) shouldBe FirearmState(FirearmId.FLINTLOCK, 1, matchId)
                verify(exactly = 1) { fixture.network.reconfigure() }
            }
        }
    }
})

internal class TttRoundFixture(
    private val disposable: Boolean = false,
    private val scopes: TttScopes? = null,
    private val scopePreviewItemId: (ItemStack) -> String? = { null },
    private val shots: FirearmShots? = null,
    spawnXs: List<Double> = listOf(0.5),
    private val escrowWork: EventWork? = null,
    private val stateCodec: PaperPlayerStateCodec = PaperPlayerStateCodec(),
    private val serviceWork: EventWork? = null,
) : AutoCloseable {
    var rejectRecovery = false
    var clientProtocolVersion = MIN_DIALOG_PROTOCOL
    val paper = MockBukkitTestRuntime.open()
    private val plugin = paper.createSimplePlugin("ArcEventsTttRoundTest")
    private val dataRoot = Files.createTempDirectory("arcevents-ttt-round-")
    private val world = paper.addSimpleWorld("ttt_arena")
    private val disastersWorld = paper.addSimpleWorld("arcevents_disasters_coast")
    private val fishingWorld = FishingTestWorld(paper.server).also(paper.server::addWorld)
    private var nowMs = 1_787_730_000_000L
    private var started = false
    private val debugLines = mutableListOf<String>()
    private val plain = PlainTextComponentSerializer.plainText()
    private val nextMessages = mutableMapOf<UUID, () -> Component?>()
    val packetVisuals = mutableListOf<PacketDisplay>()
    val packetDisplays = mockk<PaperPacketDisplays>(relaxed = true) {
        every { spawnText(any(), any()) } answers { trackDisplay(mockk<PacketTextDisplay>(relaxed = true), firstArg()) }
        every { spawnItem(any(), any()) } answers { trackDisplay(mockk<PacketItemDisplay>(relaxed = true), firstArg()) }
        every { spawnBlock(any(), any()) } answers { trackDisplay(mockk<PacketBlockDisplay>(relaxed = true), firstArg()) }
    }

    private var settings: ArcEventsConfig
    val locale: ArcEventsLocale
    val items: TttItems
    val firearms: TttFirearms
    val lootSpawner: TttLootSpawner = mockk(relaxed = true) {
        every { spawnAsync(any(), any(), any()) } returns CompletableFuture.completedFuture(Unit)
    }
    var escrow: PlayerStateEscrow
        private set
    val network: EventNetworkCoordinator = mockk(relaxed = true) {
        every { stats(any()) } returns PlayerEventStats()
    }
    val arenaPool: ArenaPool
    var service: ArcEventsService
        private set
    val players: List<Player>
    private val originals: Map<UUID, OriginalPlayerState>
    private var reservationBatch: ReservationBatch? = null

    init {
        PaperArcRuntime.installScheduling(plugin)
        writeFixtureFiles(dataRoot, spawnXs)
        for (x in -2..2) for (z in -2..2) {
            world.getBlockAt(x, 63, z).type = Material.STONE
        }
        if (spawnXs.size > 1) spawnXs.forEach { spawnX ->
            val x = spawnX.toInt()
            world.loadChunk(x shr 4, 0)
            world.getBlockAt(x, 63, 0).type = Material.STONE
        }
        ConfigManager.clear()
        if (disposable) {
            val configPath = dataRoot.resolve("config.yml")
            Files.writeString(configPath, Files.readString(configPath).replace(
                "node-mode: HOST",
                "node-mode: HOST\nplayer-state:\n  mode: DISPOSABLE",
            ))
        }
        settings = ArcEventsConfig.load(dataRoot)
        settings.arena.spawns.map { it.x } shouldBe spawnXs
        locale = ArcEventsLocale(dataRoot) { settings }
        items = TttItems(plugin, locale) { settings }
        escrow = openEscrow()
        arenaPool = ArenaPool(settings = { settings }, ready = { _, _ -> true })
        firearms = TttFirearms(plugin, locale) { settings }
        service = installService()
        players = listOf(
            createPlayer("Alpha", Material.DIAMOND, 10.0, 1),
            createPlayer("Bravo", Material.EMERALD, 20.0, 2),
            createPlayer("Charlie", Material.GOLD_INGOT, 30.0, 3),
            createPlayer("Delta", Material.LAPIS_LAZULI, 40.0, 4),
        )
        originals = players.associate { player ->
            player.uniqueId to OriginalPlayerState(
                location = player.location.clone(),
                gameMode = player.gameMode,
                mainHand = player.inventory.itemInMainHand.clone(),
            )
        }
    }

    private fun openEscrow() = PlayerStateEscrow(RecoveryBatchStore(dataRoot, mode = settings.playerStateMode),
        work = escrowWork, stateCodec = stateCodec)

    fun manualArchive(match: UUID, id: UUID) = dataRoot.resolve("data/manual-recovery/$match-$id.json")

    /** Discard the old process's match and callbacks, leaving its committed journal and native players in place. */
    fun restartAfterCrash() {
        org.bukkit.event.HandlerList.unregisterAll(plugin)
        paper.server.scheduler.cancelTasks(plugin)
        escrow.close()
        arenaPool.clear()
        escrow = openEscrow()
        service = installService()
        service.start()
    }

    private fun installService(): ArcEventsService {
        val lootScene = TttLootScene(plugin, firearms, packetDisplays) { settings }
        val service = ArcEventsService(
            plugin = plugin,
            settings = { settings },
            locale = locale,
            escrow = escrow,
            items = items,
            firearms = firearms,
            hud = mockk(relaxed = true),
            lootScene = lootScene,
            smokeGrenades = mockk(relaxed = true),
            network = network,
            debug = ArcEventsDebug({ true }, debugLines::add),
            redisConnected = { true },
            arenaPool = arenaPool,
            weaponPoints = mockk(relaxed = true),
            lootSpawner = lootSpawner,
            packetDisplays = packetDisplays,
            clock = { nowMs },
            clientProtocol = { clientProtocolVersion },
            scopes = scopes,
            scopePreviewItemId = scopePreviewItemId,
            shots = shots ?: FirearmShots(packetDisplays, { false }, { false }),
            work = serviceWork,
        )
        paper.server.pluginManager.registerEvents(
            ArcEventsListener(service, mockk(relaxed = true), items),
            plugin,
        )
        paper.server.pluginManager.registerEvents(object : org.bukkit.event.Listener {
            @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST)
            fun rejectTeleport(event: org.bukkit.event.player.PlayerTeleportEvent) {
                if (rejectRecovery) event.isCancelled = true
            }
        }, plugin)
        return service
    }

    fun prepareArcadeTerrain(mode: EventMode) {
        when (mode) {
            EventMode.DISASTERS -> for (x in -24..24) for (z in -24..24) {
                disastersWorld.getBlockAt(x, 63, z).type = Material.STONE
                disastersWorld.getBlockAt(x, 64, z).type = Material.MOSS_BLOCK
            }
            EventMode.FISHING -> for (stage in FishingArenaStage.entries) {
                for (x in stage.centerX - 4..stage.centerX + 4) for (z in -10..13) {
                    fishingWorld.getBlockAt(x, 64, z).type = Material.OAK_PLANKS
                }
            }
            else -> Unit
        }
    }

    fun startPreparingRound(mode: EventMode = EventMode.TTT): CompletableFuture<DebugMutationResult> {
        check(!started) { "The fixture owns one TTT round" }
        prepareArcadeTerrain(mode)
        started = true
        service.start()
        paper.performTicks(1)
        return service.debugStartLocalAsync(players, "test", mode)
    }

    fun startActiveRound(mode: EventMode = EventMode.TTT) {
        startPreparingRound(mode).join() shouldBe DebugMutationResult.APPLIED
        service.phase() shouldBe MatchPhase.PREPARING
        escrow.pendingCount(requireNotNull(service.currentMatch()).matchId) shouldBe
            if (disposable) 0 else players.size
        players.forEach { player ->
            player.gameMode shouldBe GameMode.ADVENTURE
            player.world shouldBe world
            player.location.x shouldBe 0.5
            player.location.y shouldBe 64.0
            player.location.z shouldBe 0.5
        }

        service.debugAdvance() shouldBe DebugMutationResult.APPLIED
        service.phase() shouldBe MatchPhase.COUNTDOWN
        service.currentMatch()?.participants?.values?.all { it.status == ParticipantStatus.ALIVE } shouldBe true
        service.debugAdvance() shouldBe DebugMutationResult.APPLIED
        service.phase() shouldBe MatchPhase.ACTIVE
    }

    fun startActiveArcade(mode: EventMode) {
        check(mode != EventMode.TTT)
        check(!started) { "The fixture owns one event round" }
        prepareArcadeTerrain(mode)
        if (mode == EventMode.FISHING) {
            reloadRuntime { raw -> raw.replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
            firearms.enabled shouldBe true
        }
        started = true
        service.start()
        paper.performTicks(1)
        service.debugStartLocal(if (mode == EventMode.FISHING) players.take(1) else players,
            when (mode) { EventMode.DISASTERS -> "disasters"; EventMode.FISHING -> "fishing"; else -> "test" }, mode) shouldBe DebugMutationResult.APPLIED
        advanceTime(16_000)
        service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
    }

    fun advanceTime(milliseconds: Long) {
        require(milliseconds >= 0)
        nowMs += milliseconds
        paper.performTicks(20)
    }

    fun startReservation(mode: EventMode = EventMode.TTT): ReservationBatch {
        if (mode == EventMode.FISHING) prepareArcadeTerrain(mode)
        if (!started) {
            started = true
            service.start()
            paper.performTicks(1)
        }
        check(service.matchState().first == null) { "The fixture must release its prior match before reserving again" }
        val matchId = UUID.randomUUID()
        val roster = if (mode == EventMode.FISHING) players.take(1) else players
        reservationBatch = ReservationBatch(matchId, roster.mapIndexed { index, player ->
            QueueEntry(
                playerId = player.uniqueId.toString(),
                playerName = player.name,
                originServer = if (index == 0) "spawn" else "survival",
                mode = mode.id,
                state = QueueState.ARRIVED,
                joinedAtMs = nowMs - 1_000,
                expiresAtMs = Long.MAX_VALUE,
                matchId = matchId.toString(),
                destinationServer = "parkour",
            )
        }, mode = mode)
        service.onReservation(requireNotNull(reservationBatch)) shouldBe true
        return requireNotNull(reservationBatch)
    }

    fun reservationMatchId(): UUID = requireNotNull(reservationBatch).matchId

    fun startPracticeReservation(mode: EventMode, origin: String = "parkour"): ReservationBatch {
        prepareArcadeTerrain(mode)
        if (!started) {
            started = true
            service.start()
            paper.performTicks(1)
        }
        val owner = players.first()
        owner.isOp = true
        val id = QueueEntry.newPracticeMatchId()
        val entry = QueueEntry(owner.uniqueId.toString(), owner.name, origin, mode.id, QueueState.ARRIVED,
            nowMs - 1000, Long.MAX_VALUE, id.toString(), "parkour")
        return ReservationBatch(id, listOf(entry), owner.uniqueId, preferredArenaId = if (mode in setOf(EventMode.GUN_GAME, EventMode.TTT)) "test" else null,
            mode = mode, practice = true).also {
            reservationBatch = it
            service.onReservation(it) shouldBe true
        }
    }

    fun arrive(player: Player): Boolean {
        val batch = requireNotNull(reservationBatch)
        return service.onArrival(batch.entries.single { it.playerId == player.uniqueId.toString() })
    }

    fun playerWithRole(role: TttRole): Player {
        val playerId = requireNotNull(service.currentMatch()).participants.values.single { it.role == role }.playerId
        return players.single { it.uniqueId == playerId }
    }

    @Suppress("DEPRECATION")
    fun meleeHit(attacker: Player, victim: Player, damage: Double): EntityDamageByEntityEvent {
        val source = DamageSource.builder(DamageType.PLAYER_ATTACK)
            .withCausingEntity(attacker)
            .withDirectEntity(attacker)
            .build()
        val event = EntityDamageByEntityEvent(attacker, victim, DamageCause.ENTITY_ATTACK, source, damage)
        return paper.callEvent(event)
    }

    fun diagnostics(): String = buildString {
        append("phase=").append(service.phase())
        append(" match=").append(service.currentMatch())
        append(" debug=").append(debugLines.joinToString(" | "))
    }

    fun qaStatusFields(): Map<String, String> = service.qaStatus()
        .split(' ')
        .drop(1)
        .associate { field ->
            val separator = field.indexOf('=')
            require(separator > 0) { "Malformed QA status field: $field" }
            field.substring(0, separator) to field.substring(separator + 1)
        }

    fun assertOriginalPlayerStateRestored(participants: Collection<Player> = players) {
        players.forEach { player ->
            val original = requireNotNull(originals[player.uniqueId])
            player.gameMode shouldBe original.gameMode
            player.inventory.itemInMainHand shouldBe original.mainHand
            player.location.world shouldBe original.location.world
            player.location.x shouldBe original.location.x
            player.location.y shouldBe original.location.y
            player.location.z shouldBe original.location.z
            paper.playerDataSaveCount(player) shouldBe if (player in participants) 2 else 0
        }
    }

    fun currentSettings(): ArcEventsConfig = settings

    fun arcadeWithRecovery(recover: (Player, (Result<PlayerRecovery?>) -> Unit) -> Unit): ArcadeSession {
        // This harness owns a separate session and its recovery callback. The service's
        // teleport guard belongs to its own session and must not intercept this fixture.
        org.bukkit.event.HandlerList.unregisterAll(plugin)
        lateinit var session: ArcadeSession
        session = ArcadeSession(
            plugin, { settings }, locale, items, firearms, arenaPool, network, escrow,
            teleport = { player, point ->
                check(player.teleport(Location(requireNotNull(paper.server.getWorld(point.world)), point.x, point.y, point.z)))
            },
            recover = recover,
            recovered = { player, recovery -> session.markRecovered(player, recovery) },
            clearWeaponState = {},
            packetDisplays = packetDisplays,
            clock = { nowMs },
            hud = mockk(relaxed = true),
        )
        return session
    }

    private fun <T : PacketDisplay> trackDisplay(display: T, initial: Location): T {
        var active = true
        var location = initial.clone()
        every { display.uniqueId } returns UUID.randomUUID()
        every { display.isValid } answers { active }
        every { display.location } answers { location.clone() }
        every { display.teleport(any()) } answers { location = firstArg<Location>().clone() }
        every { display.remove() } answers { active = false }
        packetVisuals += display
        return display
    }

    fun addOutsider(name: String): Player = paper.addPlayer(name).also { player ->
        nextMessages[player.uniqueId] = player::nextComponentMessage
        player.teleport(Location(world, 0.5, 64.0, 0.5))
    }

    fun move(player: Player, x: Double) {
        player.teleport(Location(world, x, 64.0, 0.5)) shouldBe true
    }

    fun chat(player: Player, rawMessage: String) {
        val message = Component.text(rawMessage)
        val event = AsyncChatEvent(
            true,
            player,
            paper.server.onlinePlayers.mapTo(mutableSetOf<Audience>()) { it },
            ChatRenderer.defaultRenderer(),
            message,
            message,
            SignedMessage.system(rawMessage, message),
        )
        paper.server.scheduler.executeAsyncEvent(event).get(5, TimeUnit.SECONDS)
        event.isCancelled shouldBe true
        paper.performTicks(2)
    }

    fun drainAllMessages(players: Iterable<Player>) {
        players.forEach(::drainMessages)
    }

    fun drainMessages(player: Player): List<String> {
        val nextMessage = requireNotNull(nextMessages[player.uniqueId])
        return buildList {
            while (true) {
                val message = nextMessage() ?: break
                add(plain.serialize(message))
            }
        }
    }

    fun reloadRuntime(transform: (String) -> String) {
        val configPath = dataRoot.resolve("config.yml")
        Files.writeString(configPath, transform(Files.readString(configPath)))
        settings = ArcEventsConfig.inspect(dataRoot)
        service.reconfigureRuntime()
    }

    private fun createPlayer(name: String, material: Material, x: Double, amount: Int): Player =
        paper.addPlayer(name).also { player ->
            nextMessages[player.uniqueId] = player::nextComponentMessage
            player.gameMode = GameMode.SURVIVAL
            player.teleport(Location(world, x, 70.0, -5.0, 90f, 0f))
            player.inventory.setItemInMainHand(ItemStack.of(material, amount))
        }

    override fun close() {
        var failure: Throwable? = null

        fun closeStep(block: () -> Unit) {
            try {
                block()
            } catch (thrown: Throwable) {
                val previous = failure
                if (previous == null) {
                    failure = thrown
                } else {
                    previous.addSuppressed(thrown)
                }
            }
        }

        if (started) closeStep(service::close)
        closeStep(Tasks::reset)
        closeStep(ConfigManager::clear)
        closeStep(paper::close)
        closeStep {
            check(dataRoot.toFile().deleteRecursively()) { "Failed to delete fixture directory $dataRoot" }
        }
        failure?.let { throw it }
    }
}

private data class OriginalPlayerState(
    val location: Location,
    val gameMode: GameMode,
    val mainHand: ItemStack,
)

private fun writeFixtureFiles(dataRoot: Path, spawnXs: List<Double>) {
    Files.writeString(dataRoot.resolve("config.yml"), tttFixtureConfig(spawnXs))
    listOf("lang/ru.yml", "lang/en.yml").forEach { resource ->
        val destination = dataRoot.resolve(resource)
        Files.createDirectories(destination.parent)
        requireNotNull(TttRoundLifecycleMockBukkitTest::class.java.getResourceAsStream("/$resource")).use { source ->
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

private fun tttFixtureConfig(spawnXs: List<Double>): String = """
    enabled: true
    server-id: parkour
    node-mode: HOST
    host-server: parkour
    locale:
      default: ru
      use-client-locale: false
    debug:
      enabled: true
      allowed-server-ids:
        - parkour
    network:
      enabled: true
      allowed-origins:
        - parkour
      return-to-origin: false
    gameplay:
      clear-inventory: true
    ttt:
      minimum-players: 4
      maximum-players: 4
      preparation-seconds: 3
      countdown-seconds: 3
      round-seconds: 60
      post-round-seconds: 3
      traitor-player-ratio: 4
      detective-minimum-players: 4
      traitor-credits: 2
      detective-credits: 1
      body-despawn-seconds: 60
    arcade:
      fishing:
        preparation-seconds: 0
        countdown-seconds: 0
        creature-health: 4.0
        boss-health: 4.0
        attack-interval-ticks: 1200
      gungame:
        minimum-players: 3
        maximum-players: 4
        preparation-seconds: 0
        countdown-seconds: 0
        round-seconds: 60
        respawn-seconds: 3
      disasters:
        arena:
          enabled: true
        minimum-players: 3
        maximum-players: 4
        preparation-seconds: 0
        countdown-seconds: 0
        round-seconds: 180
        intermission-seconds: 3
        disaster-seconds: 5
        disaster-rounds: 6
    ui:
      sounds: false
      particles: false
      bossbar: false
      scoreboard: false
      loot-displays: false
      dialogs-enabled: true
    weapons:
      enabled: false
      dna-seconds: 90
      visuals:
        flintlock: {material: IRON_HORSE_ARMOR, custom-model-data: 0}
    arenas:
      test:
        enabled: true
        world: ttt_arena
        template: ''
        lobby: '0.5,64.0,0.5'
        spectator: '5.5,66.0,5.5'
        minimum: '-20.0,50.0,-20.0'
        maximum: '60.0,100.0,60.0'
        spawns:
${spawnXs.joinToString("\n") { "          - '$it,64.0,0.5'" }}
        loot-spawns: []
        weapon-count: 0
""".trimIndent() + "\n"
