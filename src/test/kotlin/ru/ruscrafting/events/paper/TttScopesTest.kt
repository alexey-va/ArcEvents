package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.event.UserDisconnectEvent
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.protocol.component.ComponentTypes
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemCustomModelData
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemModel
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemSwingAnimation
import com.github.retrooper.packetevents.protocol.item.ItemStack as PacketItemStack
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound
import com.github.retrooper.packetevents.protocol.nbt.NBTInt
import com.github.retrooper.packetevents.protocol.nbt.NBTString
import com.github.retrooper.packetevents.resources.ResourceLocation
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.player.Equipment
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot
import com.github.retrooper.packetevents.protocol.player.ClientVersion
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerAbilities
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPlayerInventory
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetCursorItem
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems
import io.github.retrooper.packetevents.impl.netty.NettyManagerImpl
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import ru.arc.core.ScheduledTask
import ru.ruscrafting.events.domain.FirearmId
import java.util.UUID
import java.util.concurrent.CompletableFuture

class TttScopesTest : StringSpec({
    "a first hip shot plays three frames then restores the current item for shooter and trackers" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.CREATIVE
            f.baseline()
            f.tracked = true
            f.real = gunPacketItem()
            f.scopes.animateShot(f.player, FirearmId.G36)
            f.scopes.isAiming(f.playerId) shouldBe false
            f.scopes.isPreview(f.playerId) shouldBe false
            // The muzzle solver must keep the original left-hand offset throughout this burst.
            f.scopes.hasViewmodel(f.playerId) shouldBe false
            f.models().single() shouldBe "arc:event_sights/g36_fire_raw_1"
            f.real = gunPacketItem(rounds = 6)
            val afterDebit = f.real.copy()
            val update = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real)) as WrapperPlayServerSetPlayerInventory
            update.stack.modelKey() shouldBe f.models().last()
            update.stack.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe afterDebit.getComponent(ComponentTypes.CUSTOM_DATA)
            f.tick(1)
            val replay = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, f.real), Equipment(EquipmentSlot.OFF_HAND, f.real))),
                99, f.observerId) as WrapperPlayServerEntityEquipment
            replay.equipment.first().item shouldBe f.observerHands().last()
            replay.equipment.last().item shouldBe afterDebit
            f.tick(2)
            f.models() shouldBe listOf("fire_raw_1", "fire_raw_2", "fire_raw_3", "raw").map { "arc:event_sights/g36_$it" }
            f.observerHands().last() shouldBe afterDebit
            f.packets.filterIsInstance<WrapperPlayServerPlayerAbilities>().size shouldBe 0
            f.scopes.hasViewmodel(f.playerId) shouldBe false
            f.pendingTimers() shouldBe 0
            f.real shouldBe afterDebit
            verify(exactly = 0) { f.inventory.setItemInMainHand(any()) }
        }
    }

    "all event profiles and packed variants share only the fifteen Gold Guns model families" {
        ScopeFixture().use { f ->
            f.baseline()
            f.tracked = true
            val cases = FirearmId.entries.map { f.target.copy(firearm = it) to gunPacketItem(event = true, id = it) } +
                packedFirearms.filterValues { !it.animated }.keys.map { identity ->
                    requireNotNull(packedScopeTarget(identity, 2)) to gunPacketItem(vendor = identity)
                }
            cases.size shouldBe 19
            val temporary = mutableSetOf<String>()
            for ((target, item) in cases) for (pose in listOf("raw", "hip", "aim")) {
                f.real = item
                val prefix = target.nativeItemId?.let { "packed/${it.replace(':', '/')}" } ?: expectedSight(target.firearm)
                if (pose != "raw") f.scopes.toggle(f.player, target) shouldBe true
                if (pose == "hip") f.scopes.toggle(f.player, target) shouldBe true
                if (pose != "raw") f.models().last() shouldBe "arc:event_sights/${prefix}_equip_$pose"
                f.tick(6)
                if (pose != "raw") f.models().last() shouldBe expectedPose(prefix, pose)
                f.packets.clear()
                f.observerPackets.clear()
                f.scopes.animateShot(f.player, target.firearm)
                f.scopes.hasViewmodel(f.playerId) shouldBe (pose != "raw")
                f.tick(3)
                val frames = (1..3).map { expectedPose(prefix, "fire_${pose}_$it") }
                val local = f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().map { it.stack }
                local.size shouldBe 4
                local.take(3).map { it.modelKey() } shouldBe frames
                local.last().modelKey() shouldBe expectedPose(prefix, pose)
                if (pose == "raw") local.last() shouldBe firearmClientItem(item, ClientVersion.V_26_3.protocolVersion)
                val remote = f.observerHands()
                remote.size shouldBe 4
                remote.take(3).map { it.modelKey() } shouldBe frames
                val data = item.getComponent(ComponentTypes.CUSTOM_DATA)
                data.isPresent shouldBe true
                local.take(3).forEach { it.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe data }
                remote.take(3).forEach {
                    val displayed = it.getComponent(ComponentTypes.CUSTOM_DATA)
                    if (target.matchId != null) displayed.isPresent shouldBe false else displayed shouldBe data
                }
                item.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe data
                remote.take(3).all { it.type == ItemTypes.CROSSBOW && it.getComponent(ComponentTypes.CHARGED_PROJECTILES).get().items.size == 1 } shouldBe true
                if (pose != "aim") remote.last() shouldBe item
                else remote.last().modelKey() shouldBe "arc:event_sights/${prefix}_aim"
                f.scopes.isAiming(f.playerId) shouldBe (pose == "aim")
                f.scopes.projectedZoom(f.playerId) shouldBe firearmScopeZoom(target.firearm).takeIf { pose == "aim" }
                local.all { it.type == item.type } shouldBe true
                temporary += frames
                f.scopes.clear(f.playerId)
            }
            temporary.size shouldBe 15 * 9 - 6
            var model = ""
            val echo = mockk<ItemStack>()
            every { echo.isEmpty } returns false
            every { echo.itemMeta.itemModel } answers { org.bukkit.NamespacedKey("arc", model.substringAfter(':')) }
            for (key in temporary) {
                model = key
                isScopeViewmodelItem(echo) shouldBe true
            }
        }
    }

    "one tick bursts alternate impulses without neutral frames or restarting the aimed laser" {
        ScopeFixture().use { f ->
            f.baseline()
            f.laserEnabled = true
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.tick(5)
            f.packets.clear()
            fun fire() = f.scopes.animateShot(f.player, f.target.firearm)
            fire()
            f.tick(2) { fire() }
            f.runCancelled()
            f.tick(1)
            fire()
            f.tick(3)
            f.models().map { it.substringAfter("vss_vintorez_") } shouldBe
                listOf("fire_aim_1", "fire_aim_2", "fire_aim_1", "fire_aim_2", "fire_aim_1", "fire_aim_2", "fire_aim_3", "aim")
            f.scopes.projectedZoom(f.playerId) shouldBe 3f
            f.packets.filterIsInstance<WrapperPlayServerPlayerAbilities>().size shouldBe 0
            f.pendingTimers() shouldBe 1
            verify(exactly = 12) { f.laser.update() }
            verify(exactly = 0) { f.laser.close() }
        }
    }

    "a hip burst keeps the observers hold between rounds and lowers it only after recovery" {
        ScopeFixture().use { f ->
            f.tracked = true
            f.real = gunPacketItem()
            fun fire() = f.scopes.animateShot(f.player, FirearmId.G36)
            fire()
            f.tick(1)
            f.tick(1) { fire() }
            f.tick(1)
            f.tick(1) { fire() }
            f.tick(3)
            f.models().map { it.substringAfter("g36_") } shouldBe
                listOf("fire_raw_1", "fire_raw_2", "fire_raw_1", "fire_raw_2", "fire_raw_1", "fire_raw_2", "fire_raw_3", "raw")
            f.observerHands().dropLast(1).all { it.type == ItemTypes.CROSSBOW } shouldBe true
            f.observerHands().last() shouldBe f.real
            f.pendingTimers() shouldBe 0
        }
    }

    "a queued aim reset survives a replacement hip shot that never owns the field of view" {
        ScopeFixture(queued = true).use { f ->
            f.baseline()
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.runQueued()
            f.packets.clear()
            f.scopes.clear(f.playerId)
            f.real = gunPacketItem()
            f.scopes.animateShot(f.player, FirearmId.G36)
            f.runQueued()
            f.tick(3)
            f.runQueued()
            ScopeAbilities.read(f.packets.filterIsInstance<WrapperPlayServerPlayerAbilities>().single()) shouldBe f.native
            f.scopes.projectedZoom(f.playerId) shouldBe null
        }
    }

    "matched shots require a live matching item and stop on lost authorization or disconnect" {
        ScopeFixture().use { f ->
            f.scopes.animateShot(f.player, FirearmId.G36)
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.animateShot(f.player, FirearmId.G36)
            f.packets.size shouldBe 0
            f.scopes.animateShot(f.player, f.target.firearm)
            f.scopeAuthorized = false
            f.tick(1)
            f.scopes.hasViewmodel(f.playerId) shouldBe false
            f.pendingTimers() shouldBe 0
            f.scopeAuthorized = true
            f.scopes.animateShot(f.player, f.target.firearm)
            val sent = f.packets.size
            f.scopes.onUserDisconnect(UserDisconnectEvent(mockk<User> {
                every { uuid } returns f.playerId
                every { entityId } returns f.entityId
            }))
            f.tick(3)
            f.pendingTimers() shouldBe 0
            f.packets.size shouldBe sent
        }
    }

    "shot and aim never mask unrelated equipment, a different match or another vendor sharing the profile" {
        ScopeFixture().use { f ->
            f.tracked = true
            val diamond = PacketItemStack.builder().type(ItemTypes.DIAMOND).build()
            val packed = requireNotNull(packedScopeTarget("gold_guns:gold_rpg_7", 2))
            for ((target, alternate) in listOf(f.target to gunPacketItem(event = true, id = f.target.firearm, match = "old"),
                packed to gunPacketItem(vendor = "gold_guns:gold_m79"))) {
                f.real = target.nativeItemId?.let { gunPacketItem(vendor = it) } ?: gunPacketItem(event = true, id = target.firearm)
                f.scopes.toggle(f.player, target) shouldBe true
                for (firing in listOf(false, true)) {
                    if (firing) f.scopes.animateShot(f.player, target.firearm)
                    for (replacement in listOf(diamond, alternate)) {
                        val local = f.filter(WrapperPlayServerSetSlot(0, 3, 38, replacement)) as WrapperPlayServerSetSlot
                        local.item shouldBe firearmClientItem(replacement, ClientVersion.V_26_3.protocolVersion)
                        val remote = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                            listOf(Equipment(EquipmentSlot.MAIN_HAND, replacement))), 99, f.observerId) as WrapperPlayServerEntityEquipment
                        remote.equipment.single().item shouldBe replacement
                    }
                }
                f.real = diamond
                f.tick(1)
                f.observerHands().last() shouldBe diamond
                f.pendingTimers() shouldBe 0
                f.scopes.hasViewmodel(f.playerId) shouldBe false
            }
        }
    }

    "automatic reload on the next tick lets a packed launcher recover without delaying its ammo timer" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.SURVIVAL
            f.tracked = true
            val id = "gold_guns:gold_rpg_7"
            val target = requireNotNull(packedScopeTarget(id, 2))
            f.real = gunPacketItem(vendor = id, rounds = 1)
            f.scopes.animateShot(f.player, target.firearm)
            f.real = gunPacketItem(vendor = id, rounds = 0)
            f.tick(1) { f.scopes.animateReload(f.player, target, 5) { true } }
            f.scopes.reloadProgress(f.playerId) shouldBe 0.0
            f.tick(1)
            val frames = (1..3).map { packedSightModel(id, "fire_raw_$it") }
            f.models() shouldBe frames
            f.observerHands().map { it.modelKey() } shouldBe frames
            f.tick(1)
            f.observerHands().last() shouldBe f.real
            f.models() shouldBe frames + packedSightModel(id, "raw")
            f.tick(2)
            f.scopes.reloadProgress(f.playerId) shouldBe .8
            f.tick(1)
            f.scopes.isReloading(f.playerId) shouldBe false
            f.models().last() shouldBe packedSightModel(id, "hip")
            f.pendingTimers() shouldBe 0
        }
    }

    "same tick automatic reload keeps the last aimed impulse then starts the mechanism and clears zoom" {
        ScopeFixture().use { f ->
            f.baseline()
            f.laserEnabled = true
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.tick(6)
            f.packets.clear()
            f.scopes.animateShot(f.player, f.target.firearm)
            f.scopeAuthorized = false
            f.scopes.animateReload(f.player, f.target, 42) { true }
            f.runCancelled()
            f.tick(2)
            f.models() shouldBe (1..3).map { "arc:event_sights/vss_vintorez_fire_aim_$it" }
            f.scopes.projectedZoom(f.playerId) shouldBe 3f
            f.scopes.reloadProgress(f.playerId) shouldBe 2.0 / 42
            f.tick(1)
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.scopes.projectedZoom(f.playerId) shouldBe null
            ScopeAbilities.read(f.packets.filterIsInstance<WrapperPlayServerPlayerAbilities>().single()) shouldBe f.native
            f.tick(38)
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.scopeAuthorized = true
            f.tick(1)
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.pendingTimers() shouldBe 0
        }
    }

    "cancelling an automatic reload during recovery removes its queued pose and restores zoom" {
        ScopeFixture(queued = true).use { f ->
            f.baseline()
            f.tracked = true
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.runQueued()
            f.packets.clear()
            f.observerPackets.clear()
            f.scopes.animateShot(f.player, f.target.firearm)
            val handle = f.scopes.animateReload(f.player, f.target, 42) { true }
            f.tick(1)
            handle.close()
            f.runCancelled()
            f.runQueued()
            f.pendingTimers() shouldBe 0
            f.scopes.isReloading(f.playerId) shouldBe false
            f.scopes.zoom(f.playerId) shouldBe null
            ScopeAbilities.read(f.packets.filterIsInstance<WrapperPlayServerPlayerAbilities>().single()) shouldBe f.native
            f.observerHands().single() shouldBe f.real
        }
    }

    "a one tick reload still shows the final mechanism and completes on its original tick" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.scopes.animateShot(f.player, f.target.firearm)
            f.scopes.animateReload(f.player, f.target, 1) { true }
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.tick(1)
            f.scopes.isReloading(f.playerId) shouldBe false
            f.pendingTimers() shouldBe 0
        }
    }

    "queued shot frames yield to manual reload, aim, slot invalidation and close" {
        ScopeFixture(queued = true).use { f ->
            f.tracked = true
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            fun fire() = f.scopes.animateShot(f.player, f.target.firearm)
            fire()
            f.scopes.clear(f.playerId) // The manual swap-hand route explicitly interrupts the active pose.
            f.scopes.animateReload(f.player, f.target, 42) { true }.use {
                fire()
                f.runCancelled()
                f.runQueued()
                f.models().single() shouldBe "arc:event_sights/vss_vintorez_hip"
                f.observerHands().single().modelKey() shouldBe f.models().last()
            }
            fire()
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.runCancelled()
            f.tick(6)
            f.runQueued()
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_aim"
            f.models().none { it.contains("_fire_") } shouldBe true
            fire()
            f.heldSlot = 3
            f.tick(1)
            f.runQueued()
            f.observerHands().last() shouldBe f.real
            f.pendingTimers() shouldBe 0
            fire()
            val close = f.scopes.closeAsync()
            f.runCancelled()
            f.runQueued()
            close.join()
            f.observerHands().last() shouldBe f.real
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
            f.pendingTimers() shouldBe 0
        }
    }

    "reload keeps the original cue timeline and sends at most twenty representative poses" {
        for (duration in 1..200) {
            val frames = (0 until duration).map { FirearmReloadAnimation.frame(it, duration) }
            frames.first() shouldBe if (duration == 1) 39 else 0
            frames.last() shouldBe 39
            frames.distinct().size shouldBe minOf(40, duration)
            frames shouldBe frames.sorted()
            val poses = frames.map(FirearmReloadAnimation::pose)
            poses.first() shouldBe frames.first()
            poses.last() shouldBe 39
            poses shouldBe poses.sorted()
            (poses.distinct().size <= minOf(20, duration)) shouldBe true
            frames.indices.all { kotlin.math.abs(frames[it] - poses[it]) <= 1 } shouldBe true
            if (duration >= 40) {
                poses.distinct() shouldBe listOf(0, 2, 3, 4, 5, 7, 10, 13, 16, 19, 22, 24, 26, 29, 31, 33, 34, 35, 37, 39)
            }
            if (duration >= 28) {
                frames.take(7) shouldBe (0..6).toList()
                frames.takeLast(7) shouldBe (33..39).toList()
            }
        }
    }

    "reload uses the eight animated sequences or the packed item's stable model at the same gameplay ticks" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.baseline()
            for (id in FirearmId.entries) {
                f.packets.clear()
                f.real = gunPacketItem(event = true, id = id)
                val prefix = "arc:event_sights/${expectedSight(id)}"
                val packed = id in PACKED_EVENT_SIGHTS
                val authoritativeBefore = f.real.copy()
                val duration = if (id == FirearmId.FIVE_SEVEN) 28 else 64
                val handle = f.scopes.animateReload(f.player, f.target.copy(firearm = id), duration) { true }
                f.scopes.isReloading(f.playerId) shouldBe true
                f.scopes.reloadProgress(f.playerId) shouldBe 0.0
                f.models().single() shouldBe if (packed) "${prefix}_raw" else "${prefix}_hip"
                f.scopes.isAiming(f.playerId) shouldBe false
                f.scopes.projectedZoom(f.playerId) shouldBe null
                f.tick(duration - 1)
                f.scopes.reloadProgress(f.playerId) shouldBe (duration - 1).toDouble() / duration
                val samples = (0 until duration).map {
                    FirearmReloadAnimation.pose(FirearmReloadAnimation.frame(it, duration))
                }.distinct()
                (f.models().size <= 20) shouldBe true
                f.models() shouldBe if (packed) listOf("${prefix}_raw") else samples.map {
                    if (it == 0 || it == 39) "${prefix}_hip" else "${prefix}_reload_${it.toString().padStart(2, '0')}"
                }
                f.tick(1)
                f.scopes.isReloading(f.playerId) shouldBe false
                f.scopes.reloadProgress(f.playerId) shouldBe null
                f.models().last() shouldBe expectedPose(expectedSight(id), "hip")
                f.pendingTimers() shouldBe 0
                handle.close()
                f.real shouldBe authoritativeBefore
                f.scopes.clear(f.playerId)
            }
        }
    }

    "reload sound accents follow the displayed sample and never stack on a short timer" {
        val unwanted = setOf(Sound.ITEM_CROSSBOW_LOADING_MIDDLE, Sound.ITEM_CROSSBOW_LOADING_END, Sound.BLOCK_IRON_TRAPDOOR_CLOSE)
        FirearmId.entries.flatMap(FirearmReloadAnimation::cues).none { it.sound in unwanted } shouldBe true
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            val accents = mutableListOf<Triple<Int, String, Float>>()
            every { f.player.playSound(f.player, any<Sound>(), SoundCategory.PLAYERS, any<Float>(), any<Float>()) } answers {
                accents += Triple(f.player.server.currentTick, f.models().last().substringAfter("vss_vintorez_"), arg<Float>(3))
            }
            f.scopes.animateReload(f.player, f.target, 28, sounds = true) { true }
            f.tick(28)
            accents shouldBe listOf(
                Triple(0, "hip", .7f), Triple(8, "reload_10", 1f), Triple(17, "reload_26", 1f), Triple(21, "reload_33", 1f),
            )
            accents.clear()
            f.scopes.animateReload(f.player, f.target, 1, sounds = true) { true }
            f.tick(1)
            accents shouldBe listOf(Triple(28, "hip", 1f))
            f.pendingTimers() shouldBe 0
        }
    }

    "an accepted reload plays one private handling cue attached to the player on its first frame" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            every { f.player.playSound(f.player, any<Sound>(), any<SoundCategory>(), any<Float>(), any<Float>()) } returns Unit
            f.scopes.animateReload(f.player, f.target, 42, sounds = true) { true }
            f.models().single() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.tick(4)
            verify(exactly = 1) {
                f.player.playSound(f.player, Sound.ITEM_ARMOR_EQUIP_LEATHER, SoundCategory.PLAYERS, .7f, 1.25f)
            }
        }
    }

    "reload uses the gameplay lease while ordinary aim authorization is temporarily false" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.baseline()
            f.scopeAuthorized = false
            var current = true
            f.scopes.animateReload(f.player, f.target, 42) { current }
            f.scopes.validate { _, _ -> false }
            f.tick(5)
            f.models().last().contains("_reload_") shouldBe true
            current = false
            f.real = PacketItemStack.builder().type(ItemTypes.GOLDEN_HOE).build()
            f.tick(1)
            f.pendingTimers() shouldBe 0
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
            f.runCancelled()
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
        }
    }

    "reload inventory projection preserves metadata and never covers a replacement item" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.scopes.animateReload(f.player, f.target.copy(matchId = null), 42) { true }
            f.tick(9)
            val held = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real)) as WrapperPlayServerSetPlayerInventory
            held.stack.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe f.models().last()
            held.stack.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe f.real.getComponent(ComponentTypes.CUSTOM_DATA)
            val replacement = PacketItemStack.builder().type(ItemTypes.DIAMOND).build()
            val updated = f.filter(WrapperPlayServerSetPlayerInventory(2, replacement)) as WrapperPlayServerSetPlayerInventory
            updated.stack shouldBe replacement
            val otherSlot = f.filter(WrapperPlayServerSetPlayerInventory(3, f.real)) as WrapperPlayServerSetPlayerInventory
            otherSlot.stack.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/g36_raw"
        }
    }

    "tracked and late observers receive reload mechanisms in a native two-handed pose then restore" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.baseline()
            f.tracked = true
            val original = f.real.copy()
            f.scopes.animateReload(f.player, f.target, 42) { true }
            fun shown() = (f.observerPackets.last() as WrapperPlayServerEntityEquipment).equipment.single().item
            shown().type shouldBe ItemTypes.CROSSBOW
            shown().getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.tick(20)
            shown().getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe f.models().last()
            val replay = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, f.real), Equipment(EquipmentSlot.OFF_HAND, f.real))),
                99, f.observerId) as WrapperPlayServerEntityEquipment
            replay.equipment[0].item shouldBe shown()
            replay.equipment[1].item shouldBe original
            val replacement = PacketItemStack.builder().type(ItemTypes.DIAMOND).build()
            val changed = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, replacement))), 99, f.observerId) as WrapperPlayServerEntityEquipment
            changed.equipment.single().item shouldBe replacement
            f.tick(21)
            shown().type shouldBe ItemTypes.CROSSBOW
            shown().modelKey() shouldBe "arc:event_sights/vss_vintorez_hip"
            f.tick(1)
            shown() shouldBe original
            f.real shouldBe original
            f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().forEach { it.stack.type shouldBe original.type }
            verify(exactly = 0) { f.observer.inventory }
        }
    }

    "cancelled queued observer reload frames cannot overwrite a newer aim pose" {
        ScopeFixture(queued = true).use { f ->
            f.real = gunPacketItem()
            f.baseline()
            f.tracked = true
            val old = f.scopes.animateReload(f.player, f.target, 42) { true }
            f.tick(8)
            f.scopes.cancelReload(f.playerId)
            f.scopes.toggle(f.player, f.target) shouldBe true
            old.close()
            f.tick(6)
            f.runCancelled()
            f.runQueued()
            val shown = f.observerPackets.filterIsInstance<WrapperPlayServerEntityEquipment>().map { it.equipment.single().item }
            shown.size shouldBe 1
            shown.single().getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_aim"
            f.scopes.clear(f.playerId)
            f.runQueued()
            (f.observerPackets.last() as WrapperPlayServerEntityEquipment).equipment.single().item shouldBe f.real
        }
    }

    "packed event models retain the original inventory and restore observers through reload" {
        for (id in PACKED_EVENT_SIGHTS.keys) ScopeFixture().use { f ->
            f.real = gunPacketItem(event = true, id = id)
            f.baseline()
            f.tracked = true
            val original = f.real.copy()
            val target = f.target.copy(firearm = id)
            val prefix = "arc:event_sights/${expectedSight(id)}_"
            fun shown() = (f.observerPackets.last() as WrapperPlayServerEntityEquipment).equipment.single().item
            fun observerModel() = shown().getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString()
            f.scopes.toggle(f.player, target) shouldBe true
            observerModel() shouldBe "${prefix}equip_aim"
            f.models().last() shouldBe "${prefix}equip_aim"
            f.tick(6)
            observerModel() shouldBe "${prefix}aim"
            f.models().last() shouldBe "${prefix}aim"

            f.scopes.animateReload(f.player, target, 42) { true }
            shown() shouldBe original
            f.models().last() shouldBe "${prefix}raw"
            f.tick(20)
            shown() shouldBe original
            val replay = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, f.real))), 99, f.observerId) as WrapperPlayServerEntityEquipment
            replay.equipment.single().item shouldBe shown()
            f.tick(21)
            shown() shouldBe original
            f.models().last() shouldBe "${prefix}raw"
            f.tick(1)
            shown() shouldBe original
            f.scopes.toggle(f.player, target) shouldBe true
            f.scopes.clear(f.playerId)
            shown() shouldBe original
            f.real shouldBe original
            f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().forEach {
                it.stack.type shouldBe original.type
                (it.stack.getComponent(ComponentTypes.ITEM_MODEL).orElse(null)?.modelLocation?.toString()?.contains("observer") == true) shouldBe false
            }
        }
    }

    "cancelled queued reload frames and old handles cannot overwrite a newer scope" {
        ScopeFixture(queued = true).use { f ->
            f.real = gunPacketItem()
            f.baseline()
            val old = f.scopes.animateReload(f.player, f.target, 42) { true }
            f.tick(5)
            f.scopes.cancelReload(f.playerId)
            f.scopes.toggle(f.player, f.target.copy(firearm = FirearmId.G36)) shouldBe true
            old.close()
            old.close()
            f.runCancelled()
            f.runQueued()
            f.models() shouldBe listOf("arc:event_sights/g36_equip_aim")
            f.scopes.cancelReload(f.playerId)
            f.tick(6)
            f.runQueued()
            f.models().last() shouldBe "arc:event_sights/g36_aim"
        }
    }

    "Creative manual reload remains cosmetic and a slot or death invalidation cleans up" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.gameMode = GameMode.CREATIVE
            f.scopes.animateReload(f.player, f.target.copy(matchId = null), 28) { true }
            f.tick(5)
            f.models().last().contains("_reload_") shouldBe true
            f.scopes.cancelReload(f.playerId)
            f.scopes.reloadProgress(f.playerId) shouldBe null
            f.pendingTimers() shouldBe 0
            f.scopes.hasViewmodel(f.playerId) shouldBe false
            f.scopes.animateReload(f.player, f.target.copy(matchId = null), 28) { true }
            f.heldSlot = 3
            f.tick(1)
            f.pendingTimers() shouldBe 0
            f.heldSlot = 2
            f.scopes.animateReload(f.player, f.target.copy(matchId = null), 28) { true }
            f.dead = true
            f.tick(1)
            f.pendingTimers() shouldBe 0
            f.scopes.hasViewmodel(f.playerId) shouldBe false
        }
    }

    "native swing suppression preserves item identity and metadata and leaves crossbows and other items alone" {
        ScopeFixture().use {
            val native = gunPacketItem()
            val model = ItemModel(ResourceLocation("arc:gold_guns/gold_g36"))
            native.setComponent(ComponentTypes.ITEM_MODEL, model)
            val data = native.getComponent(ComponentTypes.CUSTOM_DATA).get()
            val original = native.copy()
            val quiet = firearmWithoutSwing(native, ClientVersion.V_26_3.protocolVersion)
            quiet.type shouldBe native.type
            quiet.amount shouldBe native.amount
            quiet.getComponent(ComponentTypes.ITEM_MODEL).get() shouldBe model
            quiet.getComponent(ComponentTypes.CUSTOM_DATA).get() shouldBe data
            quiet.shouldSuppressSwing()
            native shouldBe original
            (firearmWithoutSwing(quiet, ClientVersion.V_26_3.protocolVersion) === quiet) shouldBe true
            (firearmWithoutSwing(native, ClientVersion.V_1_21_4.protocolVersion) === native) shouldBe true
            val crossbow = gunPacketItem(crossbow = true)
            (firearmWithoutSwing(crossbow, ClientVersion.V_26_3.protocolVersion) === crossbow) shouldBe true
            val vanilla = PacketItemStack.builder().type(ItemTypes.NETHERITE_SHOVEL).build()
            (firearmWithoutSwing(vanilla, ClientVersion.V_26_3.protocolVersion) === vanilla) shouldBe true
        }
    }

    "firearm slot packets round trip in the server schema even when the recipient uses another protocol" {
        ScopeFixture().use {
            val netty = PacketEvents.getAPI().nettyManager
            for ((version, client) in listOf(
                ServerVersion.V_1_21_11 to ClientVersion.V_26_3,
                ServerVersion.V_26_3 to ClientVersion.V_1_21_11,
            )) {
                val original = gunPacketItem(version = version.toClientVersion())
                val shown = firearmWithoutSwing(original, client.protocolVersion)
                val buffer = netty.byteBufAllocationOperator.buffer()
                try {
                    WrapperPlayServerSetSlot(2, 11, 38, shown).apply {
                        serverVersion = version
                        this.buffer = buffer
                        write()
                    }
                    val decoded = WrapperPlayServerSetSlot(0, 0, 0, PacketItemStack.EMPTY).apply {
                        serverVersion = version
                        this.buffer = buffer
                        read()
                    }
                    netty.byteBufOperator.readableBytes(buffer) shouldBe 0
                    decoded.slot shouldBe 38
                    decoded.item.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe original.getComponent(ComponentTypes.CUSTOM_DATA)
                    if (version == ServerVersion.V_1_21_11) {
                        decoded.item.getComponent(ComponentTypes.SWING_ANIMATION).get() shouldBe ItemSwingAnimation(ItemSwingAnimation.Type.NONE, 6)
                    } else decoded.item.shouldSuppressSwing()
                    (firearmWithoutSwing(decoded.item, client.protocolVersion) === decoded.item) shouldBe true
                } finally {
                    netty.byteBufOperator.release(buffer)
                }
            }
        }
    }

    "unscoped raw and event guns receive the component in inventory and cursor packets before first use" {
        ScopeFixture().use { f ->
            val cases = listOf(gunPacketItem(), gunPacketItem(event = true)).map { it to "arc:event_sights/g36_raw" } +
                listOf("gold_g3a3", "gold_vsk", "gold_beretta_arx200").map { id ->
                    gunPacketItem(vendor = "gold_guns:$id") to "arc:event_sights/packed/gold_guns/${id}_raw"
                }
            for ((native, idle) in cases) {
                val original = native.copy()
                val inventory = f.filter(WrapperPlayServerSetPlayerInventory(2, native)) as WrapperPlayServerSetPlayerInventory
                val slot = f.filter(WrapperPlayServerSetSlot(0, 11, 38, native)) as WrapperPlayServerSetSlot
                val window = f.filter(WrapperPlayServerWindowItems(2, 12, listOf(native), native)) as WrapperPlayServerWindowItems
                val cursor = f.filter(WrapperPlayServerSetCursorItem(native)) as WrapperPlayServerSetCursorItem
                listOf(inventory.stack, slot.item, window.items.single(), window.carriedItem.get(), cursor.stack).forEach { shown ->
                    shown.shouldSuppressSwing()
                    shown.modelKey() shouldBe idle
                    shown.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe native.getComponent(ComponentTypes.CUSTOM_DATA)
                    shown.type shouldBe native.type
                }
                native shouldBe original
                slot.stateId shouldBe 11
                window.stateId shouldBe 12
            }
            f.packets.isEmpty() shouldBe true
            f.pendingTimers() shouldBe 0
        }
    }

    "all 554 saved models project to 506 resources without changing originals or unprotecting old frames" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.CREATIVE
            val common = listOf("raw", "hip", "aim", "equip_hip", "equip_aim") +
                (1..3).flatMap { listOf("fire_raw_$it", "fire_hip_$it", "fire_aim_$it") }
            val animated = common + listOf("raise_1", "raise_2", "raise_3") +
                (0..39).map { "reload_${it.toString().padStart(2, '0')}" }
            val cases = buildMap {
                for (id in FirearmId.entries - PACKED_EVENT_SIGHTS.keys) for (pose in animated) {
                    val family = expectedSight(id)
                    val display = if (pose.startsWith("raise_") || pose == "reload_00" || pose == "reload_39") "hip" else pose
                    put("arc:event_sights/${family}_$pose", "arc:event_sights/${family}_$display")
                }
                for (identity in packedFirearms.filterValues { !it.animated }.keys) for (pose in common) {
                    val family = "packed/${identity.replace(':', '/')}"
                    put("arc:event_sights/${family}_$pose", expectedPose(family, pose))
                }
            }
            cases.size shouldBe 554
            val originals = cases.keys.map { model -> gunPacketItem(crossbow = true).also {
                it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation(model)))
            } }
            val cursor = originals.first { it.modelKey().endsWith("_raise_1") }
            val window = f.filter(WrapperPlayServerWindowItems(0, 7, originals, cursor)) as WrapperPlayServerWindowItems
            val displayed = window.items.map { it.modelKey() }
            displayed shouldBe cases.values.toList()
            displayed.distinct().size shouldBe 506
            window.carriedItem.get().modelKey() shouldBe cases.getValue(cursor.modelKey())
            originals.map { it.modelKey() } shouldBe cases.keys.toList()
            val echo = mockk<ItemStack>()
            every { echo.isEmpty } returns false
            var model = ""
            every { echo.itemMeta.itemModel } answers { org.bukkit.NamespacedKey("arc", model.substringAfter(':')) }
            for ((original, projected) in originals.zip(window.items)) {
                model = original.modelKey()
                isScopeViewmodelItem(echo) shouldBe !model.endsWith("_raw")
                (projected === original) shouldBe (model == projected.modelKey())
                (firearmClientItem(projected, ClientVersion.V_26_3.protocolVersion) === projected) shouldBe true
            }
            val hands = listOf(cursor, originals.first { it.modelKey().endsWith("gold_g3a3_fire_raw_2") })
            val remote = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, hands[0]), Equipment(EquipmentSlot.OFF_HAND, hands[1]))),
                99, f.observerId) as WrapperPlayServerEntityEquipment
            remote.equipment.map { it.item.modelKey() } shouldBe hands.map { cases.getValue(it.modelKey()) }
            verify(exactly = 0) { f.inventory.setItemInMainHand(any()) }
        }
    }

    "saved creative models are remapped only on outgoing copies for the holder and observers" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.CREATIVE
            val retired = "voxelspawns_megaflintlocks"
            val variants = listOf("vs_pistol3", "vs_pistol_multi", "vs_rifle", "vs_rifle_bayonet", "vs_rifle_3",
                "vs_rifle_epic", "vs_rifle_magic", "vs_rifle_magic2", "vs_rifle_magic3", "vs_rifle_magic4",
                "vs_rifle_alchemy", "vs_rifle_alchemy2", "vs_rifle_alchemy3", "vs_rifle_alchemy4", "vs_rifle_alchemy5",
                "vs_snipe", "vs_snipe_epic")
            fun saved(key: String) = gunPacketItem(crossbow = true, vendor = "$retired:vs_pistol3").also {
                it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation(key)))
            }
            val cases = PACKED_EVENT_SIGHTS.keys.associate { id ->
                "arc:event_sights/${id.name.lowercase()}_raw" to "arc:event_sights/${expectedSight(id)}_raw"
            } + variants.associate { packedSightModel("$retired:$it", "raw") to "minecraft:crossbow" }
            val originals = cases.keys.map(::saved)
            val window = f.filter(WrapperPlayServerWindowItems(0, 7, originals, originals.first())) as WrapperPlayServerWindowItems
            window.items.map { it.modelKey() } shouldBe cases.values.toList()
            window.carriedItem.get().modelKey() shouldBe cases.values.first()
            for ((original, displayed) in originals.zip(window.items)) {
                displayed.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe original.getComponent(ComponentTypes.CUSTOM_DATA)
                displayed.getComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS) shouldBe original.getComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS)
                displayed.type shouldBe original.type
            }
            val remote = f.filter(WrapperPlayServerEntityEquipment(f.entityId,
                listOf(Equipment(EquipmentSlot.MAIN_HAND, originals.first()), Equipment(EquipmentSlot.OFF_HAND, originals.last()))),
                99, f.observerId) as WrapperPlayServerEntityEquipment
            remote.equipment.map { it.item.modelKey() } shouldBe listOf(cases.values.first(), "minecraft:crossbow")
            originals.map { it.modelKey() } shouldBe cases.keys.toList()
            for (key in listOf("operator:event_sights/flintlock_raw", "arc:event_sights/g36_raw",
                "arc:event_sights/packed/gold_guns/gold_g3a3_raw", "arc:event_sights/packed/other/vs_rifle_raw")) {
                val custom = saved(key)
                (firearmClientItem(custom, ClientVersion.V_26_3.protocolVersion) === custom) shouldBe true
            }
            verify(exactly = 0) { f.inventory.setItemInMainHand(any()) }
        }
    }

    "native world items use the event model without reviving retired vendor items" {
        ScopeFixture().use { f ->
            val protocol = ClientVersion.V_26_3.protocolVersion
            for (id in PACKED_EVENT_SIGHTS.keys) {
                val held = gunPacketItem(vendor = "retired:old_item")
                val data = held.getComponent(ComponentTypes.CUSTOM_DATA).get()
                data.getCompoundTagOrThrow("PublicBukkitValues").setTag("arcevents:world_firearm", NBTString(id.name))
                f.real = held
                firearmClientItem(held, protocol) shouldBe held
                f.scopes.animateShot(f.player, id)
                f.models().isEmpty() shouldBe true
                data.removeTag("itemsadder")
                val prefix = "arc:event_sights/${expectedSight(id)}"
                firearmClientItem(held, protocol).modelKey() shouldBe "${prefix}_raw"
                f.scopes.animateShot(f.player, id)
                f.tick(3)
                f.models() shouldBe listOf("fire_raw_1", "fire_raw_2", "fire_raw_3", "raw").map { expectedPose(expectedSight(id), it) }
                f.packets.clear()
            }
        }
    }

    "raw aliases preserve native state and custom models through repeated client projection" {
        ScopeFixture().use {
            val protocol = ClientVersion.V_26_3.protocolVersion
            for (id in FirearmId.entries) {
                val native = gunPacketItem(event = true)
                native.getComponent(ComponentTypes.CUSTOM_DATA).get().getCompoundTagOrNull("PublicBukkitValues")!!
                    .setTag("arcevents:firearm", NBTString(id.name))
                val displayed = firearmClientItem(native, protocol)
                displayed.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe
                    "arc:event_sights/${expectedSight(id)}_raw"
                displayed.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe native.getComponent(ComponentTypes.CUSTOM_DATA)
                displayed.type shouldBe native.type
                displayed.amount shouldBe native.amount
                (firearmClientItem(displayed, protocol) === displayed) shouldBe true
                (firearmClientItem(native, ClientVersion.V_1_21_4.protocolVersion) === native) shouldBe true
            }
            val crossbow = gunPacketItem(event = true, crossbow = true, id = FirearmId.FLINTLOCK)
            crossbow.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(crossbow.type.name))
            val displayed = firearmClientItem(crossbow, protocol)
            displayed.type shouldBe ItemTypes.CROSSBOW
            displayed.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/packed/gold_guns/gold_g3a3_raw"
            displayed.getComponent(ComponentTypes.ATTACK_ANIMATION) shouldBe crossbow.getComponent(ComponentTypes.ATTACK_ANIMATION)
            displayed.getComponent(ComponentTypes.INTERACT_ANIMATION) shouldBe crossbow.getComponent(ComponentTypes.INTERACT_ANIMATION)
            displayed.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe crossbow.getComponent(ComponentTypes.CUSTOM_DATA)
            (firearmClientItem(displayed, protocol) === displayed) shouldBe true
            val custom = gunPacketItem()
            val model = ItemModel(ResourceLocation("operator:custom_gun"))
            custom.setComponent(ComponentTypes.ITEM_MODEL, model)
            firearmClientItem(custom, protocol).getComponent(ComponentTypes.ITEM_MODEL).get() shouldBe model
            for (modelData in listOf(null, 0)) {
                val fallback = gunPacketItem(event = true)
                if (modelData == null) fallback.unsetComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS)
                else fallback.setComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS, ItemCustomModelData(modelData))
                val shown = firearmClientItem(fallback, protocol)
                shown.getComponent(ComponentTypes.ITEM_MODEL) shouldBe fallback.getComponent(ComponentTypes.ITEM_MODEL)
                shown.getComponent(ComponentTypes.CUSTOM_DATA) shouldBe fallback.getComponent(ComponentTypes.CUSTOM_DATA)
                shown.shouldSuppressSwing()
            }
            val unrelated = PacketItemStack.builder().type(ItemTypes.PAPER).build()
            (firearmClientItem(unrelated, protocol) === unrelated) shouldBe true
        }
    }

    "aimed silent sends and ordinary clear retain suppression while close restores authoritative inventory" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem()
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.tick(6)
            f.scopes.clear(f.playerId)
            f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().forEach {
                it.stack.shouldSuppressSwing()
            }
            f.scopes.toggle(f.player, f.target)
            f.scopes.closeAsync().join()
            f.inventoryRefreshes shouldBe 1
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
            val afterClose = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real)) as WrapperPlayServerSetPlayerInventory
            afterClose.stack shouldBe f.real
        }
    }

    "aiming restores the latest native abilities and current held item without ever replacing a helmet" {
        ScopeFixture().use { f ->
            val original = ScopeAbilities(false, false, false, false, .05f, .1f)
            f.baseline(original)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.tick(6)
            f.scopes.zoom(f.playerId) shouldBe 3f
            ScopeAbilities.read(f.packets.first() as WrapperPlayServerPlayerAbilities) shouldBe original.copy(walkingSpeed = -.3f)
            val latest = ScopeAbilities(true, true, true, false, .08f, .2f)
            f.native = latest
            val update = latest.packet()
            f.scopes.rewriteAbilities(f.playerId, f.entityId, update)
            ScopeAbilities.read(update) shouldBe latest.copy(walkingSpeed = -.6f)
            f.real = PacketItemStack.builder().type(ItemTypes.GOLDEN_HOE).build()
            f.scopes.clear(f.playerId)
            ScopeAbilities.read(f.packets[f.packets.lastIndex - 1] as WrapperPlayServerPlayerAbilities) shouldBe latest
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
            f.scopes.zoom(f.playerId) shouldBe null
            f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().any { it.slot == 39 } shouldBe false
            verify(exactly = 0) { f.player.walkSpeed = any() }
            verify(exactly = 0) { f.inventory.helmet }
            verify(exactly = 0) { f.inventory.setHelmet(any()) }
        }
    }

    "match sights work for Creative and online players present before plugin activation" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.CREATIVE
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.models().single() shouldBe "arc:event_sights/vss_vintorez_equip_aim"
            val native = ScopeAbilities(true, true, true, true, .05f, .1f)
            f.native = native
            val packet = native.packet()
            f.scopes.rewriteAbilities(f.playerId, f.entityId, packet)
            ScopeAbilities.read(packet) shouldBe native.copy(walkingSpeed = -.3f)
            f.scopes.projectedZoom(f.playerId) shouldBe 3f
        }
        ScopeFixture(protocol = ClientVersion.V_1_21_2.protocolVersion).use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target.copy(matchId = null)) shouldBe false
        }
    }

    "creative preview works without a baseline and preserves native creative flags when abilities arrive" {
        ScopeFixture().use { f ->
            f.gameMode = GameMode.CREATIVE
            val preview = f.target.copy(matchId = null)
            f.scopes.toggle(f.player, preview) shouldBe true
            f.scopes.isPreview(f.playerId) shouldBe true
            f.tick(6)
            f.packets.any { it is WrapperPlayServerPlayerAbilities } shouldBe false
            val native = ScopeAbilities(true, true, true, true, .09f, .1f)
            f.native = native
            val packet = native.packet()
            f.scopes.rewriteAbilities(f.playerId, f.entityId, packet)
            ScopeAbilities.read(packet) shouldBe native.copy(walkingSpeed = -.3f)
            f.scopes.clear(f.playerId)
            ScopeAbilities.read(f.packets[f.packets.lastIndex - 1] as WrapperPlayServerPlayerAbilities) shouldBe native
            verify(exactly = 0) { f.player.gameMode = any() }
            verify(exactly = 0) { f.player.walkSpeed = any() }
        }
    }

    "all twelve weapons send native transition and stable endpoints without intermediate pose packets" {
        ScopeFixture().use { f ->
            f.baseline()
            for (id in FirearmId.entries) {
                f.packets.clear()
                f.scopes.toggle(f.player, f.target.copy(firearm = id)) shouldBe true
                f.models() shouldBe listOf("arc:event_sights/${expectedSight(id)}_equip_aim")
                f.tick(6)
                f.models() shouldBe listOf("equip_aim", "aim").map { "arc:event_sights/${expectedSight(id)}_$it" }
                firearmScopeZoom(id) shouldBe when (id) {
                    FirearmId.VSS_VINTOREZ -> 3f
                    FirearmId.MCMILLAN -> 5f
                    FirearmId.AEK_971, FirearmId.RPL_20, FirearmId.VEPR_12 -> 1.35f
                    else -> 1.15f
                }
                f.scopes.clear(f.playerId)
            }
        }
    }

    "expanded vendor guns retain their own model through raw projection aim and reload" {
        ScopeFixture().use { f ->
            f.baseline()
            val identity = "gold_guns:gold_beretta_arx200"
            val native = PacketItemStack.builder().type(ItemTypes.PAPER).build().also { item ->
                val data = NBTCompound()
                data.setTag("itemsadder", NBTCompound().also {
                    it.setTag("namespace", NBTString("gold_guns"))
                    it.setTag("id", NBTString("gold_beretta_arx200"))
                })
                item.setComponent(ComponentTypes.CUSTOM_DATA, data)
            }
            f.real = native
            val idle = "arc:event_sights/packed/gold_guns/gold_beretta_arx200_raw"
            val protocol = ClientVersion.V_26_3.protocolVersion
            val projected = firearmClientItem(native, protocol)
            projected.modelKey() shouldBe idle
            (firearmClientItem(projected, protocol) === projected) shouldBe true
            (firearmClientItem(native, ClientVersion.V_1_21_4.protocolVersion) === native) shouldBe true
            val custom = native.copy().also {
                it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation("test:custom")))
            }
            firearmClientItem(custom, protocol).modelKey() shouldBe "test:custom"
            val target = requireNotNull(packedScopeTarget(identity, f.target.heldSlot))
            f.scopes.toggle(f.player, target) shouldBe true
            f.tick(6)
            val aimed = f.filter(WrapperPlayServerSetPlayerInventory(target.heldSlot, native)) as WrapperPlayServerSetPlayerInventory
            aimed.stack.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe
                "arc:event_sights/packed/gold_guns/gold_beretta_arx200_aim"
            f.scopes.hasViewmodel(f.playerId) shouldBe true
            f.scopes.animateReload(f.player, target, 10, false) { true }.use {
                f.tick(2)
                f.scopes.reloadProgress(f.playerId) shouldBe .2
                val reloading = f.filter(WrapperPlayServerSetPlayerInventory(target.heldSlot, native)) as WrapperPlayServerSetPlayerInventory
                reloading.stack.modelKey() shouldBe idle
            }
        }
    }

    "native Apocalypse items keep their own packet identity before the first scope toggle" {
        ScopeFixture().use {
            val native = gunPacketItem().also { item ->
                val data = NBTCompound()
                data.setTag("PublicBukkitValues", NBTCompound().also {
                    it.setTag("arcevents:world_firearm", NBTString("RPL_20"))
                    it.setTag("arcevents:apocalypse_source_gun", NBTString("tacz:m249"))
                })
                item.setComponent(ComponentTypes.CUSTOM_DATA, data)
            }
            firearmClientItem(native, ClientVersion.V_26_3.protocolVersion)
                .getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/rpl_20_raw"
        }
    }

    "rapid lower then raise cancels old settling and retains the newest native transition" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.tick(2)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.models().last().endsWith("equip_hip") shouldBe true
            f.tick(1)
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.runCancelled()
            f.tick(5)
            f.models().map { it.substringAfter("vss_vintorez_") } shouldBe listOf("equip_aim", "equip_hip", "equip_aim")
            f.tick(1)
            f.models().last().endsWith("vss_vintorez_aim") shouldBe true
            f.scopes.zoom(f.playerId) shouldBe 3f
            f.scopes.toggle(f.player, f.target)
            f.tick(6)
            f.models().takeLast(2).map { it.substringAfter("vss_vintorez_") } shouldBe listOf("equip_hip", "hip")
            f.scopes.zoom(f.playerId) shouldBe null
            f.scopes.isAiming(f.playerId) shouldBe false
            val native = ScopeAbilities(false, false, false, false, .05f, .1f).packet()
            f.scopes.rewriteAbilities(f.playerId, f.entityId, native)
            native.fovModifier shouldBe .1f
            val hip = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real)) as WrapperPlayServerSetPlayerInventory
            hip.stack.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_hip"
        }
    }

    "two immediate RMB presses return to hip and a third press cannot be cleared by the cancelled raise" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.scopes.toggle(f.player, f.target)
            f.scopes.zoom(f.playerId) shouldBe null
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_equip_hip"
            f.scopes.toggle(f.player, f.target)
            f.runCancelled()
            f.tick(6)
            f.scopes.zoom(f.playerId) shouldBe 3f
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_aim"
        }
    }

    "settled ammo and custom data updates retain the stable model without reentering equip animation" {
        ScopeFixture().use { f ->
            f.real = gunPacketItem(event = true, id = f.target.firearm)
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.tick(6)
            val native = firearmClientItem(gunPacketItem(event = true, id = f.target.firearm, rounds = 6),
                ClientVersion.V_26_3.protocolVersion).also { it.amount = 2 }
            val data = native.getComponent(ComponentTypes.CUSTOM_DATA).get()
            val originalModel = native.getComponent(ComponentTypes.ITEM_MODEL)
            val update = f.filter(WrapperPlayServerSetPlayerInventory(2, native)) as WrapperPlayServerSetPlayerInventory
            update.stack.amount shouldBe 2
            update.stack.getComponent(ComponentTypes.CUSTOM_DATA).get() shouldBe data
            update.stack.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_aim"
            native.getComponent(ComponentTypes.ITEM_MODEL) shouldBe originalModel
            val slot = f.filter(WrapperPlayServerSetSlot(0, 11, 38, native)) as WrapperPlayServerSetSlot
            slot.item.getComponent(ComponentTypes.CUSTOM_DATA).get() shouldBe data
            slot.stateId shouldBe 11
            val items = List(46) { native }
            val full = f.filter(WrapperPlayServerWindowItems(0, 12, items, native)) as WrapperPlayServerWindowItems
            full.items[38].getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_aim"
            full.items[5] shouldBe native
            val other = f.filter(WrapperPlayServerSetSlot(2, 13, 38, native)) as WrapperPlayServerSetSlot
            other.item shouldBe native
        }
    }

    "invalidation restores immediately and no delayed frame reaches an old slot or new scope" {
        ScopeFixture(queued = true).use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.runQueued()
            f.packets.clear()
            f.scopes.clear(f.playerId)
            f.scopes.toggle(f.player, f.target.copy(firearm = FirearmId.G36, heldSlot = 4))
            f.runCancelled()
            f.tick(6)
            f.runQueued()
            val slots = f.packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>()
            slots.first().slot shouldBe 2
            slots.first().stack shouldBe f.real
            slots.drop(1).all { it.slot == 4 } shouldBe true
            f.models().last() shouldBe "arc:event_sights/g36_aim"
            f.scopes.zoom(f.playerId) shouldBe 1.15f
        }
    }

    "old connection packets and disconnect never replace the new baseline or clear its sight" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.scopes.clear(f.playerId)
            val oldId = f.entityId
            f.entityId = 8
            val current = ScopeAbilities(true, false, true, false, .08f, .2f)
            f.baseline(current)
            f.scopes.toggle(f.player, f.target.copy(firearm = FirearmId.AEK_971)) shouldBe true
            val oldPacket = ScopeAbilities(false, false, false, false, .03f, .4f).packet()
            f.scopes.rewriteAbilities(f.playerId, oldId, oldPacket)
            oldPacket.fovModifier shouldBe .4f
            val oldItem = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real), oldId) as WrapperPlayServerSetPlayerInventory
            oldItem.stack.getComponent(ComponentTypes.ITEM_MODEL) shouldBe f.real.getComponent(ComponentTypes.ITEM_MODEL)
            f.scopes.onUserDisconnect(UserDisconnectEvent(mockk<User> {
                every { uuid } returns f.playerId
                every { entityId } returns oldId
            }))
            f.tick(6)
            f.scopes.zoom(f.playerId) shouldBe 1.35f
            f.packets.clear()
            f.scopes.clear(f.playerId)
            ScopeAbilities.read(f.packets.first() as WrapperPlayServerPlayerAbilities) shouldBe current
        }
    }

    "login packets and disconnects with a null UUID do not touch scope state" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            val user = mockk<User> { every { uuid } returns null }
            val event = mockk<PacketSendEvent>(relaxed = true) {
                every { this@mockk.user } returns user
                every { packetType } returns PacketType.Play.Server.PLAYER_ABILITIES
            }
            f.scopes.onPacketSend(event)
            f.scopes.onUserDisconnect(UserDisconnectEvent(user))
            f.scopes.zoom(f.playerId) shouldBe 3f
            verify(exactly = 0) { event.markForReEncode(any()) }
        }
    }

    "shutdown cancels settling and waits for accepted restore packets before completing" {
        ScopeFixture(queued = true).use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            val close = f.scopes.closeAsync()
            close.isDone shouldBe false
            f.tick(6)
            f.runCancelled()
            f.runQueued()
            close.join()
            f.packets.size shouldBe 2
            ScopeAbilities.read(f.packets.first() as WrapperPlayServerPlayerAbilities).walkingSpeed shouldBe .1f
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack shouldBe f.real
            f.scopes.toggle(f.player, f.target) shouldBe false
        }
    }

    "shutdown owns the scheduled handle even after a network disconnect removed its active scope" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target)
            f.pendingTimers() shouldBe 1
            f.scopes.onUserDisconnect(UserDisconnectEvent(mockk<User> {
                every { uuid } returns f.playerId
                every { entityId } returns f.entityId
            }))
            val count = f.packets.size
            f.scopes.closeAsync().join()
            f.pendingTimers() shouldBe 0
            f.runCancelled()
            f.tick(6)
            f.packets.size shouldBe count
        }
    }
    "accepted flight toggles refresh stale flags at zoom entry lower and invalidation" {
        ScopeFixture().use { f ->
            f.baseline(ScopeAbilities(false, false, true, false, .05f, .1f))
            // A double-space flight toggle is accepted without an outbound abilities packet.
            f.native = f.native.copy(flying = true, flySpeed = .08f)
            f.scopes.toggle(f.player, f.target) shouldBe true
            ScopeAbilities.read(f.packets.first() as WrapperPlayServerPlayerAbilities) shouldBe f.native.copy(walkingSpeed = -.3f)
            f.scopes.toggle(f.player, f.target)
            ScopeAbilities.read(f.packets[f.packets.lastIndex - 1] as WrapperPlayServerPlayerAbilities) shouldBe f.native
            f.scopes.toggle(f.player, f.target)
            f.native = f.native.copy(flying = false, flightAllowed = false)
            f.scopes.clear(f.playerId)
            ScopeAbilities.read(f.packets[f.packets.lastIndex - 1] as WrapperPlayServerPlayerAbilities) shouldBe f.native
            verify(exactly = 0) { f.player.isFlying = any() }
            verify(exactly = 0) { f.player.allowFlight = any() }
            verify(exactly = 0) { f.player.flySpeed = any() }
            verify(exactly = 0) { f.player.walkSpeed = any() }
        }
    }

    "observers see a charged gun pose without inventory writes and late equipment updates keep the pose" {
        ScopeFixture().use { f ->
            f.baseline()
            f.tracked = true
            f.real = firearmClientItem(gunPacketItem(event = true, id = f.target.firearm), ClientVersion.V_26_3.protocolVersion)
            val original = f.real.copy()
            f.scopes.toggle(f.player, f.target)
            val pose = f.observerPackets.single() as WrapperPlayServerEntityEquipment
            pose.entityId shouldBe f.entityId
            pose.equipment.single().item.type shouldBe ItemTypes.CROSSBOW
            pose.equipment.single().item.getComponent(ComponentTypes.CHARGED_PROJECTILES).get().items.size shouldBe 1
            pose.equipment.single().item.getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString() shouldBe "arc:event_sights/vss_vintorez_equip_aim"
            f.real shouldBe original
            (f.packets.last() as WrapperPlayServerSetPlayerInventory).stack.type shouldBe original.type
            val native = WrapperPlayServerEntityEquipment(f.entityId, listOf(Equipment(EquipmentSlot.MAIN_HAND, f.real), Equipment(EquipmentSlot.OFF_HAND, f.real)))
            val replay = f.filter(native, 99, f.observerId) as WrapperPlayServerEntityEquipment
            replay.equipment[0].item.type shouldBe ItemTypes.CROSSBOW
            replay.equipment[1].item shouldBe original
            // An observer's own slots and other entities are independent of the shooter's aim.
            val inventory = f.filter(WrapperPlayServerSetPlayerInventory(2, f.real), 99, f.observerId) as WrapperPlayServerSetPlayerInventory
            inventory.stack shouldBe original
            f.scopes.toggle(f.player, f.target)
            (f.observerPackets.last() as WrapperPlayServerEntityEquipment).equipment.single().item shouldBe original
            f.scopes.toggle(f.player, f.target)
            f.scopes.clear(f.playerId)
            (f.observerPackets.last() as WrapperPlayServerEntityEquipment).equipment.single().item shouldBe original
            verify(exactly = 0) { f.observer.inventory }
        }
    }

    "native equip aliases remain presentation items rejected by the creative inventory boundary" {
        for (suffix in listOf("equip_aim", "equip_hip")) {
            val item = mockk<ItemStack>()
            every { item.isEmpty } returns false
            every { item.itemMeta.itemModel } returns org.bukkit.NamespacedKey("arc", "event_sights/vss_vintorez_$suffix")
            isScopeViewmodelItem(item) shouldBe true
        }
        for (weapon in PACKED_EVENT_SIGHTS.values) {
            for (suffix in listOf("equip_aim", "equip_hip", "aim", "hip")) {
                val item = mockk<ItemStack>()
                every { item.isEmpty } returns false
                every { item.itemMeta.itemModel } returns org.bukkit.NamespacedKey("arc", "event_sights/packed/gold_guns/${weapon}_$suffix")
                isScopeViewmodelItem(item) shouldBe true
            }
        }
    }

    "stable raw vendor aliases remain movable through the creative inventory boundary" {
        val raw = FirearmId.entries.map { "event_sights/${expectedSight(it)}_raw" }.toSet() +
            packedFirearms.filterValues { !it.animated }.keys.map { packedSightModel(it, "raw").substringAfter(':') }
        raw.size shouldBe 15
        for (key in raw) {
            val item = mockk<ItemStack>()
            every { item.isEmpty } returns false
            every { item.itemMeta.itemModel } returns org.bukkit.NamespacedKey("arc", key)
            isScopeViewmodelItem(item) shouldBe false
        }
    }

    "VSS keeps its zoom and model with no laser work while the setting is disabled" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target) shouldBe true
            f.pendingTimers() shouldBe 1
            f.tick(6)
            f.pendingTimers() shouldBe 0
            f.scopes.zoom(f.playerId) shouldBe 3f
            f.models().last() shouldBe "arc:event_sights/vss_vintorez_aim"
            verify(exactly = 0) { f.laser.update() }
        }
    }

    "laser reload reconciles an already aimed VSS each tick without rebuilding its scope" {
        ScopeFixture().use { f ->
            f.baseline()
            f.scopes.toggle(f.player, f.target.copy(firearm = FirearmId.G36))
            f.laserEnabled = true
            f.scopes.validate { _, _ -> true }
            f.tick(6)
            f.pendingTimers() shouldBe 0
            verify(exactly = 0) { f.laser.update() }
            f.scopes.toggle(f.player, f.target)
            f.pendingTimers() shouldBe 2
            f.tick(1)
            verify(exactly = 2) { f.laser.update() }
            f.laserEnabled = false
            f.scopes.validate { _, _ -> true }
            verify(exactly = 1) { f.laser.close() }
            f.tick(5)
            f.pendingTimers() shouldBe 0
            f.scopes.isAiming(f.playerId) shouldBe true
            f.laserEnabled = true
            f.scopes.validate { _, _ -> true }
            f.pendingTimers() shouldBe 1
            f.tick(1)
            verify(exactly = 4) { f.laser.update() }
            f.worldId = UUID.randomUUID()
            f.tick(1)
            f.pendingTimers() shouldBe 0
            f.scopes.isAiming(f.playerId) shouldBe false
            verify(exactly = 2) { f.laser.close() }
        }
    }

})

