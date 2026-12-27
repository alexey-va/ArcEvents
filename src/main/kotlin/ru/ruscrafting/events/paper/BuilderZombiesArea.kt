package ru.ruscrafting.events.paper

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.block.Sign
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.type.Slab
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.sign.Side
import org.bukkit.util.Vector
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import java.util.PriorityQueue
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.floor

/** The signed tunnel, courtyard and bunker in builder_flat. Never modifies the map. */
class BuilderZombiesArea internal constructor(private val origin: Location, private val marker: Location? = null) {
    private val world = origin.world
    private val offsetX = origin.blockX + 1 - SIGN_X
    private val offsetZ = origin.blockZ - SIGN_Z
    val anchor: Location get() = origin.clone()
    val bounds = EventBounds(
        EventLocation(world.name, origin.x - 3.5, origin.y - 2, origin.z - 25.5),
        EventLocation(world.name, offsetX + 80.0, origin.y + 13, origin.z + 24.5),
    )
    internal val wrecks = BuilderZombiesWrecks.Layout(this)

    fun contains(location: Location): Boolean {
        val (minimum, maximum) = bounds
        if (location.world !== world || location.x !in minimum.x..<maximum.x ||
            location.y !in minimum.y..maximum.y || location.z !in minimum.z..<maximum.z) return false
        val x = location.blockX - offsetX
        val z = location.blockZ - offsetZ
        // Keep the arc of a running jump off the balcony or either wing inside the match.
        // Nothing changes above the tunnel, the far yard or the outside walls.
        if (location.y > origin.y + 8) return roof(x, z) || yardDrop(x, z)
        return (location.x >= origin.x + 66.5 || location.z in origin.z - 5.5..<origin.z + 6.5) &&
            (x < 63 || z in -51..-13)
    }

    private fun roof(x: Int, z: Int) = x in 64..79 && z in -39..-13 ||
        x in 54..79 && (z in -53..-40 || z in -23..-13) || x in 61..63 && z in -33..-31

    private fun yardDrop(x: Int, z: Int) = x in 55..63 && z in -39..-24 ||
        x in 47..54 && (z in -52..-35 || z in -29..-13) || x in 50..53 && z == -53

    // The shutter ledge, stone parapet and eaves belong to the same storey in the route
    // graph. Check their actual support and slab height in footing. Zero means open air.
    private fun roofRise(x: Int, z: Int): Int = when {
        x in 61..62 && (z in -38..-34 || z in -30..-26) -> ROOF - 1
        x == 53 && (z in -53..-40 || z in -24..-13) || x in 54..63 && (z == -40 || z == -24) ||
            x == 63 && (z in -39..-34 || z in -30..-25) -> ROOF + 1
        roof(x, z) || x == 52 && (z in -53..-40 || z in -24..-13) ||
            x == 51 && (z == -53 || z == -40 || z == -24) -> ROOF
        else -> 0
    }

    private fun onCourse(at: Location) = contains(at) &&
        (at.y <= origin.y + 8 || roofRise(at.blockX - offsetX, at.blockZ - offsetZ) > 0)

    // Coordinates in the surveyed build, relative to the signed entrance.
    internal fun point(x: Int, y: Int, z: Int): Location =
        Location(world, offsetX + x + .5, origin.y + y - SIGN_Y, offsetZ + z + .5)

    internal fun outsideTunnel(at: Location): Boolean = contains(at) && at.x >= origin.x + 74.5

    internal fun atDefensePoint(at: Location): Boolean = contains(at) &&
        (at.blockX - offsetX >= 66 && at.y in origin.y..<origin.y + 8 ||
            at.y >= origin.y + ROOF - .5 && roof(at.blockX - offsetX, at.blockZ - offsetZ))

    internal fun gunPads() = GUNS.map { (x, y, z) -> point(x, y, z).apply { yaw = 90f } }

    internal fun guardPosts() = listOf(-70 to -27, -63 to -32, -55 to -31, -43 to -33,
        -36 to -32, -29 to -28, -24 to -33, -17 to -30, -10 to -32).map { (x, z) ->
        point(x, SIGN_Y, z).apply { yaw = 90f }
    }

