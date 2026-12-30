package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.protocol.player.ClientVersion
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerRotation
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.google.gson.GsonBuilder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Bukkit
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.inventory.MainHand
import org.bukkit.util.BoundingBox
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Vector3f
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PacketBlockDisplay
import ru.ruscrafting.events.domain.FirearmProjectile
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.FirearmSpec
import ru.ruscrafting.events.domain.TttFirearmCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class FirearmShotsTest : StringSpec({
    "a full selected magazine launches at bounded intervals and only charges emitted rounds" {
        firearmBurstCosts(7, 4, 2) shouldBe listOf(2, 2, 2, 1)
        for (stopAfter in listOf(7, 48)) withShotFixture { f ->
            val spec = TttFirearmCatalog.specs.getValue(FirearmId.RPL_20)
            val releases = mutableListOf<Int>()
            val completed = mutableListOf<Boolean>()
            val burst = FirearmBurst(48, 2, 0) {
                if (releases.size >= stopAfter) false else { releases += f.tick; true }
            }
            f.shots.fireBurst(f.player, spec, { false }, { true }, { false }, 1.0, burst, completed::add) { _, _, _ -> false } shouldBe true
            releases shouldBe listOf(0)
            f.until(180) { completed.isNotEmpty() }
            releases.size shouldBe stopAfter
            f.animations shouldBe releases.map { it to spec.id }
            releases.zipWithNext().all { (a, b) -> b - a >= 2 } shouldBe true
            completed shouldBe listOf(stopAfter == 48)
        }
    }

    "a pellet volley plays a single held pose and a rejected trigger plays none" {
        withShotFixture { f ->
            val spec = TttFirearmCatalog.specs.getValue(FirearmId.VEPR_12)
            f.valid = false
            f.fire(spec) shouldBe false
            f.animations shouldBe emptyList()
            f.valid = true
            f.fire(spec) shouldBe true
            f.animations shouldBe listOf(0 to spec.id)
        }
    }

    "only an ordinary RPG applies a world blast, once, even with no other targets" {
        for (case in listOf("feet", "match", "practice", "expired", "grenade", "new-event")) withShotFixture { f ->
            val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
            val rocket = packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)
            rocket.damagePerPellet shouldBe 20.0
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns emptyList()
            val floor = mockk<Block>(relaxed = true)
            f.aimAtPlane(f.player.location.toVector(), BlockFace.UP) { RayTraceResult(it, floor, BlockFace.UP) }
            if (case == "practice") f.practiceViewers = { listOf(f.player) }
            f.eventFeedback = case == "match"
            f.fire(if (case == "grenade") rocket.copy(projectile = FirearmProjectile.GRENADE) else rocket) shouldBe true
            if (case == "expired") f.valid = false
            f.eventFeedback = case == "new-event"
            f.until { f.scheduler.timerCount() == 0 }
            f.rockets.size shouldBe if (case == "feet") 1 else 0
            if (case == "feet") (f.rockets.single().distance(f.player.location) < .1) shouldBe true
            f.hits.size shouldBe 0
        }
    }

    "the packed rocket leaves its wake and detonates once on the exposed wall or ground face" {
        for ((face, z) in listOf(BlockFace.NORTH to 19.0, BlockFace.UP to 14.0, BlockFace.NORTH to 80.0)) withShotFixture { f ->
            f.enableVisuals()
            every { Bukkit.createBlockData(Material.SHROOMLIGHT) } returns mockk(relaxed = true)
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns emptyList()
            val wall = mockk<Block>(relaxed = true)
            val ground = face == BlockFace.UP
            val aim = Vector(0.0, if (ground) 61.4 else f.eye.y, z)
            f.aimAtPlane(aim, face) { RayTraceResult(it, wall, face) }
            data class Spark(val tick: Int, val type: Particle, val at: Vector, val count: Int, val offsets: Vector, val speed: Double)
            val sparks = mutableListOf<Spark>()
            every { f.world.getNearbyPlayers(any<Location>(), 64.0) } answers {
                if (firstArg<Location>().distance(f.eye) <= 64.0) listOf(f.player) else emptyList()
            }
            every { f.world.spawnParticle(any<Particle>(), listOf(f.player), f.player, any<Double>(), any<Double>(), any<Double>(),
                any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>(), anyNullable<Any>(), true) } answers {
                sparks += Spark(f.tick, firstArg(), Vector(arg<Double>(3), arg<Double>(4), arg<Double>(5)), arg(6),
                    Vector(arg<Double>(7), arg<Double>(8), arg<Double>(9)), arg(10))
            }
            val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
            f.fire(packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)) shouldBe true
            f.particleBirths.map { it.particle }.toSet() shouldBe setOf(Particle.FLAME, Particle.SMALL_FLAME, Particle.SMOKE)
            f.until { f.scheduler.timerCount() == 0 }
            val contact = f.rays.last().tick
            val hit = f.planeHit
            f.removals.single() shouldBe contact + 2
            f.frames.last().position.toVector() shouldBe hit
            when {
                ground -> {
                    hit.y shouldBe (aim.y plusOrMinus 1e-8)
                    (hit.z in 11.0..13.8) shouldBe true
                }
                z > 64 -> {
                    (aim.y - hit.y in 2.8..3.4) shouldBe true
                    (hit.x in -0.8..-0.6) shouldBe true
                }
                else -> (hit.x in 0.5..0.7) shouldBe true
            }
            f.rays.zip(f.frames.drop(1)).forEach { (ray, frame) ->
                val heading = frame.transform.leftRotation.transform(Vector3f(0f, 0f, 1f))
                heading.distance(ray.direction.toVector3f()).toDouble() shouldBe (0.0 plusOrMinus 1e-6)
            }
            val lastTravel = f.rays.last().origin.toVector().distance(hit)
            f.frames.last().transform.scale.x shouldBe minOf(.26f, lastTravel.toFloat())
            f.frames.last().transform.scale.z shouldBe minOf(.68f, lastTravel.toFloat())
            (f.frames[1].transform.scale.z in 1.0f..1.6f) shouldBe true
            f.frames.maxOf { it.transform.scale.z } shouldBe 2.8f
            val (wake, burst) = sparks.partition { it.count == 0 }
            wake.map { it.type }.toSet() shouldBe setOf(Particle.FLAME, Particle.SMALL_FLAME, Particle.SMOKE,
                Particle.LARGE_SMOKE, Particle.WHITE_SMOKE)
            wake.all { it.at.z < hit.z && it.at.distanceSquared(f.eye.toVector()) >= .64 } shouldBe true
            // The final fraction of a block can be shorter than the first wake sample and its clearance.
            val smoking = if (lastTravel <= .30) f.rays.dropLast(1) else f.rays
            wake.map { it.tick }.distinct() shouldBe smoking.map { it.tick + 1 }
            val segments = f.rays.withIndex().associateBy { it.value.tick + 1 }
            for (puff in wake) {
                val ray = segments.getValue(puff.tick).value
                val offset = puff.at.clone().subtract(ray.origin.toVector())
                (offset.dot(ray.direction) in 0.0..ray.distance) shouldBe true
                (offset.getCrossProduct(ray.direction).length() <= .116) shouldBe true
                puff.offsets.dot(ray.direction) shouldBe (-1.0 plusOrMinus 1e-8)
            }
            wake.groupBy { it.tick }.values.all { it.size <= 19 && it.any { s -> s.type == Particle.FLAME } } shouldBe true
            val smoke = wake.filter { it.type == Particle.LARGE_SMOKE }.map { puff ->
                val (index, ray) = segments.getValue(puff.tick)
                index * 4.0 + puff.at.clone().subtract(ray.origin.toVector()).dot(ray.direction)
            }
            smoke.zipWithNext().forEach { (a, b) -> b - a shouldBe (.4 plusOrMinus .0001) }
            burst.map { it.tick }.distinct() shouldBe listOf(contact)
            burst.all { it.count == 1 && it.at.clone().subtract(hit).dot(face.direction) > 0.0 } shouldBe true
            burst.groupingBy { it.type }.eachCount() shouldBe mapOf(
                Particle.EXPLOSION to 6, Particle.FLAME to 5, Particle.LARGE_SMOKE to 5)
            val clouds = burst.filter { it.type == Particle.EXPLOSION }
            clouds.first().at.distance(hit) shouldBe (.075 plusOrMinus .0001)
            clouds.all { it.speed == 0.0 && it.offsets.isZero } shouldBe true
            sparks.groupBy { it.tick }.values.all { it.size <= 48 } shouldBe true
            verify(exactly = 1) { Bukkit.createBlockData(Material.SHROOMLIGHT) }
            verify(exactly = 0) { f.world.spawnParticle(Particle.EXPLOSION, any<Location>(), 1) }
            System.getenv("ARC_EVENTS_ROCKET_PREVIEW")?.let { output ->
                val export = mapOf("contact" to contact, "eye" to f.eye.toVector(), "sparks" to sparks,
                    "launch" to f.particleBirths.map { listOf(it.particle, it.at.toVector(), it.count, it.offsets, it.extra) },
                    "core" to f.frames.map { listOf(it.position.toVector(), it.transform.scale.x, it.transform.scale.z) },
                    "ticks" to f.rays.map { it.tick }, "removal" to f.removals.single())
                val path = when {
                    ground -> Path.of(output).resolveSibling("rocket-ground.json")
                    z > 64 -> Path.of(output).resolveSibling("rocket-distant.json")
                    else -> Path.of(output)
                }
                Files.writeString(path, GsonBuilder().create().toJson(export))
            }
        }
    }

    "the packed rocket spirals about its falling arc without changing launch or speed" {
        withShotFixture { f ->
            val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
            f.fire(packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)) shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.rays.size shouldBe 25
            f.rays.forEach { it.distance shouldBe (4.0 plusOrMinus 1e-8) }
            f.rays[1].direction.distance(f.rays.first().direction) shouldBe (0.0 plusOrMinus 1e-8)
            f.rays.zipWithNext().forEach { (a, b) ->
                (a.direction.distance(b.direction) < .12) shouldBe true
                val end = a.origin.toVector().add(a.direction.clone().multiply(a.distance))
                end.distance(b.origin.toVector()) shouldBe (0.0 plusOrMinus 1e-8)
            }
            // The centre descends between successive turns, while each half turn crosses the sight line.
            val turns = f.rays.drop(5).filterIndexed { index, _ -> index % 5 == 0 }.map { it.origin }
            turns.map { it.x > 0.0 } shouldBe listOf(true, false, true, false)
            (turns[2].y < turns[0].y - 1.0 && turns[3].y < turns[1].y - 2.0) shouldBe true
            val last = f.rays.last()
            val end = last.origin.toVector().add(last.direction.clone().multiply(last.distance))
            (f.eye.y - end.y in 6.0..7.0) shouldBe true
        }
    }

    "vertical rockets keep winding around the launch axis in either direction" {
        for (pitch in listOf(-90f, 90f)) withShotFixture { f ->
            f.eye.pitch = pitch
            // A flush obstacle brings the muzzle to the eye so the initial direction is vertical.
            f.barrelHit = { origin, _, _ -> RayTraceResult(origin.toVector(), f.target) }
            val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
            f.fire(packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)) shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.rays.size shouldBe 25
            val orbit = f.rays.drop(5).map { Vector(it.origin.x, 0.0, it.origin.z) }
            orbit.forEach { (it.length() in 0.72..0.78) shouldBe true }
            orbit.zipWithNext().forEach { (a, b) ->
                (a.getCrossProduct(b).y * pitch < 0.0) shouldBe true
                (a.distance(b) in 0.43..0.49) shouldBe true
            }
            orbit.first().distance(orbit[10]) shouldBe (0.0 plusOrMinus 1e-6)
        }
    }

    "a spiral clips a side block clear of the centre arc and detonates at that face" {
        withShotFixture { f ->
            val block = mockk<Block>(relaxed = true)
            val bounds = BoundingBox(-2.0, 64.0, 36.0, -1.0, 65.0, 37.0)
            f.ray = { origin, direction, length ->
                bounds.rayTrace(origin.toVector(), direction, length)?.let { RayTraceResult(it.hitPosition, block, it.hitBlockFace) }
            }
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns emptyList()
            val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
            f.fire(packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)) shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            val start = f.rays.first()
            // Gravity alone leaves the X/Z heading unchanged, entirely on the open side of this block.
            bounds.rayTrace(start.origin.toVector(), start.direction, 100.0) shouldBe null
            val last = f.rays.last()
            val hit = requireNotNull(bounds.rayTrace(last.origin.toVector(), last.direction, last.distance))
            hit.hitBlockFace shouldBe BlockFace.EAST
            val blast = hit.hitPosition.subtract(last.direction.clone().multiply(.06))
            verify(exactly = 1) {
                f.world.getNearbyEntities(match<Location> { it.toVector().distance(blast) < 1e-8 }, 3.0, 3.0, 3.0)
            }
        }
    }

    "a point blank untraced rocket still explodes unless particles are switched off before contact" {
        for (enabled in listOf(true, false)) withShotFixture { f ->
            f.enableVisuals()
            every { Bukkit.createBlockData(Material.SHROOMLIGHT) } returns mockk(relaxed = true)
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns emptyList()
            every { f.world.getNearbyPlayers(any<Location>(), 64.0) } returns listOf(f.player)
            val hit = RayTraceResult(Vector(0.0, f.eye.y, .35), f.target)
            f.aimHit = hit
            // Equal spread selects only the first tracer. The last pellet alone makes contact.
            f.ray = { _, _, _ -> if (f.rays.size == 4) hit else null }
            f.fire(f.spec.copy(projectile = FirearmProjectile.ROCKET, pellets = 4, range = 4.0)) shouldBe true
            f.births.size shouldBe 1
            f.particlesEnabled = enabled
            f.until { f.scheduler.timerCount() == 0 }
            f.removals.size shouldBe 1
            verify(exactly = if (enabled) 6 else 0) {
                f.world.spawnParticle(Particle.EXPLOSION, listOf(f.player), f.player, any<Double>(), any<Double>(),
                    any<Double>(), 1, 0.0, 0.0, 0.0, 0.0, null, true)
            }
        }
    }

    "the packed RPG has a distinct launch for both listeners under every shared preset" {
        val packed = packedFirearms.getValue("gold_guns:gold_rpg_7")
        val rocket = packed.spec(TttFirearmCatalog.specs.getValue(packed.profile))
        for (preset in FirearmSoundPreset.entries) withShotFixture { f ->
            f.preset = preset
            f.soundsEnabled = true
            val listener = mockk<Player>(relaxed = true)
            every { listener.location } returns f.eye.clone().add(8.0, 0.0, 0.0)
            every { f.world.players } returns listOf(f.player, listener)
            f.fire(rocket) shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 1) {
                f.player.playSound(f.player, "arc:weapon_rpg_7_fire", SoundCategory.PLAYERS, 4f, 1f)
                listener.playSound(any<Location>(), "arc:weapon_rpg_7_fire", SoundCategory.PLAYERS, 4f, 1f)
            }
            verify(exactly = 0) {
                f.player.playSound(f.player, match<String> { it != "arc:weapon_rpg_7_fire" }, any(), any(), any())
                f.world.playSound(any<Location>(), Sound.ENTITY_GENERIC_EXPLODE, any(), any(), any())
            }
        }
    }

    "RPG blasts reach the shooter from a distant impact while grenades stay local and mute is respected" {
        for ((item, distance, volume) in listOf(Triple("gold_rpg_7", 100.0, 10f), Triple("gold_m79", 8.0, 1f))) {
            val packed = packedFirearms.getValue("gold_guns:$item")
            for (enabled in listOf(true, false)) withShotFixture { f ->
                f.soundsEnabled = enabled
                f.aimAtPlane(Vector(0.0, f.eye.y, distance), BlockFace.NORTH) { RayTraceResult(it, f.target) }
                every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns emptyList()
                f.fire(packed.spec(TttFirearmCatalog.specs.getValue(packed.profile)).copy(spreadDegrees = 0.0)) shouldBe true
                f.until { f.scheduler.timerCount() == 0 }
                val hit = f.planeHit
                hit.z shouldBe (distance plusOrMinus 1e-8)
                if (item == "gold_rpg_7") {
                    (f.eye.y - hit.y in 6.0..7.0) shouldBe true
                    (hit.x in 0.6..0.8) shouldBe true
                }
                val blast = hit.clone().subtract(f.rays.last().direction.clone().multiply(.06))
                verify(exactly = if (enabled) 1 else 0) {
                    f.world.playSound(match<Location> { it.toVector().distance(blast) < 1e-8 },
                        Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.PLAYERS, volume, .85f)
                }
                if (!enabled) verify(exactly = 0) {
                    f.player.playSound(f.player, any<String>(), any(), any(), any())
                    f.world.playSound(any<Location>(), Sound.ENTITY_GENERIC_EXPLODE, any(), any(), any())
                }
            }
        }
    }

    "launcher blasts use radial falloff and respect both target admission and cover" {
        for (covered in listOf(false, true)) withShotFixture { f ->
            val contact = Vector(0.0, 65.0, 2.0)
            val wall = mockk<Block>(relaxed = true)
            val outsider = mockk<Player>(relaxed = true)
            every { outsider.isValid } returns true
            every { f.target.boundingBox } returns BoundingBox(-.3, 64.0, 2.5, .3, 66.0, 3.1)
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns
                listOf(f.player, outsider, f.target)
            every { f.world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns
                if (covered) RayTraceResult(contact, wall, null) else null
            f.ray = { _, _, _ -> RayTraceResult(contact.clone(), wall, null) }
            f.fire(TttFirearmCatalog.specs.getValue(FirearmId.HAND_CANNON).copy(projectile = FirearmProjectile.ROCKET)) shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.until { if (covered) f.rays.isNotEmpty() else f.hits.isNotEmpty() }
            if (covered) f.hits.size shouldBe 0
            else {
                f.hits.size shouldBe 1
                (f.hits.single().second in 0.1..15.99) shouldBe true
                f.hitDetails.single().headshot shouldBe false
            }
            verify(exactly = 0) { outsider.boundingBox }
        }
        firearmBlastDamage(20.0, 0.0, 3.0) shouldBe 20.0
        firearmBlastDamage(20.0, 1.5, 3.0) shouldBe 12.5
        firearmBlastDamage(20.0, 3.0, 3.0) shouldBe 0.0
    }

    "blast candidates remain queued across the same per-tick work budget" {
        withShotFixture { f ->
            var examined = 0
            every { f.target.boundingBox } answers {
                examined++
                BoundingBox(-.3, 64.0, 2.5, .3, 66.0, 3.1)
            }
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns List(250) { f.target }
            every { f.world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns null
            f.ray = { _, _, _ -> RayTraceResult(Vector(0.0, 65.0, 2.0), mockk<Block>(relaxed = true), null) }
            f.fire(TttFirearmCatalog.specs.getValue(FirearmId.HAND_CANNON).copy(projectile = FirearmProjectile.ROCKET)) shouldBe true
            f.until { examined > 0 }
            (examined <= 96) shouldBe true
            f.hits.size shouldBe 0
            f.until(500) { f.hits.isNotEmpty() }
            examined shouldBe 250
            f.hits.size shouldBe 1
        }
    }

    "a blast detonating on the last flight tick keeps its accepted work after expiry" {
        withShotFixture { f ->
            var contact = Vector()
            every { f.target.boundingBox } answers {
                BoundingBox(contact.x - .3, contact.y - 1, contact.z + .4,
                    contact.x + .3, contact.y + 1, contact.z + 1.0)
            }
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns List(4) { f.target }
            every { f.world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns null
            f.ray = { origin, direction, _ ->
                if (f.rays.size < 40) null else {
                    contact = origin.toVector().add(direction.clone())
                    RayTraceResult(contact.clone(), mockk<Block>(relaxed = true), null)
                }
            }
            f.fire(TttFirearmCatalog.specs.getValue(FirearmId.HAND_CANNON)
                .copy(range = 160.0, spreadDegrees = 0.0, projectile = FirearmProjectile.ROCKET)) shouldBe true
            f.until { f.rays.size >= 20 }
            f.until { f.hits.isNotEmpty() }
            f.rays.last().tick shouldBe 40
            f.hits.size shouldBe 1
        }
    }

    "blast cover never queries an unloaded intervening chunk" {
        withShotFixture { f ->
            var examined = false
            f.eye.x = 15.5
            f.eye.z = 12.0
            every { f.world.isChunkLoaded(0, 1) } returns false
            every { f.target.boundingBox } answers {
                examined = true
                BoundingBox(16.2, 64.0, 17.2, 16.8, 66.0, 17.8)
            }
            every { f.world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns listOf(f.target)
            f.ray = { _, _, _ -> RayTraceResult(Vector(15.5, 65.0, 15.5), mockk<Block>(relaxed = true), null) }
            f.fire(TttFirearmCatalog.specs.getValue(FirearmId.HAND_CANNON).copy(projectile = FirearmProjectile.ROCKET)) shouldBe true
            f.until { examined }
            f.hits.size shouldBe 0
            verify(exactly = 0) { f.world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) }
        }
    }

    "loaded segment clipping protects negative coordinates exact endpoints and diagonal corner crossings" {
        firearmLoadedRange(Vector(15.0, 64.0, 0.0), Vector(1.0, 0.0, 0.0), 1.0) { x, _ -> x == 0 } shouldBe (.99 plusOrMinus 1e-8)
        firearmLoadedRange(Vector(-.2, 64.0, 0.0), Vector(-1.0, 0.0, 0.0), 32.0) { x, _ -> x == -1 } shouldBe (15.79 plusOrMinus 1e-8)
        firearmLoadedRange(Vector(16.0, 64.0, 0.0), Vector(-1.0, 0.0, 0.0), 32.0) { x, _ -> x == 1 } shouldBe 0.0
        firearmLoadedRange(Vector(15.9, 64.0, 15.0), Vector(1.0, 0.0, 1.0).normalize(), 32.0) { x, _ -> x == 0 } shouldBe
            ((.1 * kotlin.math.sqrt(2.0) - .01) plusOrMinus 1e-8)
        firearmLoadedRange(Vector(15.0, 64.0, 15.0), Vector(1.0, 0.0, 1.0).normalize(), 32.0) { x, z -> x == z } shouldBe
            ((kotlin.math.sqrt(2.0) - .01) plusOrMinus 1e-8)
        firearmLoadedRange(Vector(), Vector(-0.0, 1.0, 0.0), 32.0) { _, _ -> true } shouldBe 32.0
    }

    "automatic weapons fire successive rounds while shotguns keep one pellet volley and total damage" {
        firearmRoundPellets(TttFirearmCatalog.specs.getValue(FirearmId.G36)) shouldBe listOf(1, 1, 1)
        firearmRoundPellets(TttFirearmCatalog.specs.getValue(FirearmId.RPL_20)) shouldBe listOf(1, 1, 1, 1)
        firearmRoundPellets(TttFirearmCatalog.specs.getValue(FirearmId.DOUBLE_BARREL)) shouldBe listOf(10)
        firearmRoundPellets(TttFirearmCatalog.specs.getValue(FirearmId.VEPR_12)) shouldBe listOf(8)
        for (spec in TttFirearmCatalog.specs.values) firearmRoundPellets(spec).sum() shouldBe spec.pellets
    }

    "partial triggers preserve each configured round pellet allocation and every other weapon property" {
        val burst = TttFirearmCatalog.specs.getValue(FirearmId.G36)
        firearmTriggerSpec(burst, 0) shouldBe null
        firearmTriggerSpec(burst, -1) shouldBe null
        firearmTriggerSpec(burst, 30) shouldBe burst
        for (pellets in listOf(3, 4, 5, 8)) {
            val spec = burst.copy(pellets = pellets)
            val pattern = firearmRoundPellets(spec)
            for (rounds in 1..spec.roundsPerShot) {
                val partial = requireNotNull(firearmTriggerSpec(spec, rounds))
                partial shouldBe spec.copy(roundsPerShot = rounds, pellets = pattern.take(rounds).sum())
                firearmRoundPellets(partial) shouldBe pattern.take(rounds)
            }
        }
        for (id in listOf(FirearmId.DOUBLE_BARREL, FirearmId.VEPR_12)) {
            val spec = TttFirearmCatalog.specs.getValue(id)
            firearmTriggerSpec(spec, 1) shouldBe spec
        }
    }

    "partial bursts physically launch only their paid rounds and report completion after the final muzzle" {
        for (rounds in 1..2) withShotFixture { f ->
            f.enableVisuals()
            val configured = TttFirearmCatalog.specs.getValue(FirearmId.G36)
            val partial = requireNotNull(firearmTriggerSpec(configured, rounds))
            val completed = mutableListOf<Pair<Boolean, Int>>()
            f.fire(partial, afterFiring = { completed += it to f.births.size }) shouldBe true
            completed shouldBe emptyList()
            f.until { completed.isNotEmpty() }
            completed shouldBe listOf(true to rounds)
            f.births.size shouldBe rounds
            f.scheduler.tick(50)
            f.births.size shouldBe rounds
            completed.size shouldBe 1
        }
    }

    "completion follows the last delayed round and leaves accepted bullets eligible for damage" {
        withShotFixture { f ->
            f.enableVisuals()
            val burst = TttFirearmCatalog.specs.getValue(FirearmId.G36).copy(spreadDegrees = 0.0)
            val completed = mutableListOf<Pair<Boolean, Int>>()
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone()), f.target) }
            f.fire(burst, afterFiring = {
                completed += it to f.births.size
                f.zoom = null // An ordinary reload may lower the model after the final muzzle.
            }) shouldBe true
            f.until { f.births.isNotEmpty() }
            completed shouldBe emptyList()
            f.until { completed.isNotEmpty() }
            completed shouldBe listOf(true to 3)
            f.until { f.hits.size == 3 }
            f.hits.sumOf { it.second } shouldBe (burst.damagePerPellet * 3 plusOrMinus 1e-8)
        }
    }

    "cancelled closed or unloaded bursts complete once without authorizing automatic reload" {
        val burst = TttFirearmCatalog.specs.getValue(FirearmId.G36)
        for (abort in listOf<(ShotFixture) -> Unit>(
            { it.valid = false },
            { it.shots.close() },
            { f -> every { f.world.isChunkLoaded(any<Int>(), any<Int>()) } returns false },
        )) withShotFixture { f ->
            f.enableVisuals()
            val completed = mutableListOf<Boolean>()
            f.fire(burst, afterFiring = completed::add) shouldBe true
            abort(f)
            f.scheduler.tick(50)
            completed shouldBe listOf(false)
            f.births.size shouldBe 1 // The accepted input already launched its first muzzle.
        }
        withShotFixture { f ->
            f.enableVisuals()
            val completed = mutableListOf<Boolean>()
            f.fire(burst, afterFiring = completed::add) shouldBe true
            f.until { f.births.size == 1 }
            f.valid = false
            f.scheduler.tick(50)
            completed shouldBe listOf(false)
            f.births.size shouldBe 1
        }
    }

    "short tracer is centered behind its collision point in vertical backward and diagonal directions" {
        for (direction in listOf(Vector(0, 0, 1), Vector(0, 0, -1), Vector(0, 1, 0), Vector(-3, 4, -7).normalize())) {
            val transform = firearmBulletTransform(direction, 1.35f, .056f)
            val tip = Vector3f(.5f, .5f, 1f).mul(transform.scale).rotate(transform.leftRotation).add(transform.translation)
            tip.length().toDouble() shouldBe (0.0 plusOrMinus 1e-6)
            val tail = Vector3f(.5f, .5f, 0f).mul(transform.scale).rotate(transform.leftRotation).add(transform.translation)
            tail.length().toDouble() shouldBe (1.35 plusOrMinus 1e-6)
            transform.scale.x shouldBe .056f
            transform.scale.y shouldBe .056f
        }
    }

    "the tracer grows from the actual muzzle and clips its last visible frame to close or distant contact" {
        for (wallZ in listOf(.20, 38.0)) withShotFixture { f ->
            f.enableVisuals()
            val rifle = TttFirearmCatalog.specs.getValue(FirearmId.G36).copy(pellets = 1, roundsPerShot = 1, spreadDegrees = 0.0)
            val wall = mockk<Block>(relaxed = true)
            every { wall.type } returns Material.GLASS
            val contact = Vector(0.0, f.eye.y, wallZ)
            f.aimHit = RayTraceResult(contact, wall, BlockFace.NORTH)
            var sweptContact: Vector? = null
            f.ray = { origin, direction, distance ->
                val toWall = (wallZ - origin.z) / direction.z
                if (toWall in 0.0..distance) {
                    val at = origin.toVector().add(direction.clone().multiply(toWall))
                    sweptContact = at
                    RayTraceResult(at, wall, BlockFace.NORTH)
                } else null
            }
            f.fire(rifle) shouldBe true
            f.until { f.removals.isNotEmpty() }
            val birth = f.frames.first()
            val hit = f.frames.last()
            birth.transform.scale.z shouldBe .032f
            birth.transformTicks shouldBe 0
            hit.position.toVector().distance(requireNotNull(sweptContact)) shouldBe (0.0 plusOrMinus 1e-8)
            hit.position.z shouldBe (wallZ plusOrMinus 1e-8)
            hit.transform.scale.z.toDouble() shouldBe (minOf(2.1, hit.position.distance(f.frames[f.frames.lastIndex - 1].position)) plusOrMinus 1e-6)
            val duration = if (wallZ < 1) 0 else 1
            hit.teleportTicks shouldBe duration
            hit.transformTicks shouldBe duration
            if (wallZ < 1) (hit.transform.scale.x <= wallZ * .024 + 1e-7) shouldBe true
            else {
                f.frames.size shouldBe 3
                f.frames[1].position.distance(birth.position) shouldBe (26.0 plusOrMinus 1e-6)
                (hit.position.y < contact.y) shouldBe true
                hit.transform.scale.x shouldBe .10f
            }
            f.removals.single() - f.rays.last().tick shouldBe 2
        }
    }

    "the fading trail starts after each real sweep and clips before near cover or switched-off particles" {
        for ((enabled, wallZ) in listOf(true to 38.0, true to .20, false to 38.0)) withShotFixture { f ->
            f.enableVisuals()
            f.particlesEnabled = enabled
            val rifle = TttFirearmCatalog.specs.getValue(FirearmId.G36).copy(pellets = 1, roundsPerShot = 1, spreadDegrees = 0.0)
            val wall = mockk<Block>(relaxed = true)
            f.aimHit = RayTraceResult(Vector(0.0, f.eye.y, wallZ), wall, BlockFace.NORTH)
            var contact: Vector? = null
            f.ray = { origin, direction, length ->
                val distance = (wallZ - origin.z) / direction.z
                if (distance in 0.0..length) {
                    contact = origin.toVector().add(direction.clone().multiply(distance))
                    RayTraceResult(requireNotNull(contact), wall, BlockFace.NORTH)
                } else null
            }
            val trail = mutableListOf<Pair<Int, Vector>>()
            every { f.world.getNearbyPlayers(any<Location>(), 64.0) } returns listOf(f.player)
            every { f.world.spawnParticle(Particle.DUST_COLOR_TRANSITION, listOf(f.player), f.player,
                any<Double>(), any<Double>(), any<Double>(), 1, 0.0, 0.0, 0.0, 0.0, any<Particle.DustTransition>(), true) } answers {
                trail += f.tick to Vector(arg<Double>(3), arg<Double>(4), arg<Double>(5))
            }
            f.fire(rifle) shouldBe true
            trail.isEmpty() shouldBe true
            f.until { contact != null }
            if (enabled && wallZ > 1.0) {
                val groups = trail.groupBy { it.first }
                groups.keys shouldBe f.rays.map { it.tick }.toSet()
                for (ray in f.rays) {
                    val along = groups.getValue(ray.tick).map { (_, point) ->
                        val delta = point.clone().subtract(ray.origin.toVector())
                        val distance = delta.dot(ray.direction)
                        delta.distance(ray.direction.clone().multiply(distance)) shouldBe (0.0 plusOrMinus 1e-7)
                        distance
                    }
                    val end = minOf(ray.distance, (wallZ - ray.origin.z) / ray.direction.z)
                    along.first() shouldBe (1.5 plusOrMinus 1e-7)
                    (along.size in 2..8 && along.zipWithNext().all { (a, b) -> a < b }) shouldBe true
                    along.last() shouldBe (end - 1.0 plusOrMinus 1e-7)
                }
            } else trail.isEmpty() shouldBe true
        }
    }

    "point blank zeroing keeps the muzzle before contact and never reverses or produces NaN" {
        val direction = Vector(0, 0, 1)
        val offset = Vector(-.5, -.2, 2.0)
        for (distance in listOf(0.0, .01, .2, 2.0, 30.0)) {
            val clipped = firearmMuzzleBeforeContact(offset, direction, distance)
            (clipped.z <= (distance - .03).coerceAtLeast(0.0) + 1e-8) shouldBe true
            val velocity = firearmZeroingDirection(clipped, direction.clone().multiply(distance), direction)
            velocity.length() shouldBe (1.0 plusOrMinus 1e-8)
            (velocity.dot(direction) > 0.0) shouldBe true
        }
    }

    "a close shot emits at input and sweeps on the next flight tick" {
        withShotFixture { f ->
            f.enableVisuals()
            f.soundsEnabled = true
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone()), f.target) }
            f.fire() shouldBe true
            f.births.single().first shouldBe 0
            verify(exactly = 1) { f.player.playSound(f.player, "arc:weapon_vss_fire", SoundCategory.PLAYERS, 4f, 1f) }
            f.hits.size shouldBe 0
            f.until { f.hits.isNotEmpty() }
            f.rays.single().tick shouldBe 1
        }
    }

    "aim narrows single bullet spread while a shotgun keeps its pattern" {
        val rifle = TttFirearmCatalog.specs.getValue(FirearmId.G36)
        firearmSpreadDegrees(rifle, false) shouldBe rifle.spreadDegrees
        firearmSpreadDegrees(rifle, true) shouldBe rifle.spreadDegrees * .65
        val shotgun = TttFirearmCatalog.specs.getValue(FirearmId.VEPR_12)
        firearmSpreadDegrees(shotgun, true) shouldBe shotgun.spreadDegrees
        firearmSpreadDegrees(rifle.copy(spreadDegrees = 0.0), true) shouldBe 0.0
    }

    "closest points use the complete swept segment including zero length and the near miss boundary" {
        val start = Vector(0.0, 64.0, 0.0)
        val end = Vector(0.0, 64.0, 10.0)
        firearmClosestPointOnSegment(Vector(1.0, 65.0, 5.0), start, end) shouldBe Vector(0.0, 64.0, 5.0)
        firearmClosestPointOnSegment(Vector(0.0, 64.0, -1.0), start, end) shouldBe start
        firearmClosestPointOnSegment(Vector(0.0, 64.0, 11.0), start, end) shouldBe end
        firearmClosestPointOnSegment(Vector(1.0, 65.0, 5.0), start, start) shouldBe start
        for ((offset, inside) in listOf(2.0 to true, 2.0001 to false)) {
            val eye = Vector(offset, 64.0, 5.0)
            (eye.distanceSquared(firearmClosestPointOnSegment(eye, start, end)) <= 4.0) shouldBe inside
        }
        start shouldBe Vector(0.0, 64.0, 0.0)
        end shouldBe Vector(0.0, 64.0, 10.0)
    }

    "recoil packets add only their delta and recovery preserves independent mouse movement" {
        withShotFixture { f ->
            val kick = firearmRecoilPacket(.2f, -2f)
            kick.isRelativeYaw shouldBe true
            kick.isRelativePitch shouldBe true
            var currentPitch = 10f + kick.pitch
            currentPitch += 7f // a real mouse movement after the kick
            var debt = -kick.pitch
            repeat(30) {
                val recovered = firearmRecoilRecovery(debt)
                currentPitch += recovered
                debt -= recovered
            }
            currentPitch.toDouble() shouldBe (17.0 plusOrMinus 1e-5)
            debt shouldBe 0f
            f.scheduler.timerCount() shouldBe 0
        }
    }

    "a burst sends distinct kicks and returns its entire relative camera offset after the last round" {
        withShotFixture { f ->
            val deltas = f.observeRecoil()
            val rifle = TttFirearmCatalog.specs.getValue(FirearmId.G36)
            f.shots.fireBurst(f.player, rifle, { f.zoom != null }, { true }, { false }, 1.0,
                FirearmBurst(3, 2, null) { true }, {}) { _, _, _ -> false } shouldBe true
            f.zoom = 1.15f // Raise the sight after the first muzzle, before the two queued rounds.
            f.until { f.scheduler.timerCount() == 0 }
            val kicks = deltas.filter { it.second.pitch < 0f }
            kicks.size shouldBe 3
            kicks.first().first shouldBe 0
            (-kicks[1].second.pitch < -kicks[0].second.pitch) shouldBe true
            deltas.filter { it.second.pitch > 0f }.all { it.first >= kicks.last().first + 2 } shouldBe true
            deltas.all { it.second.isRelativePitch && it.second.isRelativeYaw } shouldBe true
            deltas.sumOf { it.second.pitch.toDouble() } shouldBe (0.0 plusOrMinus 1e-5)
            deltas.sumOf { it.second.yaw.toDouble() } shouldBe (0.0 plusOrMinus 1e-5)
        }
    }

    "vertical recoil never creates recovery debt for an angle the client cannot apply" {
        firearmRecoilKick(-90f, 3f, 0f) shouldBe 0f
        firearmRecoilKick(-89.7f, 3f, 0f).toDouble() shouldBe (-.3 plusOrMinus 1e-5)
        firearmRecoilKick(89f, 3f, 0f) shouldBe -3f
        firearmRecoilKick(0f, 3f, 8.5f) shouldBe -.5f
        firearmRecoilKick(0f, 3f, 10f) shouldBe 0f
    }

    "a held magazine keeps a kick on every round inside the camera limit" {
        withShotFixture { f ->
            val deltas = f.observeRecoil()
            val gun = TttFirearmCatalog.specs.getValue(FirearmId.RPL_20)
            f.shots.fireBurst(f.player, gun, { false }, { true }, { false }, 1.0,
                FirearmBurst(20, 2, null) { true }, {}) { _, _, _ -> false } shouldBe true
            f.until(100) { f.scheduler.timerCount() == 0 }
            deltas.count { it.second.pitch < 0f } shouldBe 20
            var offset = 0.0
            for ((_, rotation) in deltas) {
                offset += rotation.pitch
                (offset in -9.00001..0.00001) shouldBe true
            }
            offset shouldBe (0.0 plusOrMinus 1e-5)
        }
    }

    "admission reserves the whole trigger and a full engine or invalid shooter has no partial shot" {
        withShotFixture { f ->
            f.valid = false
            f.fire() shouldBe false
            f.scheduler.timerCount() shouldBe 0
            f.valid = true
            val scatter = f.spec.copy(pellets = 16)
            repeat(12) { f.fire(scatter) shouldBe true }
            var rejectedCompletions = 0
            f.fire(scatter, afterFiring = { rejectedCompletions++ }) shouldBe false
            rejectedCompletions shouldBe 0
            f.hits.isEmpty() shouldBe true
            val queriesBeforeClose = f.rays.size
            f.shots.close()
            f.scheduler.tick(3)
            f.rays.size shouldBe queriesBeforeClose
            f.scheduler.timerCount() shouldBe 0
            f.fire() shouldBe false
            rejectedCompletions shouldBe 0
        }
    }

    "flight sweeps each complete segment applies gravity and delivers one later entity impact" {
        withShotFixture { f ->
            f.ray = { origin, direction, _ ->
                if (origin.z >= 14.0) RayTraceResult(origin.toVector().add(direction.clone().multiply(3.0)), f.target) else null
            }
            f.fire() shouldBe true
            f.hits.isEmpty() shouldBe true
            f.until { f.hits.isNotEmpty() }
            f.rays.size shouldBe 2
            f.rays[0].distance shouldBe 15.0
            f.rays[1].origin.distance(f.rays[0].origin) shouldBe (15.0 plusOrMinus 1e-8)
            (f.rays[1].direction.y < f.rays[0].direction.y) shouldBe true
            f.hits.single().second shouldBe f.spec.damagePerPellet
            f.hits.single().first.distance(f.rays[1].origin.toVector()) shouldBe (3.0 plusOrMinus 1e-8)
            f.scheduler.tick(4)
            f.hits.size shouldBe 1
            verify(exactly = 0) { f.world.loadChunk(any<Int>(), any<Int>()) }
        }
    }

    "a wall terminates the bullet without an entity damage callback and an unloaded edge clips the ray" {
        withShotFixture { f ->
            val wall = mockk<Block>()
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone()), wall, null) }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.scheduler.tick(4)
            f.rays.size shouldBe 1
            f.hits.isEmpty() shouldBe true
        }
        withShotFixture { f ->
            f.eye = Location(f.world, 0.0, 64.0, 14.0)
            every { f.world.isChunkLoaded(any<Int>(), any<Int>()) } answers { secondArg<Int>() == 0 }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            val ray = f.rays.single()
            val endpoint = ray.origin.toVector().add(ray.direction.clone().multiply(ray.distance))
            endpoint.z shouldBe ((16.0 - .01 * ray.direction.z) plusOrMinus 1e-8)
            f.scheduler.tick(3)
            f.rays.size shouldBe 1
            f.hits.isEmpty() shouldBe true
        }
    }

    "muzzle birth and swept flight share their origin and each spread heading without root double rotation" {
        withShotFixture { f ->
            f.enableVisuals()
            f.eye = Location(f.world, 4.0, 64.0, 5.0, 123f, -37f)
            f.fire(f.spec.copy(pellets = 2, spreadDegrees = 3.0)) shouldBe true
            f.until { f.rays.size >= 2 }
            f.births.size shouldBe 2
            f.births.forEach { (_, location) -> location.yaw shouldBe 0f; location.pitch shouldBe 0f }
            f.frames.take(2).zip(f.rays.take(2)).forEach { (frame, ray) ->
                frame.position.toVector().distance(ray.origin.toVector()) shouldBe (0.0 plusOrMinus 1e-8)
                val heading = frame.transform.leftRotation.transform(Vector3f(0f, 0f, 1f))
                heading.distance(ray.direction.toVector3f()).toDouble() shouldBe (0.0 plusOrMinus 1e-6)
            }
        }
    }

    "a scattered volley draws three actual trajectories while every pellet still reaches its target" {
        withShotFixture { f ->
            f.enableVisuals()
            val shotgun = TttFirearmCatalog.specs.getValue(FirearmId.DOUBLE_BARREL)
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone().multiply(8.0)), f.target) }
            f.fire(shotgun) shouldBe true
            f.until { f.hits.isNotEmpty() }
            f.births.size shouldBe 3
            f.rays.size shouldBe shotgun.pellets
            f.hits.single().second shouldBe (shotgun.damagePerPellet * shotgun.pellets plusOrMinus 1e-8)
            val selected = f.frames.take(3).map { it.transform.leftRotation.transform(Vector3f(0f, 0f, 1f)) }
            selected.forEach { heading -> f.rays.any { it.direction.toVector3f().distance(heading) < 1e-5 } shouldBe true }
        }
    }

    "near crosshair contact and a blocked barrel retract the shared origin before the obstruction" {
        withShotFixture { f ->
            f.aimHit = RayTraceResult(Vector(0.0, 64.0, .2), f.target)
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            (f.rays.first().origin.z <= .17 + 1e-8) shouldBe true
            (f.rays.first().direction.z > 0.0) shouldBe true
        }
        withShotFixture { f ->
            f.barrelHit = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone().multiply(.3)), mockk<Block>(), null) }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.rays.first().origin.distance(f.eye) shouldBe (.27 plusOrMinus 1e-8)
        }
    }

    "flame leaves the same model muzzle as the bullet with a directed emission" {
        withShotFixture { f ->
            f.enableVisuals()
            f.fire(TttFirearmCatalog.specs.getValue(FirearmId.FIVE_SEVEN).copy(spreadDegrees = 0.0)) shouldBe true
            f.until { f.rays.isNotEmpty() }
            val birth = f.births.single().second
            val direction = f.rays.first().direction
            verify(exactly = 1) {
                f.world.spawnParticle(Particle.SMALL_FLAME, match<Location> { it.distance(birth) < 1e-8 }, 0,
                    match<Double> { kotlin.math.abs(it - direction.x) < 1e-8 },
                    match<Double> { kotlin.math.abs(it - direction.y) < 1e-8 },
                    match<Double> { kotlin.math.abs(it - direction.z) < 1e-8 }, .025)
            }
        }
    }

    "muzzle families stay compact and distinct including a flashless suppressor and a broad heavy shot" {
        val samples = mutableListOf<Map<String, Any>>()
        for (id in listOf(FirearmId.FIVE_SEVEN, FirearmId.G36, FirearmId.HAND_CANNON,
            FirearmId.FLINTLOCK, FirearmId.VSS_VINTOREZ)) withShotFixture { f ->
            f.enableVisuals()
            val spec = TttFirearmCatalog.specs.getValue(id).copy(pellets = 1, roundsPerShot = 1, spreadDegrees = 0.0)
            f.fire(spec) shouldBe true
            f.until { f.births.isNotEmpty() }
            val muzzle = f.births.single().second
            val emissions = f.particleBirths
            (emissions.sumOf { maxOf(1, it.count) } <= 8) shouldBe true
            emissions.forEach { (particle, at, _, offsets) ->
                (at.distance(muzzle) <= .14) shouldBe true
                listOf(offsets.x, offsets.y, offsets.z).all(Double::isFinite) shouldBe true
                (particle == Particle.FLASH || particle == Particle.EXPLOSION) shouldBe false
            }
            val flames = emissions.filter { it.particle == Particle.FLAME || it.particle == Particle.SMALL_FLAME }
            when (id) {
                FirearmId.VSS_VINTOREZ -> {
                    flames.size shouldBe 0
                    emissions.map { it.particle } shouldBe listOf(Particle.SMOKE)
                }
                FirearmId.HAND_CANNON -> {
                    flames.size shouldBe 3
                    val flanks = flames.drop(1).map { it.at.toVector().subtract(muzzle.toVector()) }
                    flanks[0].distance(flanks[1]) shouldBe (.18 plusOrMinus 1e-8)
                }
                FirearmId.FLINTLOCK -> emissions.single { it.particle == Particle.SMOKE }.count shouldBe 6
                FirearmId.FIVE_SEVEN -> flames.single().particle shouldBe Particle.SMALL_FLAME
                else -> flames.single().particle shouldBe Particle.FLAME
            }
            samples += mapOf("weapon" to id, "profile" to firearmFlightProfile(id),
                "muzzle" to listOf(muzzle.x, muzzle.y, muzzle.z), "emissions" to emissions.map { emission ->
                    mapOf("particle" to emission.particle.name, "position" to listOf(emission.at.x, emission.at.y, emission.at.z),
                        "count" to emission.count, "offsets" to listOf(emission.offsets.x, emission.offsets.y, emission.offsets.z),
                        "extra" to emission.extra)
                })
        }
        System.getenv("ARC_EVENTS_FIREARM_FEEL_PREVIEW")?.let { output ->
            val path = Path.of(output)
            path.parent?.let(Files::createDirectories)
            Files.writeString(path, GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                "evidence" to "Production muzzle particle calls and profiles; emission data only, not native particle playback or audio",
                "samples" to samples,
            )))
        }
    }

    "queued burst rounds use the current muzzle pose after an aim toggle" {
        withShotFixture { f ->
            f.enableVisuals()
            f.scopedViewmodel = true
            f.zoom = 3f
            every { f.world.rayTrace(any(), any(), any(), FluidCollisionMode.NEVER, true, .12, any()) } returns null
            f.fire(f.spec.copy(roundsPerShot = 2, pellets = 2), aiming = true) shouldBe true
            f.until { f.births.size == 1 }
            val first = firearmMuzzleOffset(f.spec.id, f.eye.direction, f.eye.yaw, true, false, true, 3f)
            f.births[0].second.toVector().distance(f.eye.toVector().add(first)) shouldBe (0.0 plusOrMinus 1e-8)
            f.zoom = null // RMB lowered the current scoped model before the next round launches.
            f.until { f.births.size == 2 }
            val second = firearmMuzzleOffset(f.spec.id, f.eye.direction, f.eye.yaw, false, false, true)
            f.births[1].second.toVector().distance(f.eye.toVector().add(second)) shouldBe (0.0 plusOrMinus 1e-8)
        }
    }

    "private practice keeps bystanders out of the firing line, particles and gunshots" {
        withShotFixture { f ->
            f.enableVisuals()
            f.soundsEnabled = true
            val ally = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            val outside = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            every { ally.location } returns ally.eyeLocation
            every { outside.location } returns outside.eyeLocation
            val viewers = listOf(f.player, ally)
            every { f.world.players } returns viewers + outside
            every { f.world.getNearbyPlayers(any<Location>(), 64.0) } returns viewers + outside
            f.practiceViewers = { viewers }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.filters.last().test(outside) shouldBe false
            f.filters.last().test(ally) shouldBe true
            f.filters.last().test(mockk<Zombie>(relaxed = true)) shouldBe false
            f.particleBirths.isEmpty() shouldBe true
            verify(atLeast = 1) {
                ally.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any<Float>(), any<Float>())
                f.world.spawnParticle(Particle.SMOKE, viewers, f.player, any<Double>(), any<Double>(), any<Double>(),
                    any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>(), anyNullable<Any>(), false)
            }
            verify(exactly = 0) {
                outside.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "a protected living body collides with the bullet without receiving a damage callback" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val protected = mockk<Player>(relaxed = true)
            every { protected.isDead } returns false
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction), protected) }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.filters.last().test(protected) shouldBe true
            f.scheduler.tick(4)
            f.rays.size shouldBe 1
            f.hits.isEmpty() shouldBe true
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), "arc:bullet_impact", SoundCategory.PLAYERS, 1f, 1f)
                f.world.playSound(any<Location>(), any<Sound>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "one shotgun volley aggregates all target pellets before invoking native damage" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val shotgun = TttFirearmCatalog.specs.getValue(FirearmId.DOUBLE_BARREL).copy(spreadDegrees = 0.0)
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone()), f.target) }
            f.fire(shotgun) shouldBe true
            f.until { f.hits.isNotEmpty() }
            f.rays.size shouldBe shotgun.pellets
            f.hits.size shouldBe 1
            f.hits.single().second shouldBe ((shotgun.pellets * shotgun.damagePerPellet) plusOrMinus 1e-8)
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), "arc:bullet_impact", SoundCategory.PLAYERS, 1f, 1f)
            }
        }
    }

    "rapid bursts space reports by two ticks without skipping a round or silencing the next trigger" {
        for (interval in listOf(1, 2)) withShotFixture { f ->
            f.soundsEnabled = true
            val spec = TttFirearmCatalog.specs.getValue(FirearmId.RPL_20)
            val releases = mutableListOf<Int>()
            val reports = mutableListOf<Int>()
            val pitches = mutableListOf<Float>()
            every { f.player.playSound(f.player, "arc:weapon_rpl_20_fire", SoundCategory.PLAYERS, 3.4f, any<Float>()) } answers {
                reports += f.tick
                pitches += arg<Float>(4)
            }
            repeat(2) {
                val burst = FirearmBurst(4, interval, null) { releases += f.tick; true }
                var finished = false
                f.shots.fireBurst(f.player, spec, { false }, { true }, { false }, 1.0, burst,
                    { finished = it }) { _, _, _ -> false } shouldBe true
                f.until { finished }
            }
            releases.size shouldBe 8
            reports shouldBe releases.chunked(4).flatMap { ticks ->
                if (interval == 1) listOf(ticks[0], ticks[2]) else ticks
            }
            pitches.first() shouldBe .88f
            pitches[pitches.size / 2] shouldBe .88f
            pitches.all { it in 0.88f * .97f..0.88f * 1.03f } shouldBe true
        }
    }

    "the shooter gets one following sound and other clients get one positional sample within event range" {
        for ((id, range) in listOf(FirearmId.FIVE_SEVEN to 96, FirearmId.G36 to 128, FirearmId.HAND_CANNON to 144,
            FirearmId.FLINTLOCK to 112, FirearmId.VSS_VINTOREZ to 80)) withShotFixture { f ->
            f.eventFeedback = true
            f.soundsEnabled = true
            val gun = requireNotNull(firearmTriggerSpec(TttFirearmCatalog.specs.getValue(id), 1))
            val cue = FirearmSoundPreset.ORIGINAL.soundKey(gun)
            val muzzle = f.eye.clone().add(firearmMuzzleOffset(id, f.eye.direction, f.eye.yaw,
                aiming = false, leftHand = false))
            val inside = mockk<Player>(relaxed = true)
            val outside = mockk<Player>(relaxed = true)
            every { inside.location } returns muzzle.clone().add(range - .5, 0.0, 0.0)
            every { outside.location } returns muzzle.clone().add(range + .5, 0.0, 0.0)
            every { f.world.players } returns listOf(f.player, inside, outside)
            var finished = false
            f.fire(gun, afterFiring = { finished = it }) shouldBe true
            f.until { finished }
            verify(exactly = 1) {
                f.player.playSound(f.player, cue, SoundCategory.PLAYERS, range / 16f, firearmFlightProfile(id).pitch)
            }
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), cue, any(), any(), any())
                f.player.playSound(any<Location>(), cue, any(), any(), any())
                outside.playSound(any<Location>(), cue, any(), any(), any())
            }
            verify(exactly = 1) {
                inside.playSound(match<Location> { it.world === f.world && it.distanceSquared(muzzle) < 1e-8 },
                    cue, SoundCategory.PLAYERS, range / 16f, firearmFlightProfile(id).pitch)
            }
        }
    }

    "a private marker and snare require accepted damage and coalesce a shotgun volley hitting two targets" {
        for ((contact, accepted, particles) in listOf(Triple(false, false, true), Triple(true, false, true),
            Triple(true, true, true), Triple(true, true, false))) withShotFixture { f ->
            f.eventFeedback = true
            f.soundsEnabled = true
            if (particles) f.enableVisuals()
            val other = f.listener(f.eye.clone().add(0.0, 0.0, 8.0))
            var pellets = 0
            f.ray = { origin, direction, _ ->
                if (!contact) null else RayTraceResult(origin.toVector().add(direction.clone()),
                    if (pellets++ % 2 == 0) f.target else other)
            }
            var damageCalls = 0
            val shotgun = TttFirearmCatalog.specs.getValue(FirearmId.DOUBLE_BARREL).copy(spreadDegrees = 0.0)
            f.shots.fire(f.player, shotgun, { false }, { true }, { it === other || it === f.target }) { _, _, _ ->
                damageCalls++
                accepted
            } shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            damageCalls shouldBe if (contact) 2 else 0
            val expected = if (accepted) 1 else 0
            f.markers.map { it.first } shouldBe List(expected) { f.player }
            verify(exactly = expected) {
                f.player.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_SNARE, SoundCategory.PLAYERS, .64f, any<Float>())
            }
            verify(exactly = 0) {
                other.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_SNARE, any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "only a boosted headshot on the first accepted target earns the critical mark and snare" {
        for ((bodyAccepted, multiplier, critical) in listOf(Triple(true, 1.5, false),
            Triple(false, 1.0, false), Triple(false, 1.5, true))) withShotFixture { f ->
            f.eventFeedback = true
            f.soundsEnabled = true
            val other = f.listener(f.eye.clone().add(0.0, 0.0, 2.0))
            var pellet = 0
            f.ray = { _, _, _ ->
                if (pellet++ == 0) RayTraceResult(Vector(0.0, f.targetEyeY - 1.0, 1.0), f.target)
                else RayTraceResult(other.eyeLocation.toVector(), other)
            }
            f.shots.fire(f.player, f.spec.copy(pellets = 2), { false }, { true },
                { it === f.target || it === other }, headshotMultiplier = multiplier) { target, _, _ ->
                target === other || bodyAccepted
            } shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.markers shouldBe listOf(Triple(f.player, critical, false))
            verify(exactly = 1) {
                f.player.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_SNARE, SoundCategory.PLAYERS,
                    .64f, if (critical) 1.95f else 1.65f)
            }
        }
    }

    "infected headshots use the adventure threshold once, even with a different PvP multiplier" {
        for ((offset, critical, removed) in listOf(Triple(.351, false, false), Triple(.35, true, false),
            Triple(.1, true, true))) withShotFixture { f ->
            var present = true
            val mob = mockk<Zombie>(relaxed = true) {
                every { uniqueId } returns UUID.randomUUID()
                every { isValid } answers { present }
                every { isDead } returns false
                every { scoreboardTags } returns emptySet()
                every { eyeLocation } returns Location(f.world, 0.0, f.targetEyeY, 1.0)
            }
            f.ray = { _, _, _ -> RayTraceResult(Vector(0.0, f.targetEyeY - offset, 1.0), mob) }
            val damage = mutableListOf<Double>()
            f.shots.fire(f.player, f.spec, { false }, { true }, { it === mob }, headshotMultiplier = 2.5) { _, hit, base ->
                damage += base * if (hit.checkZombieHeadshot(mob)) 1.75 else 1.0
                present = !removed
                true
            } shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            damage shouldBe listOf(f.spec.damagePerPellet * if (critical) 1.75 else 1.0)
            f.markers shouldBe listOf(Triple(f.player, critical, removed))
        }
    }

    "a confirmed match elimination is lethal even when the target stays alive for respawn" {
        for (eliminated in listOf(false, true)) withShotFixture { f ->
            f.ray = { _, _, _ -> RayTraceResult(Vector(0.0, f.targetEyeY, 1.0), f.target) }
            f.shots.fire(f.player, f.spec, { false }, { true }, { it === f.target }, headshotMultiplier = 1.5) { _, hit, _ ->
                hit.matchElimination = eliminated
                true
            } shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.markers shouldBe listOf(Triple(f.player, true, eliminated))
        }
    }

    "only an accepted kill gets a lethal mark, evaluated after damage" {
        for (accepted in listOf(false, true)) withShotFixture { f ->
            var dead = false
            every { f.target.isDead } answers { dead }
            f.ray = { _, _, _ -> RayTraceResult(Vector(0.0, f.targetEyeY, 1.0), f.target) }
            f.shots.fire(f.player, f.spec, { false }, { true }, { it === f.target }, headshotMultiplier = 1.5) { _, _, _ ->
                dead = true
                accepted
            } shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.markers shouldBe if (accepted) listOf(Triple(f.player, true, true)) else emptyList()
        }
    }

    "ordinary guns give the shooter the same immediate private mark and optional snare at any range" {
        for ((distance, accepted, sounds) in listOf(Triple(4, true, true), Triple(4, false, true),
            Triple(30, false, true), Triple(30, true, true), Triple(30, true, false))) withShotFixture { f ->
            f.soundsEnabled = sounds
            f.acceptsDamage = accepted
            f.ray = { origin, direction, length ->
                val travel = (distance - origin.z) / direction.z
                if (travel !in 0.0..length) null else RayTraceResult(origin.toVector().add(direction.clone().multiply(travel)), f.target)
            }
            f.fire() shouldBe true
            f.until { f.hits.isNotEmpty() }
            f.markers shouldBe if (accepted) listOf(Triple(f.player, false, false)) else emptyList()
            verify(exactly = if (accepted && sounds) 1 else 0) {
                f.player.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_SNARE, SoundCategory.PLAYERS, .64f, 1.65f)
            }
            f.until { f.scheduler.timerCount() == 0 }
            verify(exactly = 0) {
                f.displays.spawnText(any(), any())
                f.player.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_HAT, any<SoundCategory>(), any<Float>(), any<Float>())
                f.player.sendActionBar(any<Component>())
                f.player.showTitle(any<Title>())
                f.player.clearTitle()
            }
        }
    }

    "VSS fires its recorded rifle sample once on the moving shooter independently of particles and hits" {
        withShotFixture { f ->
            f.soundsEnabled = true
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 1) {
                f.player.playSound(f.player, "arc:weapon_vss_fire", SoundCategory.PLAYERS, 4f, 1f)
            }
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), Sound.ENTITY_ARROW_SHOOT, any<Float>(), any<Float>())
                f.world.playSound(any<Location>(), Sound.BLOCK_IRON_TRAPDOOR_CLOSE, any<Float>(), any<Float>())
            }
            f.hits.isEmpty() shouldBe true
        }
        withShotFixture { f ->
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 0) {
                f.player.playSound(f.player, any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
                f.world.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "every firearm starts with its own recorded sample through the players category" {
        for (spec in TttFirearmCatalog.specs.values) withShotFixture { f ->
            f.soundsEnabled = true
            var fired = false
            f.fire(requireNotNull(firearmTriggerSpec(spec, 1)), afterFiring = { fired = it }) shouldBe true
            f.until { fired }
            val key = if (spec.id == FirearmId.VSS_VINTOREZ) "arc:weapon_vss_fire"
                else "arc:weapon_${spec.id.name.lowercase()}_fire"
            val profile = firearmFlightProfile(spec.id)
            verify(exactly = 1) {
                f.player.playSound(f.player, key, SoundCategory.PLAYERS, profile.volume, profile.pitch)
            }
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), Sound.ENTITY_FIREWORK_ROCKET_BLAST, any<Float>(), any<Float>())
                f.world.playSound(any<Location>(), Sound.BLOCK_IRON_TRAPDOOR_CLOSE, any<Float>(), any<Float>())
            }
        }
    }

    "audition presets share their clip and preserve position and volume on audible rounds" {
        for ((preset, key) in listOf(
            FirearmSoundPreset.SHARP to "arc:weapon_preset_sharp_fire",
            FirearmSoundPreset.HEAVY to "arc:weapon_preset_heavy_fire",
            FirearmSoundPreset.ECHO to "arc:weapon_preset_echo_fire",
        )) {
            TttFirearmCatalog.specs.values.forEach { preset.soundKey(it) shouldBe key }
            for (id in listOf(FirearmId.VSS_VINTOREZ, FirearmId.AEK_971, FirearmId.DOUBLE_BARREL)) withShotFixture { f ->
                f.enableVisuals()
                f.soundsEnabled = true
                f.preset = preset
                val spec = TttFirearmCatalog.specs.getValue(id)
                val listener = mockk<Player>(relaxed = true)
                every { listener.location } returns f.eye.clone().add(7.0, 0.0, 0.0)
                every { f.world.players } returns listOf(f.player, listener)
                val muzzles = mutableListOf<Location>()
                every { listener.playSound(any<Location>(), key, SoundCategory.PLAYERS, any<Float>(), any<Float>()) } answers {
                    muzzles += firstArg<Location>().clone()
                }
                var fired = false
                f.fire(spec, afterFiring = { fired = it }) shouldBe true
                f.until { fired }
                val profile = firearmFlightProfile(id)
                val reports = if (id == FirearmId.AEK_971) 2 else 1
                verify(exactly = reports) {
                    listener.playSound(any<Location>(), key, SoundCategory.PLAYERS, profile.volume,
                        match { it in profile.pitch * .97f..profile.pitch * 1.03f })
                }
                muzzles.size shouldBe reports
                muzzles.forEach { sound ->
                    f.births.any { (_, bullet) -> sound.distanceSquared(bullet) < 1e-16 } shouldBe true
                }
            }
        }
    }

    "the shared sound supplier applies to every shooter and follows a global change" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val other = mockk<Player>(relaxed = true) {
                every { uniqueId } returns UUID.randomUUID()
                every { entityId } returns 6
                every { isOnline } returns true
                every { isDead } returns false
                every { world } returns f.world
                every { eyeLocation } answers { f.eye.clone() }
                every { mainHand } returns MainHand.RIGHT
            }
            for (preset in listOf(FirearmSoundPreset.SHARP, FirearmSoundPreset.HEAVY)) {
                f.preset = preset
                var completed = 0
                f.fire(afterFiring = { if (it) completed++ }) shouldBe true
                f.shots.fire(other, f.spec, { false }, { true }, { false },
                    afterFiring = { if (it) completed++ }) { _, _, _ -> false } shouldBe true
                f.until { completed == 2 }
                for (owner in listOf(f.player, other)) verify(exactly = 1) {
                    owner.playSound(owner, preset.soundKey(f.spec), SoundCategory.PLAYERS, any<Float>(), 1f)
                }
            }
        }
    }

    "accepted bursts keep one sound while the next trigger uses the changed global selection" {
        withShotFixture { f ->
            f.soundsEnabled = true
            f.preset = FirearmSoundPreset.SHARP
            val burst = TttFirearmCatalog.specs.getValue(FirearmId.AEK_971)
            var fired = false
            f.fire(burst, afterFiring = { fired = it }) shouldBe true
            f.preset = FirearmSoundPreset.HEAVY
            f.until { fired }
            verify(exactly = 2) {
                f.player.playSound(f.player, "arc:weapon_preset_sharp_fire", SoundCategory.PLAYERS, 3f, any<Float>())
            }
            fired = false
            f.fire(burst, afterFiring = { fired = it }) shouldBe true
            f.until { fired }
            verify(exactly = 2) {
                f.player.playSound(f.player, "arc:weapon_preset_heavy_fire", SoundCategory.PLAYERS, 3f, any<Float>())
            }
        }
    }

    "audition sound remains disabled by the shared UI sound toggle" {
        withShotFixture { f ->
            f.preset = FirearmSoundPreset.SHARP
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 0) {
                f.player.playSound(f.player, any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
                f.world.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "wall impact sound remains enabled when particles are disabled" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val wall = mockk<Block>(relaxed = true)
            every { wall.blockData.soundGroup.hitSound } returns Sound.BLOCK_STONE_HIT
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone()), wall, null) }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 0) { f.world.playSound(any<Location>(), "arc:bullet_impact", any(), any(), any()) }
            verify(exactly = 1) { f.world.playSound(any<Location>(), Sound.BLOCK_DRIPSTONE_BLOCK_BREAK, SoundCategory.PLAYERS, .55f, 1.40f) }
            verify(exactly = 0) { f.world.spawnParticle(any<Particle>(), any<Location>(), any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>()) }
            verify(exactly = 0) { f.world.spawnParticle(any<Particle>(), any<Location>(), any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>(), any<BlockData>()) }
        }
    }

    "wood stone metal and glass give different audible impacts while softer surfaces keep their own texture" {
        firearmSurfaceSound(Sound.BLOCK_WOOD_HIT).sound shouldBe Sound.BLOCK_BAMBOO_BREAK
        firearmSurfaceSound(Sound.BLOCK_POLISHED_DEEPSLATE_HIT).sound shouldBe Sound.BLOCK_DRIPSTONE_BLOCK_BREAK
        firearmSurfaceSound(Sound.BLOCK_METAL_HIT).sound shouldBe Sound.BLOCK_CHAIN_HIT
        firearmSurfaceSound(Sound.BLOCK_GLASS_HIT).sound shouldBe Sound.BLOCK_GLASS_BREAK
        firearmSurfaceSound(Sound.BLOCK_SAND_HIT).sound shouldBe Sound.BLOCK_SAND_HIT
    }

    "empty air flybys reach only nearby eligible eyes and each projectile plays once per listener" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val near = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            val far = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            val shooter = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            every { shooter.uniqueId } returns f.player.uniqueId
            val offline = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            every { offline.isOnline } returns false
            val invalid = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            every { invalid.isValid } returns false
            val elsewhere = f.listener(Location(f.world, 0.0, 64.0, 8.0))
            every { elsewhere.world } returns mockk { every { uid } returns UUID.randomUUID() }
            f.ray = { origin, direction, _ ->
                val along = origin.toVector().add(direction.clone().multiply(8.0))
                val side = Vector(direction.z, 0.0, -direction.x).normalize()
                every { near.eyeLocation } returns along.clone().add(side.clone().multiply(1.99)).toLocation(f.world)
                every { far.eyeLocation } returns along.clone().add(side.clone().multiply(2.01)).toLocation(f.world)
                null
            }
            f.fire() shouldBe true
            f.until { f.rays.size >= 2 }
            verify(exactly = 1) {
                near.playSound(any<Location>(), "arc:bullet_flyby", SoundCategory.PLAYERS, .8f, 1f)
            }
            for (listener in listOf(far, shooter, offline, invalid, elsewhere)) verify(exactly = 0) {
                listener.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
            verify(exactly = 0) {
                f.world.playSound(any<Location>(), "arc:bullet_flyby", any<SoundCategory>(), any<Float>(), any<Float>())
            }
            f.hits.isEmpty() shouldBe true
        }
    }

    "flybys skip the muzzle and clip at the actual wall contact" {
        withShotFixture { f ->
            f.soundsEnabled = true
            val atMuzzle = f.listener(f.eye)
            val beforeWall = f.listener(f.eye)
            val beyondWall = f.listener(f.eye)
            var contact = Vector()
            val wall = mockk<Block>(relaxed = true)
            f.ray = { origin, direction, _ ->
                every { atMuzzle.eyeLocation } returns origin.clone()
                every { beforeWall.eyeLocation } returns origin.toVector().add(direction.clone().multiply(4.0)).toLocation(f.world)
                every { beyondWall.eyeLocation } returns origin.toVector().add(direction.clone().multiply(12.0)).toLocation(f.world)
                contact = origin.toVector().add(direction.clone().multiply(8.0))
                RayTraceResult(contact.clone(), wall, null)
            }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            verify(exactly = 1) {
                beforeWall.playSound(any<Location>(), "arc:bullet_flyby", SoundCategory.PLAYERS, .8f, 1f)
            }
            for (listener in listOf(atMuzzle, beyondWall)) verify(exactly = 0) {
                listener.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
            verify(exactly = 1) { f.world.playSound(match<Location> { it.toVector().distanceSquared(contact) < 1e-8 },
                any<Sound>(), SoundCategory.PLAYERS, any<Float>(), any<Float>()) }
            f.hits.isEmpty() shouldBe true
        }
    }

    "flybys stop at the loaded segment and the global sound toggle disables both new cues" {
        withShotFixture { f ->
            f.soundsEnabled = true
            f.eye = Location(f.world, 0.0, 64.0, 4.0)
            every { f.world.isChunkLoaded(any<Int>(), any<Int>()) } answers { secondArg<Int>() == 0 }
            val near = f.listener(f.eye)
            val beyond = f.listener(f.eye)
            f.ray = { origin, direction, distance ->
                val end = origin.toVector().add(direction.clone().multiply(distance))
                every { near.eyeLocation } returns end.clone().subtract(direction.clone().multiply(3.0)).toLocation(f.world)
                every { beyond.eyeLocation } returns end.clone().add(direction.clone().multiply(3.0)).toLocation(f.world)
                null
            }
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.scheduler.tick(3)
            f.rays.size shouldBe 1
            verify(exactly = 1) { near.playSound(any<Location>(), "arc:bullet_flyby", SoundCategory.PLAYERS, .8f, 1f) }
            verify(exactly = 0) { beyond.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>()) }
            verify(exactly = 0) { f.world.loadChunk(any<Int>(), any<Int>()) }
        }
        withShotFixture { f ->
            val listener = f.listener(Location(f.world, 0.0, 64.0, 6.0))
            f.ray = { origin, direction, _ -> RayTraceResult(origin.toVector().add(direction.clone().multiply(8.0)), f.target) }
            f.fire() shouldBe true
            f.until { f.hits.isNotEmpty() }
            verify(exactly = 0) {
                f.world.getNearbyPlayers(any<Location>(), any<Double>(), any<Double>(), any<Double>())
                listener.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
                f.world.playSound(any<Location>(), any<String>(), any<SoundCategory>(), any<Float>(), any<Float>())
            }
        }
    }

    "undrawn pellets can sound one flyby per volley and grazing wall chips emerge from the exposed face" {
        withShotFixture { f ->
            f.enableVisuals()
            f.soundsEnabled = true
            val shotgun = TttFirearmCatalog.specs.getValue(FirearmId.DOUBLE_BARREL).copy(spreadDegrees = 0.0)
            val wall = mockk<Block>(relaxed = true)
            every { wall.blockData.soundGroup.hitSound } returns Sound.BLOCK_STONE_HIT
            val listener = f.listener(Location(f.world, 0.0, f.eye.y, 7.0))
            var queries = 0
            every { f.world.getNearbyPlayers(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } answers {
                if (queries++ == 0) emptyList() else listOf(listener)
            }
            var contact = Vector()
            f.ray = { origin, direction, _ ->
                contact = origin.toVector().add(direction.clone().multiply(8.0))
                RayTraceResult(contact, wall, BlockFace.WEST)
            }
            f.fire(shotgun) shouldBe true
            f.until { f.rays.size == shotgun.pellets }
            f.births.size shouldBe 1
            verify(exactly = 1) { listener.playSound(any<Location>(), "arc:bullet_flyby", SoundCategory.PLAYERS, .8f, 1f) }
            verify(exactly = 1) { f.world.playSound(any<Location>(), Sound.BLOCK_DRIPSTONE_BLOCK_BREAK, SoundCategory.PLAYERS, .55f, 1.40f) }
            val surface = contact.clone().add(BlockFace.WEST.direction.multiply(.075))
            verify(exactly = 1) {
                f.world.spawnParticle(Particle.BLOCK, match<Location> { it.toVector().distance(surface) < 1e-8 },
                    6, match<Double> { kotlin.math.abs(it - .01) < 1e-8 }, .06, .06, .10, wall.blockData)
            }
            f.hits.isEmpty() shouldBe true
        }
    }

    "mixed head and body pellets retain collision-time weights when the target moves before aggregation" {
        for (headFirst in listOf(true, false)) withShotFixture { f ->
            val shotgun = f.spec.copy(pellets = 2, damagePerPellet = 3.0)
            var collision = 0
            f.ray = { _, _, _ ->
                val isHead = (collision++ == 0) == headFirst
                // Target height changes between pellet collisions; the first hit cannot be reclassified later.
                f.targetEyeY = if (collision == 1) 65.62 else 80.0
                RayTraceResult(Vector(0.0, f.targetEyeY - if (isHead) .1 else 1.0, 1.0), f.target)
            }
            f.fire(shotgun, headshotMultiplier = 2.0) shouldBe true
            f.until { f.hits.isNotEmpty() }
            f.hits.size shouldBe 1
            f.hits.single().second shouldBe 9.0
            f.hitDetails.single().headshot shouldBe true
            f.targetEyeY shouldBe 80.0
        }
    }

    "session invalidation world change and shutdown cancel in-flight damage" {
        withShotFixture { f ->
            f.fire() shouldBe true
            f.until { f.rays.isNotEmpty() }
            f.valid = false
            f.ray = { origin, _, _ -> RayTraceResult(origin.toVector(), f.target) }
            f.scheduler.tick(5)
            f.hits.isEmpty() shouldBe true
            f.rays.size shouldBe 1
        }
        withShotFixture { f ->
            f.fire() shouldBe true
            every { f.player.world } returns mockk { every { uid } returns UUID.randomUUID() }
            f.scheduler.tick(3)
            f.rays.isEmpty() shouldBe true
        }
    }

    "representative VSS flight exports the actual swept frames for optional motion review" {
        withShotFixture { f ->
            f.enableVisuals()
            f.fire(f.spec.copy(range = 76.0)) shouldBe true
            f.until { f.scheduler.timerCount() == 0 }
            f.rays.size shouldBe 6
            f.births.first().first shouldBe 0
            f.rays.first().tick shouldBe 1
            f.rays.sumOf { it.distance } shouldBe (76.0 plusOrMinus 1e-7)
            System.getenv("ARC_EVENTS_FIREARM_PREVIEW")?.let { output ->
                val transform = f.frames[1].transform
                val export = mapOf(
                    "evidence" to "Production engine ray calls with a no-hit World double; not a native Minecraft capture",
                    "weapon" to "VSS_VINTOREZ", "tickMilliseconds" to 50,
                    "birth" to f.births.first().let { (tick, location) -> mapOf("tick" to tick, "position" to listOf(location.x, location.y, location.z)) },
                    "timing" to "Muzzle at input tick 0, six swept flight steps starting at tick 1",
                    "tracer" to mapOf("scale" to listOf(transform.scale.x, transform.scale.y, transform.scale.z), "material" to "YELLOW_CONCRETE"),
                    "frames" to f.rays.map { ray -> mapOf("tick" to ray.tick,
                        "start" to listOf(ray.origin.x, ray.origin.y, ray.origin.z),
                        "end" to ray.origin.toVector().add(ray.direction.clone().multiply(ray.distance)).let { listOf(it.x, it.y, it.z) }) },
                )
                val path = Path.of(output)
                path.parent?.let(Files::createDirectories)
                Files.writeString(path, GsonBuilder().setPrettyPrinting().create().toJson(export))
            }
        }
    }
})

