package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.inventory.meta.LeatherArmorMeta
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.domain.*

class BreachRoundMockBukkitTest : FunSpec({
    test("teams select kits, interrupt a hold and disable the beacon after the attackers are out") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.prepareBreach()
                val (first, defender, partner, other) = f.players
                val service = f.service
                fun match() = requireNotNull(service.arcadeSnapshot())
                fun state() = requireNotNull(match().breach)
                fun color(player: Player) = (player.inventory.chestplate!!.itemMeta as LeatherArmorMeta).color
                fun loadout(player: Player, slot: Int) = f.firearms.state(player.inventory.getItem(slot))?.id

                f.startPreparingRound(EventMode.BREACH).join() shouldBe DebugMutationResult.APPLIED
                service.phase() shouldBe MatchPhase.COUNTDOWN
                f.escrow.pendingCount() shouldBe 4
                f.players.map { it.location }.distinct().size shouldBe 4
                color(first) shouldBe color(partner)
                (color(first) != color(defender)) shouldBe true
                service.choosingKit(first.uniqueId) shouldBe true
                (0..2).map { loadout(first, it) } shouldBe BreachRound.KITS
                first.inventory.heldItemSlot = 2
                service.useFirearm(first) shouldBe false
                val original = first.location.clone()
                f.advanceTime(5_000)
                state().stage shouldBe BreachStage.LIVE
                loadout(first, 0) shouldBe FirearmId.M1_GARAND
                loadout(first, 1) shouldBe FirearmId.FIVE_SEVEN
                loadout(first, 2) shouldBe null
                service.shouldCancelDamage(partner.uniqueId, first.uniqueId, false, null) shouldBe true
                // An ordinary untagged melee hit must be blocked even between opponents.
                service.shouldCancelDamage(defender.uniqueId, first.uniqueId, false, null) shouldBe true
                val liveTime = requireNotNull(match().deadlineMs) - 1
                match().canBreachDamage(first.uniqueId, partner.uniqueId, liveTime) shouldBe false
                match().canBreachDamage(first.uniqueId, defender.uniqueId, liveTime) shouldBe true
                f.drainAllMessages(f.players)
                f.chat(first, "amber-only")
                f.drainMessages(partner).any { "amber-only" in it } shouldBe true
                f.drainMessages(defender).any { "amber-only" in it } shouldBe false

                val point = BreachArena.center(first.world, BreachSite.A)
                first.teleport(point) shouldBe true
                first.isSneaking = true
                f.paper.performTicks(1)
                f.advanceTime(2_900)
                state().holds.containsKey(first.uniqueId) shouldBe true
                PlayerToggleSneakEvent(first, false).callEvent()
                PlayerToggleSneakEvent(first, true).callEvent()
                state().holds.isEmpty() shouldBe true
                f.paper.performTicks(1)
                f.advanceTime(100)
                state().stage shouldBe BreachStage.LIVE
                val edge = point.clone().add(2.99, 0.0, 0.0)
                val outside = point.clone().add(3.05, 0.0, 0.0)
                PlayerMoveEvent(first, point, edge).callEvent()
                state().holds.containsKey(first.uniqueId) shouldBe true
                PlayerMoveEvent(first, edge, outside).callEvent()
                PlayerMoveEvent(first, outside, edge).callEvent()
                state().holds.isEmpty() shouldBe true
                f.paper.performTicks(1)
                f.advanceTime(2_900)
                state().stage shouldBe BreachStage.LIVE
                f.advanceTime(100)
                state().site shouldBe BreachSite.A
                service.eliminate(first, defender.uniqueId)
                service.eliminate(partner, other.uniqueId)
                first.gameMode shouldBe GameMode.SPECTATOR
                f.advanceTime(3_200)
                first.gameMode shouldBe GameMode.SPECTATOR
                state().stage shouldBe BreachStage.ARMED
                defender.teleport(point) shouldBe true
                defender.isSneaking = true
                f.paper.performTicks(1)
                f.advanceTime(4_000)
                state().round shouldBe 2
                state().score(BreachTeam.AZURE) shouldBe 1
                state().side(first.uniqueId) shouldBe BreachSide.DEFENSE
                first.gameMode shouldBe GameMode.ADVENTURE
                (first.location.x != original.x) shouldBe true
                first.inventory.heldItemSlot shouldBe 2
                service.useFirearm(first) shouldBe false
                service.shouldCancelDamage(first.uniqueId, defender.uniqueId, false, null) shouldBe true
                repeat(2) {
                    f.advanceTime(5_000)
                    state().stage shouldBe BreachStage.LIVE
                    service.eliminate(first, defender.uniqueId)
                    service.eliminate(partner, other.uniqueId)
                    f.paper.performTicks(1)
                }
                match().phase shouldBe MatchPhase.RESOLVING
                match().winners shouldBe setOf(defender.uniqueId, other.uniqueId)
                state().score(BreachTeam.AZURE) shouldBe 3
                f.advanceTime(9_000)
                service.arcadeSnapshot() shouldBe null
                f.escrow.pendingCount() shouldBe 0
                f.assertOriginalPlayerStateRestored()
            }
        }
    }

    test("a failed opening frame cancels the game and restores every player") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.prepareBreach()
                every { f.packetDisplays.spawnText(any(), any()) } throws IllegalStateException("marker unavailable")
                f.startPreparingRound(EventMode.BREACH).join() shouldBe DebugMutationResult.INTERNAL_ERROR
                f.advanceTime(6_000)
                f.service.arcadeSnapshot() shouldBe null
                f.arenaPool.active() shouldBe null
                f.escrow.pendingCount() shouldBe 0
                f.assertOriginalPlayerStateRestored()
            }
        }
    }

    test("leaving an empty team during warmup cancels the series and removes the kit and displays") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.prepareBreach()
                f.startPreparingRound(EventMode.BREACH).join() shouldBe DebugMutationResult.APPLIED
                f.service.handleQuit(f.players[0])
                f.service.handleQuit(f.players[2])
                f.advanceTime(6_000)
                f.service.arcadeSnapshot() shouldBe null
                f.escrow.pendingCount() shouldBe 0
                f.assertOriginalPlayerStateRestored()
            }
        }
    }
})

private fun TttRoundFixture.prepareBreach() {
    reloadRuntime { it.replace("  test:\n", "  deadwood:\n")
        .replace("template: ''", "template: deadwood-v1")
        .replace("60.0,100.0,60.0", "88.0,102.0,87.0")
        .replace("weapons:\n  enabled: false", "weapons:\n  enabled: true") }
    val world = players.first().world
    for (attacking in listOf(true, false)) for (i in 0..4) {
        BreachArena.spawn(world, attacking, i).block.getRelative(0, -1, 0).type = Material.STONE
    }
    for (site in BreachSite.entries) {
        BreachArena.center(world, site).block.getRelative(0, -1, 0).type = Material.STONE
    }
}