private fun PacketItemStack.modelKey() = getComponent(ComponentTypes.ITEM_MODEL).get().modelLocation.toString()

private val PACKED_EVENT_SIGHTS = mapOf(
    FirearmId.FLINTLOCK to "gold_g3a3",
    FirearmId.REVOLVER to "gold_beretta_arx200",
    FirearmId.HAND_CANNON to "gold_m79",
    FirearmId.DOUBLE_BARREL to "gold_toz_34",
)

private fun expectedSight(id: FirearmId) = PACKED_EVENT_SIGHTS[id]?.let { "packed/gold_guns/$it" } ?: id.name.lowercase()

private fun expectedPose(family: String, pose: String): String {
    val frame = when (family) {
        "packed/gold_guns/gold_g3a3", "packed/gold_guns/gold_toz_34" ->
            if (pose == "hip") "raw" else pose.replace("fire_raw_", "fire_hip_")
        else -> pose
    }
    return "arc:event_sights/${family}_$frame"
}

private fun PacketItemStack.shouldSuppressSwing() {
    val quiet = ItemSwingAnimation(ItemSwingAnimation.Type.NONE, 6)
    getComponent(ComponentTypes.ATTACK_ANIMATION).get() shouldBe quiet
    getComponent(ComponentTypes.INTERACT_ANIMATION).get() shouldBe quiet
    components.patches.containsKey(ComponentTypes.SWING_ANIMATION) shouldBe false
}

