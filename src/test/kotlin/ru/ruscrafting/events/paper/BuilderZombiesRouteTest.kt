package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.Stairs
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
            area.usableFloor(area.point(72, 70, -15)) shouldBe true
            area.usableFloor(area.point(72, 70, -13)) shouldBe false
            area.usableFloor(area.point(74, 70, -51)) shouldBe false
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

    test("the upper H, the lower room and the gun overlook use distinct levels and a continuous staircase") {
        withSurvey { area, _ ->
            val start = area.point(-7, 70, -34)
            val roof = area.point(74, 79, -17)
            val overlook = area.point(62, 79, -32)
            val room = area.point(74, 70, -17)
            for (at in listOf(roof, overlook, area.point(54, 79, -53), area.point(79, 79, -13))) {
                area.contains(at.clone().add(0.0, 3.8, 0.0)) shouldBe true
                area.atDefensePoint(at) shouldBe true
            }
            area.contains(area.point(41, 79, -36)) shouldBe false
            area.contains(area.point(80, 79, -17)) shouldBe false
            area.contains(area.point(74, 84, -17)) shouldBe false
            for (target in listOf(roof, overlook, room)) {
                val party = listOf(target)
                area.beginDefense(party)
                repeat(3) { area.refreshRoutes(party); area.hasRoute(start) }
                check(area.spawnLocations(party, defense = true).isNotEmpty()) { "No wave route to $target" }
                val route = area.follow(start, target)
                if (target === room) route.all { it.y == 70.0 } shouldBe true
                else {
                    for (n in 1..9) route.any {
                        it.blockX in 66..68 && it.blockZ == n - 25 && it.blockY == 70 + n
                    } shouldBe true
                    route.none { it.blockX in 56..57 && it.blockZ in -21..-13 } shouldBe true
                }
            }
            area.follow(roof, room).any { it.blockY == 74 } shouldBe true
        }
    }

    test("the balcony and both roof wings open onto the yard without moving the rally point or the perimeter") {
        withSurvey { area, _ ->
            val balcony = area.point(61, 79, -32)
            area.atDefensePoint(balcony) shouldBe true
            for ((x, z) in listOf(60 to -32, 58 to -36, 58 to -26, 51 to -44, 51 to -20, 50 to -53)) {
                for (y in listOf(81.2, 80.0, 79.0, 78.001, 78.0, 74.5, 70.0)) {
                    val drop = area.point(x, 70, z).also { it.y = y }
                    area.contains(drop) shouldBe true
                    area.outsideTunnel(drop) shouldBe true
                    area.atDefensePoint(drop) shouldBe false
                    if (y > 78) {
                        area.safePathNode(drop) shouldBe false
                        area.allowsMove(drop, .3) shouldBe false
                    }
                }
            }
            for (p in listOf(area.point(45, 79, -44), area.point(49, 79, -53), area.point(51, 79, -54), area.point(53, 79, -12),
                area.point(80, 79, -32), area.point(60, 84, -32), area.point(-8, 79, -32))) {
                area.contains(p) shouldBe false
            }
        }
    }

    test("a falling survivor is approached on the road and a rooftop walker still has to take the stairs") {
        withSurvey { area, _ ->
            val road = area.point(55, 70, -32)
            val roof = area.point(65, 79, -32)
            val landing = area.point(59, 70, -32)
            val party = listOf(landing.clone().add(0.0, 9.0, 0.0))
            area.beginDefense(party)
            area.spawnLocations(party, defense = true).isNotEmpty() shouldBe true
            area.chasePoint(road, party.single(), 0) shouldBe landing
            area.chasePoint(roof, party.single(), 0) shouldBe area.point(66, 79, -15)
            // A cold search can exhaust the per-pulse probe allowance on the wave starts.
            repeat(3) { area.refreshRoutes(party); area.hasRoute(roof) }
            area.follow(roof, landing).any { it.blockY == 74 } shouldBe true
            area.refreshRoutes(listOf(landing))
            area.follow(road, landing).all { it.y == 70.0 } shouldBe true
        }
    }

    test("walkers reach the lower shutter from the balcony and can follow a player onto the stone rim") {
        withSurvey { area, _ ->
            val roof = area.point(65, 79, -35)
            val shutter = area.point(61, 78, -37)
            val rim = area.point(63, 80, -37)
            val halfStep = area.point(63, 79, -36).add(0.0, .5, 0.0)
            for (target in listOf(shutter, rim, halfStep)) {
                area.atDefensePoint(target) shouldBe false
                area.refreshRoutes(listOf(target))
                val route = area.follow(roof, target)
                route.last() shouldBe target
                route.zipWithNext().all { (a, b) -> kotlin.math.abs(a.y - b.y) <= 1.0 } shouldBe true
                if (target == shutter) route.any { it.blockX == 62 && it.blockZ == -33 } shouldBe true
            }
        }
    }

    test("a broken stair flight never validates a wave underneath survivors on the roof") {
        withSurvey { area, world ->
            val party = listOf(area.point(74, 79, -17))
            area.beginDefense(party)
            area.spawnLocations(party, defense = true).isNotEmpty() shouldBe true
            world.missingStair = -20
            repeat(3) {
                area.refreshRoutes(party)
                area.spawnLocations(party, defense = true) shouldBe emptyList()
            }
            world.missingStair = 0
            area.refreshRoutes(party)
            area.spawnLocations(party, defense = true).isNotEmpty() shouldBe true
        }
    }

    test("approaches spread out in the yard, use the raised landing and avoid private obstacles") {
        withSurvey { area, _ ->
            val roof = area.point(74, 79, -17)
            val room = area.point(74, 70, -17)
            val at = area.point(12, 70, -32)
            val lanes = (0..8).map { area.chasePoint(at, roof, it) }
            lanes.map { it.blockZ }.distinct().size shouldBe 9
            lanes.all { it.blockX == 30 && it.blockZ in -36..-28 && area.safePathNode(it) } shouldBe true
            val gates = (0..8).map { area.chasePoint(area.point(51, 70, -32), area.point(62, 79, -32), it) }
            gates.all { it.blockX == 66 } shouldBe true
            gates.map { it.blockZ }.toSet() shouldBe (-36..-28).toSet()
            area.chasePoint(area.point(67, 70, -30), roof, 1) shouldBe area.point(67, 70, -25)
            area.chasePoint(area.point(67, 70, -25), roof, 1) shouldBe area.point(67, 79, -15)
            area.chasePoint(area.point(67, 75, -20), room, 1) shouldBe area.point(67, 70, -25)
            area.chasePoint(roof, room, 1) shouldBe area.point(67, 79, -15)
            area.safePathNode(area.point(67, 79, -20)) shouldBe false
            area.safePathNode(area.point(67, 75, -20)) shouldBe true
            area.safePathNode(area.point(56, 79, -17)) shouldBe false
            area.allowsMove(area.point(61, 79, -32), .3) shouldBe false
            area.allowsMove(area.point(74, 70, -14), .3) shouldBe false
            area.allowsMove(area.point(74, 79, -14), .42) shouldBe true
            area.allowsMove(area.point(81, 70, -32), .42) shouldBe false
            for (car in area.wrecks.vehicles) {
                area.allowsMove(car.anchor.clone().add(-4.0, 0.0, 0.0), car.anchor.clone().add(4.0, 0.0, 0.0), .3) shouldBe false
                area.safePathNode(car.anchor) shouldBe false
                area.allowsMove(car.anchor, .3) shouldBe false
            }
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
        val next = routePoint(steps.last(), 1) ?: break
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
    var missingStair = 0
    private val blocks = mutableMapOf<Material, BlockMock>()

    override fun isChunkLoaded(x: Int, z: Int) = x != missingX

    override fun getHighestBlockYAt(x: Int, z: Int, heightMap: HeightMap): Int {
        check(isChunkLoaded(x shr 4, z shr 4))
        return 69
    }

    override fun getBlockAt(x: Int, y: Int, z: Int): BlockMock {
        check(isChunkLoaded(x shr 4, z shr 4)) { "Read in a missing chunk at $x $y $z" }
        reads++
        val cell = when {
            x to z in blocked -> '#'
            x <= -7 -> tunnel.getOrNull(z + 37)?.getOrNull(x + 83) ?: '#'
            x to z in setOf(16 to -39, 15 to -25, 41 to -44, 48 to -30) -> '.'
            x <= 65 && z !in -37..-27 -> '#'
            x == 63 || x == 65 -> 's'
            x == 64 -> '^'
            else -> '.'
        }
        val incline = x in 66..68 && z in -24..-16
        val type = when {
            incline && z != missingStair && y == 70 + z + 24 -> Material.POLISHED_ANDESITE_STAIRS
            incline && y < 70 + z + 24 -> Material.POLISHED_DEEPSLATE
            x in 61..62 && z in -38..-34 && y == 78 -> Material.AIR
            x in 61..62 && z in -38..-34 && y == 77 ->
                if (x == 61) Material.POLISHED_TUFF_SLAB else Material.POLISHED_TUFF
            x == 63 && z in -38..-34 && y == 79 ->
                if (z % 2 == 0) Material.STONE_BRICK_SLAB else Material.STONE_BRICKS
            y == 78 && x in 54..79 && !(incline && z >= -22) && x to z !in blocked -> Material.GRASS_BLOCK
            y == 69 -> if (cell == 's') Material.STONE_BRICK_STAIRS else Material.BLACK_CONCRETE
            y == 70 -> when (cell) {
                '#' -> Material.STONE
                'b' -> Material.COBBLESTONE_SLAB
                'S' -> Material.OAK_SIGN
                'r' -> Material.REDSTONE_WIRE
                else -> Material.AIR
            }
            y == 73 -> when {
                x in 63..65 -> Material.IRON_TRAPDOOR
                cell == '^' -> Material.GLASS_PANE
                else -> Material.AIR
            }
            else -> Material.AIR
        }
        return blocks.getOrPut(type) {
            BlockMock(type).apply {
                if (type == Material.POLISHED_ANDESITE_STAIRS) blockData = (type.createBlockData() as Stairs).apply {
                    facing = BlockFace.SOUTH
                    half = Bisected.Half.BOTTOM
                    shape = Stairs.Shape.STRAIGHT
                    isWaterlogged = false
                }
                if (type in listOf(Material.COBBLESTONE_SLAB, Material.STONE_BRICK_SLAB, Material.POLISHED_TUFF_SLAB)) {
                    val slab = if (type == Material.POLISHED_TUFF_SLAB) Slab.Type.TOP else Slab.Type.BOTTOM
                    blockData = (type.createBlockData() as Slab).apply {
                        this.type = slab
                        isWaterlogged = false
                    }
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
