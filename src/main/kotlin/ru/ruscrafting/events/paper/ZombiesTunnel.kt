package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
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
    private val plugin: Plugin,
    private val area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val director: ZombiesDirector,
) : AutoCloseable {
    private class Cache(val chest: Location, val center: Location, val exposed: Boolean) {
        val claimed = mutableSetOf<UUID>()
        var marker: PacketBlockDisplay? = null
        var hitbox: Interaction? = null
        val visible = mutableSetOf<UUID>()
        val masked = mutableSetOf<UUID>()

        fun present(): Boolean = chest.world.isChunkLoaded(chest.blockX shr 4, chest.blockZ shr 4) &&
            chest.block.type == Material.CHEST
    }

    private val viewers = mutableMapOf<UUID, Player>()
    private val pendingMasks = mutableSetOf<Pair<Player, Cache>>()
    private val posts = area.guardPosts().toMutableList()
    // These signed chests are the map author's difficulty samples and notes. Give the
    // signs a plain support during practice so only actual loot looks collectible.
    private val signBases = listOf(0 to -44, 38 to -38, 40 to -38, 42 to -38, 44 to -38, 56 to -46)
        .map { (x, z) -> cache(x, 70, z) }

    fun showSignBases(players: List<Player>) {
        for (player in players) {
            val at = player.location
            val id = player.uniqueId
            for (base in signBases) {
                if (at.distanceSquared(base.chest) > 32 * 32) {
                    base.masked.remove(id)
                } else if (id !in base.masked && base.present()) {
                    viewers[id] = player
                    base.masked.add(id)
                    base.claimed.add(id)
                    player.sendBlockChange(base.chest, Material.GREEN_TERRACOTTA.createBlockData())
                }
            }
        }
    }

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
        players.forEach { viewers[it.uniqueId] = it }
        for (cache in caches) {
            val present = cache.present()
            for (player in players) {
                val id = player.uniqueId
                if (!present || player.location.distanceSquared(cache.center) > 18 * 18) {
                    hideMarker(player, cache)
                    cache.masked.remove(id)
                    continue
                }
                if (id in cache.claimed) {
                    if (cache.masked.add(id)) mask(player, cache)
                    continue
                }
                if (!cache.visible.add(id)) continue
                val marker = cache.marker ?: marker(cache).also { cache.marker = it }
                marker.showTo(player)
                // Empty-hand right click in air has no reliable native event. The barrels
                // above inaccessible chests get a target only their current viewers can see.
                if (!cache.exposed) {
                    val hitbox = cache.hitbox ?: cache.center.world.spawn(cache.center.clone().subtract(0.0, .4, 0.0),
                        Interaction::class.java) {
                        it.isPersistent = false
                        it.isVisibleByDefault = false
                        it.interactionWidth = .8f
                        it.interactionHeight = .8f
                    }.also { cache.hitbox = it }
                    player.showEntity(plugin, hitbox)
                }
            }
        }
    }

    private fun hideMarker(player: Player, cache: Cache) {
        if (!cache.visible.remove(player.uniqueId)) return
        cache.marker?.hideFrom(player)
        cache.hitbox?.let { player.hideEntity(plugin, it) }
    }

    private fun mask(player: Player, cache: Cache) {
        if (player.isOnline && player.world === cache.chest.world && cache.present()) {
            player.sendBlockChange(cache.chest, Material.AIR.createBlockData())
        }
    }

    // Paper can correct a denied block interaction at the end of the inbound packet.
    fun flushMasks() {
        pendingMasks.forEach { (player, cache) -> mask(player, cache) }
        pendingMasks.clear()
    }

    fun owns(entity: Entity) = caches.any { it.hitbox === entity }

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
            if (hit?.hitBlock == cache.chest.block && (clicked == null || clicked.block == cache.chest.block)) return@firstOrNull true
            if (cache.exposed) return@firstOrNull false
            val point = BoundingBox.of(cache.center.toVector(), .40, .40, .40)
                .rayTrace(eye.toVector(), direction, reach)?.hitPosition ?: return@firstOrNull false
            hit == null || eye.toVector().distanceSquared(point) <= eye.toVector().distanceSquared(hit.hitPosition)
        } ?: return false
        val id = player.uniqueId
        if (id !in cache.claimed && director.grantSupplies(id, copper = 1, powder = 2, iron = 1, points = 400)) {
            cache.claimed.add(id)
            viewers[id] = player
            hideMarker(player, cache)
            cache.masked.add(id)
            mask(player, cache)
            pendingMasks.add(player to cache)
            received()
        } else if (id in cache.claimed && clicked?.block == cache.chest.block) {
            pendingMasks.add(player to cache)
        }
        return true
    }

    fun hide(player: Player) {
        viewers.remove(player.uniqueId)
        pendingMasks.removeIf { it.first.uniqueId == player.uniqueId }
        for (cache in caches + signBases) {
            hideMarker(player, cache)
            if (player.uniqueId in cache.claimed && player.isOnline && player.world === cache.chest.world && cache.present()) {
                player.sendBlockChange(cache.chest, cache.chest.block.blockData)
            }
        }
    }

    fun retirePosts() {
        caches.forEach {
            it.marker?.remove()
            it.marker = null
            it.hitbox?.remove()
            it.hitbox = null
        }
        posts.clear()
    }

    override fun close() {
        viewers.values.toList().forEach(::hide)
        retirePosts()
    }
}