private fun gunPacketItem(
    event: Boolean = false, crossbow: Boolean = false, id: FirearmId = FirearmId.G36, rounds: Int = 7,
    match: String = "match", vendor: String = "gold_guns:gold_g36",
    version: ClientVersion = ClientVersion.V_26_3,
): PacketItemStack {
    val data = NBTCompound()
    if (event) {
        data.setTag("PublicBukkitValues", NBTCompound().also {
            it.setTag("arcevents:event_item", NBTString("FIREARM"))
            it.setTag("arcevents:firearm", NBTString(id.name))
            it.setTag("arcevents:match_id", NBTString(match))
            it.setTag("arcevents:loaded_rounds", NBTInt(rounds))
        })
    } else {
        data.setTag("itemsadder", NBTCompound().also {
            it.setTag("namespace", NBTString(vendor.substringBefore(':')))
            it.setTag("id", NBTString(vendor.substringAfter(':')))
        })
        data.setTag("PublicBukkitValues", NBTCompound().also { it.setTag("arcevents:world_loaded_rounds", NBTInt(rounds)) })
    }
    return PacketItemStack.builder().version(version).type(if (crossbow) ItemTypes.CROSSBOW else ItemTypes.PAPER).amount(1).build().also {
        it.setComponent(ComponentTypes.CUSTOM_DATA, data)
        it.setComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS, ItemCustomModelData(if (crossbow) 2100101 else 2100003))
    }
}