    // Before the snapshot is committed the whole party can still be anywhere in this world.
    internal fun canEnter(at: Location): Boolean = at.world === world

    internal fun playerSpawns(count: Int): List<EventLocation>? {
        if (count !in 1..MAX_PLAYERS) return null
        val spawns = List(count) { EventLocation(world.name, origin.x, origin.y, origin.z + it, origin.yaw, origin.pitch) }
        return spawns.takeIf(::readyFor)
    }

    fun ready(): Boolean = playerSpawns(1) != null

    internal fun readyFor(spawns: List<EventLocation>): Boolean {
        if (marker != null) {
            if (!world.isChunkLoaded(marker.blockX shr 4, marker.blockZ shr 4)) return false
            val sign = marker.block.state as? Sign ?: return false
            val plain = PlainTextComponentSerializer.plainText()
            if (sign.getSide(Side.FRONT).lines().none { plain.serialize(it).trim().equals("старт", true) }) return false
        }
        val points = spawns.map { Location(world, it.x, it.y, it.z) }
        if (points.isEmpty() || !points.all(::usableFloor)) return false
        // A builder may have removed the only half-step since the previous reservation check.
        invalidateTerrain()
        refreshRoutes(points)
        // The courtyard may still be unloaded while the party is entering the tunnel.
        return spawnLocations(points).isNotEmpty()
    }

    // Relative rises keep a roof tile separate from the room underneath it. Only the surveyed
    // south-facing flight joins the two levels, even beside the holes in the old stairwell.
    private data class Cell(val x: Int, val z: Int, val rise: Int = 0)

    private fun stairRise(x: Int, z: Int): Int =
        if (x - offsetX in 66..68 && z - offsetZ in -24..-16) z - offsetZ + 25 else 0

    private fun cell(at: Location): Cell {
        val stair = stairRise(at.blockX, at.blockZ)
        val upper = stair < 3 && at.y >= origin.y + ROOF - 1 &&
            roofRise(at.blockX - offsetX, at.blockZ - offsetZ) > 0
        return Cell(at.blockX, at.blockZ, if (upper) ROOF else stair)
    }

    private fun Cell.shift(dx: Int, dz: Int): Cell? {
        val stair = stairRise(x + dx, z + dz)
        val next = if (rise == ROOF && stair < 3) ROOF else stair
        if (abs(rise - next) > 1) return null
        if (rise == ROOF && next == ROOF && dx != 0) {
            // Cross from the low ledges at the platform or the flush ends, never up a two-block lip.
            val edge = minOf(x, x + dx) - offsetX
            val row = z - offsetZ
            if (edge == 62 && roofRise(edge, row) == ROOF - 1 ||
                edge == 52 && row != -53 && row != -40 && row != -24) return null
        }
        return Cell(x + dx, z + dz, next)
    }

    private fun Cell.distance(other: Cell): Int {
        if (rise == other.rise) return abs(x - other.x) + abs(z - other.z)
        // Aim at the stairwell while on opposite storeys. Searching directly for the tile
        // under a rooftop player would waste the whole probe budget on the wrong floor.
        val entrance = offsetX + 67
        val start = offsetZ + if (rise > 0) -16 else -25
        val end = offsetZ + if (other.rise > 0) -16 else -25
        return abs(x - entrance) + abs(z - start) + abs(other.x - entrance) + abs(other.z - end) +
            if (rise in 1 until ROOF) 0 else abs(rise - other.rise)
    }

    private data class Route(val next: Cell, val distance: Int)
    private class Path(val cell: Cell, val previous: Path?, val remaining: Int) {
        val distance: Int = (previous?.distance ?: -1) + 1
    }
    private val routes = linkedMapOf<Cell, Route>()
    private var sources = emptyList<Cell>()
    private val terrain = mutableMapOf<Cell, Boolean>()
    private val chunks = mutableMapOf<Cell, Boolean>()
    private val unreachable = mutableSetOf<Cell>()
    private var probes = 0

    private fun invalidateTerrain() {
        chunks.clear()
        terrain.clear()
        routes.clear()
        unreachable.clear()
    }

