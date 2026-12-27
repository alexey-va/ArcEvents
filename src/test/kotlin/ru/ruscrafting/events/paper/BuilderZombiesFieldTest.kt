package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import org.bukkit.FluidCollisionMode
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import org.mockbukkit.mockbukkit.block.BlockMock
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesRules
import java.util.UUID
import java.util.function.Consumer

class BuilderZombiesFieldTest : StringSpec({
    "only the four outdoor pads with clear sky across the full chute are candidates" {
        withField { f ->
            val area = f.area
            val sites = listOf(16 to -39, 15 to -25, 41 to -44, 48 to -30).map { (x, z) -> area.point(x, 70, z) }
            area.dropLocations() shouldBe sites
            f.ceiling += 15 to -40  // A glass corner above the first parachute, across a chunk boundary.
            f.unloaded += 2 to -3
            area.dropLocations() shouldBe listOf(sites[1], sites[3])
            f.ceiling.clear()
            f.unloaded.clear()
            area.dropLocations() shouldBe sites
            f.ceiling.addAll(sites.map { it.blockX to it.blockZ })
            f.field.drop(0, manual = true) shouldBe false
            f.field.drop(0) shouldBe true
            f.field.tick(5_001)
            f.field.hasPendingDrop() shouldBe false
            f.blocks.isEmpty() shouldBe true
        }
    }

    "roof previews follow the holder, recheck cover on click and retire for everyone when occupied" {
        withField { f ->
            val roof = f.area.point(61, 79, -32)
            f.aim(roof)
            f.field.tick(0) { if (it === f.owner) ZombiesGear.TURRET else null }
            val ghosts = f.blocks.toList()
            ghosts.size shouldBe f.area.gunPads().size * 4
            ghosts.count { it.location.blockX == roof.blockX && it.location.blockZ == roof.blockZ } shouldBe 4
            val owner = f.owner.uniqueId
            val guest = f.guest.uniqueId
            for (part in ghosts) {
                verify(exactly = 1) { part.isVisibleByDefault = false }
                verify(exactly = 1) { part.isGlowing = true }
                verify(exactly = 1) { part.showTo(owner) }
                verify(exactly = 0) { part.showTo(guest) }
            }
            f.field.tick(100) { null }
            ghosts.forEach { verify(exactly = 1) { it.remove() } }
            var consumed = 0
            fun place(player: Player) = f.field.perform(player, ZombiesGear.TURRET, 200) { consumed++; true }
            f.blockRay = { true }
            place(f.owner) shouldBe false
            f.blockRay = { false }
            f.field.tick(200) { ZombiesGear.TURRET }
            val sharedRoof = f.blocks.drop(ghosts.size).filter {
                it.location.blockX == roof.blockX && it.location.blockY == roof.blockY && it.location.blockZ == roof.blockZ
            }
            sharedRoof.size shouldBe 8
            f.field.perform(f.owner, ZombiesGear.TURRET, 200) { false } shouldBe false
            place(f.owner) shouldBe true
            place(f.owner) shouldBe false
            place(f.guest) shouldBe false
            consumed shouldBe 1
            sharedRoof.forEach { verify(exactly = 1) { it.remove() } }
            f.field.disconnect(f.owner)
            place(f.guest) shouldBe true
            consumed shouldBe 2
        }
    }

    "rejected seat creation costs nothing and a removed seat is replaced without a second purchase" {
        withField { f ->
            f.aim(f.area.point(61, 79, -32))
            f.rejectSeat = true
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { error("Rejected mount") } shouldBe false
            f.field.isPlaced(f.owner.uniqueId, ZombiesGear.TURRET) shouldBe false
            f.rejectSeat = false
            f.field.perform(f.owner, ZombiesGear.TURRET, 100) { true } shouldBe true
            val removed = f.seats.last()
            every { removed.isValid } returns false
            f.field.tick(200)
            f.seats.size shouldBe 3
            f.field.board(f.owner, removed, 300) shouldBe false
            f.field.board(f.owner, f.seats.last(), 300) shouldBe true
        }
    }

    "a failed first-person display creation rolls back the native mount and keeps auto fire available" {
        withField { f ->
            f.aim(f.area.point(61, 79, -32))
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            f.rejectDisplay = true
            f.field.board(f.owner, f.seats.single(), 0) shouldBe false
            f.riding shouldBe null
            f.field.isGunner(f.owner) shouldBe false
            val enemy = f.mob(43, -32)
            f.field.tick(200)
            f.field.tick(300)
            f.hits shouldBe listOf(enemy)
        }
    }

    "only the owner can mount a visible turret and the machine gun follows aim, trigger and dismount" {
        withField { f ->
            val roof = f.area.point(61, 79, -32)
            f.aim(roof)
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            val seat = f.seats.single()
            f.field.board(f.guest, seat, 0) shouldBe false
            f.field.board(f.owner, mockk<Interaction>(), 0) shouldBe false
            f.blockRay = { true }
            f.field.board(f.owner, seat, 0) shouldBe false
            f.blockRay = { false }
            f.field.board(f.owner, seat, 0) shouldBe true
            f.field.isGunner(f.owner) shouldBe true
            f.field.isGunner(f.guest) shouldBe false
            f.at = roof.clone().add(.0, .4, .0)
            val enemy = f.mob(43, -32)
            fun aim() { f.at.direction = enemy.eyeLocation.toVector().subtract(f.owner.eyeLocation.toVector()) }
            aim()
            for (now in 0L..1000L step 100) f.field.tick(now)
            f.hits.isEmpty() shouldBe true
            f.field.trigger(f.guest, 1050)
            repeat(2) { f.field.trigger(f.owner, 1100) }
            for (now in 1100L..1800L step 100) f.field.tick(now)
            f.hits shouldBe List(3) { enemy }
            f.at.pitch = -40f
            f.jump = true
            f.field.tick(1900)
            f.hits.size shouldBe 3
            aim()
            f.field.tick(2000)
            f.field.tick(2001)
            f.field.tick(2100)
            f.hits.size shouldBe 5
            f.jump = false
            f.field.tick(2600)
            f.hits.size shouldBe 5
            f.riding = null
            f.field.tick(2700)
            f.field.tick(2800)
            f.hits.size shouldBe 6
            f.field.isGunner(f.owner) shouldBe false
            f.field.disconnect(f.owner)
            verify(exactly = 1) { seat.remove() }
        }
    }

    "dismount cannot refill a manual belt and a downed gunner loses control without a parting shot" {
        withField { f ->
            val pad = f.area.point(57, 70, -37)
            f.aim(pad)
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            val seat = f.seats.single()
            val enemy = f.mob(46, -37)
            fun board(now: Long) {
                f.aim(pad)
                f.field.board(f.owner, seat, now) shouldBe true
                f.at = pad.clone().add(.0, .4, .0)
                f.at.direction = enemy.eyeLocation.toVector().subtract(f.owner.eyeLocation.toVector())
            }
            board(0)
            f.jump = true
            for (now in 200L..2000L step 100) f.field.tick(now)
            f.hits.size shouldBe 18
            f.field.dismount(f.owner)
            f.riding shouldBe null
            board(2100)
            f.field.tick(4899)
            f.hits.size shouldBe 18
            // The first click after a completed reload can arrive before that pulse.
            f.jump = false
            f.field.trigger(f.owner, 4900)
            f.field.tick(4900)
            f.hits.size shouldBe 19
            f.alive.remove(f.owner)
            f.field.tick(5000)
            f.hits.size shouldBe 19
            f.riding shouldBe null
        }
    }

    "roof fire leads with the mount, recoils down the live sight line and spaces all three rounds" {
        withField { f ->
            val roof = f.area.point(61, 79, -32)
            f.aim(roof)
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            f.particles = true
            f.sounds = true
            for (x in 52..56) f.mob(x, -32)
            val exposed = f.mob(43, -32)
            f.mob(23, -32)
            f.blockRay = { distance -> distance < 15 }
            f.field.tick(0)
            f.field.tick(250)
            f.hits.isEmpty() shouldBe true
            val pivot = roof.clone().add(0.0, ZombiesGearVisual.MUZZLE_HEIGHT, 0.0)
            val axis = exposed.eyeLocation.toVector().subtract(pivot.toVector()).normalize()
            val barrel = f.blocks.last()
            (barrel.location.direction.dot(axis) > .99999) shouldBe true
            (barrel.location.pitch > 20f) shouldBe true
            f.field.tick(349)
            f.hits.isEmpty() shouldBe true
            f.field.tick(350)
            f.hits.single() shouldBe exposed
            (barrel.location.distance(pivot.clone().subtract(axis.clone().multiply(.25))) < .0001) shouldBe true
            f.blocks.takeLast(4).take(2).forEach { it.location.pitch shouldBe 0f }
            f.field.tick(450)
            (barrel.location.distance(pivot) < .0001) shouldBe true
            f.field.tick(549)
            f.hits.size shouldBe 1
            f.field.tick(550)
            f.field.tick(750)
            f.field.tick(2_149)
            f.hits shouldBe List(3) { exposed }
            val muzzle = pivot.clone().add(axis.clone().multiply(ZombiesGearVisual.BARREL_LENGTH))
            val flash = muzzle.clone().add(axis.multiply(.125))
            verify(exactly = 3) {
                f.owner.spawnParticle(Particle.FLAME, match<Location> { it.distance(flash) < .0001 }, 3, .035, .035, .035, .012)
            }
            for (viewer in listOf(f.owner, f.guest)) verify(exactly = 3) {
                viewer.playSound(match<Location> { it.distance(muzzle) < .0001 }, "arc:weapon_rpl_20_fire",
                    SoundCategory.PLAYERS, 2.5f, any<Float>())
            }
            verify(exactly = 3) {
                f.guest.spawnParticle(Particle.TRAIL, any<Location>(), 1, .0, .0, .0, .0, any<Particle.Trail>())
            }
            val impact = exposed.eyeLocation
            verify(exactly = 3) { f.owner.spawnParticle(Particle.CRIT, impact, 4, .11, .13, .11, .12) }
            verify(exactly = 0) { f.world.playSound(any<Location>(), any<String>(), any<Float>(), any<Float>()) }
            f.field.tick(2_150)
            f.hits.size shouldBe 4
        }
    }

    "a low shot stops at a private wall, and a distant teammate receives no muzzle effects" {
        withField { f ->
            f.aim(f.area.point(57, 70, -37))
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            f.aim(f.area.point(61, 70, -37))
            f.field.perform(f.guest, ZombiesGear.WALL, 0) { true } shouldBe true
            val base = f.area.point(61, 70, -37)
            val shooter = base.clone().add(-8.0, 1.8, .0)
            val feet = base.clone().add(.8, .15, .0)
            val blast = base.clone().add(-.8, .75, .0)
            f.field.blockedByWall(shooter, feet) shouldBe true
            f.field.blockedByWall(blast, feet.clone().add(.0, .7, .0)) shouldBe true
            f.field.blockedByWall(shooter, feet.clone().add(.0, 1.5, .0)) shouldBe false
            f.particles = true
            f.sounds = true
            every { f.guest.location } returns f.area.point(3, 70, -32)
            val behind = f.mob(73, -37)
            f.field.tick(0)
            f.field.tick(100)
            f.hits.isEmpty() shouldBe true
            val open = f.mob(47, -38)
            f.field.tick(350)
            f.field.tick(450)
            f.hits shouldBe listOf(open)
            f.field.disconnect(f.guest)
            f.field.blockedByWall(shooter, feet) shouldBe false
            f.enemies.remove(open)
            f.field.tick(550)
            f.field.tick(650)
            f.hits shouldBe listOf(open, behind)
            verify(exactly = 0) {
                f.guest.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any<Float>(), any<Float>())
            }
            verify(exactly = 0) {
                f.guest.spawnParticle(Particle.TRAIL, any<Location>(), 1, .0, .0, .0, .0, any<Particle.Trail>())
            }
        }
    }

    "a lost sight line, absent owner or changed target cannot release a stale burst" {
        withField { f ->
            f.aim(f.area.point(61, 79, -32))
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            val near = f.mob(53, -32)
            val far = f.mob(43, -32)
            f.field.tick(0)
            f.field.tick(100)
            f.hits shouldBe listOf(near)
            f.blockRay = { true }
            f.field.tick(300)
            f.blockRay = { distance -> distance < 15 }
            f.field.tick(650)
            f.alive.remove(f.owner)
            f.field.tick(750)
            f.alive += f.owner
            f.field.tick(850)
            f.hits shouldBe listOf(near)
            f.field.tick(950)
            f.hits shouldBe listOf(near, far)
            f.unloaded += 3 to -2
            f.field.tick(1_150)
            f.hits.size shouldBe 2
            f.blockRay = { false }
            f.field.disconnect(f.owner)
            f.field.tick(2_000)
            f.hits.size shouldBe 2
            f.blocks.forEach { verify(exactly = 1) { it.remove() } }
        }
    }

    "each new wave supplies one magazine at the earned level and keeps the same private mount" {
        withField { f ->
            f.aim(f.area.point(61, 79, -32))
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            val mount = f.blocks.toList()
            f.mob(43, -32)
            for (wave in 1..6) {
                val start = wave * 20_000L
                if (wave > 1) f.director.jumpToWave(wave, start) shouldBe true
                val level = when (wave) {
                    1, 2 -> TurretLevel.I
                    3, 4, 5 -> TurretLevel.II
                    else -> TurretLevel.III
                }
                f.field.turretProgress(f.owner.uniqueId) shouldBe TurretProgress(level, wave - 1)
                val before = f.damage.size
                for (time in start..start + 13_000 step 100) f.field.tick(time)
                val count = listOf(18, 21, 24)[level.ordinal]
                f.damage.drop(before) shouldBe List(count) { listOf(9.0, 12.0, 14.0)[level.ordinal] }
                f.field.isPlaced(f.owner.uniqueId, ZombiesGear.TURRET) shouldBe true
                f.field.perform(f.owner, ZombiesGear.TURRET, start) { error("No second purchase") } shouldBe false
                while (f.director.pending > 0) f.director.removeEnemy(requireNotNull(f.director.spawn()), null, start + 14_000)
                f.field.waveCleared()
            }
            f.blocks shouldBe mount
            verify(exactly = 6) { f.locale.render("zombies.field.turret-reload", f.owner, any()) }
            verify(exactly = 0) { f.locale.render("zombies.field.turret-reload", f.guest, any()) }
            verify(exactly = 2) { f.locale.render("zombies.field.turret-upgraded", f.owner, any()) }
        }
    }

    "a wall spans its own side gate only and shares that socket with the slowing wire" {
        withField { f ->
            val gate = f.area.point(61, 70, -37)
            f.aim(gate)
            f.field.perform(f.owner, ZombiesGear.WALL, 0) { true } shouldBe true
            f.field.perform(f.guest, ZombiesGear.WIRE, 0) { error("Occupied socket charged") } shouldBe false
            fun across(z: Int) = f.field.blocksStep(f.area.point(60, 70, z), f.area.point(62, 70, z))
            for (z in -38..-36) across(z) shouldBe true
            for (z in listOf(-39, -35, -32, -27)) across(z) shouldBe false
            f.field.blocksStep(f.area.point(60, 79, -37), f.area.point(62, 79, -37)) shouldBe false
            val mob = f.mob(60, -38)
            f.field.breakingWall(mob.location) shouldBe true
            f.field.breakingWall(f.area.point(60, 79, -38)) shouldBe false
            repeat(24) { f.field.tick(it * 1_000L) }
            across(-37) shouldBe true
            f.field.tick(24_000)
            across(-37) shouldBe false
            f.field.breakingWall(mob.location) shouldBe false
            f.field.perform(f.guest, ZombiesGear.WIRE, 24_000) { true } shouldBe true
            f.field.tick(24_000)
            across(-37) shouldBe false
            f.field.breakingWall(mob.location) shouldBe false
            verify(exactly = 1) { mob.addPotionEffect(any()) }
            f.field.disconnect(f.guest)
            f.field.isPlaced(f.guest.uniqueId, ZombiesGear.WIRE) shouldBe false
        }
    }

    "two waves queue distinct crates and each teammate collects each successful grant once" {
        withField { f ->
            val first = f.area.dropLocations().first()
            val second = f.area.dropLocations()[1]
            f.aim(first)
            f.field.drop(0) shouldBe true
            f.field.drop(0) shouldBe false
            f.field.drop(0, manual = true) shouldBe false
            f.director.jumpToWave(2, 1) shouldBe true
            f.field.drop(1) shouldBe true
            f.field.tick(100)
            f.field.interact(f.owner, 100) shouldBe false
            f.field.tick(6_000)
            f.field.status().startsWith("airdrop=1/2") shouldBe true
            f.field.tick(12_000)
            f.field.status().startsWith("airdrop=2/2") shouldBe true
            f.rejectClaim = true
            f.field.interact(f.owner, 12_001) shouldBe true
            f.rejectClaim = false
            repeat(2) { f.field.interact(f.owner, 12_002) shouldBe true }
            f.claims shouldBe listOf(f.owner)
            f.aim(second)
            f.field.interact(f.owner, 12_003) shouldBe true
            f.field.interact(f.guest, 12_003) shouldBe true
            f.field.tick(13_000)
            f.field.status().startsWith("airdrop=1/1") shouldBe true
            f.aim(first)
            f.field.interact(f.guest, 13_001) shouldBe true
            f.field.tick(14_000)
            f.claims shouldBe listOf(f.owner, f.owner, f.guest, f.guest)
            f.field.hasPendingDrop() shouldBe false
            f.labels.isNotEmpty() shouldBe true
            f.labels.forEach { verify(exactly = 1) { it.remove() } }
        }
    }

    "a pad covered in flight is skipped, a replacement can land and expires without a grant" {
        withField { f ->
            f.field.drop(0) shouldBe true
            f.ceiling += 16 to -39
            f.field.tick(6_000)
            f.field.status().startsWith("airdrop=0/1") shouldBe true
            f.labels.isEmpty() shouldBe true
            f.field.tick(12_000)
            f.field.status().startsWith("airdrop=1/1") shouldBe true
            f.field.tick(41_999)
            f.field.hasPendingDrop() shouldBe true
            f.field.tick(42_000)
            f.field.hasPendingDrop() shouldBe false
            f.claims.isEmpty() shouldBe true
        }
    }

    "the dedicated arena keeps floor placement and manual ammunition without builder auto fire" {
        withField(builder = false) { f ->
            val floor = BlockMock(Material.STONE, Location(f.world, 4.0, 64.0, 0.0))
            every { f.world.rayTraceBlocks(any(), any(), 4.75, FluidCollisionMode.NEVER, true) } returns
                RayTraceResult(Vector(4.5, 65.0, .5), floor, BlockFace.UP)
            val feet = mockk<org.bukkit.block.Block>(relaxed = true)
            every { f.world.getBlockAt(any<Location>()) } returns feet
            every { feet.isPassable } returns true
            every { feet.getRelative(0, 1, 0).isPassable } returns true
            every { feet.getRelative(0, -1, 0).type } returns Material.STONE
            every { f.world.rayTrace(any<Location>(), any(), any<Double>(), FluidCollisionMode.NEVER, true, .1, any()) } returns null
            f.at = Location(f.world, 2.5, 65.0, .5)
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            f.mob(48, -32)
            f.field.tick(100)
            f.hits.isEmpty() shouldBe true
            f.field.perform(f.owner, ZombiesGear.AP, 100) { true } shouldBe true
            f.field.perform(f.owner, ZombiesGear.HE, 1_899) { error("On cooldown") } shouldBe false
            f.field.perform(f.owner, ZombiesGear.HE, 1_900) { true } shouldBe true
        }
    }
})

