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
    // Slots 0–1 hold the weapon and knife, 9–12 are reserved for magazine refills.
    private val hotbar = listOf(ZombiesGear.WIRE, ZombiesGear.WALL, ZombiesGear.TURRET, ZombiesGear.FRAG,
        ZombiesGear.SMOKE, ZombiesGear.HE, ZombiesGear.AP)
    private val shown = mutableMapOf<UUID, ZombiesSurvivor>()
    private val usedAt = mutableMapOf<UUID, Long>()

    fun refresh(player: Player) {
        val state = director.players.getValue(player.uniqueId)
        val before = shown[player.uniqueId]
        // A three-person hardcore run can yield 970 powder to one shooter. The label also
        // retains the exact balance for repeated console grants beyond a full inventory.
        fun stacks(key: String, material: Material, first: Int, extra: IntRange, old: Int?, total: Int) {
            if ((old ?: 0) == total) return
            val template = if (total == 0) null else items.zombiesItem(player, match, material, 1,
                "zombies.pack.$key", "zombies.pack.material", total)
            for (index in 0..extra.count()) {
                val count = (total - index * 99).coerceIn(0, 99)
                if (count == 0 && (old ?: 0) <= index * 99) break
                val slot = if (index == 0) first else extra.first + index - 1
                player.inventory.setItem(slot, if (count == 0) null else requireNotNull(template).asQuantity(count))
            }
        }
        stacks("copper", Material.COPPER_INGOT, 13, 16..24, before?.copper, state.copper)
        stacks("powder", Material.GUNPOWDER, 14, 25..33, before?.powder, state.powder)
        stacks("iron", Material.IRON_INGOT, 15, 34..35, before?.iron, state.iron)
        shown[player.uniqueId] = state
    }

    private fun matches(item: ItemStack?, gear: ZombiesGear) = item != null && item.type == gear.benchMaterial &&
        items.kind(item) == EventItemKind.ZOMBIES_GEAR && items.belongsTo(item, match)

    fun craft(player: Player, gear: ZombiesGear): Boolean {
        val id = player.uniqueId
        if (!director.canBuyGear(id, gear)) return false
        if (gear == ZombiesGear.BENCH) return director.buyGear(id, gear)
        val slot = hotbar.indexOf(gear) + 2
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
        val hint = when (gear) {
            ZombiesGear.HE, ZombiesGear.AP -> "fire"
            ZombiesGear.FRAG, ZombiesGear.SMOKE -> "throw"
            else -> "place"
        }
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
            val reason = when (gear) {
                ZombiesGear.HE, ZombiesGear.AP -> "near-turret"
                ZombiesGear.FRAG, ZombiesGear.SMOKE -> "busy"
                else -> "floor"
            }
            player.sendEventActionBar(locale.render("zombies.pack.$reason", player))
        }
        return true
    }
}
