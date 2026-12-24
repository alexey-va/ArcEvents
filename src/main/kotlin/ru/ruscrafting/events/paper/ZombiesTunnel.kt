package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.domain.ZombiesDirector
import java.util.UUID

/** Private markers only. The map's containers, including the difficulty samples in the yard, stay intact. */
internal class ZombiesTunnel(
    private val area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val director: ZombiesDirector,
) : AutoCloseable {
    private class Cache(val chest: Location, val center: Location, val exposed: Boolean) {
        val claimed = mutableSetOf<UUID>()
        var marker: PacketBlockDisplay? = null

        fun present(): Boolean = chest.world.isChunkLoaded(chest.blockX shr 4, chest.blockZ shr 4) &&
            chest.block.type == Material.CHEST
    }

    private val posts = area.guardPosts().toMutableList()
    private val caches = listOf(
        cache(-76, 71, -35), cache(-75, 72, -29),
        cache(-58, 71, -35, area.point(-59, 72, -35)),
        cache(-28, 71, -34),
        cache(-25, 71, -30, area.point(-26, 71, -29)),
        cache(-21, 71, -35, area.point(-21, 72, -34)),
        cache(-14, 71, -35, area.point(-15, 72, -35)),
        cache(-12, 71, -30, area.point(-13, 72, -30)),
    )

    private fun cache(x: Int, y: Int, z: Int, slab: Location? = null): Cache {
        val chest = area.point(x, y, z)
        return Cache(chest, slab?.add(0.0, .9, 0.0) ?: chest.clone().add(0.0, .45, 0.0), slab == null)
    }

    fun update(players: List<Player>, spawn: (Location) -> Unit) {
        posts.removeIf { point ->
            val closest = players.minOf { it.location.distanceSquared(point) }
            when {
                closest > 32 * 32 -> false
                closest < 8 * 8 || players.any { it.location.x >= point.x } -> true
                !area.usableFloor(point) -> false
                else -> { spawn(point); true }
            }
        }
        for (cache in caches) {
            val present = cache.present()
            for (player in players) {
                if (!present || player.uniqueId in cache.claimed || player.location.distanceSquared(cache.center) > 18 * 18) {
                    cache.marker?.hideFrom(player)
                    continue
                }
                val marker = cache.marker ?: marker(cache).also { cache.marker = it }
                marker.showTo(player)
            }
        }
    }

    private fun marker(cache: Cache): PacketBlockDisplay {
        // The small inner block gives an exposed chest an outline without covering its texture.
        val size = if (cache.exposed) .84f else .80f
        val material = if (cache.exposed) Material.GOLD_BLOCK else Material.BARREL
        return displays.spawnBlock(cache.center, material.createBlockData()).apply {
            isVisibleByDefault = false
            transformation = Transformation(Vector3f(-size / 2), Quaternionf(), Vector3f(size), Quaternionf())
            brightness = Display.Brightness(15, 15)
            isGlowing = true
            viewRange = .5f
        }
    }

    fun interact(player: Player, clicked: Location?, received: () -> Unit): Boolean {
        val eye = player.eyeLocation
        val direction = eye.direction
        val reach = area.loadedRange(eye, direction, 4.5)
        if (reach <= 0) return false
        val hit = eye.world.rayTraceBlocks(eye, direction, reach, FluidCollisionMode.NEVER, true)
        val cache = caches.firstOrNull { cache ->
            if (!cache.present() || eye.distanceSquared(cache.center) > 25) return@firstOrNull false
            if (clicked?.block == cache.chest.block && hit?.hitBlock == cache.chest.block) return@firstOrNull true
            if (cache.exposed) return@firstOrNull false
            val point = BoundingBox.of(cache.center.toVector(), .40, .40, .40)
                .rayTrace(eye.toVector(), direction, reach)?.hitPosition ?: return@firstOrNull false
            hit == null || eye.toVector().distanceSquared(point) <= eye.toVector().distanceSquared(hit.hitPosition)
        } ?: return false
        val id = player.uniqueId
        if (id !in cache.claimed && director.grantSupplies(id, copper = 1, powder = 2, iron = 1, points = 400)) {
            cache.claimed.add(id)
            cache.marker?.hideFrom(player)
            received()
        }
        return true
    }

    fun hide(player: Player) = caches.forEach { it.marker?.hideFrom(player) }

    override fun close() {
        caches.forEach { it.marker?.remove(); it.marker = null }
        posts.clear()
    }
}