private class ScopeFixture(private val queued: Boolean = false, protocol: Int = ClientVersion.V_26_3.protocolVersion) : AutoCloseable {
    private val previousApi = PacketEvents.getAPI()
    init {
        PacketEvents.setAPI(object : PacketEventsAPI<Any>() {
            private val netty = NettyManagerImpl()
            override fun getServerManager() = ServerManager { ServerVersion.V_26_3 }
            override fun getNettyManager() = netty
            override fun getPlugin(): Any = this
            override fun getProtocolManager(): com.github.retrooper.packetevents.manager.protocol.ProtocolManager = error("No live protocol in codec test")
            override fun getPlayerManager(): com.github.retrooper.packetevents.manager.player.PlayerManager = error("No player manager in codec test")
            override fun getInjector(): com.github.retrooper.packetevents.injector.ChannelInjector = error("No channel injection in codec test")
            override fun load() = Unit
            override fun init() = Unit
            override fun terminate() = Unit
            override fun isLoaded() = true
            override fun isInitialized() = true
            override fun isTerminated() = false
        })
    }
    val playerId = UUID.randomUUID()
    var entityId = 7
    val target = FirearmScopeTarget("match", FirearmId.VSS_VINTOREZ, 2)
    val player = mockk<Player>()
    val inventory = mockk<PlayerInventory>(relaxed = true)
    var gameMode = GameMode.ADVENTURE
    var native = ScopeAbilities(false, false, false, false, .05f, .1f)
    var worldId = UUID.randomUUID()
    val observerId = UUID.randomUUID()
    val observer = mockk<Player>()
    var tracked = false
    val observerPackets = mutableListOf<PacketWrapper<*>>()
    val laser = mockk<TttScopeLaser>(relaxed = true)
    var laserEnabled = false
    var real = PacketItemStack.builder().type(ItemTypes.NETHERITE_SHOVEL).build()
    var inventoryRefreshes = 0
    var scopeAuthorized = true
    var heldSlot = 2
    var dead = false
    private val heldNative = mockk<ItemStack>()
    val packets = mutableListOf<PacketWrapper<*>>()
    private val queue = mutableListOf<() -> Unit>()
    private var now = 0L
    private val timers = mutableListOf<Timer>()
    val scopes: TttScopes