private fun withShotFixture(action: (ShotFixture) -> Unit) {
    val scheduler = TestTaskScheduler()
    Tasks.withScheduler(scheduler) { ShotFixture(scheduler).use(action) }
}

private class ShotFixture(val scheduler: TestTaskScheduler) : AutoCloseable {
    private val previousApi = PacketEvents.getAPI()
    init {
        val api = mockk<PacketEventsAPI<Any>>(relaxed = true)
        every { api.serverManager } returns ServerManager { ServerVersion.V_26_3 }
        every { api.playerManager.getUser(any<Player>()) } returns null
        PacketEvents.setAPI(api)
    }
    val world = mockk<World>(relaxed = true)
    val player = mockk<Player>(relaxed = true)
    val target = mockk<Player>(relaxed = true)
    val displays = mockk<PaperPacketDisplays>(relaxed = true)
    var soundsEnabled = false
    var particlesEnabled = false
    var scopedViewmodel = false
    var zoom: Float? = null
    var preset = FirearmSoundPreset.ORIGINAL
    var eventFeedback = false
    var practiceViewers: (() -> List<Player>)? = null
    var acceptsDamage = true
    private var mockedBukkit = false
    val animations = mutableListOf<Pair<Int, FirearmId>>()
    val markers = mutableListOf<Triple<Player, Boolean, Boolean>>()
    val rockets = mutableListOf<Location>()
    val shots = FirearmShots(displays, { particlesEnabled }, { soundsEnabled }, { scopedViewmodel }, { zoom }, { preset }, { eventFeedback },
        showHitMarker = { player, critical, lethal -> markers += Triple(player, critical, lethal) },
        animateShot = { _, id -> animations += tick to id },
        practiceViewers = { practiceViewers }, worldRocket = { _, at -> rockets.add(at) })
    val spec: FirearmSpec = TttFirearmCatalog.specs.getValue(FirearmId.VSS_VINTOREZ).copy(spreadDegrees = 0.0)
    var eye = Location(world, 0.0, 64.0, 0.0)
    var valid = true
    var targetEyeY = 65.62
    var tick = 0
        private set
    data class Ray(val tick: Int, val origin: Location, val direction: Vector, val distance: Double)
    val rays = mutableListOf<Ray>()
    val births = mutableListOf<Pair<Int, Location>>()
    data class Frame(val position: Location, val transform: Transformation, val teleportTicks: Int, val transformTicks: Int)
    val frames = mutableListOf<Frame>()
    val removals = mutableListOf<Int>()
    data class ParticleBirth(val particle: Particle, val at: Location, val count: Int, val offsets: Vector, val extra: Double)
    val particleBirths = mutableListOf<ParticleBirth>()
    val filters = mutableListOf<java.util.function.Predicate<Entity>>()
    var aimHit: RayTraceResult? = null
    lateinit var planeHit: Vector
        private set
    var barrelHit: (Location, Vector, Double) -> RayTraceResult? = { _, _, _ -> null }
    private var launchQueries = 0
    val hits = mutableListOf<Pair<Vector, Double>>()
    val hitDetails = mutableListOf<FirearmHit>()
    val nearbyPlayers = mutableListOf<Player>()
    var ray: (Location, Vector, Double) -> RayTraceResult? = { _, _, _ -> null }

