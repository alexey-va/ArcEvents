package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesSurvivor
import java.util.UUID

/** Match-only supplies. The director owns the balance, the protected hotbar owns crafted equipment. */
internal class BuilderZombiesInventory(
    private val items: TttItems,
    private val locale: ArcEventsLocale,
    private val match: String,
    private val director: ZombiesDirector,
    private val field: ZombiesField,
) {
    // Slot 0 holds the weapon. Keep 1 free for an empty hand and 9–12 for magazine refills.
    private val hotbar = ZombiesDirector.BUILDER_GEAR
    // At most 1,067 copper and 1,110 powder for one shooter on three-player Hardcore.
    // Use the last three free hotbar slots only after ten stacks of a material.
    private val copperSlots = intArrayOf(13, 16, 17, 18, 19, 20, 21, 22, 23, 24, 6)
    private val powderSlots = intArrayOf(14, 25, 26, 27, 28, 29, 30, 31, 32, 33, 7, 8)
    private val ironSlots = intArrayOf(15, 34, 35)
    private val shown = mutableMapOf<UUID, ZombiesSurvivor>()
    private val usedAt = mutableMapOf<UUID, Long>()

    fun refresh(player: Player) {
        val state = director.players.getValue(player.uniqueId)
        val before = shown[player.uniqueId]
        // The label retains the exact balance for console grants beyond a full inventory.
        fun stacks(key: String, material: Material, slots: IntArray, old: Int?, total: Int) {
            if ((old ?: 0) == total) return
            val template = if (total == 0) null else items.zombiesItem(player, match, material, 1,
                "zombies.pack.$key", "zombies.pack.material", total)
            for ((index, slot) in slots.withIndex()) {
                val count = (total - index * 99).coerceIn(0, 99)
                if (count == 0 && (old ?: 0) <= index * 99) break
                player.inventory.setItem(slot, if (count == 0) null else requireNotNull(template).asQuantity(count))
            }
        }
        stacks("copper", Material.COPPER_INGOT, copperSlots, before?.copper, state.copper)
        stacks("powder", Material.GUNPOWDER, powderSlots, before?.powder, state.powder)
        stacks("iron", Material.IRON_INGOT, ironSlots, before?.iron, state.iron)
        shown[player.uniqueId] = state
    }

    private fun matches(item: ItemStack?, gear: ZombiesGear) = item != null && item.type == gear.benchMaterial &&
        items.kind(item) == EventItemKind.ZOMBIES_GEAR && items.belongsTo(item, match)

    fun craft(player: Player, gear: ZombiesGear): Boolean {
        val id = player.uniqueId
        if (!director.canBuyGear(id, gear)) return false
        val slot = hotbar.indexOf(gear).takeIf { it >= 0 }?.plus(2) ?: return false
        val inventory = player.inventory
        val held = inventory.getItem(slot)?.takeUnless(ItemStack::isEmpty)
        val placing = gear == ZombiesGear.WALL || gear == ZombiesGear.WIRE || gear == ZombiesGear.TURRET
        val otherBarrier = when (gear) {
            ZombiesGear.WIRE -> inventory.getItem(3)
            ZombiesGear.WALL -> inventory.getItem(2)
            else -> null
        }
        if (placing && (field.isPlaced(id, gear) || held != null || otherBarrier?.isEmpty == false)) {
            player.sendEventActionBar(locale.render(if (gear == ZombiesGear.TURRET) "zombies.pack.has-turret" else "zombies.pack.has-barrier", player))
            return false
        }
        if (held != null && (!matches(held, gear) || held.amount >= held.maxStackSize)) {
            player.sendEventActionBar(locale.render("zombies.pack.full", player))
            return false
        }
        val hint = if (gear == ZombiesGear.FRAG) "throw" else "place"
        val crafted = items.zombiesItem(player, match, gear.benchMaterial, (held?.amount ?: 0) + 1,
            "zombies.bench.name.${gear.name.lowercase()}", "zombies.pack.$hint")
        // The inventory is locked and all mutations run synchronously. A failed slot write costs nothing.
        inventory.setItem(slot, crafted)
        if (!director.buyGear(id, gear)) {
            inventory.setItem(slot, held)
            return false
        }
        refresh(player)
        return true
    }

    fun heldGear(player: Player): ZombiesGear? {
        val inventory = player.inventory
        val slot = inventory.heldItemSlot
        return hotbar.getOrNull(slot - 2)?.takeIf { matches(inventory.getItem(slot), it) }
    }

    fun use(player: Player, now: Long): Boolean {
        val inventory = player.inventory
        val slot = inventory.heldItemSlot
        val gear = hotbar.getOrNull(slot - 2) ?: return false
        val held = inventory.getItem(slot)?.takeIf { matches(it, gear) } ?: return false
        val id = player.uniqueId
        if (usedAt[id]?.let { now - it < 200 } == true) return true
        usedAt[id] = now
        val applied = field.perform(player, gear, now) {
            if (inventory.heldItemSlot != slot || inventory.getItem(slot) != held) false else {
                inventory.setItem(slot, if (held.amount == 1) null else held.asQuantity(held.amount - 1))
                true
            }
        }
        if (!applied) {
            val reason = if (gear == ZombiesGear.FRAG) "busy" else "floor"
            player.sendEventActionBar(locale.render("zombies.pack.$reason", player))
        }
        return true
    }
}
