package ru.ruscrafting.events.paper

import io.papermc.paper.datacomponent.DataComponentTypes
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.papermc.paper.event.player.PlayerArmSwingEvent
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import net.kyori.adventure.text.Component
import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.World
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockFace
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.RecipeChoice
import org.bukkit.inventory.meta.Damageable
import org.bukkit.persistence.PersistentDataType
import ru.arc.config.ConfigManager
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSpec
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import java.nio.file.Files
import java.util.UUID

class WorldFirearmsTest : FunSpec({
    test("right clicks leave catalog ammo box stacks intact in either hand") {
        WorldFirearmFixture().use { f ->
            val inventory = f.player.inventory
            for (catalogBox in AMMO_BOXES.values) {
                val box = f.supply(catalogBox.identity, 2)
                inventory.setItemInMainHand(box.clone())
                inventory.setItemInOffHand(box.clone())
                for (hand in listOf(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
                    f.runtime.interact(f.interaction(Action.RIGHT_CLICK_AIR, hand)) shouldBe false
                }
                inventory.itemInMainHand shouldBe box
                inventory.itemInOffHand shouldBe box
                inventory.storageContents.filterNotNull().filterNot { it.isEmpty } shouldBe listOf(box)
            }
        }
    }

    test("splitting stacked ammo boxes keeps both boxes and the magazine intact until there is room") {
        WorldFirearmFixture().use { f ->
            val inventory = f.player.inventory
            inventory.storageContents = Array(36) { ItemStack.of(Material.STONE) }
            val boxes = f.supply("arc:firearm_ammo_box_heavy", 2)
            inventory.setItemInMainHand(f.gun(loaded = 2))
            inventory.setItem(9, boxes.clone())
            val before = inventory.storageContents.map { it?.clone() }

            f.reload() shouldBe true
            f.advance(f.reloadTicks)
            inventory.storageContents.toList() shouldBe before
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 24

            inventory.clear(11)
            f.reload() shouldBe true
            f.advance(f.reloadTicks)
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 6
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 20
            val full = boxes.asOne()
            val remainingBoxes = listOfNotNull(inventory.getItem(9), inventory.getItem(11))
            remainingBoxes.size shouldBe 2
            remainingBoxes.count { it == full } shouldBe 1
            val partial = remainingBoxes.single { it != full }
            partial.amount shouldBe 1
            f.firearms.boxRounds(partial) shouldBe 8
        }
    }

    test("only accepted primary clicks consume world supplies and creative keeps the item") {
        WorldFirearmFixture().use { f ->
            val actor = mockk<Player>(relaxed = true)
            val world = mockk<World>(relaxed = true)
            val id = f.player.uniqueId
            every { actor.uniqueId } returns id
            every { actor.inventory } returns f.player.inventory
            every { actor.location } answers { Location(world, 1.0, 64.0, 1.0) }
            every { actor.eyeLocation } answers { actor.location.add(0.0, 1.62, 0.0) }
            every { actor.world } returns world
            every { actor.isValid } returns true
            every { actor.isOnline } returns true
            every { actor.gameMode } answers { f.player.gameMode }
            every { world.getEntity(id) } returns actor
            every { world.minHeight } returns -64
            every { world.maxHeight } returns 320
            every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
            every { world.getNearbyPlayers(any<Location>(), 32.0) } returns emptyList()
            var hasFloor = false
            every { world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } answers {
                if (hasFloor && secondArg<Vector>().y < 0) RayTraceResult(Vector(1, 64, 1), BlockFace.UP) else null
            }
            fun use(denied: Boolean = false): Boolean {
                val event = PlayerInteractEvent(actor, Action.RIGHT_CLICK_AIR, actor.inventory.itemInMainHand,
                    null, BlockFace.SELF, EquipmentSlot.HAND)
                if (denied) event.setUseItemInHand(Event.Result.DENY)
                return f.runtime.interact(event)
            }
            actor.inventory.setItemInMainHand(f.supply("arc:crown_mine", 2))
            use() shouldBe true
            actor.inventory.itemInMainHand.amount shouldBe 2
            hasFloor = true
            for (kind in GadgetKind.entries) {
                actor.inventory.setItemInMainHand(f.supply(kind.itemId, 2))
                use(denied = true) shouldBe true
                actor.inventory.itemInMainHand.amount shouldBe 2
                use() shouldBe true
                actor.inventory.itemInMainHand.amount shouldBe 1
                use() shouldBe true
                actor.inventory.itemInMainHand.amount shouldBe 1
                f.runtime.forget(id)
                use() shouldBe true
                actor.inventory.itemInMainHand.isEmpty shouldBe true
                f.runtime.forget(id)
                f.player.gameMode = GameMode.CREATIVE
                val supply = f.supply(kind.itemId)
                actor.inventory.setItemInMainHand(supply)
                use() shouldBe true
                actor.inventory.itemInMainHand shouldBe supply
                f.runtime.forget(id)
                f.player.gameMode = GameMode.SURVIVAL
            }
            verify(exactly = 15) { f.displays.spawnItem(any(), any()) }
            verify(exactly = 12) { actor.swingMainHand() }
        }
    }

    test("selected fire debits each live item round and cancellation keeps the last-round cooldown") {
        WorldFirearmFixture().use { f ->
            val base = f.firearms.spec(FirearmId.G36)
            val custom = f.firearms.setBurst(f.firearms.setTuning(
                f.gun(WORLD_GUN_IDS.getValue(base.id), 20), base, 6.25, 0.0), base, 15)
            f.player.inventory.setItemInMainHand(custom)
            f.click() shouldBe true
            val (spec, burst, complete) = f.bursts.single()
            spec.damagePerPellet shouldBe 6.25
            spec.spreadDegrees shouldBe 0.0
            burst.size shouldBe 15
            burst.intervalTicks shouldBe 2
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 20
            f.advance(1)
            burst.takeRound() shouldBe true
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 19
            f.click() // Stop with LMB.
            burst.takeRound() shouldBe false
            complete(false)
            f.click()
            f.bursts.size shouldBe 1
            f.advance(2)
            f.click()
            val next = f.bursts.last().second
            next.takeRound() shouldBe true
            f.player.inventory.heldItemSlot = 1
            next.takeRound() shouldBe false
            f.runtime.state(f.player.inventory.getItem(0))?.loaded shouldBe 18
            f.firearms.selectedBurst(f.player.inventory.getItem(0)!!, base) shouldBe 15
        }
    }

    test("a quick second click leaves the stock G36 burst running at its catalog cadence") {
        WorldFirearmFixture().use { f ->
            val gun = FirearmId.G36
            val spec = f.firearms.spec(gun)
            f.player.inventory.setItemInMainHand(f.firearms.worldFirearmItem(gun, f.player, 6))
            f.click()
            val (_, burst, complete) = f.bursts.single()
            burst.intervalTicks shouldBe 2
            burst.takeRound() shouldBe true
            f.advance(1)
            f.click()
            f.advance(1)
            burst.takeRound() shouldBe true
            f.advance(2)
            burst.takeRound() shouldBe true
            complete(true)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 3
            f.advance((spec.cooldownTicks - 4).toLong())
            f.click()
            f.bursts.size shouldBe 2
        }
    }

    test("a refused reload preserves the sight when the magazine is full or reserve is empty") {
        WorldFirearmFixture().use { f ->
            for (loaded in listOf(6, 1)) {
                f.player.inventory.setItemInMainHand(f.gun(loaded = loaded))
                f.reload()
            }
            verify(exactly = 0) { f.scopes.clear(f.player.uniqueId) }
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
        }
    }

    test("selected Creative burst is magazine-bounded and never spends ammunition") {
        WorldFirearmFixture().use { f ->
            val base = f.firearms.spec(FirearmId.RPL_20)
            f.player.gameMode = GameMode.CREATIVE
            f.player.inventory.setItemInMainHand(f.firearms.setBurst(f.gun(WORLD_GUN_IDS.getValue(base.id), 0), base, 48))
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.LIGHT, 12))
            f.click()
            val (_, burst, complete) = f.bursts.single()
            burst.size shouldBe 48
            repeat(48) { burst.takeRound() shouldBe true }
            complete(true)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
            f.nativeBoxReserve() shouldBe 12
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
        }
    }

    test("native ArcEvents guns fire and reload without an ItemsAdder item") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.firearms.worldFirearmItem(FirearmId.FIVE_SEVEN, f.player, 1))
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 1
            f.click() shouldBe true
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.LIGHT, 6))
            f.reload() shouldBe true
            f.advance(f.firearms.spec(FirearmId.FIVE_SEVEN).reloadTicks.toLong())
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
        }
    }
    test("the three ammo box recipes use exact iron ingredients and are removed with their generation") {
        WorldFirearmFixture().use { f ->
            val ingredientsByCapacity = mapOf(
                24 to mapOf(Material.IRON_INGOT to 2, Material.IRON_NUGGET to 6),
                12 to mapOf(Material.IRON_INGOT to 1, Material.IRON_NUGGET to 3),
                6 to mapOf(Material.IRON_NUGGET to 6),
            )
            val keys = f.ammoRecipe().use { generation ->
                generation.recipes.size shouldBe ingredientsByCapacity.size
                generation.recipes.map { f.firearms.boxRounds(it.result) }.toSet() shouldBe ingredientsByCapacity.keys
                generation.recipes.map { recipe ->
                    recipe.result.amount shouldBe 1
                    val capacity = requireNotNull(f.firearms.boxRounds(recipe.result))
                    val ingredients = recipe.choiceList.map { choice ->
                        val material = (choice as RecipeChoice.ExactChoice).choices.single().type
                        choice.test(ItemStack.of(material)) shouldBe true
                        choice.test(ItemStack.of(material).also { item ->
                            item.editMeta { it.displayName(Component.text("Custom iron")) }
                        }) shouldBe false
                        material
                    }.groupingBy { it }.eachCount()
                    ingredients shouldBe ingredientsByCapacity.getValue(capacity)
                    f.paper.server.getRecipe(recipe.key)?.result shouldBe recipe.result
                    recipe.key
                }
            }
            keys.forEach { f.paper.server.getRecipe(it) shouldBe null }
        }
    }

    test("every packed firearm uses its own box type and retains its vendor identity") {
        WorldFirearmFixture().use { f ->
            packedFirearms.keys shouldBe AMMO_KIND_BY_WEAPON.keys
            val inventory = f.player.inventory
            val boxSlots = AMMO_BOXES.keys.withIndex().associate { (index, kind) -> kind to (10 + index) }
            for ((identity, gun) in packedFirearms) {
                val ammoKind = AMMO_KIND_BY_WEAPON.getValue(identity)
                f.runtime.forget(f.player.uniqueId)
                inventory.clear()
                inventory.setItemInMainHand(f.gun(identity, 0))
                for ((kind, box) in AMMO_BOXES) {
                    inventory.setItem(boxSlots.getValue(kind), f.supply(box.identity, 4))
                }
                val reserve = AMMO_BOXES.getValue(ammoKind).capacity * 4
                f.runtime.ammoHudState(f.player)?.reserve shouldBe reserve
                val spec = gun.spec(f.firearms.spec(gun.profile))
                f.reload() shouldBe true
                f.advance(spec.reloadTicks.toLong())
                f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe spec.magazineSize
                f.runtime.ammoHudState(f.player)?.reserve shouldBe reserve - spec.magazineSize
                for ((kind, box) in AMMO_BOXES) {
                    if (kind != ammoKind) inventory.getItem(boxSlots.getValue(kind)) shouldBe f.supply(box.identity, 4)
                }
                val before = f.accepted.size
                f.click() shouldBe true
                f.accepted.size shouldBe before + 1
                f.accepted.last().spec shouldBe spec
                inventory.itemInMainHand.itemMeta.persistentDataContainer
                    .get(f.identityKey, PersistentDataType.STRING) shouldBe identity
            }
        }
    }

    for ((identity, reloadTicks) in listOf("gold_guns:gold_rpg_7" to 40L, "gold_guns:gold_m79" to 54L)) {
        test("$identity can fire again on automatic reload tick $reloadTicks") {
            WorldFirearmFixture().use { f ->
                val inventory = f.player.inventory
                inventory.setItemInMainHand(f.gun(identity, 1))
                val boxes = f.supply("arc:firearm_ammo_box_launcher", 2)
                inventory.setItem(10, boxes.clone())
                f.click() shouldBe true
                f.accepted.single().afterFiring(true)

                f.advance(reloadTicks - 1)
                f.runtime.ammoHudState(f.player)?.reloading shouldBe true
                f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 0
                inventory.getItem(10) shouldBe boxes
                f.runtime.ammoHudState(f.player)?.reserve shouldBe 12
                f.click() shouldBe true
                f.accepted.size shouldBe 1

                f.advance(1)
                f.runtime.ammoHudState(f.player)?.reloading shouldBe false
                f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 1
                f.runtime.ammoHudState(f.player)?.reserve shouldBe 11
                val remainingBoxes = inventory.storageContents.filterIndexed { slot, item ->
                    slot != inventory.heldItemSlot && item != null && !item.isEmpty
                }
                val full = boxes.asOne()
                remainingBoxes.size shouldBe 2
                remainingBoxes.count { it == full } shouldBe 1
                val partial = requireNotNull(remainingBoxes.single { it != full })
                f.firearms.boxRounds(partial) shouldBe 5
                partial.amount shouldBe 1
                partial.maxStackSize shouldBe 1
                val durability = partial.itemMeta as Damageable
                durability.maxDamage shouldBe 6
                f.click() shouldBe true
                f.accepted.size shouldBe 2
                f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 0
            }
        }
    }

    test("expedition supplies stay separate and changing inventory owners cancels a pending reload") {
        WorldFirearmFixture().use { f ->
            val inventory = f.player.inventory
            inventory.setItemInMainHand(f.gun(loaded = 0))
            inventory.setItem(10, f.firearms.worldAmmunition(f.player, 3))
            inventory.setItem(11, ItemStack.of(Material.IRON_NUGGET, 2))
            inventory.setItem(12, f.ammoBox(AmmoBox.HEAVY, 8))
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 8
            f.reload()
            f.expedition = true
            f.advance(f.reloadTicks)
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 0
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 5
            f.reload()
            f.advance(f.reloadTicks)
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 5
            f.nativeBoxReserve() shouldBe 8
        }
    }

    test("each missing charge adds one point of visible damage to an opened box") {
        WorldFirearmFixture().use { f ->
            // MockBukkit drops custom data components on inventory copies. Check the original stack.
            for (box in AmmoBox.entries) {
                for (rounds in 1 until box.capacity) {
                    val opened = f.ammoBox(box, rounds)
                    opened.getData(DataComponentTypes.DAMAGE) shouldBe box.capacity - rounds
                    (opened.itemMeta as Damageable).maxDamage shouldBe box.capacity
                    f.firearms.boxRounds(opened) shouldBe rounds
                }
            }
        }
    }

    test("a partially used launcher box runs out after exactly its remaining shots") {
        WorldFirearmFixture().use { f ->
            val inventory = f.player.inventory
            inventory.setItemInMainHand(f.gun("gold_guns:gold_rpg_7", 0))
            inventory.setItem(10, f.ammoBox(AmmoBox.LAUNCHER, 2))
            inventory.setItem(11, f.ammoBox(AmmoBox.HEAVY, 5))
            f.reload()
            f.advance(40)
            val last = requireNotNull(inventory.getItem(10))
            (last.itemMeta as Damageable).maxDamage shouldBe 6
            f.firearms.boxRounds(last) shouldBe 1
            f.click()
            f.accepted.single().afterFiring(true)
            f.advance(40)
            inventory.getItem(10) shouldBe null
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 0
            f.nativeBoxReserve() shouldBe 5
        }
    }

    test("legacy ammunition counts one to one for light weapons and ignores nuggets and tagged ammo") {
        WorldFirearmFixture().use { f ->
            val inventory = f.player.inventory
            val ignored = mapOf(
                12 to f.firearms.ammunition(f.player, "other-match", 64),
                13 to ItemStack.of(Material.IRON_NUGGET, 2),
                14 to ItemStack.of(Material.PAPER, 64),
                15 to f.supply("arc:firearm_ammo_box").also { item ->
                    item.editMeta { meta ->
                        meta.persistentDataContainer.set(f.eventItemKey, PersistentDataType.STRING, EventItemKind.AMMUNITION.name)
                    }
                },
            )
            inventory.setItem(10, f.legacyAmmo(3))
            inventory.setItem(11, f.supply("arc:firearm_ammo", 2))
            ignored.forEach { (slot, item) -> inventory.setItem(slot, item.clone()) }

            for (identity in listOf("gold_guns:gold_beretta_arx200", "gold_guns:gold_rpg_7")) {
                inventory.setItemInMainHand(f.gun(identity, 0))
                f.runtime.ammoHudState(f.player)?.reserve shouldBe 0
                f.reload() shouldBe true
                f.runtime.ammoHudState(f.player)?.reloading shouldBe false
            }

            val lightGun = FirearmId.FIVE_SEVEN
            inventory.setItemInMainHand(f.gun(WORLD_GUN_IDS.getValue(lightGun), 0))
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 5
            f.reload() shouldBe true
            f.advance(f.firearms.spec(lightGun).reloadTicks.toLong())
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 5
            inventory.getItem(10) shouldBe null
            inventory.getItem(11) shouldBe null
            ignored.forEach { (slot, item) -> inventory.getItem(slot) shouldBe item }
        }
    }

    test("burst guns fire every remaining round without inflating the partial volley") {
        WorldFirearmFixture().use { f ->
            for (id in listOf(FirearmId.G36, FirearmId.AEK_971, FirearmId.RPL_20)) {
                val spec = f.firearms.spec(id)
                for (loaded in 1 until spec.roundsPerShot) {
                    f.runtime.forget(f.player.uniqueId)
                    f.player.inventory.setItemInMainHand(f.gun(WORLD_GUN_IDS.getValue(id), loaded))
                    val before = f.accepted.size
                    f.click() shouldBe true
                    f.accepted.size shouldBe before + 1
                    f.bursts.last().second.size shouldBe loaded
                    f.bursts.last().second.intervalTicks shouldBe if (id == FirearmId.G36) 2 else 1
                    f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe loaded
                    repeat(loaded) { f.bursts.last().second.takeRound() shouldBe true }
                    f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
                    f.nativeBoxReserve() shouldBe 0
                }
            }
            f.runtime.forget(f.player.uniqueId)
            val shotgun = f.firearms.spec(FirearmId.DOUBLE_BARREL)
            f.player.inventory.setItemInMainHand(f.gun(WORLD_GUN_IDS.getValue(shotgun.id), 1))
            f.click() shouldBe true
            f.accepted.last().spec shouldBe shotgun
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
        }
    }

    test("reload progress and completion stay on the private HUD while real refusals still reach the player") {
        WorldFirearmFixture().use { f ->
            val bars = mutableListOf<Component>()
            ArcEventsMessageDelivery.activate { player, text, overlay ->
                if (player === f.player && overlay) bars += text
            }
            try {
                f.player.inventory.setItemInMainHand(f.gun(loaded = 1))
                f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 5))
                f.reload() shouldBe true
                f.reload() shouldBe true
                f.click() shouldBe true
                f.runtime.ammoHudState(f.player)?.reloading shouldBe true
                f.advance(f.reloadTicks)
                f.runtime.ammoHudState(f.player)?.loaded shouldBe 6
                bars.size shouldBe 0
                f.reload() shouldBe true
                bars.size shouldBe 1
                f.player.gameMode = GameMode.CREATIVE
                f.reload() shouldBe true
                bars.size shouldBe 1
            } finally {
                ArcEventsMessageDelivery.deactivate()
            }
        }
    }

    test("an empty trigger starts one ordinary reload when a compatible ammo box is present") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 0))
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 8))
            f.click() shouldBe true
            f.runtime.ammoHudState(f.player)?.reloading shouldBe true
            f.click() shouldBe true
            f.accepted.size shouldBe 0
            f.nativeBoxReserve() shouldBe 8
            verify(exactly = 1) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
            f.nativeBoxReserve() shouldBe 2
        }
    }

    test("the last accepted burst starts one reload only after its final muzzle") {
        WorldFirearmFixture().use { f ->
            val id = FirearmId.G36
            f.player.inventory.setItemInMainHand(f.gun(WORLD_GUN_IDS.getValue(id), 2))
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.LIGHT, 7))
            f.click() shouldBe true
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 2
            repeat(2) { f.bursts.single().second.takeRound() shouldBe true }
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
            f.nativeBoxReserve() shouldBe 7
            f.click() shouldBe true
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.accepted.single().afterFiring(true)
            f.accepted.single().afterFiring(true)
            verify(exactly = 0) { f.scopes.clear(f.player.uniqueId) }
            verify(exactly = 1) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.nativeBoxReserve() shouldBe 7
            f.advance(f.firearms.spec(id).reloadTicks.toLong())
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 7
            f.nativeBoxReserve() shouldBe 0
        }
    }

    test("deferred reloads are revoked by abort cancellation item slot world authority and creative changes") {
        WorldFirearmFixture().use { f ->
            val elsewhere = f.paper.addSimpleWorld("auto-elsewhere")
            val changes: List<() -> Unit> = listOf(
                { f.runtime.cancel(f.player.uniqueId) },
                { f.player.inventory.heldItemSlot = 1 },
                { f.player.inventory.setItemInMainHand(f.gun(loaded = 0).also { item -> item.editMeta { it.lore(listOf(Component.text("replacement"))) } }) },
                { f.player.teleport(Location(elsewhere, 0.0, 64.0, 0.0)); Unit },
                { f.actionsAllowed = false },
                { f.player.gameMode = GameMode.CREATIVE },
            )
            for (change in changes) {
                f.runtime.forget(f.player.uniqueId)
                f.actionsAllowed = true
                f.player.gameMode = GameMode.SURVIVAL
                f.player.teleport(Location(f.world, 0.0, 64.0, 0.0))
                f.player.inventory.clear()
                f.player.inventory.heldItemSlot = 0
                f.player.inventory.setItemInMainHand(f.gun(loaded = 1))
                f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 6))
                f.click() shouldBe true
                val shot = f.accepted.last()
                change()
                shot.afterFiring(true)
                f.advance(f.reloadTicks)
                f.runtime.state(f.player.inventory.getItem(0))?.loaded shouldBe 0
                f.nativeBoxReserve() shouldBe 6
            }
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.runtime.forget(f.player.uniqueId)
            f.player.gameMode = GameMode.SURVIVAL
            f.player.inventory.heldItemSlot = 0
            f.player.inventory.setItemInMainHand(f.gun(loaded = 1))
            f.click() shouldBe true
            f.accepted.last().afterFiring(false)
            f.advance(f.reloadTicks)
            f.nativeBoxReserve() shouldBe 6
            f.click() shouldBe true
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
            f.nativeBoxReserve() shouldBe 0
        }
    }

    test("manual reload replaces a deferred auto reload and rejected admission never starts one") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 1))
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 8))
            f.admission = false
            f.click() shouldBe true
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 1
            f.nativeBoxReserve() shouldBe 8
            f.accepted.size shouldBe 0
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.admission = true
            f.click() shouldBe true
            f.reload() shouldBe true
            verify(exactly = 1) { f.scopes.clear(f.player.uniqueId) }
            f.accepted.single().afterFiring(true)
            verify(exactly = 1) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
            f.runtime.cancel(f.player.uniqueId)
            f.accepted.single().afterFiring(true)
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
            f.nativeBoxReserve() shouldBe 8
        }
    }

    test("creative empty bursts never acquire an automatic reload or consume their reserve") {
        WorldFirearmFixture().use { f ->
            val gun = f.gun(WORLD_GUN_IDS.getValue(FirearmId.G36), 0)
            f.player.inventory.setItemInMainHand(gun)
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.LIGHT, 6))
            f.player.gameMode = GameMode.CREATIVE
            f.click() shouldBe true
            f.accepted.single().spec shouldBe f.firearms.spec(FirearmId.G36)
            f.accepted.single().afterFiring(true)
            f.advance(100)
            f.player.inventory.itemInMainHand shouldBe gun
            f.nativeBoxReserve() shouldBe 6
            verify(exactly = 0) { f.scopes.animateReload(any(), any(), any(), any(), any()) }
        }
    }

    test("first reload normalizes a paper gun before capturing its magazine lease") {
        WorldFirearmFixture().use { f ->
            val gun = f.gun(identity = WORLD_GUN_IDS.getValue(FirearmId.G36)).also { it.type = Material.PAPER }
            gun.maxStackSize shouldBe 64
            f.player.inventory.setItemInMainHand(gun)
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.LIGHT, 4))
            f.reload() shouldBe true
            f.player.inventory.itemInMainHand.maxStackSize shouldBe 1
            f.advance(f.firearms.spec(FirearmId.G36).reloadTicks.toLong())
            f.runtime.state(f.player.inventory.itemInMainHand) shouldBe WorldFirearmState(FirearmId.G36, 4)
            f.nativeBoxReserve() shouldBe 0
        }
    }

    test("world hologram reads magazine authority and hides when firearm use is unavailable") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 3))
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 8))
            f.runtime.ammoHudState(f.player) shouldBe FirearmAmmoHudState(3, 6, 8, ammoBox = AmmoBox.HEAVY)
            f.player.gameMode = GameMode.CREATIVE
            f.runtime.ammoHudState(f.player) shouldBe FirearmAmmoHudState(3, 6, 8, creative = true, ammoBox = AmmoBox.HEAVY)
            f.actionsAllowed = false
            f.runtime.ammoHudState(f.player) shouldBe null
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 3
        }
    }

    test("all mapped raw guns start empty on a relay independently of event weapon enablement") {
        WorldFirearmFixture().use { f ->
            f.settings.nodeMode shouldBe NodeMode.RELAY
            f.firearms.enabled shouldBe false
            WORLD_GUN_IDS.forEach { (id, identity) ->
                val gun = f.gun(identity = identity)
                f.runtime.state(gun) shouldBe WorldFirearmState(id, 0)
                f.player.inventory.setItemInMainHand(gun)
                f.click() shouldBe true
                f.player.inventory.itemInMainHand shouldBe gun
                f.runtime.forget(f.player.uniqueId)
            }
            f.accepted.size shouldBe 0

            val fake = ItemStack.of(Material.IRON_HORSE_ARMOR).also {
                it.editMeta { meta -> meta.displayName(Component.text("Revolver")) }
            }
            f.player.inventory.setItemInMainHand(fake)
            f.click() shouldBe false
            f.player.inventory.itemInMainHand shouldBe fake
            val retired = f.gun(loaded = 1).also { item ->
                item.editMeta { it.persistentDataContainer.set(f.identityKey, PersistentDataType.STRING, "retired:old_item") }
            }
            f.player.inventory.setItemInMainHand(retired)
            f.runtime.state(retired) shouldBe null
            f.click() shouldBe false
            f.player.inventory.itemInMainHand shouldBe retired
        }
    }

    test("reload takes started boxes before full boxes once and preserves the gun metadata") {
        WorldFirearmFixture().use { f ->
            val original = f.gun()
            val inventory = f.player.inventory
            val full = f.supply("arc:firearm_ammo_box_heavy")
            inventory.setItemInMainHand(original)
            inventory.setItem(9, full.clone())
            inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 4))
            inventory.setItem(12, f.ammoBox(AmmoBox.HEAVY, 4))
            val eventAmmo = f.firearms.ammunition(f.player, "event-match", 9)
            val renamed = ItemStack.of(Material.IRON_NUGGET, 64).also {
                it.editMeta { meta -> meta.displayName(Component.text("Ammunition")) }
            }
            inventory.setItem(11, eventAmmo)
            inventory.setItem(13, renamed)

            f.reload() shouldBe true
            f.reload() shouldBe true
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 0
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 20
            f.advance(f.reloadTicks)

            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 6
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 14
            inventory.getItem(9) shouldBe full
            val partial = listOfNotNull(inventory.getItem(10), inventory.getItem(12)).single()
            f.firearms.boxRounds(partial) shouldBe 2
            inventory.getItem(11) shouldBe eventAmmo
            inventory.getItem(13) shouldBe renamed
            val restored = inventory.itemInMainHand.clone().also { item ->
                item.editMeta { meta ->
                    meta.persistentDataContainer.remove(f.firearmKey)
                    meta.persistentDataContainer.remove(f.loadedKey)
                }
            }
            restored shouldBe original
            f.runtime.state(original)?.loaded shouldBe 0
            f.reload() shouldBe true
            f.advance(f.reloadTicks * 2)
            f.runtime.state(inventory.itemInMainHand)?.loaded shouldBe 6
            f.runtime.ammoHudState(f.player)?.reserve shouldBe 14
        }
    }

    test("cancellation and a changed slot snapshot world or authority never debit a pending reload") {
        WorldFirearmFixture().use { f ->
            val elsewhere = f.paper.addSimpleWorld("elsewhere")
            val changes: List<() -> Unit> = listOf(
                { f.runtime.cancel(f.player.uniqueId) },
                { f.player.inventory.heldItemSlot = 1 },
                { f.player.inventory.setItemInMainHand(f.gun().also { gun -> gun.editMeta { it.lore(listOf(Component.text("changed"))) } }) },
                { f.actionsAllowed = false },
                { f.player.teleport(Location(elsewhere, 0.0, 64.0, 0.0)); Unit },
            )
            changes.forEach { change ->
                f.actionsAllowed = true
                f.player.teleport(Location(f.world, 0.0, 64.0, 0.0))
                f.player.inventory.clear()
                f.player.inventory.heldItemSlot = 0
                f.player.inventory.setItemInMainHand(f.gun())
                f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 6))
                f.reload() shouldBe true
                change()
                f.advance(f.reloadTicks)
                f.runtime.state(f.player.inventory.getItem(0))?.loaded shouldBe 0
                f.nativeBoxReserve() shouldBe 6
            }
            f.actionsAllowed = true
            f.player.teleport(Location(f.world, 0.0, 64.0, 0.0))
            f.player.inventory.heldItemSlot = 0
            f.reload() shouldBe true
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
            f.nativeBoxReserve() shouldBe 0
        }
    }

    test("world preview rejects event weapons without copying item metadata") {
        WorldFirearmFixture().use { f ->
            val tagged = spyk(f.gun(loaded = 6).also { item ->
                item.editMeta { meta ->
                    meta.persistentDataContainer.set(f.eventItemKey, PersistentDataType.STRING, EventItemKind.FIREARM.name)
                }
            })
            f.runtime.state(tagged) shouldBe null
            verify(exactly = 0) { tagged.itemMeta }
            verify(exactly = 1) { tagged.persistentDataContainer }
        }
    }

    test("stacked event-tagged or malformed guns cannot fire or load and event ammo is never reserve") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 12))
            val invalid = listOf(
                f.gun(loaded = 6).also { it.amount = 2 },
                f.gun(loaded = 6).also { gun -> gun.editMeta { meta ->
                    meta.persistentDataContainer.set(f.eventItemKey, PersistentDataType.STRING, EventItemKind.FIREARM.name)
                } },
                f.gun().also { gun -> gun.editMeta { meta ->
                    meta.persistentDataContainer.set(f.loadedKey, PersistentDataType.INTEGER, 6)
                } },
                f.gun(loaded = 6).also { gun -> gun.editMeta { meta ->
                    meta.persistentDataContainer.set(f.loadedKey, PersistentDataType.STRING, "6")
                } },
                f.gun(loaded = 7),
                f.gun(loaded = 6).also { gun -> gun.editMeta { meta ->
                    meta.persistentDataContainer.set(f.firearmKey, PersistentDataType.STRING, FirearmId.G36.name)
                } },
            )
            invalid.forEach { gun ->
                f.runtime.state(gun) shouldBe null
                f.player.inventory.setItemInMainHand(gun)
                f.click()
                f.reload()
                f.advance(f.reloadTicks)
                f.player.inventory.itemInMainHand shouldBe gun
                f.nativeBoxReserve() shouldBe 12
            }
            f.accepted.size shouldBe 0
            f.player.inventory.clear()
            f.player.inventory.setItemInMainHand(f.gun())
            f.player.inventory.setItem(10, f.firearms.ammunition(f.player, "event-match", 32))
            f.reload() shouldBe true
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
            f.player.inventory.getItem(10)?.amount shouldBe 32
        }
    }

    test("LMB and entity packet attacks share one cooldown including after a weapon switch") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 6))
            val air = f.interaction().also { it.isCancelled = true }
            f.runtime.interact(air) shouldBe true
            air.useItemInHand() shouldBe Event.Result.DENY
            val melee = PrePlayerAttackEntityEvent(f.player, mockk<Entity>(), true)
            f.runtime.attack(melee) shouldBe true
            melee.isCancelled shouldBe true
            f.accepted.size shouldBe 1
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 5
            f.runtime.interact(f.interaction(Action.RIGHT_CLICK_AIR)) shouldBe false
            f.runtime.interact(f.interaction(hand = EquipmentSlot.OFF_HAND)) shouldBe false

            f.player.inventory.setItemInMainHand(f.gun(identity = WORLD_GUN_IDS.getValue(FirearmId.FIVE_SEVEN), loaded = 20))
            f.runtime.cancel(f.player.uniqueId)
            f.click()
            f.accepted.size shouldBe 1
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 20
            f.advance(f.firearms.spec(FirearmId.REVOLVER).cooldownTicks.toLong())
            f.runtime.attack(PrePlayerAttackEntityEvent(f.player, mockk<Entity>(), true)) shouldBe true
            f.accepted.size shouldBe 2
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 19

            f.advance(100)
            val denied = PrePlayerAttackEntityEvent(f.player, mockk<Entity>(), true).also { it.isCancelled = true }
            f.runtime.attack(denied) shouldBe true
            f.accepted.size shouldBe 2
        }
    }

    test("ordinary-world gun input cancels native melee and its separate arm animation") {
        WorldFirearmFixture().use { f ->
            val listener = ArcEventsListener(mockk(relaxed = true), mockk(), EventItemResolver { null }, f.runtime)
            FirearmItems({ scopePreviewFirearm(it.itemMeta.persistentDataContainer.get(f.identityKey, PersistentDataType.STRING)) != null }).use { policy ->
                f.player.inventory.setItemInMainHand(f.gun(loaded = 6))
                val air = f.interaction()
                listener.onInteract(air)
                air.useItemInHand() shouldBe Event.Result.DENY
                val airSwing = PlayerArmSwingEvent(f.player, EquipmentSlot.HAND)
                policy.onSwing(airSwing)
                airSwing.isCancelled shouldBe true
                f.accepted.size shouldBe 1

                f.advance(f.firearms.spec(FirearmId.REVOLVER).cooldownTicks.toLong())
                val attack = PrePlayerAttackEntityEvent(f.player, mockk<Entity>(), true)
                listener.onFirearmAttack(attack)
                attack.isCancelled shouldBe true
                val entitySwing = PlayerArmSwingEvent(f.player, EquipmentSlot.HAND)
                policy.onSwing(entitySwing)
                entitySwing.isCancelled shouldBe true
                f.accepted.size shouldBe 2
                f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 4

                f.player.inventory.setItemInMainHand(ItemStack.of(Material.IRON_SWORD))
                val ordinaryAttack = PrePlayerAttackEntityEvent(f.player, mockk<Entity>(), true)
                listener.onFirearmAttack(ordinaryAttack)
                ordinaryAttack.isCancelled shouldBe false
            }
        }
    }

    test("a denied shot admission does not consume a round or acquire cooldown") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 6))
            f.admission = false
            f.click() shouldBe true
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
            f.admission = true
            f.click() shouldBe true
            f.accepted.size shouldBe 1
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 5
        }
    }

    test("impact rechecks PvP target and source authority then delegates native damage with its shooter") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 6))
            f.click()
            val shot = f.accepted.single()
            val impact = FirearmHit(Vector(), headshot = false)
            val victim = mockk<Player>(relaxed = true)
            every { victim.uniqueId } returns UUID.randomUUID()
            every { victim.world } returns f.world
            every { victim.isValid } returns true
            every { victim.isDead } returns false
            every { victim.isOnline } returns true
            every { victim.gameMode } returns GameMode.SURVIVAL

            shot.target(f.player) shouldBe false
            shot.target(mockk<Entity>()) shouldBe false
            f.world.pvp = false
            shot.target(victim) shouldBe true
            shot.hit(victim, impact, 8.0)
            f.world.pvp = true
            f.targetsAllowed = false
            shot.target(victim) shouldBe true
            shot.hit(victim, impact, 8.0)
            verify(exactly = 0) { victim.damage(any<Double>(), any<Entity>()) }

            f.targetsAllowed = true
            f.player.inventory.setItemInMainHand(ItemStack.empty())
            shot.valid() shouldBe true
            shot.target(victim) shouldBe true
            shot.hit(victim, impact, 8.0)
            verify(exactly = 1) { victim.damage(8.0, f.player) }
            f.accepted.size shouldBe 1

            f.actionsAllowed = false
            shot.valid() shouldBe false
            shot.hit(victim, impact, 8.0)
            f.actionsAllowed = true
            f.player.teleport(Location(f.paper.addSimpleWorld("other"), 0.0, 64.0, 0.0))
            shot.valid() shouldBe false
            shot.hit(victim, impact, 8.0)
            verify(exactly = 1) { victim.damage(any<Double>(), any<Entity>()) }
        }
    }

    test("impact confirms native health and absorption losses and rejects cancelled or zero damage") {
        WorldFirearmFixture().use { f ->
            f.player.inventory.setItemInMainHand(f.gun(loaded = 6))
            f.click()
            val shot = f.accepted.single()
            val target = mockk<LivingEntity>(relaxed = true)
            var health = 20.0
            var absorption = 4.0
            every { target.uniqueId } returns UUID.randomUUID()
            every { target.world } returns f.world
            every { target.isValid } returns true
            every { target.health } answers { health }
            every { target.absorptionAmount } answers { absorption }
            val impact = FirearmHit(f.player.eyeLocation.toVector().add(Vector(0, 0, 5)), false)
            shot.hit(target, impact, 2.0) shouldBe false
            shot.hit(target, impact, 0.0) shouldBe false
            every { target.damage(2.0, f.player) } answers { absorption -= 2.0 }
            shot.hit(target, impact, 2.0) shouldBe true
            every { target.damage(2.0, f.player) } answers { health -= 2.0 }
            shot.hit(target, impact, 2.0) shouldBe true
        }
    }

    test("creative fires without ammunition and preserves the magazine through game mode changes") {
        WorldFirearmFixture().use { f ->
            f.player.gameMode = GameMode.CREATIVE
            listOf(f.gun(), f.gun(loaded = 0)).forEach { original ->
                f.player.inventory.setItemInMainHand(original)
                val before = f.accepted.size
                f.click() shouldBe true
                f.accepted.size shouldBe before + 1
                f.player.inventory.itemInMainHand shouldBe original
                f.nativeBoxReserve() shouldBe 0
                f.reload() shouldBe true
                f.advance(f.reloadTicks)
                f.player.inventory.itemInMainHand shouldBe original
            }
            f.player.gameMode = GameMode.SURVIVAL
            f.click() shouldBe true
            f.accepted.size shouldBe 2
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0

            val original = f.gun(loaded = 2)
            f.player.inventory.setItemInMainHand(original)
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 4))
            f.player.gameMode = GameMode.CREATIVE
            f.advance(f.reloadTicks)
            f.click() shouldBe true
            f.accepted.size shouldBe 3
            f.reload() shouldBe true
            f.advance(f.reloadTicks)
            f.player.inventory.itemInMainHand shouldBe original
            f.nativeBoxReserve() shouldBe 4
            f.player.gameMode = GameMode.ADVENTURE
            f.click() shouldBe true
            f.accepted.size shouldBe 4
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 1
            f.nativeBoxReserve() shouldBe 4
        }
    }

    test("creative cannot complete or carry a pending survival reload back into survival") {
        WorldFirearmFixture().use { f ->
            val transitions: List<() -> Unit> = listOf(
                { f.player.gameMode = GameMode.CREATIVE },
                {
                    f.player.gameMode = GameMode.CREATIVE
                    f.reload() shouldBe true
                    f.player.gameMode = GameMode.SURVIVAL
                },
                {
                    f.player.gameMode = GameMode.CREATIVE
                    val before = f.accepted.size
                    f.click() shouldBe true
                    f.accepted.size shouldBe before + 1
                    f.player.gameMode = GameMode.SURVIVAL
                },
            )
            transitions.forEach { transition ->
                f.player.gameMode = GameMode.SURVIVAL
                f.player.inventory.setItemInMainHand(f.gun())
                f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 6))
                f.reload() shouldBe true
                transition()
                f.advance(f.reloadTicks)
                f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 0
                f.nativeBoxReserve() shouldBe 6
            }
        }
    }

    test("reload presentation follows the exact pending inventory and closes after completion or cancellation") {
        WorldFirearmFixture().use { f ->
            var closes = 0
            var stillCurrent: () -> Boolean = { false }
            every { f.scopes.animateReload(any(), any(), any(), any(), any()) } answers {
                stillCurrent = arg(4)
                AutoCloseable { closes++ }
            }
            f.player.inventory.setItemInMainHand(f.gun())
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 6))
            f.reload() shouldBe true
            stillCurrent() shouldBe true
            f.nativeBoxReserve() shouldBe 6
            f.reload() shouldBe true
            closes shouldBe 0
            stillCurrent() shouldBe true
            f.advance(f.reloadTicks)
            stillCurrent() shouldBe false
            closes shouldBe 1
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 6
            f.nativeBoxReserve() shouldBe 0

            f.player.inventory.setItemInMainHand(f.gun())
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 6))
            f.reload() shouldBe true
            stillCurrent() shouldBe true
            f.player.inventory.setItemInMainHand(ItemStack.of(Material.STONE))
            stillCurrent() shouldBe false
            f.runtime.cancel(f.player.uniqueId)
            f.advance(f.reloadTicks)
            closes shouldBe 2
            f.nativeBoxReserve() shouldBe 6
            f.player.inventory.itemInMainHand.type shouldBe Material.STONE
        }
    }

    test("survival and adventure consume reserve and shutdown cancels reloads and impacts") {
        WorldFirearmFixture().use { f ->
            listOf(GameMode.SURVIVAL, GameMode.ADVENTURE).forEach { mode ->
                f.player.gameMode = mode
                f.player.inventory.clear()
                f.player.inventory.setItemInMainHand(f.gun())
                f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 2))
                f.reload() shouldBe true
                f.advance(f.reloadTicks)
                f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 2
                f.nativeBoxReserve() shouldBe 0
                f.click() shouldBe true
                f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 1
            }
            val shot = f.accepted.last()
            f.player.inventory.setItem(10, f.ammoBox(AmmoBox.HEAVY, 3))
            f.reload() shouldBe true
            f.runtime.close()
            f.advance(f.reloadTicks)
            f.runtime.state(f.player.inventory.itemInMainHand)?.loaded shouldBe 1
            f.nativeBoxReserve() shouldBe 3
            shot.valid() shouldBe false
            f.click() shouldBe false
        }
    }
})