private fun withField(builder: Boolean = true, test: (FieldFixture) -> Unit) {
    MockBukkitTestRuntime.open().use {
        val fixture = FieldFixture(builder)
        fixture.field.use { test(fixture) }
    }
}

private class FieldFixture(builder: Boolean) {
    val world = mockk<World>(relaxed = true)
    val area: BuilderZombiesArea
    val owner = mockk<Player>(relaxed = true)
    val guest = mockk<Player>(relaxed = true)
    val alive = mutableSetOf(owner, guest)
    val locale = mockk<ArcEventsLocale>(relaxed = true)
    val director: ZombiesDirector
    val field: ZombiesField
    val blocks = mutableListOf<PacketBlockDisplay>()
    val labels = mutableListOf<PacketTextDisplay>()
    val claims = mutableListOf<Player>()
    val hits = mutableListOf<Zombie>()
    val damage = mutableListOf<Double>()
    val ceiling = mutableSetOf<Pair<Int, Int>>()
    val unloaded = mutableSetOf<Pair<Int, Int>>()
    val enemies = mutableListOf<Zombie>()
    val seats = mutableListOf<Interaction>()
    var rejectSeat = false
    var rejectDisplay = false
    var riding: Interaction? = null
    var jump = false
    var at = Location(world, 63.5, 70.0, -31.5)
    var rejectClaim = false
    var particles = false
    var sounds = false
    var blockRay: (Double) -> Boolean = { false }

