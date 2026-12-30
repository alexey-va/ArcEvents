package ru.ruscrafting.events.paper

import com.destroystokyo.paper.entity.Pathfinder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.excludeRecords
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.event.entity.EntityMoveEvent
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeInstance
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.data.BlockData
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.event.entity.EntityTargetEvent
import org.bukkit.event.entity.EntityTargetLivingEntityEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.Vector
import org.bukkit.util.RayTraceResult
import org.bukkit.FluidCollisionMode
import org.mockbukkit.mockbukkit.block.BlockMock
import org.mockbukkit.mockbukkit.entity.ZombieMock
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.Tasks
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.TttFirearmCatalog
import ru.ruscrafting.events.domain.ZombieKind
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesOffer
import ru.ruscrafting.events.domain.ZombiesPhase
import ru.ruscrafting.events.domain.ZombiesRules
import ru.ruscrafting.events.domain.ZombiesStatus
import java.util.UUID
import java.util.function.Consumer

class ZombiesAdventureTest : StringSpec({
    "practice trace expires and drops a departing slot without exposing player identities" {
        withZombieController(multiplayer = true, builder = true) { f ->
            val guest = requireNotNull(f.teammate)
            every { f.player.ping } returns 342
            every { guest.ping } returns 40
            f.game.start()
            f.game.debugLatency("on")!!.contains("trace_ms=60000") shouldBe true
            repeat(3) { f.game.recordShot(f.player.uniqueId) }
            f.game.recordShot(UUID.randomUUID())
            f.game.tick()
            val status = f.game.debugLatency("status")!!
            status.contains("ping_ms=342 max_two_tick_gap_ms=0 slot=1") shouldBe true
            status.contains("ping_ms=40 max_two_tick_gap_ms=0 slot=2") shouldBe true
            status.contains(guest.name) shouldBe false
            status.contains(guest.uniqueId.toString()) shouldBe false
            status.lines().single { "slot=1 " in it }.contains("shots=3 ") shouldBe true
            status.lines().single { "slot=2 " in it }.contains("shots=0 ") shouldBe true
            f.game.tick()
            f.game.debugLatency("status")!!.contains("shots=3 ") shouldBe false
            f.now += 60_001
            f.game.debugLatency("status")!!.contains("trace_ms=0 ") shouldBe true
            f.game.debugLatency("on")
            f.game.debugLatency("off")!!.contains("trace_ms=0 ") shouldBe true
            f.game.disconnect(guest)
            f.game.debugLatency("status")!!.contains("slot=2") shouldBe false
            f.game.close()
            f.game.debugLatency("status")!!.contains("slot=") shouldBe false
        }
        withZombieController { f -> f.game.debugLatency("on") shouldBe null }
    }

    "walkers pursue and hit in the tunnel, then waves enter from the tunnel after the last survivor reaches the bunker" {
        withZombieController(multiplayer = true, builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            val game = f.game
            game.start()
            f.inventory[0]?.isEmpty shouldBe false
            f.inventory[1] shouldBe null
            val guest = requireNotNull(f.teammate)
            every { guest.location } returns f.at.clone().add(1.0, 0.0, 0.0)
            repeat(5) {
                f.now += 1_000
                f.at.yaw += 36f
                f.at.y += if (it % 2 == 0) .1 else -.1
                game.tick()
                game.tickEffects()
            }
            f.mobs.isEmpty() shouldBe true
            f.at.x += .7
            game.tick()
            val guards = f.mobs.associateWith { it.location }
            guards.size shouldBe 1
            guards.values.all { it.x > f.at.x && it.distanceSquared(f.at) >= 64 } shouldBe true
            f.now = 90_000
            game.tickEffects()
            game.tick()
            game.director.phase shouldBe ZombiesPhase.TUNNEL
            game.director.pending shouldBe 0
            val sentry = f.mobs.first()
            val idleTarget = EntityTargetLivingEntityEvent(sentry, guest, org.bukkit.event.entity.EntityTargetEvent.TargetReason.CLOSEST_PLAYER)
            game.handleTarget(idleTarget) shouldBe true
            idleTarget.isCancelled shouldBe true
            verify { sentry.pathfinder.moveTo(any<Pathfinder.PathResult>(), 1.0) }
            verify(exactly = 0) { sentry.teleport(any<Location>()) }
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            sentry.teleport(f.at.clone().add(1.0, 0.0, 0.0))
            game.tick()
            game.tick()
            f.hits shouldBe listOf(f.player to 2.5)
            val initial = game.director.players
            game.hitByFirearm(f.player, sentry, FirearmHit(sentry.location.toVector(), false), 999.0, f.match.toString()) shouldBe true
            game.director.players shouldBe initial
            game.director.completedWaves shouldBe 0
            f.at = area.point(-7, 70, -32)
            game.tick()
            game.director.phase shouldBe ZombiesPhase.TUNNEL
            f.at = area.point(-6, 70, -32)
            game.tick()
            game.director.phase shouldBe ZombiesPhase.TUNNEL
            every { guest.location } returns area.point(41, 70, -32)
            f.at = area.point(70, 70, -18)
            game.tick()
            game.director.phase shouldBe ZombiesPhase.TUNNEL
            every { guest.location } answers { f.at.clone().add(1.0, 0.0, 0.0) }
            game.tick()
            game.director.phase shouldBe ZombiesPhase.INTERMISSION
            f.mobs.none(game::ownsBuilderMob) shouldBe true
            for (z in listOf(-32, -27)) {
                f.at = area.point(-6, 70, z)
                area.outsideTunnel(requireNotNull(game.respawnPoint())) shouldBe true
                area.dropLocations().all(area::outsideTunnel) shouldBe true
            }
            f.at = area.point(70, 70, -18)
            f.now += 24_999
            game.tick()
            game.director.wave shouldBe 0
            f.now++
            game.tick()
            game.director.wave shouldBe 1
            val attackers = f.mobs.filter(game::ownsBuilderMob)
            attackers.isNotEmpty() shouldBe true
            attackers.all { !area.outsideTunnel(it.location) && it.location.distanceSquared(f.at) >= 144 } shouldBe true
            game.tickEffects()
            f.blockWrites shouldBe 0
        }
    }

    "the bunker countdown keeps every digit when the one-second phase loop crosses a boundary late" {
        withZombieController(builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            val shown = mutableListOf<Component>()
            every { f.player.showTitle(any<Title>()) } answers { shown += firstArg<Title>().title() }
            f.game.start()
            f.at = area.point(70, 70, -18)
            f.game.tick()
            f.game.director.phase shouldBe ZombiesPhase.INTERMISSION
            val start = f.game.director.nextWaveAt
            for (remaining in listOf(3_004, 2_905, 2_805, 2_007, 1_909, 1_007, 999, 902, 40, 0)) {
                f.now = start - remaining
                if (remaining == 3_004 || remaining == 2_007 || remaining == 999) f.game.tick()
                f.game.tickEffects()
            }
            shown.filter { it != Component.text("Test") } shouldBe listOf("3", "2", "1").map { Component.text(it) }
            f.game.director.wave shouldBe 0
            f.game.tick()
            f.game.director.wave shouldBe 1
        }
    }

    "one shooter can carry every material from a three-player Hardcore run without replacing equipment" {
        withZombieController(builder = true) { f ->
            f.game.start()
            f.at = requireNotNull(f.builderArea).point(74, 70, -15)
            f.game.tick()
            val reserved = (0..5) + (9..12)
            val before = reserved.map { f.inventory[it]?.clone() }
            f.game.director.grantSupplies(f.player.uniqueId, copper = 1_043, powder = 1_080, iron = 70) shouldBe true
            f.game.debugGrant(f.player) shouldBe true
            fun total(material: Material) = f.inventory.values.filterNotNull().filter { it.type == material }.sumOf { it.amount }
            total(Material.COPPER_INGOT) shouldBe 1_067
            total(Material.GUNPOWDER) shouldBe 1_110
            total(Material.IRON_INGOT) shouldBe 78
            reserved.map { f.inventory[it] } shouldBe before
        }
    }

    "the bunker bench spends once, fills the hotbar and keeps an unplaceable barrier" {
        withZombieController(builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            val game = f.game
            game.start()
            f.at = area.point(74, 70, -15)
            every { f.player.server.currentTick } answers { (f.now / 50).toInt() }
            every { f.player.getAttribute(org.bukkit.attribute.Attribute.ENTITY_INTERACTION_RANGE) } returns null
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            game.tick()
            game.tickEffects()
            game.director.phase shouldBe ZombiesPhase.INTERMISSION
            game.canOpenFieldKit(f.player) shouldBe false
            fun sample(gear: ZombiesGear) {
                val center = area.point(74, 70, -13).add(0.0, 0.0, -.25).toVector().add(BuilderZombiesBenchModel.centers.getValue(gear))
                f.at.direction = center.subtract(f.player.eyeLocation.toVector())
                f.now += 350
                repeat(2) { game.interact(f.player, null, worldTargetOnly = true) shouldBe true }
            }
            sample(ZombiesGear.FRAG)
            f.inventory[5] shouldBe null
            repeat(4) { game.debugGrant(f.player) shouldBe true }
            listOf(14, 25).map { f.inventory[it]?.amount } shouldBe listOf(99, 21)
            sample(ZombiesGear.FRAG)
            listOf(5, 13, 14, 25).map { f.inventory[it]?.amount } shouldBe listOf(1, 94, 99, 19)
            sample(ZombiesGear.WALL)
            f.inventory[3]?.amount shouldBe 1
            val paid = game.director.players.getValue(f.player.uniqueId)
            paid.points shouldBe 19_700
            sample(ZombiesGear.WIRE)
            f.inventory[2] shouldBe null
            every { f.player.inventory.heldItemSlot } returns 3
            f.at.direction = Vector(0.0, -.5, -1.0)
            game.interact(f.player, null) shouldBe true
            f.inventory[3]?.amount shouldBe 1
            f.at = area.point(64, 70, -37)
            f.at.direction = area.point(61, 70, -37).add(0.0, .5, 0.0).toVector().subtract(f.player.eyeLocation.toVector())
            f.now += 350
            game.tickEffects()
            game.interact(f.player, null, worldTargetOnly = true) shouldBe true
            f.inventory[3] shouldBe null
            game.director.players.getValue(f.player.uniqueId) shouldBe paid
            game.debugStatus().contains("barriers=1") shouldBe true
        }
    }

    "lit caches accept one direct or unobstructed roof click per survivor without opening an inventory" {
        withZombieController(multiplayer = true, builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            val game = f.game
            val guest = requireNotNull(f.teammate)
            val chest = area.point(-76, 71, -35)
            val hidden = area.point(-58, 71, -35)
            val target = area.point(-59, 72, -35).add(0.0, .9, 0.0)
            fun seed(at: Location) = f.block(at.blockX, at.blockY, at.blockZ).seed(Material.CHEST)
            seed(chest)
            seed(hidden)
            game.start()
            f.at = area.point(-79, 70, -35)
            f.at.direction = chest.toVector().subtract(f.player.eyeLocation.toVector())
            every { guest.eyeLocation } answers { f.player.eyeLocation }
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns
                RayTraceResult(chest.toVector(), chest.block, BlockFace.WEST)
            game.tick()
            val marker = f.boards.single()
            verify { marker.isGlowing = true; marker.showTo(f.player); marker.showTo(guest) }
            repeat(2) { game.interact(f.player, chest) shouldBe true }
            verify { marker.hideFrom(f.player) }
            verify(exactly = 0) { marker.hideFrom(guest) }
            verify { f.player.sendBlockChange(chest, match<BlockData> { it.material.isAir }) }
            verify(exactly = 0) { guest.sendBlockChange(any(), any<BlockData>()) }
            f.inventory[13]?.type shouldBe Material.COPPER_INGOT
            f.inventory[14]?.type shouldBe Material.GUNPOWDER
            f.inventory[15]?.type shouldBe Material.IRON_INGOT
            (13..15).map { f.inventory[it]?.amount } shouldBe listOf(1, 2, 1)
            f.inventory[4] shouldBe null
            game.director.players.getValue(f.player.uniqueId).points shouldBe 900
            game.director.players.getValue(guest.uniqueId).points shouldBe 500
            game.interact(guest, chest) shouldBe true
            game.director.players.getValue(guest.uniqueId).points shouldBe 900
            f.at = area.point(-62, 70, -35)
            f.at.direction = target.toVector().subtract(f.player.eyeLocation.toVector())
            game.tick()
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns
                RayTraceResult(f.player.eyeLocation.toVector(), f.at.block, BlockFace.WEST)
            game.interact(f.player, null) shouldBe false
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            repeat(2) { game.interact(f.player, null) shouldBe true }
            val wallet = game.director.players.getValue(f.player.uniqueId)
            listOf(wallet.points, wallet.iron, wallet.copper, wallet.powder) shouldBe listOf(1300, 2, 2, 4)
            (13..15).map { f.inventory[it]?.amount } shouldBe listOf(2, 4, 2)
            // Builders can reuse the former equipment stands without the match hiding their blocks.
            val retired = listOf(area.point(0, 70, -44)) + (38..44 step 2).map { area.point(it, 70, -38) }
            retired.forEach(::seed)
            val note = area.point(56, 70, -46)
            seed(note)
            f.at = area.point(1, 70, -44)
            game.tick()
            f.at = area.point(39, 70, -37)
            game.tick()
            verify { f.player.sendBlockChange(note, match<BlockData> { it.material == Material.GREEN_TERRACOTTA }) }
            game.director.players.getValue(f.player.uniqueId) shouldBe wallet
            game.close()
            retired.forEach { at -> verify(exactly = 0) { f.player.sendBlockChange(at, any<BlockData>()) } }
            verify { f.player.sendBlockChange(note, match<BlockData> { it.material == Material.CHEST }) }
            verify { f.player.sendBlockChange(chest, match<BlockData> { it.material == Material.CHEST }) }
            verify { f.player.setPlayerTime(18_000L, false); f.player.setPlayerTime(0L, true) }
            f.boards.forEach { verify(exactly = 1) { it.remove() } }
            f.blockWrites shouldBe 0
        }
    }

    "builder practice spawns and pursues locally with private actors, gear and airdrops without touching the terrain" {
        withZombieController(builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            val outsider = mockk<Player>(relaxed = true)
            every { outsider.uniqueId } returns UUID.randomUUID()
            every { outsider.isOnline } returns true
            every { outsider.world } returns f.world
            every { outsider.location } returns f.at.clone()
            val unknown = mockk<Entity>(relaxed = true)
            every { unknown.uniqueId } returns UUID.randomUUID()
            every { unknown.scoreboardTags } returns setOf("arcevents-zombies")
            every { f.world.entities } returns listOf(unknown)
            val unloaded = area.anchor.add(-14.0, 0.0, 0.0)
            every { f.world.isChunkLoaded(unloaded.blockX shr 4, unloaded.blockZ shr 4) } returns false
            val duoSpawns = requireNotNull(area.playerSpawns(2))
            duoSpawns.size shouldBe 2
            duoSpawns.toSet().size shouldBe 2
            area.readyFor(duoSpawns) shouldBe true

            f.game.start()
            f.game.barricadeBoards() shouldBe emptyList()
            f.game.stationAt(Location(f.world, -11.5, 65.0, -21.5)) shouldBe null
            f.signs shouldBe emptyList()
            f.game.debugWave(3) shouldBe true
            f.game.debugSpawn(ZombieKind.RUNNER) shouldBe true
            val mob = f.mobs.single()
            val initial = mob.location.distanceSquared(f.at)
            area.contains(mob.location) shouldBe true
            (initial >= 64) shouldBe true
            f.game.ownsBuilderMob(mob) shouldBe true
            f.game.ownsBuilderMob(unknown) shouldBe false
            f.game.isFirearmTarget(outsider, mob, f.match.toString()) shouldBe false
            f.game.isFirearmTarget(f.player, mob, f.match.toString()) shouldBe true
            verify(exactly = 0) { mob.setAI(false) }
            verify(exactly = 0) { mob.setNoPhysics(true) }
            verify(exactly = 0) { mob.setGravity(false) }
            verify(exactly = 1) { mob.server.mobGoals.removeAllGoals(mob) }
            verify(exactly = 1) { mob.despawnInPeacefulOverride = net.kyori.adventure.util.TriState.FALSE }
            verify(exactly = 1) { mob.isVisibleByDefault = false }
            verify(exactly = 1) { f.player.showEntity(any(), mob) }
            verify(exactly = 0) { outsider.showEntity(any(), mob) }
            f.game.tickEffects()
            verify(exactly = 1) { mob.target = f.player }
            val pathfinder = mob.pathfinder
            verify(exactly = 1) { pathfinder.moveTo(any<Pathfinder.PathResult>(), 1.0) }
            verify(exactly = 0) { mob.teleport(any<Location>()) }

            f.game.debugGrant(f.player) shouldBe true
            f.at = area.point(64, 70, -37)
            val gate = area.point(61, 70, -37)
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            f.at.direction = gate.clone().add(0.0, .5, 0.0).toVector().subtract(f.player.eyeLocation.toVector())
            val placement = f.block(gate.blockX, gate.blockY, gate.blockZ)
            placement.seed(Material.STONE_PRESSURE_PLATE)
            f.game.debugGear(f.player, ZombiesGear.WALL) shouldBe false
            placement.seed(Material.AIR)
            f.game.debugGear(f.player, ZombiesGear.WALL) shouldBe true
            f.game.debugGear(f.player, ZombiesGear.BENCH) shouldBe false
            f.at = area.point(59, 70, -27)
            f.at.direction = area.point(57, 70, -27).add(0.0, .5, 0.0).toVector().subtract(f.player.eyeLocation.toVector())
            f.game.debugGear(f.player, ZombiesGear.TURRET) shouldBe true
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            every { f.world.rayTrace(any<Location>(), any(), any<Double>(), FluidCollisionMode.NEVER, true, .1, any()) } returns null
            f.game.debugGear(f.player, ZombiesGear.HE) shouldBe false

            f.game.debugAirdrop() shouldBe true
            f.game.debugAirdrop() shouldBe false
            f.now += AirdropFlight.FINISH_MS
            f.game.tickEffects()
            val before = f.game.director.players.getValue(f.player.uniqueId).copper
            val crate = area.dropLocations().first().add(0.0, .4, 0.0)
            f.at = crate.clone().add(2.0, -.4, 0.0)
            f.at.direction = crate.toVector().subtract(f.player.eyeLocation.toVector())
            f.game.interact(f.player, null) shouldBe true
            f.game.interact(f.player, null) shouldBe true
            f.game.director.players.getValue(f.player.uniqueId).copper shouldBe before + 3

            f.game.close()
            f.blockWrites shouldBe 0
            f.blockStateReads shouldBe 0
            verify(exactly = 0) { f.world.entities }
            verify(exactly = 0) { unknown.remove() }
            verify(exactly = 1) { mob.remove() }
        }
    }

    "a dedicated arena turret advances once per milestone, reuses its displays and leaves with its owner" {
        withZombieController(multiplayer = true, practice = true) { f ->
            val owner = f.player
            val guest = requireNotNull(f.teammate)
            val game = f.game
            val director = game.director
            game.start()
            fun clearWave(number: Int) {
                game.debugWave(number) shouldBe true
                // Leave one live actor to exercise the real end-of-wave and supply callbacks.
                game.debugSpawn(ZombieKind.WALKER) shouldBe true
                while (director.pending > 0) director.removeEnemy(requireNotNull(director.spawn()), null, f.now)
                val last = f.mobs.last()
                game.hitByFirearm(owner, last, FirearmHit(last.location.toVector(), false), 1_000.0, f.match.toString()) shouldBe true
            }
            clearWave(1)
            game.turretProgress(owner) shouldBe null
            repeat(2) { game.debugGrant(owner) shouldBe true }
            repeat(2) { game.fieldGear(owner, ZombiesGear.BENCH) shouldBe true }
            f.aimAtFloor(0, -2)
            val existing = f.boards.toList()
            val initial = director.players.getValue(owner.uniqueId)
            game.fieldGear(owner, ZombiesGear.TURRET) shouldBe true
            game.fieldGear(owner, ZombiesGear.TURRET) shouldBe false
            director.players.getValue(owner.uniqueId) shouldBe initial.copy(iron = initial.iron - 4)
            game.turretProgress(guest) shouldBe null
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.I, 0)
            val parts = f.boards.drop(existing.size)
            parts.size shouldBe 8
            val accents = parts.filter { it.blockData.material == Material.COPPER_BLOCK }
            accents.size shouldBe 2
            every { f.world.rayTrace(any<Location>(), any(), any<Double>(), FluidCollisionMode.NEVER, true, .1, any()) } returns null
            fun checkCooldown(milliseconds: Long) {
                f.now += 2_000
                game.fieldGear(owner, ZombiesGear.HE) shouldBe true
                val paid = director.players.getValue(owner.uniqueId)
                f.now += milliseconds - 1
                game.fieldGear(owner, ZombiesGear.AP) shouldBe false
                director.players.getValue(owner.uniqueId) shouldBe paid
                f.now++
                game.fieldGear(owner, ZombiesGear.AP) shouldBe true
                director.players.getValue(owner.uniqueId) shouldBe paid.copy(copper = paid.copper - 7, powder = paid.powder - 9)
            }
            checkCooldown(1800)
            game.debugWave(8) shouldBe true
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.I, 0)
            clearWave(8)
            clearWave(8)
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.I, 1)
            verify(exactly = 0) { f.locale.render("zombies.field.turret-upgraded", any(), any()) }
            clearWave(9)
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.II, 2)
            accents.forEach { it.blockData.material shouldBe Material.GOLD_BLOCK }
            checkCooldown(1600)
            clearWave(10)
            clearWave(11)
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.II, 4)
            clearWave(12)
            game.turretProgress(owner) shouldBe TurretProgress(TurretLevel.III, 5)
            accents.forEach { it.blockData.material shouldBe Material.DIAMOND_BLOCK }
            checkCooldown(1400)
            clearWave(13)
            verify(exactly = 2) { f.locale.render("zombies.field.turret-upgraded", owner, any()) }
            verify(exactly = 0) { f.locale.render("zombies.field.turret-upgraded", guest, any()) }
            f.boards shouldBe existing + parts
            director.players.getValue(owner.uniqueId).iron shouldBe initial.iron - 4
            game.disconnect(owner)
            game.turretProgress(owner) shouldBe null
            f.blockWrites shouldBe 0
            game.close()
            parts.forEach { verify(exactly = 1) { it.remove() } }
            // Only the dedicated arena restores the original three boards at each window on close.
            f.blockWrites shouldBe ZombiesArenaGenerator.WINDOWS.size * 3
        }
    }

    "private movement and targeting reject strangers and stop following a guest who leaves" {
        withZombieController(multiplayer = true, builder = true) { f ->
            val area = requireNotNull(f.builderArea)
            f.game.start()
            f.game.debugWave(1) shouldBe true
            f.game.debugSpawn(ZombieKind.WALKER) shouldBe true
            val mob = f.mobs.single()
            val guest = requireNotNull(f.teammate)
            val stranger = mockk<Player>(relaxed = true)
            every { stranger.uniqueId } returns UUID.randomUUID()
            fun target(player: Player) = EntityTargetLivingEntityEvent(mob, player,
                EntityTargetEvent.TargetReason.CLOSEST_PLAYER).also { f.game.handleTarget(it) shouldBe true }
            target(guest).isCancelled shouldBe false
            target(stranger).isCancelled shouldBe true
            val car = area.wrecks.vehicles.first().anchor
            val nearby = car.clone().add(4.0, 0.0, 0.0)
            EntityMoveEvent(mob, nearby, car).also {
                f.game.handleBuilderMove(it)
                it.isCancelled shouldBe true
            }
            EntityMoveEvent(mob, f.at, f.at.clone().add(.1, 0.0, .1)).also {
                f.game.handleBuilderMove(it)
                it.isCancelled shouldBe false
            }
            val recycled = mockk<Zombie>(relaxed = true)
            every { recycled.uniqueId } returns mob.uniqueId
            EntityMoveEvent(recycled, nearby, car).also {
                f.game.handleBuilderMove(it)
                it.isCancelled shouldBe false
            }
            mob.target = guest
            f.game.disconnect(guest)
            mob.target shouldBe null
            verify(exactly = 1) { guest.hideEntity(any(), mob) }
            target(guest).isCancelled shouldBe true
            target(f.player).isCancelled shouldBe false
        }
    }

    "builder pursuit, uniforms, armor and death bursts follow each combat role" {
        withZombieController(builder = true) { f ->
            f.game.start()
            f.game.debugWave(1) shouldBe true
            for (kind in listOf(ZombieKind.WALKER, ZombieKind.RUNNER, ZombieKind.ARMORED, ZombieKind.BLOATER))
                f.game.debugSpawn(kind) shouldBe true
            val (walker, runner, armored, bloater) = f.mobs
            repeat(2) { f.game.tickEffects() }
            fun speed(mob: Zombie) = requireNotNull(mob.getAttribute(Attribute.MOVEMENT_SPEED)).baseValue
            (speed(walker) > 0) shouldBe true
            speed(runner) shouldBe (speed(walker) * 1.5 plusOrMinus 1e-8)
            (speed(bloater) > 0 && speed(bloater) < speed(walker)) shouldBe true
            speed(armored) shouldBe (speed(walker) plusOrMinus 1e-8)
            for (mob in f.mobs) verify { mob.pathfinder.moveTo(any<Pathfinder.PathResult>(), 1.0) }

            armored.equipment.helmet.type shouldBe Material.IRON_HELMET
            armored.equipment.chestplate.type shouldBe Material.IRON_CHESTPLATE
            verify(exactly = 1) { f.player.showEntity(any(), armored) }
            walker.equipment.chestplate.type shouldBe Material.CHAINMAIL_CHESTPLATE
            runner.equipment.boots.type shouldBe Material.LEATHER_BOOTS
            bloater.equipment.chestplate.type shouldBe Material.LEATHER_CHESTPLATE
            fun hit(mob: Zombie, amount: Double) = f.game.hitByFirearm(f.player, mob,
                FirearmHit(mob.location.toVector(), false), amount, f.match.toString())
            hit(walker, 28.0) shouldBe true
            f.game.ownsBuilderMob(walker) shouldBe false
            // Both start with 28 HP. A 37-point hit leaves the armored zombie with 0.25 HP.
            hit(armored, 37.0) shouldBe true
            f.game.ownsBuilderMob(armored) shouldBe true
            hit(armored, 1.0 / 3) shouldBe true
            f.game.ownsBuilderMob(armored) shouldBe false

            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            f.at = bloater.location.add(1.0, 0.0, 0.0)
            f.hits shouldBe emptyList()
            hit(bloater, 100.0) shouldBe true
            hit(bloater, 100.0) shouldBe false
            f.hits shouldBe listOf(f.player to 7.0)
            f.blockWrites shouldBe 0
        }
    }

    "a brute slam checks ground cover at the marked spot even if the brute has already rounded the corner" {
        withZombieController(builder = true) { f ->
            f.game.start()
            val warning = f.at.clone().add(3.0, .0, .0)
            var covered = true
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } answers {
                if (covered && firstArg<Location>() == warning.clone().add(.0, .15, .0))
                    RayTraceResult(warning.toVector()) else null
            }
            fun slam() {
                f.game.debugWave(2) shouldBe true
                f.game.debugSpawn(ZombieKind.BRUTE) shouldBe true
                val mob = f.mobs.last()
                mob.teleport(warning)
                f.game.tick()
                mob.teleport(f.at.clone().add(.0, .0, 2.0))
                f.now += 2_000
                f.game.tick()
            }
            slam()
            f.hits shouldBe emptyList()
            covered = false
            slam()
            f.hits shouldBe listOf(f.player to 10.0)
        }
    }

    "acid marks one fixed spot, rewards a dodge and cannot splash through cover or into another wave" {
        withZombieController(builder = true) { f ->
            val game = f.game
            game.start()
            val origin = f.at.clone()
            val line = { blocked: Boolean ->
                every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns
                    if (blocked) RayTraceResult(origin.toVector()) else null
            }
            fun fire() {
                line(false)
                f.at = origin.clone()
                game.debugWave(3) shouldBe true
                repeat(2) {
                    game.debugSpawn(ZombieKind.BLOATER) shouldBe true
                    f.mobs.last().teleport(origin.clone().add(9.0, .0, it * 2.0))
                }
                game.tick()
                f.now += 1_599
                game.tickEffects()
                f.hits shouldBe emptyList()
            }
            fire()
            // The HUD may refresh in the one tick before leaving another world is acknowledged.
            f.at = Location(mockk<World>(relaxed = true), .5, 65.0, .5)
            game.hud(f.player)
            f.at = origin.clone()
            f.at.z += 3
            f.now++
            game.tickEffects()
            f.hits shouldBe emptyList()
            fire()
            line(true)
            f.now++
            game.tickEffects()
            f.hits shouldBe emptyList()
            fire()
            game.debugWave(4) shouldBe true
            f.now++
            game.tickEffects()
            f.hits shouldBe emptyList()
            fire()
            f.now++
            repeat(3) { game.tickEffects() }
            f.hits shouldBe listOf(f.player to 5.0)
            f.blockWrites shouldBe 0
        }
    }

    "only a living owner can hit a known mob and lethal hits remove it once without native health damage" {
        withZombieController { f ->
            f.startWave()
            val mob = f.mobs.first()
            val outsider = mockk<Player>(relaxed = true)
            every { outsider.uniqueId } returns UUID.randomUUID()
            every { outsider.isOnline } returns true
            every { outsider.world } returns f.world
            f.game.isFirearmTarget(outsider, mob, f.match.toString()) shouldBe false
            f.game.isFirearmTarget(f.player, mob, UUID.randomUUID().toString()) shouldBe false
            val hit = FirearmHit(mob.location.toVector(), false)
            f.game.hitByFirearm(outsider, mob, hit, 1.0, f.match.toString()) shouldBe false
            f.game.hitByFirearm(f.player, mob, hit, 1.0, f.match.toString()) shouldBe true
            verify(exactly = 1) { mob.playHurtAnimation(any()) }
            f.game.hitByFirearm(f.player, mob, hit, 1000.0, f.match.toString()) shouldBe true
            f.game.hitByFirearm(f.player, mob, hit, 1000.0, f.match.toString()) shouldBe false
            verify(exactly = 1) { mob.remove() }
            verify(exactly = 0) { mob.health = any() }
            verify(exactly = 0) { mob.damage(any<Double>()) }
            f.kills shouldBe 1
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 600
            f.game.director.alive shouldBe 1
            f.game.close()
            f.game.close()
            f.mobs.forEach { verify(exactly = 1) { it.remove() } }
            f.signs.forEach { verify(exactly = 1) { it.remove() } }
        }
    }

    "an owned actor moved out of its arena is removed without awarding a kill" {
        withZombieController { f ->
            f.startWave()
            val moved = f.mobs.first()
            val otherWorld = mockk<World> { every { uid } returns UUID.randomUUID() }
            every { moved.world } returns otherWorld
            f.now += 1000
            f.game.tick()
            verify(exactly = 1) { moved.remove() }
            f.game.isFirearmTarget(f.player, moved, f.match.toString()) shouldBe false
            f.kills shouldBe 0
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 500
            f.game.close()
            verify(exactly = 1) { moved.remove() }
        }
    }

    "stale purchase callbacks and movement away from the physical station cannot spend points twice" {
        withZombieController { f ->
            f.game.start()
            val state = f.game.director.players.getValue(f.player.uniqueId)
            f.game.buy(f.player, state, ZombiesOffer.AMMO) shouldBe false
            f.at = Location(f.world, -11.5, 65.0, -21.0)
            f.game.buy(f.player, state, ZombiesOffer.AMMO) shouldBe true
            f.game.buy(f.player, state, ZombiesOffer.AMMO) shouldBe false
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 350
            f.game.down(f.player)
            f.game.buy(f.player, f.game.director.players.getValue(f.player.uniqueId), ZombiesOffer.AMMO) shouldBe false
        }
    }

    "losing all tunnel approaches closes an empty wave once without loading or modifying the terrain" {
        withZombieController(builder = true) { f ->
            f.game.start()
            f.game.debugWave(1) shouldBe true
            every { f.world.isChunkLoaded(any<Int>(), any<Int>()) } returns false
            f.now = 15_000
            f.game.tick()
            f.completed shouldBe emptyList()
            f.now += 12_000
            f.game.tick()
            f.game.tick()
            f.completed shouldBe listOf(false)
            f.game.belongsTo(f.player) shouldBe false
            f.blockWrites shouldBe 0
        }
    }

    "a last enemy cut off beside the player cannot hold the wave open after all spawns have run out" {
        withZombieController(builder = true) { f ->
            val game = f.game
            game.start()
            game.debugWave(1) shouldBe true
            game.debugSpawn(ZombieKind.WALKER) shouldBe true
            val director = game.director
            while (director.pending > 0) director.removeEnemy(requireNotNull(director.spawn()), null, f.now)
            director.alive shouldBe 1
            val mob = f.mobs.single()
            mob.teleport(f.at.clone().add(2.0, 0.0, 0.0)) shouldBe true
            // A builder has enclosed the player. There is no other valid approach on either side.
            for ((x, z) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                f.block(f.at.blockX + x, f.at.blockY, f.at.blockZ + z).seed(Material.STONE)
            }
            game.tick()
            f.now += 11_999
            game.tick()
            f.completed shouldBe emptyList()
            f.now++
            game.tick()
            game.tick()
            f.completed shouldBe listOf(false)
            verify(exactly = 1) { mob.remove() }
            f.blockWrites shouldBe 0
        }
    }

    "native spawn failure resolves and closes the session instead of leaving an unfinishable wave" {
        withZombieController { f ->
            f.failSpawn = true
            f.startWave()
            f.completed shouldBe listOf(false)
            f.game.belongsTo(f.player) shouldBe false
            f.signs.forEach { verify(exactly = 1) { it.remove() } }
            f.game.tick()
            f.completed shouldBe listOf(false)
        }
    }

    "sneak release and leaving reach between wave ticks each restart the rescue timer" {
        withZombieController(multiplayer = true) { f ->
            val teammate = requireNotNull(f.teammate)
            val teammateId = teammate.uniqueId
            val patient = Component.text(teammate.name)
            f.game.start()
            f.game.down(teammate)
            f.game.rescueHint(f.player) shouldBe null
            f.sneaking = true
            f.game.tick()
            f.game.rescueHint(f.player) shouldBe Component.text("Test")
            f.game.rescueHint(teammate) shouldBe null
            verify { f.locale.render("zombies.card-revive", f.player,
                mapOf("player" to patient, "seconds" to Component.text("3"))) }

            val service = mockk<ArcEventsGameplayBoundary>()
            every { service.zombiesAdventure(f.player) } returns f.game
            val listener = ArcEventsListener(service, mockk(), mockk())
            f.now = 2_000
            f.sneaking = false
            listener.onSneak(PlayerToggleSneakEvent(f.player, false))
            f.game.rescueHint(f.player) shouldBe null
            f.sneaking = true
            f.now = 3_000
            f.game.tick()
            f.game.director.players.getValue(teammateId).status shouldBe ZombiesStatus.DOWNED

            f.now = 4_000
            f.game.rescueHint(f.player) shouldBe Component.text("Test")
            verify { f.locale.render("zombies.card-revive", f.player,
                mapOf("player" to patient, "seconds" to Component.text("2"))) }
            f.game.handleMove(PlayerMoveEvent(f.player, f.at.clone(), f.at.clone().add(5.0, 0.0, 0.0))) shouldBe false
            f.game.rescueHint(f.player) shouldBe null
            f.now = 6_000
            f.game.tick()
            f.game.director.players.getValue(teammateId).status shouldBe ZombiesStatus.DOWNED

            f.now = 9_000
            f.game.tick()
            f.game.director.players.getValue(teammateId).status shouldBe ZombiesStatus.ALIVE
            f.game.rescueHint(f.player) shouldBe null
        }
    }

    "physical box rolls before a single slot replacement and its repeated click never charges again" {
        withZombieController { f ->
            f.fundBox()
            val before = f.game.director.players.getValue(f.player.uniqueId).weapon
            f.clickBox()
            f.game.mysteryBoxPhase() shouldBe "rolling"
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 50
            f.clickBox()
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 50
            f.game.director.players.getValue(f.player.uniqueId).weapon shouldBe before
            f.now += ZombiesMysteryBox.ROLL_MS
            f.game.tickEffects()
            f.game.mysteryBoxPhase() shouldBe "ready"
            f.game.interact(f.player, null) shouldBe false // looking away preserves ordinary firearm input
            val byBox = f.at.clone()
            f.at = Location(f.world, 15.0, 65.0, 15.0)
            f.game.interact(f.player, null) shouldBe false
            f.at = byBox
            f.at.direction = Vector(-.3, .58, -.55)
            val obstruction = mockk<RayTraceResult> { every { hitBlock } returns f.block(-4, 66, -21) }
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns obstruction
            f.game.interact(f.player, null) shouldBe false
            every { f.world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            val foreign = mockk<World> { every { uid } returns UUID.randomUUID() }
            every { f.player.world } returns foreign
            f.game.interact(f.player, null) shouldBe false
            every { f.player.world } returns f.world
            f.game.director.players.getValue(f.player.uniqueId).weapon shouldBe before
            f.game.interact(f.player, null) shouldBe true
            f.game.mysteryBoxPhase() shouldBe "idle"
            (f.game.director.players.getValue(f.player.uniqueId).weapon != before) shouldBe true
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 50
            f.clickBox()
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 50
            f.weaponDisplays.forEach { verify(exactly = 1) { it.remove() } }
            verify(exactly = 0) { f.world.dropItem(any<Location>(), any<ItemStack>()) }
        }
    }

    "box expiry spends the roll while changed chest and failed inventory delivery refund once" {
        for (failure in listOf("expiry", "chest", "inventory", "leave", "shutdown")) withZombieController { f ->
            f.fundBox()
            val oldWeapon = f.game.director.players.getValue(f.player.uniqueId).weapon
            // Force a real reserve change even if the new weapon also starts with a full first stack.
            if (failure == "inventory") f.inventory.getValue(9)!!.amount = 1
            val oldStack = f.inventory[0]?.clone()
            val oldInventory = f.inventory.mapValues { it.value?.clone() }
            f.clickBox()
            when (failure) {
                "expiry" -> { f.now += ZombiesMysteryBox.ROLL_MS + ZombiesMysteryBox.CLAIM_MS; f.game.tickEffects() }
                "chest" -> { f.block(-5, 65, -22).setType(Material.STONE, false); f.game.tickEffects() }
                "inventory" -> {
                    f.now += ZombiesMysteryBox.ROLL_MS
                    f.game.tickEffects()
                    f.failSlotOnce = 9
                    f.clickBox()
                    f.inventory[0] shouldBe oldStack
                    f.inventory shouldBe oldInventory
                    f.inventory[0]?.itemMeta?.displayName() shouldBe Component.text(oldWeapon.name)
                }
                "leave" -> f.game.disconnect(f.player)
                else -> f.game.close()
            }
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe
                if (failure in setOf("expiry", "leave")) 50 else 700
            f.game.director.players.getValue(f.player.uniqueId).weapon shouldBe oldWeapon
            f.game.close()
            f.weaponDisplays.forEach { verify(exactly = 1) { it.remove() } }
        }
    }

    "assigned zombies breach three boards before entering and continuous aimed sneak repairs without points" {
        withZombieController { f ->
            f.startWave()
            val mob = f.mobs.first()
            val index = ZombiesArenaGenerator.WINDOWS.indexOfFirst { window ->
                kotlin.math.abs(window.along(mob.location.x, mob.location.z)) < .1 &&
                    kotlin.math.abs(window.inward(mob.location.x, mob.location.z) + 1.5) < .1
            }
            val window = ZombiesArenaGenerator.WINDOWS[index]
            repeat(3) {
                f.now += ZombiesBarricades.STRIKE_MS
                f.game.tick()
                f.game.barricadeBoards()[index] shouldBe 2 - it
            }
            window.gateCells().forEach { (x, y, z) -> f.block(x, y, z).type shouldBe Material.AIR }
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 500
            f.mobs.filter { window.inward(it.location.x, it.location.z) < 1.1 &&
                kotlin.math.abs(window.along(it.location.x, it.location.z)) < 1.8 }.forEach {
                it.teleport(Location(f.world, window.x + .5 + window.inwardX * 4, 65.0, window.z + .5 + window.inwardZ * 4))
            }
            f.at = Location(f.world, window.x + .5 + window.inwardX * 2, 65.0, window.z + .5 + window.inwardZ * 2)
            f.at.direction = Vector(-window.inwardX.toDouble(), -.2, -window.inwardZ.toDouble())
            f.sneaking = true
            f.game.tickEffects()
            f.now += ZombiesBarricades.REPAIR_MS - 1
            f.game.tickEffects()
            f.game.barricadeBoards()[index] shouldBe 0
            f.sneaking = false
            f.now += 1
            f.game.tickEffects()
            f.game.barricadeBoards()[index] shouldBe 0
            f.sneaking = true
            f.game.tickEffects()
            repeat(3) {
                f.now += ZombiesBarricades.REPAIR_MS
                f.game.tickEffects()
                f.game.barricadeBoards()[index] shouldBe it + 1
            }
            f.game.director.players.getValue(f.player.uniqueId).points shouldBe 500
            window.gateCells().forEach { (x, y, z) -> f.block(x, y, z).type shouldBe Material.SPRUCE_FENCE }
            f.game.close()
            f.boards.forEach { verify(exactly = 1) { it.remove() } }
        }
    }
})