    // Share map reads across actors and player movements. Never remember a missing chunk as a wall.
    private fun walkable(cell: Cell): Boolean {
        terrain[cell]?.let { return it }
        val chunk = Cell(cell.x shr 4, cell.z shr 4)
        if (!chunks.getOrPut(chunk) { world.isChunkLoaded(chunk.x, chunk.z) } || probes == 0) return false
        probes--
        return (footing(cell) != null).also { terrain[cell] = it }
    }

    internal fun refreshRoutes(players: List<Location>) {
        probes = PROBES_PER_REFRESH
        if (chunks.any { (chunk, loaded) -> world.isChunkLoaded(chunk.x, chunk.z) != loaded }) invalidateTerrain()
        val targets = players.filter(::contains).map(::cell)
        // A builder can enclose a stationary survivor without unloading the chunk. A cached
        // approach must not keep the last walker alive forever, even between movement frames.
        fun changed(cell: Cell): Boolean {
            val known = terrain[cell] ?: return false
            return known != (footing(cell) != null)
        }
        if (targets.any { target -> APPROACH.any { (dx, dz) -> target.shift(dx, dz)?.let(::changed) == true } } ||
            targets.any { it.rise > 0 } && (66..68).any { x ->
                (1..ROOF).any { rise -> changed(Cell(offsetX + x, offsetZ - 25 + rise, rise)) }
            }) invalidateTerrain()
        if (sources == targets && routes.isNotEmpty()) return
        sources = targets
        routes.clear()
        unreachable.clear()
        for (target in targets) {
            if (!world.isChunkLoaded(target.x shr 4, target.z shr 4)) continue
            if (walkable(target)) {
                routes[target] = Route(target, 0)
                continue
            }
            // A player on rubble can have a wall on one side. Keep approaches on every open side.
            for (ring in NEARBY) {
                val sides = ring.mapNotNull { (dx, dz) -> target.shift(dx, dz) }.filter(::walkable)
                if (sides.isEmpty()) continue
                sides.forEach { routes[it] = Route(it, 0) }
                break
            }
        }
    }

    // Only the entrance readiness check and local practice spawns need a distance field.
    private fun localRoutes(radius: Int): Map<Cell, Route> {
        val nearby = routes.filterValues { it.distance == 0 }.toMutableMap()
        val frontier = ArrayDeque(nearby.keys)
        while (frontier.isNotEmpty()) {
            val current = frontier.removeFirst()
            val depth = nearby.getValue(current).distance
            if (depth >= radius) continue
            for ((dx, dz) in STEPS) {
                val cell = current.shift(dx, dz) ?: continue
                if (cell in nearby || !walkable(cell)) continue
                nearby[cell] = Route(current, depth + 1)
                frontier += cell
            }
        }
        routes.putAll(nearby)
        return nearby
    }

    // A* towards the party. Join a previously verified trail as soon as possible. Probe only
    // cells removed from the queue, not all four neighbours along an eighty-block straight road.
    private fun route(start: Cell): Route? {
        routes[start]?.let { return it }
        if (routes.isEmpty() || probes == 0 || start in unreachable) return null
        // Adjacent spawn slots can feed the same lane without tracing the entire road again.
        for ((dx, dz) in STEPS) {
            val next = start.shift(dx, dz) ?: continue
            val tail = routes[next] ?: continue
            if (!walkable(start)) return null
            return Route(next, tail.distance + 1).also { routes[start] = it }
        }
        val frontier = PriorityQueue(compareBy<Path> { it.distance + it.remaining }
            .thenBy { it.remaining }.thenBy { abs(it.cell.z - start.z) })
        val visited = hashSetOf<Cell>()
        frontier += Path(start, null, sources.minOf { start.distance(it) })
        while (frontier.isNotEmpty()) {
            val path = frontier.remove()
            val cell = path.cell
            if (!visited.add(cell)) continue
            val tail = routes[cell]
            if (tail != null) {
                var next = cell
                var depth = tail.distance
                var previous = path.previous
                while (previous != null) {
                    routes[previous.cell] = Route(next, ++depth)
                    next = previous.cell
                    previous = previous.previous
                }
                return routes[start]
            }
            if (probes == 0) return null
            if (!walkable(cell)) continue
            for ((dx, dz) in STEPS) {
                val neighbour = cell.shift(dx, dz) ?: continue
                if (neighbour !in visited) frontier += Path(neighbour, path, sources.minOf { neighbour.distance(it) })
            }
        }
        unreachable.addAll(visited)
        return null
    }

