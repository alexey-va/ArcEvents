package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.papermc.paper.datacomponent.DataComponentTypes
import org.bukkit.Material
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.LeatherArmorMeta
import org.bukkit.inventory.meta.trim.TrimMaterial
import org.mockbukkit.mockbukkit.entity.ZombieMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.domain.ZombieKind
import java.util.UUID

class BuilderZombieAppearanceTest : StringSpec({
    "bunker roles differ even without colour and their costumes give no stats or drops" {
        MockBukkitTestRuntime.open().use { paper ->
            val slots = listOf(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET,
                EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)
            val outfits = ZombieKind.entries.associateWith { kind ->
                val mob = ZombieMock(paper.server, UUID.randomUUID())
                BuilderZombieAppearance.apply(mob, kind)
                val gear = requireNotNull(mob.equipment)
                slots.associateWith { gear.getItem(it) }.filterValues { !it.isEmpty }.onEach { (slot, item) ->
                    gear.getDropChance(slot) shouldBe 0f
                    item.hasData(DataComponentTypes.ATTRIBUTE_MODIFIERS) shouldBe false
                    if (slot != EquipmentSlot.HAND) (item.itemMeta as ArmorMeta).hasTrim() shouldBe true
                }
            }
            outfits.values.map { outfit -> outfit.mapValues { it.value.type } }.distinct().size shouldBe ZombieKind.entries.size
            fun piece(kind: ZombieKind, slot: EquipmentSlot) = outfits.getValue(kind).getValue(slot)
            piece(ZombieKind.WALKER, EquipmentSlot.CHEST).type shouldBe Material.CHAINMAIL_CHESTPLATE
            outfits.getValue(ZombieKind.RUNNER).keys shouldBe setOf(EquipmentSlot.HEAD, EquipmentSlot.FEET)
            piece(ZombieKind.STRONG, EquipmentSlot.HAND).type shouldBe Material.IRON_AXE
            piece(ZombieKind.ARMORED, EquipmentSlot.HEAD).type shouldBe Material.IRON_HELMET
            piece(ZombieKind.BLOATER, EquipmentSlot.HAND).type shouldBe Material.TNT
            piece(ZombieKind.BRUTE, EquipmentSlot.HAND).type shouldBe Material.MACE
            (piece(ZombieKind.BOSS, EquipmentSlot.HEAD).itemMeta as ArmorMeta).trim?.material shouldBe TrimMaterial.GOLD
            fun jacket(kind: ZombieKind) = (piece(kind, EquipmentSlot.CHEST).itemMeta as LeatherArmorMeta).color.asRGB()
            jacket(ZombieKind.STRONG) shouldBe 0xFF3030
            jacket(ZombieKind.BLOATER) shouldBe 0xA7FF15
        }
    }
})