    init {
        every { world.uid } returns UUID.randomUUID()
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.getNearbyPlayers(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } answers { nearbyPlayers.toList() }
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.entityId } returns 5
        every { player.isOnline } returns true
        every { player.isDead } returns false
        every { player.world } returns world
        every { player.eyeLocation } answers { eye.clone() }
        every { player.location } answers { eye.clone().subtract(0.0, 1.62, 0.0) }
        every { player.height } returns 1.8
        every { player.eyeHeight } returns 1.62
        every { player.mainHand } returns MainHand.RIGHT
        every { target.uniqueId } returns UUID.randomUUID()
        every { target.isValid } returns true
        every { target.isDead } returns false
        every { target.eyeLocation } answers { Location(world, 0.0, targetEyeY, 1.0) }
        every { world.rayTrace(any(), any(), any(), FluidCollisionMode.NEVER, true, .12, any()) } answers {
            val origin = firstArg<Location>()
            val direction = secondArg<Vector>()
            val distance = thirdArg<Double>()
            filters += arg<java.util.function.Predicate<Entity>>(6)
            when (launchQueries++) {
                0 -> aimHit
                1 -> barrelHit(origin, direction, distance)
                else -> {
                    rays += Ray(tick, origin.clone(), direction.clone(), distance)
                    ray(origin, direction, distance)
                }
            }
        }
    }

    fun aimAtPlane(aim: Vector, face: BlockFace, result: (Vector) -> RayTraceResult) {
        eye.direction = aim.clone().subtract(eye.toVector())
        aimHit = result(aim)
        val normal = face.direction
        ray = { origin, direction, length ->
            val distance = aim.clone().subtract(origin.toVector()).dot(normal) / direction.dot(normal)
            if (distance in 0.0..length) {
                planeHit = origin.toVector().add(direction.clone().multiply(distance))
                result(planeHit)
            } else null
        }
    }

    fun listener(eye: Location): Player = mockk<Player>(relaxed = true).also { listener ->
        every { listener.uniqueId } returns UUID.randomUUID()
        every { listener.isOnline } returns true
        every { listener.isValid } returns true
        every { listener.isDead } returns false
        every { listener.world } returns world
        every { listener.eyeLocation } answers { eye.clone() }
        nearbyPlayers += listener
    }

    fun observeRecoil(): List<Pair<Int, WrapperPlayServerPlayerRotation>> {
        val user = mockk<User>(relaxed = true)
        every { PacketEvents.getAPI().playerManager.getUser(player) } returns user
        every { user.clientVersion } returns ClientVersion.V_26_3
        val packets = mutableListOf<Pair<Int, WrapperPlayServerPlayerRotation>>()
        every { user.sendPacketSilently(any<WrapperPlayServerPlayerRotation>()) } answers {
            packets += tick to firstArg<WrapperPlayServerPlayerRotation>()
        }
        return packets
    }

    fun enableVisuals() {
        mockkStatic(Bukkit::class)
        mockedBukkit = true
        every { Bukkit.createBlockData(Material.YELLOW_CONCRETE) } returns mockk(relaxed = true)
        every { world.spawnParticle(any<Particle>(), any<Location>(), any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>()) } answers {
            particleBirths += ParticleBirth(firstArg(), secondArg<Location>().clone(), thirdArg(),
                Vector(arg<Double>(3), arg<Double>(4), arg<Double>(5)), arg(6))
        }
        every { displays.spawnBlock(any(), any()) } answers {
            var position = firstArg<Location>().clone()
            var teleportTicks = 0
            var transformTicks = 0
            births += tick to position.clone()
            mockk<PacketBlockDisplay>(relaxed = true).also { display ->
                every { display.teleportDuration = any() } answers { teleportTicks = firstArg() }
                every { display.interpolationDuration = any() } answers { transformTicks = firstArg() }
                every { display.teleport(any()) } answers { position = firstArg<Location>().clone() }
                every { display.transformation = any() } answers { frames += Frame(position.clone(), firstArg(), teleportTicks, transformTicks) }
                every { display.remove() } answers { removals += tick }
            }
        }
        particlesEnabled = true
    }

    fun fire(spec: FirearmSpec = this.spec, headshotMultiplier: Double = 1.0, aiming: Boolean = false,
             afterFiring: (Boolean) -> Unit = {}): Boolean =
        shots.fire(player, spec, { aiming && zoom != null }, { valid }, { it === target }, headshotMultiplier, afterFiring) { _, details, damage ->
        hits += details.position.clone() to damage
        hitDetails += details
        acceptsDamage
    }

    fun until(maximumTicks: Int = 35, done: () -> Boolean) {
        repeat(maximumTicks) {
            if (done()) return
            tick++
            scheduler.tick()
        }
        error("Shot did not reach the expected state in $maximumTicks ticks: rays=${rays.size}, hits=${hits.size}")
    }

    override fun close() {
        shots.close()
        if (mockedBukkit) unmockkStatic(Bukkit::class)
        PacketEvents.setAPI(previousApi)
    }
}