    private fun Cell.point() = Location(world, x + .5, origin.y + rise, z + .5)

    internal fun spawnLocations(players: List<Location>, defense: Boolean = false): List<Location> {
        if (players.isEmpty() || !players.all(::contains)) return emptyList()
        if (sources.size != players.size || players.indices.any { i ->
                sources[i] != cell(players[i])
            }) refreshRoutes(players)
        if (defense) {
            val slots = waveStarts.filter { usableFloor(it) && hasRoute(it) }
            // A survivor can run back to the mouth. Keep the wave in the tunnel even then.
            fun separatedBy(distanceSquared: Int) = slots.filter { point ->
                players.all { it.distanceSquared(point) >= distanceSquared }
            }
            return separatedBy(144).ifEmpty { separatedBy(4) }.map(Location::clone)
        }
        return localRoutes(18).asSequence().filter { it.value.distance in 10..18 }
            .map { it.key.point() }.filter { point -> players.all { it.distanceSquared(point) >= 64 } }
            .sortedByDescending { point -> players.minOf(point::distanceSquared) }.filter(::usableFloor).take(16).toList()
    }

    private val waveStarts = (-7 downTo -8).flatMap { x ->
        listOf(-34, -30, -33, -31, -32, -35, -29, -36, -28).map { z -> point(x, SIGN_Y, z) }
    }

    internal var defending = false
        private set

    internal fun beginDefense(players: List<Location>) {
        defending = true
        refreshRoutes(players)
    }

    internal fun dropLocations(): List<Location> = listOf(
        point(16, 70, -39), point(15, 70, -25), point(41, 70, -44), point(48, 70, -30),
    ).filter { landing ->
        // WORLD_SURFACE includes glass, leaves and water. Check the full parachute footprint.
        usableFloor(landing) && (-1..1).all { dx ->
            (-1..1).all { dz ->
                val x = landing.blockX + dx
                val z = landing.blockZ + dz
                world.isChunkLoaded(x shr 4, z shr 4) &&
                    world.getHighestBlockYAt(x, z, org.bukkit.HeightMap.WORLD_SURFACE) < landing.blockY
            }
        }
    }

    internal fun usableFloor(point: Location): Boolean = contains(point) && point.y == origin.y &&
        footing(cell(point), placement = true) == origin.y

    /** Full-height clearance for the boss, including the half step past the rubble beside the sign. */
    private fun footing(cell: Cell, placement: Boolean = false): Double? {
        val (x, z, rise) = cell
        val y = origin.blockY + rise
        if (!onCourse(cell.point()) || !world.isChunkLoaded(x shr 4, z shr 4) || reserved(x, y, z)) return null
        if (rise != 0) {
            if (placement) return null
            val floorRise = if (rise == ROOF) roofRise(x - offsetX, z - offsetZ) else rise
            val feet = origin.blockY + floorRise
            val base = world.getBlockAt(x, feet - 1, z)
            var height = origin.y + floorRise
            if (stairRise(x, z) == rise) {
                val stairs = base.blockData as? Stairs ?: return null
                if (stairs.half != Bisected.Half.BOTTOM || stairs.facing != BlockFace.SOUTH ||
                    stairs.shape != Stairs.Shape.STRAIGHT || stairs.isWaterlogged) return null
            } else if (rise != ROOF || base.type == Material.MAGMA_BLOCK) return null
            else if (!base.type.isOccluding) {
                val slab = base.blockData as? Slab ?: return null
                if (slab.isWaterlogged) return null
                if (slab.type == Slab.Type.BOTTOM) height -= .5
            }
            return height.takeIf { (0..2).all { world.getBlockAt(x, feet + it, z).type.isAir } }
        }
        val base = world.getBlockAt(x, y - 1, z).type
        // Both kerbs and the bunker sill (x=63,65) use stone-brick stairs at floor level.
        if (base == Material.MAGMA_BLOCK || !base.isOccluding && (placement ||
                base != Material.STONE_BRICK_STAIRS && base != Material.MOSSY_STONE_BRICK_STAIRS)) return null
        val feet = world.getBlockAt(x, y, z)
        val height = when {
            feet.type.isAir -> origin.y
            placement -> return null
            feet.type == Material.REDSTONE_WIRE -> origin.y
            // The sign has no collision. It is the only safe way into the first cache recess.
            feet.type == Material.OAK_SIGN && x - offsetX == SIGN_X && z - offsetZ == SIGN_Z -> origin.y
            feet.type == Material.COBBLESTONE_SLAB && (feet.blockData as? Slab)?.let {
                it.type == Slab.Type.BOTTOM && !it.isWaterlogged
            } == true -> origin.y + .5
            else -> return null
        }
        // Glass at the tunnel mouth and the bunker's iron shutters start three blocks up.
        for (dy in 1..(if (height > origin.y) 3 else 2)) if (!world.getBlockAt(x, y + dy, z).type.isAir) return null
        return height
    }

