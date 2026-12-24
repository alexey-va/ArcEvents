package ru.ruscrafting.events.paper

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Sign
import org.bukkit.block.data.type.Slab
import org.bukkit.block.sign.Side
import org.bukkit.util.Vector
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

/** The signed entrance, tunnel and first courtyard in builder_flat. Never modifies the map. */
class BuilderZombiesArea internal constructor(private val origin: Location, private val marker: Location? = null) {
    private val world = origin.world
    val anchor: Location get() = origin.clone()
    val bounds = EventBounds(
        EventLocation(world.name, origin.x - 3.5, origin.y - 2, origin.z - 25.5),
        EventLocation(world.name, origin.x + 143.5, origin.y + 8, origin.z + 24.5),
    )

    fun contains(location: Location): Boolean {
        val (minimum, maximum) = bounds
        return location.world === world && location.x in minimum.x..<maximum.x &&
            location.y in minimum.y..maximum.y && location.z in minimum.z..<maximum.z &&
            (location.x >= origin.x + 66.5 || location.z in origin.z - 5.5..<origin.z + 6.5)
    }

    // Coordinates in the surveyed build, relative to the signed entrance.
    internal fun point(x: Int, y: Int, z: Int): Location =
        Location(world, origin.blockX + x - SIGN_X + 1.5, origin.y + y - SIGN_Y, origin.blockZ + z - SIGN_Z + .5)