private data class WorldShot(
    val spec: FirearmSpec,
    val valid: () -> Boolean,
    val target: (Entity) -> Boolean,
    val afterFiring: (Boolean) -> Unit,
    val hit: (Entity, FirearmHit, Double) -> Boolean,
)

private class WorldFirearmFixture : AutoCloseable {
    val paper = MockBukkitTestRuntime.open()
    private val plugin = paper.createSimplePlugin("ArcEventsWorldFirearmsTest")
    private val dataRoot = Files.createTempDirectory("arcevents-world-firearms-")
    val world = paper.addSimpleWorld("ordinary")
    val player = paper.addPlayer("Shooter")
    val identityKey = NamespacedKey(plugin, "fixture_ia_identity")
    val firearmKey = NamespacedKey(plugin, "world_firearm")
    val loadedKey = NamespacedKey(plugin, "world_loaded_rounds")
    val eventItemKey = NamespacedKey(plugin, "event_item")
    private val legacyAmmoKey = NamespacedKey(plugin, "world_ammunition")
    val settings: ArcEventsConfig
    val firearms: TttFirearms
    val runtime: WorldFirearms
    val accepted = mutableListOf<WorldShot>()
    val bursts = mutableListOf<Triple<FirearmSpec, FirearmBurst, (Boolean) -> Unit>>()
    val displays = mockk<ru.arc.paper.display.PaperPacketDisplays>(relaxed = true)
    val scopes = mockk<TttScopes>(relaxed = true)
    var actionsAllowed = true
    var expedition = false
    var targetsAllowed = true
    var admission = true
    private var now = 0L
    val reloadTicks: Long get() = firearms.spec(FirearmId.REVOLVER).reloadTicks.toLong()