private fun withZombieController(
    multiplayer: Boolean = false,
    builder: Boolean = false,
    practice: Boolean = false,
    test: (ZombieControllerFixture) -> Unit,
) {
    MockBukkitTestRuntime.open().use { paper ->
        try {
            val fixture = ZombieControllerFixture(paper, multiplayer, builder, practice)
            fixture.game.use { test(fixture) }
        } finally {
            Tasks.reset()
        }
    }
}

private class ZombieControllerFixture(private val paper: MockBukkitTestRuntime, multiplayer: Boolean, private val builder: Boolean,
    practice: Boolean) {
    private val plugin = paper.createSimplePlugin("ZombieControllerTest")
    val world = mockk<World>(relaxed = true)
    val player = mockk<Player>(relaxed = true)
    val teammate = if (multiplayer) mockk<Player>(relaxed = true) else null
    val locale = mockk<ArcEventsLocale>(relaxed = true)
    val match = UUID.randomUUID()
    var at = if (builder) Location(world, 1024.5, 81.0, 1024.5) else Location(world, .5, 65.0, -18.5)
    var now = 0L
    var failSpawn = false
    var failSlotOnce: Int? = null
    var sneaking = false
    var kills = 0
    val hits = mutableListOf<Pair<Player, Double>>()
    val completed = mutableListOf<Boolean>()
    val mobs = mutableListOf<Zombie>()
    val signs = mutableListOf<PacketTextDisplay>()
    val boards = mutableListOf<PacketBlockDisplay>()
    val weaponDisplays = mutableListOf<PacketItemDisplay>()
    val inventory = mutableMapOf<Int, ItemStack?>()
    private val blocks = mutableMapOf<Triple<Int, Int, Int>, TerrainBlock>()
    var blockWrites = 0
        private set
    var blockStateReads = 0
        private set
    val builderArea: BuilderZombiesArea?
    val game: ZombiesAdventure

    init {
        Tasks.install(BukkitTaskScheduler(plugin))
        every { world.uid } returns UUID.randomUUID()
        every { world.name } returns if (builder) "builder_flat" else "zombies_arena"
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.entities } returns emptyList()
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.getHighestBlockYAt(any<Int>(), any<Int>(), org.bukkit.HeightMap.WORLD_SURFACE) } returns 80
        // A route flood reads thousands of cells. Check every read inside block() without
        // retaining the call and its stack trace for the rest of the test worker's lifetime.
        excludeRecords {
            world.isChunkLoaded(any<Int>(), any<Int>())
            world.getBlockAt(any<Int>(), any<Int>(), any<Int>())
        }
        every { world.getBlockAt(any<Location>()) } answers { firstArg<Location>().let { block(it.blockX, it.blockY, it.blockZ) } }
        every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers { block(firstArg(), secondArg(), thirdArg()) }
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.isOnline } returns true
        every { player.isPlayerTimeRelative } returns true
        every { player.world } returns world
        every { player.location } answers { at.clone() }
        every { player.eyeLocation } answers { at.clone().add(0.0, 1.62, 0.0) }
        every { player.isSneaking } answers { sneaking }
        every { player.hasLineOfSight(any<Entity>()) } returns true
        teammate?.let {
            every { it.name } returns "Aster"
            every { it.uniqueId } returns UUID.randomUUID()
            every { it.isOnline } returns true
            every { it.world } returns world
            every { it.location } answers { at.clone().add(1.0, 0.0, 0.0) }
        }
        every { player.inventory.getItem(any<Int>()) } answers { inventory[firstArg()] }
        every { player.inventory.setItem(any<Int>(), any()) } answers {
            val slot = firstArg<Int>()
            if (slot == failSlotOnce) { failSlotOnce = null; error("Synthetic inventory failure") }
            inventory[slot] = secondArg<ItemStack?>()?.clone()
        }
        every { world.spawn(any<Location>(), Interaction::class.java, any<Consumer<Interaction>>()) } answers {
            mockk<Interaction>(relaxed = true).also { input ->
                every { input.isValid } returns true
                lastArg<Consumer<Interaction>>().accept(input)
            }
        }
        every { world.spawn(any<Location>(), Zombie::class.java, any<Consumer<Zombie>>()) } answers {
            spawnMob(firstArg(), lastArg())
        }
        every { world.spawn(any<Location>(), Zombie::class.java, false, any<Consumer<Zombie>>()) } answers {
            spawnMob(firstArg(), lastArg())
        }
        every { locale.render(any(), any(), any()) } returns Component.text("Test")
        every { locale.text(any()) } answers { Component.text(firstArg<Any>().toString()) }
        val firearms = mockk<TttFirearms>(relaxed = true)
        every { firearms.spec(any()) } answers { TttFirearmCatalog.specs.getValue(firstArg<FirearmId>()) }
        every { firearms.firearmItem(any(), any(), any(), any()) } answers {
            val weapon = firstArg<FirearmId>()
            val matchId = thirdArg<String>()
            ItemStack(Material.CROSSBOW).also { item -> item.editMeta { meta ->
                meta.displayName(Component.text(weapon.name))
                meta.persistentDataContainer.set(NamespacedKey(plugin, "test_match"), PersistentDataType.STRING, matchId)
            } }
        }
        every { firearms.ammunition(any(), any(), any()) } answers { ItemStack(Material.PAPER, lastArg<Int>()) }
        val items = if (builder) TttItems(plugin, locale) { error("Not used in Zombies") } else mockk<TttItems>(relaxed = true)
        if (!builder) every { items.arcadeKnife(any(), any()) } answers { ItemStack(Material.IRON_SWORD).also { item ->
            item.editMeta { meta -> meta.displayName(Component.text("Match knife"))
                meta.persistentDataContainer.set(NamespacedKey(plugin, "test_match"), PersistentDataType.STRING, secondArg<String>()) }
        } }
        val displays = mockk<PaperPacketDisplays>(relaxed = true)
        every { displays.spawnText(any(), any()) } answers { mockk<PacketTextDisplay>(relaxed = true).also(signs::add) }
        every { displays.spawnBlock(any(), any()) } answers {
            val point = firstArg<Location>().clone()
            var data = secondArg<BlockData>()
            mockk<PacketBlockDisplay>(relaxed = true).also { display ->
                every { display.location } answers { point.clone() }
                every { display.blockData } answers { data }
                every { display.blockData = any() } answers { data = firstArg() }
                boards += display
            }
        }
        every { displays.spawnItem(any(), any()) } answers {
            val point = firstArg<Location>().clone()
            mockk<PacketItemDisplay>(relaxed = true).also { display ->
                every { display.location } answers { point.clone() }
                every { display.isValid } returns true
                weaponDisplays += display
            }
        }
        builderArea = if (builder) BuilderZombiesArea(at.clone()) else null
        val rules = if (builder || practice) ZombiesRules.forDifficulty(ZombiesDifficulty.HARDCORE) else ZombiesRules()
        game = ZombiesAdventure(plugin, locale, items, firearms, rules, match, world, listOfNotNull(player, teammate),
            active = { true }, isAlive = { true }, revivePlayer = {}, hurt = { target, amount -> hits += target to amount }, killed = { kills++ },
            complete = { completed += it }, clearWeaponState = {}, displays = displays, sounds = { false }, particles = { false },
            clock = { now }, builderArea = builderArea)
    }
    private fun spawnMob(start: Location, setup: Consumer<Zombie>): Zombie {
        if (failSpawn) error("Synthetic native spawn rejection")
        var point = start.clone()
        val mob = mockk<Zombie>(relaxed = true)
        every { mob.uniqueId } returns UUID.randomUUID()
        if (builder) {
            every { mob.equipment } returns requireNotNull(ZombieMock(paper.server, mob.uniqueId).equipment)
            every { mob.getPotionEffect(PotionEffectType.SLOWNESS) } returns null
            val speed = mockk<AttributeInstance>(relaxed = true)
            every { mob.getAttribute(Attribute.MOVEMENT_SPEED) } returns speed
            var movement = 0.0
            every { speed.baseValue = any() } answers { movement = firstArg() }
            every { speed.baseValue } answers { movement }
            every { mob.pathfinder.findPath(any<Location>()) } answers {
                val destination = firstArg<Location>()
                mockk<Pathfinder.PathResult> { every { points } returns listOf(point, destination) }
            }
            every { mob.pathfinder.moveTo(any<Pathfinder.PathResult>(), 1.0) } returns true
        }
        every { mob.world } returns world
        every { mob.location } answers { point.clone() }
        every { mob.eyeLocation } answers { point.clone().add(0.0, 1.7, 0.0) }
        every { mob.isValid } returns true
        every { mob.isDead } returns false
        var target: org.bukkit.entity.LivingEntity? = null
        every { mob.target } answers { target }
        every { mob.target = any() } answers { target = firstArg() }
        every { mob.teleport(any<Location>()) } answers { point = firstArg<Location>().clone(); true }
        setup.accept(mob)
        mobs += mob
        return mob
    }
    fun aimAtFloor(dx: Int, dz: Int) {
        val floor = block(at.blockX + dx, at.blockY - 1, at.blockZ + dz)
        val hit = RayTraceResult(Vector(floor.x + .5, floor.y + 1.0, floor.z + .5), floor, BlockFace.UP)
        every { world.rayTraceBlocks(any(), any(), 4.75, FluidCollisionMode.NEVER, true) } returns hit
    }
    fun block(x: Int, y: Int, z: Int): TerrainBlock {
        check(!builder || world.isChunkLoaded(x shr 4, z shr 4)) { "Block read in an unloaded builder chunk" }
        return blocks.getOrPut(Triple(x, y, z)) {
            val material = if (builder) {
                check(requireNotNull(builderArea).contains(Location(world, x + .5, y.toDouble(), z + .5))) {
                    "Block read outside the builder area at $x,$y,$z"
                }
                if (y == 80) Material.GRASS_BLOCK else Material.AIR
            } else ZombiesArenaGenerator.materialAt(x, y, z) ?: Material.AIR
            TerrainBlock(material, Location(world, x.toDouble(), y.toDouble(), z.toDouble()))
        }
    }

    inner class TerrainBlock(material: Material, location: Location) : BlockMock(material, location) {
        fun seed(material: Material) = super.setType(material)
        override fun isPassable() = type.isAir
        override fun getLocation(): Location = super.getLocation().clone()
        override fun getState(): BlockState {
            blockStateReads++
            return super.getState()
        }
        override fun setType(type: Material) {
            blockWrites++
            super.setType(type)
        }
        override fun setBlockData(data: BlockData, applyPhysics: Boolean) {
            blockWrites++
            super.setBlockData(data, applyPhysics)
        }
    }
    fun startWave() {
        game.start()
        if (builder) game.debugWave(1) shouldBe true
        now = 15_000
        game.tick()
    }
    fun fundBox() {
        startWave()
        mobs.take(2).forEach { game.hitByFirearm(player, it, FirearmHit(it.location.toVector(), false), 1000.0, match.toString()) }
        at = Location(world, -4.0, 65.0, -20.5)
    }
    fun clickBox() { game.interact(player, Location(world, -4.0, 65.0, -22.0)) shouldBe true }
}