    internal fun outsideTunnel(at: Location): Boolean = contains(at) && at.x >= origin.x + 74.5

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
        refreshRoutes(points)
        return spawnLocations(points).isNotEmpty() && dropLocations().isNotEmpty()
    }

    private data class Cell(val x: Int, val z: Int)
    private data class Route(val next: Cell, val distance: Int)
    private val routes = linkedMapOf<Cell, Route>()
    private val sources = mutableListOf<Cell>()

    // One bounded flood from the living players serves every actor. No diagonal corner cutting.
    internal fun refreshRoutes(players: List<Location>) {
        routes.clear()
        sources.clear()
        val frontier = ArrayDeque<Cell>()
        val visited = hashSetOf<Cell>()
        for (player in players) {
            if (!contains(player)) continue
            val start = Cell(player.blockX, player.blockZ)
            sources += start
            // A player can stand on a car or a pile of rubble. Approach from the nearest clear tile.
            val seed = NEARBY.firstNotNullOfOrNull { (dx, dz) ->
                Cell(start.x + dx, start.z + dz).takeIf { footing(it.x, it.z) != null }
            } ?: continue
            if (visited.add(seed)) {
                routes[seed] = Route(seed, 0)
                frontier += seed
            }
        }
        while (frontier.isNotEmpty()) {
            val current = frontier.removeFirst()
            val depth = routes.getValue(current).distance
            if (depth >= ROUTE_DEPTH) continue
            for ((dx, dz) in STEPS) {
                val cell = Cell(current.x + dx, current.z + dz)
                if (!visited.add(cell) || footing(cell.x, cell.z) == null) continue
                routes[cell] = Route(current, depth + 1)
                frontier += cell
            }
        }
    }

    private fun Cell.point() = Location(world, x + .5, origin.y, z + .5)

    internal fun spawnLocations(players: List<Location>, defense: Boolean = false): List<Location> {
        if (players.isEmpty()) return emptyList()
        if (sources.size != players.size || players.indices.any { i ->
                sources[i].x != players[i].blockX || sources[i].z != players[i].blockZ
            }) refreshRoutes(players)
        val depth = if (defense) 14..24 else 10..18
        return routes.asSequence().filter { it.value.distance in depth }
            .map { it.key.point() }.filter { point ->
                (!defense || outsideTunnel(point)) && players.all { it.distanceSquared(point) >= if (defense) 144 else 64 } && usableFloor(point)
            }
            .sortedByDescending { point -> players.minOf(point::distanceSquared) }.take(16).toList()
    }

    internal var defending = false
        private set

    internal fun beginDefense(players: List<Location>) {
        defending = true
        refreshRoutes(players)
    }

    internal fun dropLocations(): List<Location> = routes.asSequence()
        .filter { it.value.distance in 3..6 }.map { it.key.point() }
        .filter { point -> sources.none { it.x == point.blockX && it.z == point.blockZ } && usableFloor(point) }
        .sortedBy { it.distanceSquared(origin.clone().add(0.0, 0.0, 4.0)) }.take(4).toList()

    internal fun usableFloor(point: Location): Boolean = contains(point) && point.y == origin.y &&
        footing(point.blockX, point.blockZ, placement = true) == origin.y

    /** Full-height clearance for the boss, including the half step past the rubble beside the sign. */
    private fun footing(x: Int, z: Int, placement: Boolean = false): Double? {
        val y = origin.blockY
        val at = Location(world, x + .5, origin.y, z + .5)
        if (!contains(at) || (defending && !outsideTunnel(at)) || !world.isChunkLoaded(x shr 4, z shr 4)) return null
        val base = world.getBlockAt(x, y - 1, z).type
        if (!base.isOccluding || base == Material.MAGMA_BLOCK) return null
        val feet = world.getBlockAt(x, y, z)
        val height = when {
            feet.type.isAir -> origin.y
            placement -> return null
            feet.type == Material.REDSTONE_WIRE -> origin.y
            feet.type == Material.COBBLESTONE_SLAB && (feet.blockData as? Slab)?.let {
                it.type == Slab.Type.BOTTOM && !it.isWaterlogged
            } == true -> origin.y + .5
            else -> return null
        }
        for (dy in 1..3) if (!world.getBlockAt(x, y + dy, z).type.isAir) return null
        return height
    }

    internal fun hasRoute(from: Location): Boolean = contains(from) && Cell(from.blockX, from.blockZ) in routes

    internal fun pursuitStep(from: Location, target: Location, step: Double): Location? {
        if (!contains(from) || !contains(target) || step <= 0) return null
        val tile = Cell(from.blockX, from.blockZ)
        val route = routes[tile] ?: return null
        if (route.distance <= 1 && hypot(target.x - from.x, target.z - from.z) <= 1.45) return null
        val next = route.next
        // Finish the previous segment before turning: every actor remains centred in a one-block passage.
        val turning = next.x != tile.x && abs(from.z - tile.z - .5) > .0001 ||
            next.z != tile.z && abs(from.x - tile.x - .5) > .0001
        val goal = if (turning) tile else next
        val dx = goal.x + .5 - from.x
        val dz = goal.z + .5 - from.z
        val distance = hypot(dx, dz)
        if (distance < .0001) return null
        val scale = minOf(step / distance, 1.0)
        val x = from.x + dx * scale
        val z = from.z + dz * scale
        var y = origin.y
        for (bx in floor(x - HALF_WIDTH).toInt()..floor(x + HALF_WIDTH).toInt()) {
            for (bz in floor(z - HALF_WIDTH).toInt()..floor(z + HALF_WIDTH).toInt()) {
                y = maxOf(y, footing(bx, bz) ?: return null)
            }
        }
        return Location(world, x, y, z).apply { direction = Vector(dx, 0.0, dz) }
    }

    internal fun loadedRange(start: Location, direction: Vector, maximum: Double): Double =
        if (contains(start)) firearmLoadedRange(start.toVector(), direction, maximum, world::isChunkLoaded) else 0.0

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
        private const val ROUTE_DEPTH = 24
        private const val HALF_WIDTH = .49
        private val STEPS = listOf(1 to 0, 0 to 1, 0 to -1, -1 to 0)
        private val NEARBY = (-2..2).flatMap { x -> (-2..2).map { z -> x to z } }.sortedBy { (x, z) -> x * x + z * z }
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
