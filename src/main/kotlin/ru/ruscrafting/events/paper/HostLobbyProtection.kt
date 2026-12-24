package ru.ruscrafting.events.paper

import io.papermc.paper.event.player.PlayerOpenSignEvent
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.player.PlayerInteractEvent

/** Visitors can arrive before an event owns their inventory, or stay in the lobby after a failed transfer. */
internal class HostLobbyProtection(private val world: String) : Listener {
    private fun protect(player: Player, target: String) = target == world && !player.isOp &&
        !player.hasPermission("worldguard.region.bypass.$world")

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        if (protect(event.player, event.block.world.name)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) {
        if (protect(event.player, event.block.world.name)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onOpen(event: PlayerOpenSignEvent) {
        if (protect(event.player, event.sign.world.name)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onWrite(event: SignChangeEvent) {
        if (protect(event.player, event.block.world.name)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDecorate(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        val block = event.clickedBlock ?: return
        if (!block.type.name.endsWith("_SIGN") || !protect(event.player, block.world.name)) return
        val item = event.material
        if (item == Material.HONEYCOMB || item == Material.GLOW_INK_SAC || item == Material.INK_SAC ||
            item.name.endsWith("_DYE")) event.isCancelled = true
    }
}
