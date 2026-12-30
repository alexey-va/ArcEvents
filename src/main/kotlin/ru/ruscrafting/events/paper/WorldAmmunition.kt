package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType

internal const val LEGACY_CARTRIDGE = "arc:firearm_ammo"

internal enum class AmmoBox(val key: String, val itemId: String, val modelId: Int, val capacity: Int) {
    LIGHT("light", "arc:firearm_ammo_box", 24802, 24),
    HEAVY("heavy", "arc:firearm_ammo_box_heavy", 24813, 12),
    LAUNCHER("launcher", "arc:firearm_ammo_box_launcher", 24814, 6);

    companion object {
        fun byId(id: String?) = entries.firstOrNull { it.itemId == id }
    }
}

/** Counts and spends the same reserve. A null box is the isolated expedition inventory. */
internal class WorldAmmunition(
    private val firearms: TttFirearms,
    private val itemIdentity: (ItemStack) -> String?,
    private val eventKey: NamespacedKey,
) {
    private val nugget = ItemStack.of(Material.IRON_NUGGET)

    private fun rounds(item: ItemStack?, box: AmmoBox?): Int {
        if (item == null || item.isEmpty) return 0
        if (box == null && item.isSimilar(nugget)) return 1
        if (item.type != Material.PAPER) return 0
        val pdc = item.persistentDataContainer
        if (pdc.has(eventKey)) return 0
        if (pdc.has(firearms.boxKey)) {
            if (box == null || !pdc.has(firearms.boxKey, PersistentDataType.STRING) ||
                pdc.get(firearms.boxKey, PersistentDataType.STRING) != box.itemId) return 0
            return firearms.boxRounds(item) ?: 0
        }
        // Old cartridges have no calibre. They keep exactly one light round each.
        if (firearms.isWorldAmmunition(item)) return if (box == null || box == AmmoBox.LIGHT) 1 else 0
        if (box == null) return 0
        return when (itemIdentity(item)) {
            box.itemId -> box.capacity
            LEGACY_CARTRIDGE -> if (box == AmmoBox.LIGHT) 1 else 0
            else -> 0
        }
    }

    fun reserve(slots: Array<ItemStack?>, box: AmmoBox?) = slots.sumOf { item ->
        if (item == null) 0 else item.amount * rounds(item, box)
    }

    /** Plan on the detached storage array. Null means the remainder needs an extra slot. */
    fun spend(player: Player, slots: Array<ItemStack?>, box: AmmoBox?, requested: Int): Int? {
        val sources = slots.indices.mapNotNull { slot ->
            val count = rounds(slots[slot], box)
            if (count > 0) slot to count else null
        }.sortedWith(compareBy({ it.second }, { slots[it.first]!!.amount }))

        var left = requested
        for ((slot, count) in sources) {
            if (left == 0) break
            val stack = slots[slot]!!
            val take = minOf(left, stack.amount * count)
            val intact = stack.amount - (take + count - 1) / count
            slots[slot] = if (intact == 0) null else stack.asQuantity(intact)
            if (take % count != 0) {
                val free = if (intact == 0) slot else slots.indexOfFirst { it == null || it.isEmpty }
                if (free < 0) return null
                slots[free] = firearms.ammoBox(player, requireNotNull(box), count - take % count)
            }
            left -= take
        }
        return requested - left
    }
}
