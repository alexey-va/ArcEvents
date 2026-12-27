package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Zombie
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.testing.MockBukkitTestRuntime

class BuilderTurretAimTest : FunSpec({
    test("the first living match hitbox under the crosshair wins regardless of list order") {
        shootingRange {
            val near = zombie(25.5)
            val far = zombie(22.5)
            val missedByOneCentimetre = zombie(40.0, -36.19)
            val others = listOf(missedByOneCentimetre, zombie(39.0, dead = true), zombie(38.0, valid = false),
                zombie(37.0, dimension = mockk()))
            val hit = fire(others + far + near)
            hit.target shouldBe near
            hit.impact.x shouldBe (25.8 plusOrMinus .00001)
            fire(listOf(near, far)).target shouldBe near
            fire(listOf(far)).target shouldBe far
            val miss = fire(others + near, range = 30.0)
            miss.target shouldBe null
            miss.impact.x shouldBe (27.5 plusOrMinus .00001)
            fire(others).target shouldBe null
        }
    }

    test("the sight cannot see through high cover and the low barrel cannot shoot through a slab") {
        shootingRange {
            val mob = zombie(25.5)
            val high = BoundingBox(54.0, 71.8, -37.0, 55.0, 72.0, -36.0)
            val low = BoundingBox(52.0, 71.0, -37.0, 53.0, 71.5, -36.0)
            for (box in listOf(high, low)) {
                blocks += box
                val hit = fire(listOf(mob))
                hit.target shouldBe null
                hit.impact.x shouldBe (box.maxX plusOrMinus .00001)
                blocks.clear()
                val wall = fire(listOf(mob), walls = listOf(box))
                wall.target shouldBe null
                wall.impact.x shouldBe (box.maxX plusOrMinus .00001)
            }
            fire(listOf(mob)).target shouldBe mob
        }
    }

    test("a three-block barricade on the road stops a low shot but leaves the head visible") {
        shootingRange {
            val mob = zombie(25.5, -32.5)
            val wall = BoundingBox.of(area.point(45, 70, -35).add(.0, .5625, .0), .375, .5625, 1.5)
            aim(25.5, 70.45, -32.5)
            fire(listOf(mob)).target shouldBe mob
            val blocked = fire(listOf(mob), walls = listOf(wall))
            blocked.target shouldBe null
            blocked.impact.x shouldBe (wall.maxX plusOrMinus .00001)
            aim(25.5, 71.65, -32.5)
            fire(listOf(mob), walls = listOf(wall)).target shouldBe mob
        }
    }

    test("the projecting mount cannot cross cover or swivel back to an impact behind the pivot") {
        shootingRange {
            val mob = zombie(25.5)
            for (base in listOf(71.0, 71.8)) {
                val edge = BoundingBox(57.1, base, -37.0, 57.3, base + .25, -36.0)
                blocks += edge
                val hit = fire(listOf(mob))
                hit.target shouldBe null
                hit.impact shouldBe pivot
                blocks.clear()
                fire(listOf(mob), walls = listOf(edge)) shouldBe hit
            }
        }
    }

    test("shots from the balcony and both roof battlements clear their supports and reach the road") {
        shootingRange {
            blocks += BoundingBox(61.0, 78.0, -33.0, 64.0, 79.0, -30.0)
            for (z in listOf(-40, -24)) {
                blocks += BoundingBox(58.0, 79.0, z.toDouble(), 59.0, 80.0, z + 1.0)
                blocks += BoundingBox(57.0, 79.0, z.toDouble(), 58.0, 79.5, z + 1.0)
            }
            val mob = zombie(43.5, -31.5)
            for (site in area.gunPads().filter { it.y > 70.0 }) for (height in listOf(1.8, 2.05)) {
                eye = site.clone().add(.0, height, .0)
                aim(43.5, 71.1, -31.5, site.y)
                val hit = fire(listOf(mob))
                hit.target shouldBe mob
                hit.impact.x shouldBe (43.8 plusOrMinus .00001)
            }
        }
    }

    test("the first missing chunk stops traces without querying it, even directly at the mount") {
        shootingRange {
            val mob = zombie(25.5)
            unloaded += 2 to -3
            val hit = fire(listOf(mob))
            hit.target shouldBe null
            hit.impact.x shouldBe (48.01 plusOrMinus .00001)
            unloaded += 3 to -3
            fire(listOf(mob)).target shouldBe null
            probes shouldBe 0
        }
    }
})

private fun shootingRange(test: TurretRange.() -> Unit) {
    MockBukkitTestRuntime.open().use { TurretRange().test() }
}

private class TurretRange {
    val world = mockk<World>()
    val blocks = mutableListOf<BoundingBox>()
    val unloaded = mutableSetOf<Pair<Int, Int>>()
    var probes = 0
    val area: BuilderZombiesArea
    var eye = Location(world, 57.5, 71.9, -36.5, 90f, 0f)
    var pivot = Location(world, 57.0, 71.16, -36.5)

    init {
        every { world.name } returns "builder_flat"
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } answers { firstArg<Int>() to secondArg<Int>() !in unloaded }
        every { world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } answers {
            check(++probes <= 3)
            val start = firstArg<Location>().toVector()
            val direction = secondArg<Vector>()
            val distance = thirdArg<Double>()
            for (p in listOf(start, start.clone().add(direction.clone().multiply(distance)))) {
                check((p.blockX shr 4) to (p.blockZ shr 4) !in unloaded)
            }
            blocks.mapNotNull { it.rayTrace(start, direction, distance) }
                .minByOrNull { it.hitPosition.distanceSquared(start) }
        }
        area = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
    }

    fun zombie(x: Double, z: Double = -36.5, dead: Boolean = false, valid: Boolean = true, dimension: World = world) =
        mockk<Zombie>().also { mob ->
            every { mob.world } returns dimension
            every { mob.isDead } returns dead
            every { mob.isValid } returns valid
            every { mob.boundingBox } returns BoundingBox(x - .3, 70.0, z - .3, x + .3, 71.95, z + .3)
        }

    fun aim(x: Double, y: Double, z: Double, floor: Double = 70.0) {
        eye.direction = Vector(x, y, z).subtract(eye.toVector())
        pivot = Location(world, eye.x, floor + 1.16, eye.z).add(eye.direction.setY(.0).normalize().multiply(.5))
    }

    fun fire(mobs: List<Zombie>, walls: List<BoundingBox> = emptyList(), range: Double = 36.0): BuilderTurretAim.Shot {
        probes = 0
        return requireNotNull(BuilderTurretAim.trace(area, eye, pivot, mobs, walls, range))
    }
}
