package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.papermc.paper.event.player.PlayerOpenSignEvent
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.Sign
import org.bukkit.block.sign.Side
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class HostLobbyProtectionTest : StringSpec({
    "an unassigned visitor can click a course but cannot edit either sign face or rebuild the lobby" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.createSimplePlugin("LobbyGuard")
                paper.server.pluginManager.registerEvents(HostLobbyProtection("parkour1"), plugin)
                val player = paper.addPlayer("Visitor")
                val lobby = paper.addSimpleWorld("parkour1")
                val other = paper.addSimpleWorld("builder_flat")
                val item = ItemStack(Material.OAK_SIGN)
                fun checkWorld(world: org.bukkit.World, denied: Boolean) {
                    val block = world.getBlockAt(-2228, 73, 1057)
                    block.type = Material.OAK_SIGN
                    val sign = block.state as Sign
                    for (side in Side.entries) {
                        val open = PlayerOpenSignEvent(player, sign, side, PlayerOpenSignEvent.Cause.INTERACT)
                        val write = SignChangeEvent(block, player, List(4) { Component.text("edited") }, side)
                        paper.callEvent(open)
                        paper.callEvent(write)
                        open.isCancelled shouldBe denied
                        write.isCancelled shouldBe denied
                    }
                    val smash = BlockBreakEvent(block, player)
                    val place = BlockPlaceEvent(block, sign, block, item, player, true, EquipmentSlot.HAND)
                    paper.callEvent(smash)
                    paper.callEvent(place)
                    smash.isCancelled shouldBe denied
                    place.isCancelled shouldBe denied
                    fun click(held: ItemStack?) = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, held, block, BlockFace.WEST).also { paper.callEvent(it) }
                    (click(null).useInteractedBlock() != org.bukkit.event.Event.Result.DENY) shouldBe true
                    (click(ItemStack(Material.HONEYCOMB)).useInteractedBlock() == org.bukkit.event.Event.Result.DENY) shouldBe denied
                }
                player.isOp = false
                for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) {
                    player.gameMode = mode
                    checkWorld(lobby, true)
                }
                checkWorld(other, false)
                player.addAttachment(plugin, "worldguard.region.bypass.parkour1", true)
                checkWorld(lobby, false)
            }
        }
    }
})