    private fun reserved(x: Int, y: Int, z: Int): Boolean {
        val bx = x - offsetX
        val bz = z - offsetZ
        val upper = y >= origin.blockY + ROOF - 1
        if (GUNS.any { (gx, gy, gz) -> gx == bx && gz == bz && upper == (gy > SIGN_Y) }) return true
        if (upper) return bx in 56..57 && bz in -21..-13
        return wrecks.occupied(x, z) || bx in 72..76 && bz in -14..-13 ||
            bx in 73..75 && bz == -51
    }

    internal fun hasRoute(from: Location): Boolean = onCourse(from) && route(cell(from)) != null

    /** A surveyed waypoint for detours around private obstacles that the native navigator cannot see. */
    internal fun routePoint(from: Location, lookAhead: Int): Location? {
        if (!onCourse(from) || lookAhead <= 0) return null
        var here = cell(from)
        val start = route(here) ?: return null
        if (start.distance == 0) return null
        repeat(minOf(lookAhead, start.distance)) { here = routes.getValue(here).next }
        val height = footing(here) ?: run { invalidateTerrain(); return null }
        return here.point().also { it.y = height }
    }

    /** Give each actor its own approach through the open yard. Paper chooses the actual steps and
     * resolves solid blocks, stairs, slowness and crowding. Keep long destinations inside follow range. */
    internal fun chasePoint(from: Location, target: Location, lane: Int): Location {
        val x = from.blockX - offsetX
        val z = from.blockZ - offsetZ
        val tx = target.blockX - offsetX
        val rise = cell(from).rise
        val goal = cell(target).rise
        val track = 66 + lane.mod(3)
        if (rise != goal && (rise > 0 || x >= 65)) {
            if (rise in 1 until ROOF || x in 66..68 && (rise == ROOF && z in -16..-15 || rise == 0 && z == -25)) {
                val row = x.coerceIn(66, 68)
                return when (goal) {
                    0 -> point(row, SIGN_Y, -25)
                    ROOF -> point(row, SIGN_Y + ROOF, -15)
                    else -> target
                }
            }
            return if (rise == ROOF) point(track, SIGN_Y + ROOF, -15) else point(track, SIGN_Y, -25)
        }
        if (rise == 0 && x in -9..64 && (goal > 0 || tx >= 65 && tx - x > 8)) {
            val ahead = minOf(x + 18, 66)
            // Spread the wave across the road and both flanks of the gate.
            return point(ahead, SIGN_Y, -32 + LANES[lane.mod(LANES.size)])
        }
        if (rise == 0 && x in -9..64 && tx <= -7 && x - tx > 15) {
            return point(maxOf(x - 18, -7), SIGN_Y, -32 + lane.mod(5) - 2)
        }
        if (rise == 0 && x < -9 && tx - x > 24) {
            return routePoint(from, 15) ?: target
        }
        // Native pathfinding must aim for the landing, never the survivor's position in open air.
        return if (goal == 0 && target.y > origin.y + 1.5 && yardDrop(tx, target.blockZ - offsetZ))
            point(tx, SIGN_Y, target.blockZ - offsetZ) else target
    }

