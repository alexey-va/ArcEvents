package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.type.Slab
import org.mockbukkit.mockbukkit.block.BlockMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime

class BuilderZombiesRouteTest : FunSpec({
    test("all nine sentries can pursue through the surveyed tunnel in both directions") {
        withSurvey { area, _ ->
            area.ready() shouldBe true
            val sentries = area.guardPosts()
            sentries.size shouldBe 9
            sentries.all(area::usableFloor) shouldBe true
            val firstCache = area.point(-79, 70, -35)
            area.usableFloor(area.point(-80, 70, -33)) shouldBe false
            for (target in listOf(area.anchor, firstCache, area.point(3, 70, -32))) {
                // A cold search can pause for the next controller pulse after exhausting its read budget.
                repeat(3) {
                    area.refreshRoutes(listOf(target))
                    sentries.forEach { area.hasRoute(it) }
                }
                for (sentry in sentries) {
                    val steps = area.follow(sentry, target)
                    if (target == area.anchor) steps.any { it.y == 70.5 } shouldBe true
                    if (target == firstCache) steps.any { it.blockX == -80 && it.blockZ == -33 } shouldBe true
                }
            }
        }
    }

    test("the squad enters behind the shutters and every wave reaches the room under H from the tunnel") {
        withSurvey { area, world ->
            val target = area.point(74, 70, -17)
            area.atDefensePoint(area.point(65, 70, -32)) shouldBe false
            area.atDefensePoint(area.point(66, 70, -32)) shouldBe true
            area.atDefensePoint(target) shouldBe true
            area.atDefensePoint(area.point(74, 78, -17)) shouldBe false
            area.contains(area.point(80, 70, -32)) shouldBe false
            area.contains(area.point(72, 70, -12)) shouldBe false
            area.usableFloor(area.point(72, 70, -15)) shouldBe false
            area.usableFloor(area.point(76, 70, -14)) shouldBe false
            area.usableFloor(area.point(74, 70, -16)) shouldBe true

            val party = listOf(target)
            area.beginDefense(party)
            val starts = area.spawnLocations(party, defense = true)
            starts.isNotEmpty() shouldBe true
            starts.all { it.blockX in -8..-7 && it.blockZ in -37..-27 && !area.outsideTunnel(it) } shouldBe true
            val drops = area.dropLocations()
            drops.isNotEmpty() shouldBe true
            drops.all(area::outsideTunnel) shouldBe true
            world.reads = 0
            area.refreshRoutes(party)
            area.spawnLocations(party, defense = true).isNotEmpty() shouldBe true
            (world.reads < 100) shouldBe true
            for (start in starts) {
                val steps = area.follow(start, target)
                for (x in listOf(-6, 31, 63, 64, 65)) {
                    steps.any { it.blockX == x && it.blockZ in -37..-27 } shouldBe true
                }
            }
            val returning = area.point(-6, 70, -32)
            val fallback = area.spawnLocations(listOf(returning), defense = true)
            fallback.isNotEmpty() shouldBe true
            fallback.all { !area.outsideTunnel(it) && it.distanceSquared(returning) >= 4 } shouldBe true
        }
    }

    test("a missing span stops the wave without loading chunks and the same stationary target recovers") {
        withSurvey { area, world ->
            val party = listOf(area.point(74, 70, -17))
            world.missingX = 1
            area.beginDefense(party)
            area.spawnLocations(party, defense = true) shouldBe emptyList()
            world.missingX = null
            area.refreshRoutes(party)
            area.spawnLocations(party, defense = true).isNotEmpty() shouldBe true
            world.missingX = -1
            area.refreshRoutes(party)
            area.spawnLocations(party, defense = true) shouldBe emptyList()
        }
    }

    test("a player on rubble is approached from the connected side instead of the pocket behind the wall") {
        withSurvey { area, world ->
            val target = area.point(73, 70, -19)
            world.blocked = setOf(73 to -19, 71 to -19, 72 to -20, 72 to -18)
            area.refreshRoutes(listOf(target))
            val steps = area.follow(area.point(78, 70, -19), target)
            steps.last().blockX shouldBe 74
        }
    }
})

private fun BuilderZombiesArea.follow(from: Location, target: Location): List<Location> {
    val steps = mutableListOf(from)
    while (steps.size <= 650) {
        val next = pursuitStep(steps.last(), target, .25) ?: break
        steps += next
    }
    check(steps.last().distance(target) <= 1.45) { "Stuck at ${steps.last()} from $from towards $target" }
    return steps
}

private fun withSurvey(test: (BuilderZombiesArea, RouteWorld) -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        val world = RouteWorld().also(paper.server::addWorld)
        test(BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5)), world)
    }
}

private class RouteWorld : WorldMock() {
    var reads = 0
    var missingX: Int? = null
    var blocked = emptySet<Pair<Int, Int>>()
    private val blocks = mutableMapOf<Material, BlockMock>()

    override fun isChunkLoaded(x: Int, z: Int) = x != missingX

    override fun getBlockAt(x: Int, y: Int, z: Int): BlockMock {
        check(isChunkLoaded(x shr 4, z shr 4)) { "Read in a missing chunk at $x $y $z" }
        reads++
        val cell = when {
            x to z in blocked -> '#'
            x <= -7 -> tunnel.getOrNull(z + 37)?.getOrNull(x + 83) ?: '#'
            x <= 65 && z !in -37..-27 -> '#'
            x == 63 || x == 65 -> 's'
            x == 64 -> '^'
            else -> '.'
        }
        val type = when (y) {
            69 -> if (cell == 's') Material.STONE_BRICK_STAIRS else Material.BLACK_CONCRETE
            70 -> when (cell) {
                '#' -> Material.STONE
                'b' -> Material.COBBLESTONE_SLAB
                'S' -> Material.OAK_SIGN
                'r' -> Material.REDSTONE_WIRE
                else -> Material.AIR
            }
            73 -> when {
                x in 63..65 -> Material.IRON_TRAPDOOR
                cell == '^' -> Material.GLASS_PANE
                else -> Material.AIR
            }
            else -> Material.AIR
        }
        return blocks.getOrPut(type) {
            BlockMock(type).apply {
                if (type == Material.COBBLESTONE_SLAB) blockData = (type.createBlockData() as Slab).apply {
                    this.type = Slab.Type.BOTTOM
                }
            }
        }
    }

    // builder_flat, x=-83..-7, z=-37..-27. Blocked columns collapsed to #, b is the half step,
    // r is wire, ^ has glass overhead. Keep only the road through the yard, gate and bunker sill.
    private val tunnel = listOf(
        "###.....r#............r........r......r.......^..........................#...",
        "####.#######..######....###.r.r...r.#...########r..r.........####...#######..",
        "###r.######...######....###...#####.#..r.#######......#####..####r..#######..",
        "###..####..#..##.###.r..###.r.########...#######......#####..###....#######..",
        "##.S###...###...#.......###...#######.....r...^..r....#####..............#.r.",
        "##.#......###.^####....#####.r....###...r...........r........r###.........^..",
        "##.##.####.########.....###.....r........#....r....#..r..########.r.########.",
        "##...#############..r..r....######.r.#######...######....#######....########.",
        "##.b#############...........######...#######...######....#####......########.",
        "###...r.....#.^..r........r.######...#######.r.#####..........r.......r...^..",
        "##.r......r............r........#..r...r.#r........r...r............r......r.",
    )
}
