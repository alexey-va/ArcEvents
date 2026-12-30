package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.util.Vector
import java.util.UUID
import kotlin.math.hypot

/** The shooter's impulse is independent of PvP, target damage and permission to break terrain. */
internal class WorldRockets(
    private val terrain: (Player, Location) -> Unit,
    private val protectedArena: (Location) -> Boolean,
) : Listener {
    private data class Launch(val start: Location, val tick: Int, var airborne: Boolean = false)
    private val launches = mutableMapOf<UUID, Launch>()

    fun detonate(player: Player, at: Location) {
        if (protectedArena(at) || player.world !== at.world) return
        val feet = player.location
        val impulse = rocketImpulse(feet.toVector().subtract(at.toVector()), player.velocity)
        if (impulse != null && !player.isInsideVehicle && !player.isFlying && exposed(at, feet)) {
            if (player.gameMode != GameMode.CREATIVE) player.damage(2.0)
            // Damage listeners may have killed or moved the player.
            if (!player.isOnline || player.isDead || player.world !== at.world ||
                player.location.distanceSquared(feet) > .25) return
            player.velocity = impulse
            player.fallDistance = 0f
            launches[player.uniqueId] = Launch(feet, player.ticksLived)
        }
        if (player.gameMode == GameMode.SURVIVAL || player.gameMode == GameMode.CREATIVE) terrain(player, at)
    }

    private fun exposed(at: Location, feet: Location): Boolean {
        val ray = feet.toVector().add(Vector(0.0, .8, 0.0)).subtract(at.toVector())
        val distance = ray.length()
        if (distance < .01) return true
        ray.multiply(1.0 / distance)
        return firearmLoadedRange(at.toVector(), ray, distance, at.world::isChunkLoaded) >= distance &&
            at.world.rayTraceBlocks(at, ray, distance, FluidCollisionMode.NEVER, true) == null
    }

    /** Ignore only the height gained from the launch. Dropping off a cliff still hurts. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun move(event: PlayerMoveEvent) {
        if (launches.isEmpty()) return
        val player = event.player
        val launch = launches[player.uniqueId] ?: return
        val age = player.ticksLived - launch.tick
        if (age !in 0..65 || launch.start.world !== player.world || player.isFlying ||
            player.isGliding || player.isInsideVehicle || player.isInWater || player.isDead) {
            launches.remove(player.uniqueId)
            return
        }
        if (!player.isOnGround) launch.airborne = true
        if (player.fallDistance > 0f) {
            player.fallDistance = minOf(player.fallDistance, (launch.start.y - event.from.y).coerceAtLeast(0.0).toFloat())
        }
        if (player.isOnGround && (launch.airborne || age > 4)) launches.remove(player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun teleport(event: PlayerTeleportEvent) { launches.remove(event.player.uniqueId) }

    @EventHandler fun quit(event: PlayerQuitEvent) { launches.remove(event.player.uniqueId) }
    @EventHandler fun death(event: PlayerDeathEvent) { launches.remove(event.player.uniqueId) }
}

internal fun rocketImpulse(offset: Vector, movement: Vector): Vector? {
    val distance = offset.length()
    if (offset.y < -.8 || distance >= 3.0) return null
    val force = (1.0 - (distance - .5).coerceAtLeast(0.0) / 2.5)
    val horizontal = 1.28 * force / maxOf(1.0, hypot(offset.x, offset.z))
    val vx = movement.x + offset.x * horizontal
    val vz = movement.z + offset.z * horizontal
    val scale = 1.55 / maxOf(1.55, hypot(vx, vz))
    // At vanilla gravity and drag, 2.39 blocks/tick reaches a 27-block apex.
    return Vector(vx * scale, maxOf(movement.y, 2.39 * force), vz * scale)
}