    private class Timer(override val id: Int, val due: Long, val action: () -> Unit) : ScheduledTask {
        override var isCancelled = false
        var ran = false
        override fun cancel() { isCancelled = true }
    }

    init {
        every { player.uniqueId } returns playerId
        every { player.server.currentTick } answers { now.toInt() }
        every { player.isOnline } returns true
        every { player.isDead } answers { dead }
        every { player.gameMode } answers { gameMode }
        every { player.inventory } returns inventory
        every { player.world.uid } answers { worldId }
        every { player.isFlying } answers { native.flying }
        every { player.allowFlight } answers { native.flightAllowed }
        every { player.flySpeed } answers { native.flySpeed * 2 }
        every { player.walkSpeed } answers { native.walkingSpeed * 2 }
        every { observer.uniqueId } returns observerId
        every { observer.canSee(player) } returns true
        every { inventory.itemInMainHand } returns heldNative
        every { inventory.heldItemSlot } answers { heldSlot }
        every { inventory.getItem(any<Int>()) } returns heldNative
        val execute: (() -> Unit) -> CompletableFuture<Unit> = { action ->
            val completion = CompletableFuture<Unit>()
            val run = { action(); completion.complete(Unit); Unit }
            if (queued) queue += run else run()
            completion
        }
        scopes = TttScopes({ recipient ->
            if (recipient === observer) ScopeConnection(99, protocol, observerPackets::add, execute)
            else ScopeConnection(entityId, protocol, packets::add, execute)
        }, { real }, authorized = { _, _ -> scopeAuthorized }, schedule = { ticks, action ->
            (ticks in setOf(1L, 6L)) shouldBe true
            Timer(timers.size, now + ticks, action).also(timers::add)
        }, observers = { if (tracked) listOf(observer) else emptyList() }, createLaser = { laser }, laserEnabled = { laserEnabled },
            refreshInventories = { inventoryRefreshes++ })
    }