    internal fun safePathNode(at: Location): Boolean {
        if (!onCourse(at) || !world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4) ||
            reserved(at.blockX, at.blockY, at.blockZ)) return false
        val stair = stairRise(at.blockX, at.blockZ)
        // Do not jump off the side of the open stairwell or use the old ladder shaft.
        return stair == 0 || at.y >= origin.y + ROOF && stair < 3 ||
            abs(at.y - origin.y - stair) <= 1.0
    }

    internal fun allowsMove(from: Location, to: Location, halfWidth: Double): Boolean {
        if (from.world !== world || !allowsMove(to, halfWidth)) return false
        val extent = maxOf(abs(to.x - from.x), abs(to.z - from.z))
        if (extent <= .5) return true
        // Sweep long impulses too. Do not iterate an arbitrary distance supplied by another plugin.
        if (extent > 8) return false
        val steps = kotlin.math.ceil(extent * 2).toInt()
        return (1 until steps).all { i ->
            val t = i.toDouble() / steps
            allowsMove(Location(world, from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t,
                from.z + (to.z - from.z) * t), halfWidth)
        }
    }

    internal fun allowsMove(at: Location, halfWidth: Double): Boolean {
        if (!onCourse(at) || !world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return false
        for (x in floor(at.x - halfWidth).toInt()..floor(at.x + halfWidth).toInt()) {
            for (z in floor(at.z - halfWidth).toInt()..floor(at.z + halfWidth).toInt()) {
                if (reserved(x, at.blockY, z)) return false
            }
        }
        return true
    }

    internal fun loadedRange(start: Location, direction: Vector, maximum: Double): Double =
        if (contains(start)) wrecks.range(start, direction,
            firearmLoadedRange(start.toVector(), direction, maximum, world::isChunkLoaded)) else 0.0

    internal fun clearLine(start: Location, end: Location): Boolean {
        if (!contains(start) || !contains(end)) return false
        val direction = end.toVector().subtract(start.toVector())
        val distance = direction.length()
        if (distance <= .0001) return true
        direction.multiply(1.0 / distance)
        return loadedRange(start, direction, distance) >= distance &&
            world.rayTraceBlocks(start, direction, distance, FluidCollisionMode.NEVER, true) == null
    }

    companion object {
        internal const val MAX_PLAYERS = 3
        private const val PROBES_PER_REFRESH = 240
        private const val ROOF = 9
        private val GUNS = arrayOf(
            Triple(61, 79, -32), Triple(58, 80, -40), Triple(58, 80, -24),
            Triple(57, 70, -37), Triple(57, 70, -27), Triple(38, 70, -37), Triple(38, 70, -27),
        )
        private val LANES = intArrayOf(-3, 2, -1, 4, -4, 1, -2, 3, 0)
        private val STEPS = listOf(1 to 0, 0 to 1, 0 to -1, -1 to 0)
        private val APPROACH = STEPS + (0 to 0)
        private val NEARBY = (1..2).map { radius ->
            (-radius..radius).flatMap { x -> (-radius..radius).map { z -> x to z } }
                .filter { (x, z) -> maxOf(abs(x), abs(z)) == radius }
        }
        private const val SIGN_X = -80
        private const val SIGN_Y = 70
        private const val SIGN_Z = -33

        /** Only the existing entrance chunks. Paper loads them before any reservation or inventory change. */
        fun prepare(world: World): CompletableFuture<Void> {
            val loads = (-6..-4).flatMap { x -> (-3..-2).mapNotNull { z ->
                if (world.isChunkLoaded(x, z)) null else world.getChunkAtAsync(x, z, false)
            } }
            return CompletableFuture.allOf(*loads.toTypedArray())
        }

        fun create(world: World, count: Int): BuilderZombiesArea? {
            if (world.name != "builder_flat") return null
            val marker = Location(world, SIGN_X.toDouble(), SIGN_Y.toDouble(), SIGN_Z.toDouble())
            val start = Location(world, SIGN_X - .5, SIGN_Y.toDouble(), SIGN_Z + .5, -90f, 0f)
            return BuilderZombiesArea(start, marker).takeIf { it.playerSpawns(count) != null }
        }
    }
}
