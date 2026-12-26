package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.ruscrafting.events.network.QueueEntry

class PrivatePracticeRecoveryTest : FunSpec({
    for (origin in listOf("parkour", "survival")) {
        test("a new login restores the legacy $origin practice inventory exactly once without redirecting the player") {
            TttRoundFixture(disposable = true).use { fixture ->
                val owner = fixture.players.first() as PlayerMock
                val home = owner.location.clone()
                val inventory = owner.inventory
                val emeralds = ItemStack.of(Material.EMERALD, 27)
                val boots = ItemStack.of(Material.DIAMOND_BOOTS)
                val bread = ItemStack.of(Material.BREAD, 9)
                inventory.setItem(12, emeralds.clone())
                inventory.setBoots(boots.clone())
                inventory.setItemInOffHand(bread.clone())
                inventory.heldItemSlot = 5
                val original = inventory.contents.map { it?.clone() }

                // Simulate an interrupted practice created before Parkour stopped taking snapshots.
                val matchId = QueueEntry.newPracticeMatchId()
                fixture.escrow.commitThenMutate(matchId, listOf(owner), mapOf(owner.uniqueId to origin), 1_000L) {
                    inventory.clear()
                }
                fixture.escrow.pendingPlayers(matchId) shouldBe setOf(owner.uniqueId)
                inventory.getItem(12) shouldBe null
                inventory.setItem(17, ItemStack.of(Material.PAPER)) // Temporary event item.

                if (origin == "survival") owner.disconnect() shouldBe true
                clearMocks(fixture.network, answers = false)
                fixture.restartAfterCrash()
                fixture.service.matchIdentity() shouldBe null
                fixture.escrow.pendingPlayers(matchId) shouldBe setOf(owner.uniqueId)
                if (origin == "survival") owner.reconnect() shouldBe true
                fixture.paper.performTicks(2)

                inventory.getItem(12) shouldBe emeralds
                inventory.boots shouldBe boots
                inventory.itemInOffHand shouldBe bread
                inventory.heldItemSlot shouldBe 5
                inventory.getItem(17) shouldBe null
                owner.location shouldBe home
                fixture.escrow.pendingPlayers() shouldBe emptySet()
                inventory.contents.toList() shouldBe original
                fixture.service.isParticipant(owner.uniqueId) shouldBe false
                // The old local journal cannot redirect this new connection or consume a new reservation.
                verify(exactly = 1) { fixture.network.handleJoin(owner) }
                verify(exactly = 0) { fixture.network.returnRecoveredPlayer(owner, any()) }

                inventory.setItem(12, ItemStack.of(Material.COPPER_INGOT))
                fixture.service.handleJoin(owner)
                fixture.paper.performTicks(2)
                inventory.getItem(12)?.type shouldBe Material.COPPER_INGOT
                fixture.escrow.pendingPlayers() shouldBe emptySet()
                verify(exactly = 2) { fixture.network.handleJoin(owner) }
                verify(exactly = 0) { fixture.network.returnRecoveredPlayer(owner, any()) }
            }
        }
    }
})