    init {
        every { owner.vehicle } answers { riding }
        every { owner.isInsideVehicle } answers { riding != null }
        every { owner.currentInput.isJump } answers { jump }
        every { world.spawn(any<Location>(), Interaction::class.java, any<Consumer<Interaction>>()) } answers {
            mockk<Interaction>(relaxed = true).also { seat ->
                lastArg<Consumer<Interaction>>().accept(seat)
                every { seat.isValid } returns !rejectSeat
                every { seat.addPassenger(owner) } answers { riding = seat; true }
                every { seat.removePassenger(owner) } answers { riding = null; true }
                seats += seat
            }
        }
        every { world.name } returns "builder_flat"
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } answers { firstArg<Int>() to secondArg<Int>() !in unloaded }
        every { world.getHighestBlockYAt(any<Int>(), any<Int>(), HeightMap.WORLD_SURFACE) } answers {
            val x = firstArg<Int>()
            val z = secondArg<Int>()
            check((x shr 4) to (z shr 4) !in unloaded)
            if (x to z in ceiling) 110 else 69
        }
        val floor = BlockMock(Material.CHISELED_TUFF_BRICKS)
        val air = BlockMock(Material.AIR)
        every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers {
            val x = firstArg<Int>()
            val y = secondArg<Int>()
            val z = thirdArg<Int>()
            check((x shr 4) to (z shr 4) !in unloaded)
            if (y == 69 || y == 78 || y == 79 && x == 58 && (z == -40 || z == -24)) floor else air
        }
        every { world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } answers {
            if (blockRay(thirdArg())) RayTraceResult(firstArg<Location>().toVector()) else null
        }
        for (player in listOf(owner, guest)) {
            every { player.uniqueId } returns UUID.randomUUID()
            every { player.world } returns world
            every { player.location } answers { at.clone() }
            every { player.eyeLocation } answers { at.clone().add(0.0, 1.62, 0.0) }
        }
        every { locale.render(any(), any(), any()) } returns Component.empty()
        every { locale.text(any()) } answers { Component.text(firstArg<Any>().toString()) }
        val displays = mockk<PaperPacketDisplays>(relaxed = true)
        every { displays.spawnBlock(any(), any()) } answers {
            check(!rejectDisplay) { "Synthetic display failure" }
            var point = firstArg<Location>().clone()
            mockk<PacketBlockDisplay>(relaxed = true).also { display ->
                every { display.location } answers { point.clone() }
                every { display.teleport(any()) } answers { point = firstArg<Location>().clone() }
                blocks += display
            }
        }
        every { displays.spawnText(any(), any()) } answers {
            mockk<PacketTextDisplay>(relaxed = true).also(labels::add)
        }
        area = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
        director = ZombiesDirector(setOf(owner.uniqueId, guest.uniqueId), ZombiesRules.forDifficulty(ZombiesDifficulty.EASY), 0)
        check(director.jumpToWave(1, 0))
        field = ZombiesField(mockk<Plugin>(relaxed = true), world, UUID.randomUUID(), director, displays, locale, alive::contains,
            { listOf(owner, guest) }, { enemies.toList() },
            { player, mob, amount, piercing ->
                check(player === owner && !piercing)
                hits += mob
                damage += amount
            },
            { if (!rejectClaim) claims += it; !rejectClaim }, { sounds }, { particles }, area.takeIf { builder })
    }

    fun aim(target: Location) {
        at = target.clone().add(2.0, 0.0, 0.0)
        at.direction = target.toVector().subtract(at.toVector()).add(Vector(0.0, -1.12, 0.0))
    }

    fun mob(x: Int, z: Int): Zombie = mockk<Zombie>(relaxed = true).also { mob ->
        val point = area.point(x, 70, z)
        every { mob.world } returns world
        every { mob.isValid } returns true
        every { mob.boundingBox } answers { BoundingBox.of(point.clone().add(.0, .975, .0), .3, .975, .3) }
        every { mob.uniqueId } returns UUID.randomUUID()
        every { mob.location } answers { point.clone() }
        every { mob.eyeLocation } answers { point.clone().add(0.0, 1.6, 0.0) }
        enemies += mob
    }
}
