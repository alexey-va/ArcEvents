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
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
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
            ghosts.size shouldBe 12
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
            val sharedRoof = f.blocks.drop(ghosts.size).filter { it.location.blockY == 79 }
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

    "automatic roof fire scans past cover, respects cooldown and consumes its last round only once" {
        withField { f ->
            f.aim(f.area.point(61, 79, -32))
            f.field.perform(f.owner, ZombiesGear.TURRET, 0) { true } shouldBe true
            f.particles = true
            for (x in 52..56) f.mob(x, -32)
            val exposed = f.mob(43, -32)
            f.mob(23, -32)
            f.blockRay = { distance -> distance < 15 }
            f.field.tick(0)
            f.hits.isEmpty() shouldBe true
            f.field.tick(350)
            f.hits.single() shouldBe exposed
            f.field.tick(2_149)
            f.hits.size shouldBe 1
            f.alive.remove(f.owner)
            f.field.tick(2_150)
            f.hits.size shouldBe 1
            f.alive.add(f.owner)
            repeat(23) { f.field.tick(2_150L + it * 1_800) }
            f.field.tick(60_000)
            f.hits shouldBe List(24) { exposed }
            f.field.isPlaced(f.owner.uniqueId, ZombiesGear.TURRET) shouldBe false
            verify(exactly = 1) { f.locale.render("zombies.field.turret-empty", f.owner, any()) }
            verify(exactly = 0) { f.locale.render("zombies.field.turret-empty", f.guest, any()) }
            verify(exactly = 24) {
                f.guest.spawnParticle(Particle.TRAIL, any<Location>(), 1, .0, .0, .0, .0, any<Particle.Trail>())
            }
            f.blockRay = { false }
            f.field.perform(f.owner, ZombiesGear.TURRET, 60_000) { true } shouldBe true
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
            repeat(24) { f.field.tick(it * 1_000L) }
            across(-37) shouldBe true
            f.field.tick(24_000)
            across(-37) shouldBe false
            f.field.perform(f.guest, ZombiesGear.WIRE, 24_000) { true } shouldBe true
            f.field.tick(24_000)
            across(-37) shouldBe false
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
    val ceiling = mutableSetOf<Pair<Int, Int>>()
    val unloaded = mutableSetOf<Pair<Int, Int>>()
    private val enemies = mutableListOf<Zombie>()
    var at = Location(world, 63.5, 70.0, -31.5)
    var rejectClaim = false
    var particles = false
    var blockRay: (Double) -> Boolean = { false }

    init {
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
            if (y == 69 || y == 78) floor else air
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
            val point = firstArg<Location>().clone()
            mockk<PacketBlockDisplay>(relaxed = true).also { display ->
                every { display.location } answers { point.clone() }
                blocks += display
            }
        }
        every { displays.spawnText(any(), any()) } answers {
            mockk<PacketTextDisplay>(relaxed = true).also(labels::add)
        }
        area = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
        director = ZombiesDirector(setOf(owner.uniqueId, guest.uniqueId), ZombiesRules.forDifficulty(ZombiesDifficulty.EASY), 0)
        check(director.jumpToWave(1, 0))
        field = ZombiesField(world, UUID.randomUUID(), director, displays, locale, alive::contains,
            { listOf(owner, guest) }, { enemies.toList() },
            { player, mob, amount, piercing ->
                check(player === owner && amount == 14.0 && !piercing)
                hits += mob
            },
            { if (!rejectClaim) claims += it; !rejectClaim }, { false }, { particles }, area.takeIf { builder })
    }

    fun aim(target: Location) {
        at = target.clone().add(2.0, 0.0, 0.0)
        at.direction = target.toVector().subtract(at.toVector()).add(Vector(0.0, -1.12, 0.0))
    }

    fun mob(x: Int, z: Int): Zombie = mockk<Zombie>(relaxed = true).also { mob ->
        val point = area.point(x, 70, z)
        every { mob.uniqueId } returns UUID.randomUUID()
        every { mob.location } answers { point.clone() }
        every { mob.eyeLocation } answers { point.clone().add(0.0, 1.6, 0.0) }
        enemies += mob
    }
}
