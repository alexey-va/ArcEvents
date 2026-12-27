package ru.ruscrafting.events.paper

import io.papermc.paper.datacomponent.DataComponentTypes
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.entity.Zombie
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.LeatherArmorMeta
import org.bukkit.inventory.meta.trim.ArmorTrim
import org.bukkit.inventory.meta.trim.TrimMaterial
import org.bukkit.inventory.meta.trim.TrimPattern
import ru.ruscrafting.events.domain.ZombieKind

/** Once, before a fresh bunker actor is shown. The director owns all combat stats. */
internal object BuilderZombieAppearance {
    fun apply(mob: Zombie, kind: ZombieKind) {
        val gear = mob.equipment

        fun equip(slot: EquipmentSlot, material: Material, trim: ArmorTrim? = null, dye: Int? = null) {
            val item = ItemStack.of(material)
            if (trim != null) item.editMeta(ArmorMeta::class.java) { meta ->
                meta.trim = trim
                if (dye != null) (meta as LeatherArmorMeta).setColor(Color.fromRGB(dye))
            }
            item.unsetData(DataComponentTypes.ATTRIBUTE_MODIFIERS)
            gear.setItem(slot, item, true)
            gear.setDropChance(slot, 0f)
        }

        when (kind) {
            ZombieKind.WALKER -> {
                equip(EquipmentSlot.CHEST, Material.CHAINMAIL_CHESTPLATE, ArmorTrim(TrimMaterial.COPPER, TrimPattern.RIB))
            }
            ZombieKind.RUNNER -> {
                val stripe = ArmorTrim(TrimMaterial.QUARTZ, TrimPattern.BOLT)
                equip(EquipmentSlot.HEAD, Material.LEATHER_HELMET, stripe, 0xFF790B)
                equip(EquipmentSlot.FEET, Material.LEATHER_BOOTS, stripe, 0xFF790B)
            }
            ZombieKind.STRONG -> {
                val chevron = ArmorTrim(TrimMaterial.QUARTZ, TrimPattern.VEX)
                equip(EquipmentSlot.HEAD, Material.CHAINMAIL_HELMET, ArmorTrim(TrimMaterial.REDSTONE, TrimPattern.COAST))
                equip(EquipmentSlot.CHEST, Material.LEATHER_CHESTPLATE, chevron, 0xFF3030)
                equip(EquipmentSlot.LEGS, Material.LEATHER_LEGGINGS, chevron, 0x462B28)
                equip(EquipmentSlot.HAND, Material.IRON_AXE)
            }
            ZombieKind.ARMORED -> {
                val sentry = ArmorTrim(TrimMaterial.NETHERITE, TrimPattern.SENTRY)
                equip(EquipmentSlot.HEAD, Material.IRON_HELMET, sentry)
                equip(EquipmentSlot.CHEST, Material.IRON_CHESTPLATE, sentry)
                equip(EquipmentSlot.LEGS, Material.IRON_LEGGINGS, sentry)
                equip(EquipmentSlot.FEET, Material.IRON_BOOTS, sentry)
            }
            ZombieKind.BLOATER -> {
                val hazard = ArmorTrim(TrimMaterial.NETHERITE, TrimPattern.EYE)
                equip(EquipmentSlot.HEAD, Material.LEATHER_HELMET, hazard, 0xDBFF17)
                equip(EquipmentSlot.CHEST, Material.LEATHER_CHESTPLATE, hazard, 0xA7FF15)
                equip(EquipmentSlot.LEGS, Material.LEATHER_LEGGINGS, hazard, 0x8DCF12)
                equip(EquipmentSlot.HAND, Material.TNT)
            }
            ZombieKind.BRUTE -> {
                val bones = ArmorTrim(TrimMaterial.QUARTZ, TrimPattern.RIB)
                equip(EquipmentSlot.CHEST, Material.NETHERITE_CHESTPLATE, bones)
                equip(EquipmentSlot.FEET, Material.NETHERITE_BOOTS, bones)
                equip(EquipmentSlot.HAND, Material.MACE)
            }
            ZombieKind.BOSS -> {
                val braid = ArmorTrim(TrimMaterial.GOLD, TrimPattern.SPIRE)
                equip(EquipmentSlot.HEAD, Material.NETHERITE_HELMET, ArmorTrim(TrimMaterial.GOLD, TrimPattern.SILENCE))
                equip(EquipmentSlot.CHEST, Material.NETHERITE_CHESTPLATE, braid)
                equip(EquipmentSlot.LEGS, Material.LEATHER_LEGGINGS, braid, 0x991525)
                equip(EquipmentSlot.FEET, Material.NETHERITE_BOOTS, braid)
            }
        }
    }
}