    init {
        PaperArcRuntime.installScheduling(plugin)
        every { scopes.projectedZoom(any()) } returns null
        ConfigManager.clear()
        listOf("config.yml", "lang/ru.yml", "lang/en.yml").forEach { resource ->
            val destination = dataRoot.resolve(resource)
            Files.createDirectories(destination.parent)
            val source = requireNotNull(WorldFirearmsTest::class.java.getResourceAsStream("/$resource"))
                .use { it.bufferedReader().readText() }
            Files.writeString(destination,
                if (resource == "config.yml") source.replace("weapons:\n  enabled: true", "weapons:\n  enabled: false") else source)
        }
        settings = ArcEventsConfig.load(dataRoot)
        val locale = ArcEventsLocale(dataRoot) { settings }
        firearms = TttFirearms(plugin, locale) { settings }
        val shots = mockk<FirearmShots>()
        every { shots.fireBurst(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            if (admission) {
                bursts += Triple(arg(1), arg(6), arg(7))
                accepted += WorldShot(arg(1), arg(3), arg(4), arg(7), arg(8))
            }
            admission
        }
        every { shots.fire(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            if (admission) {
                accepted += WorldShot(arg(1), arg(3), arg(4), arg(6), arg(7))
                true
            } else false
        }
        val nativeIdentity = scopePreviewItemIdentity(plugin) { null }
        runtime = WorldFirearms(plugin, firearms, locale, scopes,
            { it.itemMeta.persistentDataContainer.get(identityKey, PersistentDataType.STRING) ?: nativeIdentity(it) },
            { actionsAllowed }, { _, _ -> targetsAllowed }, shots,
            displays, { settings.ui }, { false }, { now }, inExpedition = { expedition })
        player.teleport(Location(world, 0.0, 64.0, 0.0))
        player.gameMode = GameMode.SURVIVAL
        world.pvp = true
    }

    fun gun(identity: String = WORLD_GUN_IDS.getValue(FirearmId.REVOLVER), loaded: Int? = null): ItemStack =
        ItemStack.of(Material.IRON_HORSE_ARMOR).also { item ->
            item.editMeta { meta ->
                meta.displayName(Component.text("Collector's gun"))
                meta.lore(listOf(Component.text("Original ItemsAdder lore")))
                meta.persistentDataContainer.set(identityKey, PersistentDataType.STRING, identity)
                if (loaded != null) {
                    meta.persistentDataContainer.set(firearmKey, PersistentDataType.STRING,
                        requireNotNull(scopePreviewFirearm(identity)).name)
                    meta.persistentDataContainer.set(loadedKey, PersistentDataType.INTEGER, loaded)
                }
            }
        }

    fun supply(identity: String, amount: Int = 1) = ItemStack.of(Material.PAPER, amount).also { item ->
        item.editMeta { it.persistentDataContainer.set(identityKey, PersistentDataType.STRING, identity) }
    }

    fun ammoBox(kind: AmmoBox, rounds: Int) = firearms.ammoBox(player, kind, rounds)

    fun legacyAmmo(rounds: Int) = ItemStack.of(Material.PAPER, rounds).also { item ->
        item.editMeta { meta -> meta.persistentDataContainer.set(legacyAmmoKey, PersistentDataType.BYTE, 1.toByte()) }
    }

    fun ammoRecipe() = FirearmAmmoRecipe(plugin, firearms)

    fun interaction(action: Action = Action.LEFT_CLICK_AIR, hand: EquipmentSlot = EquipmentSlot.HAND): PlayerInteractEvent {
        val held = if (hand == EquipmentSlot.OFF_HAND) player.inventory.itemInOffHand else player.inventory.itemInMainHand
        return PlayerInteractEvent(player, action, held, null, BlockFace.SELF, hand)
    }

    fun click() = runtime.interact(interaction())

    fun reload() = runtime.swap(PlayerSwapHandItemsEvent(player, player.inventory.itemInOffHand, player.inventory.itemInMainHand))

    fun advance(ticks: Long) {
        now += ticks * 50L
        paper.performTicks(ticks)
    }

    fun nativeBoxReserve() = player.inventory.storageContents.sumOf { item ->
        if (item == null) 0 else (firearms.boxRounds(item) ?: 0) * item.amount
    }

    override fun close() {
        try {
            runtime.close()
        } finally {
            Tasks.reset()
            ConfigManager.clear()
            paper.close()
            check(dataRoot.toFile().deleteRecursively())
        }
    }
}

private data class CatalogAmmoBox(val identity: String, val capacity: Int)

private val AMMO_BOXES = mapOf(
    AmmoBox.LIGHT to CatalogAmmoBox("arc:firearm_ammo_box", 24),
    AmmoBox.HEAVY to CatalogAmmoBox("arc:firearm_ammo_box_heavy", 12),
    AmmoBox.LAUNCHER to CatalogAmmoBox("arc:firearm_ammo_box_launcher", 6),
)

private val AMMO_KIND_BY_WEAPON = mapOf(
    AmmoBox.LIGHT to listOf(
        "arcevents:world_five_seven",
        "arcevents:world_g36", "arcevents:world_aek_971", "arcevents:world_rpl_20",
        "gold_guns:gold_five_seven", "gold_guns:gold_g36", "gold_guns:gold_aek_971", "gold_guns:gold_rpl20",
    ),
    AmmoBox.HEAVY to listOf(
        "arcevents:world_flintlock", "arcevents:world_revolver", "arcevents:world_m1_garand", "arcevents:world_double_barrel",
        "arcevents:world_vepr_12", "arcevents:world_vss_vintorez", "arcevents:world_mcmillan",
        "gold_guns:gold_vepr_12", "gold_guns:gold_m1_garand", "gold_guns:gold_vss_vintorez", "gold_guns:gold_mcmillan_new",
        "gold_guns:gold_beretta_arx200", "gold_guns:gold_g3a3", "gold_guns:gold_toz_34", "gold_guns:gold_vsk",
    ),
    AmmoBox.LAUNCHER to listOf("arcevents:world_hand_cannon", "gold_guns:gold_m79", "gold_guns:gold_rg_6", "gold_guns:gold_rpg_7"),
).flatMap { (kind, identities) -> identities.map { it to kind } }.toMap()

private val WORLD_GUN_IDS = mapOf(
    FirearmId.FLINTLOCK to "arcevents:world_flintlock",
    FirearmId.REVOLVER to "arcevents:world_revolver",
    FirearmId.HAND_CANNON to "arcevents:world_hand_cannon",
    FirearmId.DOUBLE_BARREL to "arcevents:world_double_barrel",
    FirearmId.FIVE_SEVEN to "gold_guns:gold_five_seven",
    FirearmId.G36 to "gold_guns:gold_g36",
    FirearmId.AEK_971 to "gold_guns:gold_aek_971",
    FirearmId.RPL_20 to "gold_guns:gold_rpl20",
    FirearmId.VEPR_12 to "gold_guns:gold_vepr_12",
    FirearmId.M1_GARAND to "gold_guns:gold_m1_garand",
    FirearmId.VSS_VINTOREZ to "gold_guns:gold_vss_vintorez",
    FirearmId.MCMILLAN to "gold_guns:gold_mcmillan_new",
)