    fun baseline(value: ScopeAbilities = ScopeAbilities(false, false, false, false, .05f, .1f)) {
        native = value
        scopes.rewriteAbilities(playerId, entityId, value.packet())
    }

    fun models(): List<String> = packets.filterIsInstance<WrapperPlayServerSetPlayerInventory>().mapNotNull {
        it.stack.getComponent(ComponentTypes.ITEM_MODEL).orElse(null)?.modelLocation?.toString()?.takeIf { id -> id.startsWith("arc:event_sights/") }
    }

    fun observerHands() = observerPackets.filterIsInstance<WrapperPlayServerEntityEquipment>().map { it.equipment.single().item }

    fun filter(packet: PacketWrapper<*>, sourceEntityId: Int = entityId, recipientId: UUID = playerId): PacketWrapper<*> {
        var current = packet
        val event = mockk<PacketSendEvent>(relaxed = true)
        every { event.packetType } returns requireNotNull(packet.packetTypeData.packetType)
        every { event.user.uuid } returns recipientId
        every { event.user.entityId } returns sourceEntityId
        every { event.clientVersion } returns ClientVersion.V_26_3
        every { event.serverVersion } returns ServerVersion.V_26_3
        every { event.lastUsedWrapper } answers { current }
        every { event.lastUsedWrapper = any() } answers { current = firstArg() }
        scopes.onPacketSend(event)
        return current
    }

    fun tick(count: Int, beforeTimers: () -> Unit = {}) = repeat(count) {
        now++
        beforeTimers()
        timers.filter { !it.ran && !it.isCancelled && it.due <= now }.toList().forEach { timer -> timer.ran = true; timer.action() }
    }

    fun runCancelled() = timers.filter { it.isCancelled && !it.ran }.toList().forEach { it.ran = true; it.action() }
    fun pendingTimers(): Int = timers.count { !it.ran && !it.isCancelled }

    fun runQueued() {
        while (queue.isNotEmpty()) queue.removeAt(0).invoke()
    }

    override fun close() {
        val close = scopes.closeAsync()
        runQueued()
        close.join()
        PacketEvents.setAPI(previousApi)
    }
}
