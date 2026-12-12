package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** One completed sweep. Its wake follows the display's one-tick interpolation. */
internal class RocketSweep(
    private val start: Location,
    private val direction: Vector,
    private val travelled: Double,
    private val length: Double,
    result: RayTraceResult?,
) {
    private val contact = result?.hitPosition
    private val normal = result?.hitBlockFace?.takeIf { it.isCartesian }?.direction ?: direction.clone().multiply(-1.0)
    private var age = 0

    fun advance(shooter: Player, claim: () -> Boolean): Boolean {
        val world = start.world
        val anchor = contact?.toLocation(world) ?: start
        if (!world.isChunkLoaded(anchor.blockX shr 4, anchor.blockZ shr 4)) return false
        val viewers = world.getNearbyPlayers(anchor, 64.0).toList()
        if (viewers.isEmpty()) return false
        val eye = shooter.eyeLocation.toVector()
        fun emit(at: Vector, particle: Particle, exhaust: Double = 0.0) {
            if (at.distanceSquared(eye) < .64 || !claim()) return
            // count=0 emits one sprite with the supplied velocity, directed back along the flight path.
            world.spawnParticle(particle, viewers, shooter, at.x, at.y, at.z,
                0, -direction.x, -direction.y, -direction.z, exhaust, null, true)
        }

        if (age == 0) {
            // Stagger smoke across sweep boundaries. Concentrate the hot jet just behind the moving tip.
            val side = perpendicular(direction)
            val up = direction.getCrossProduct(side)
            for (i in 0 until 10) {
                val along = (i + .5) * .4
                if (along >= length - .10) break
                val distance = travelled + along
                if (distance < 2.0 || distance < 5.0 && i % 2 == 0) continue
                val center = start.toVector().add(direction.clone().multiply(along))
                val clearance = contact?.let { center.clone().subtract(it).dot(normal) } ?: Double.MAX_VALUE
                if (clearance < .16) continue
                if (clearance > .45) {
                    val smoke = if (distance < 5.0) Particle.SMOKE else Particle.LARGE_SMOKE
                    val puff = radial(side, up, distance * 2.7, if (distance < 5.0) .045 else .115)
                    emit(center.clone().add(puff), smoke, .04)
                }
                if (length - along < 1.2) {
                    emit(center, Particle.FLAME, .12 + .07 * sin(distance * 3.1))
                    emit(center.subtract(direction.clone().multiply(.18)), Particle.FLAME, .10 + .07 * cos(distance * 4.6))
                } else if (i % 2 == 1) {
                    emit(center, if (sin(distance * 2.1) > .2) Particle.SMALL_FLAME else Particle.WHITE_SMOKE, .055)
                }
            }
        }
        if (contact == null) return false
        // Alternating long and short arms turn in opposite directions, out from the exposed face.
        val side = perpendicular(normal)
        val up = normal.getCrossProduct(side)
        val t = age / 5.0
        val spread = t * (2 - t)
        val center = contact.clone().add(normal.clone().multiply(.09))
        if (age == 0) emit(center, Particle.FLAME)
        for (i in 0 until 10) {
            val long = i % 2 == 0
            if (age == 0 && !long) continue
            val radius = .14 + spread * if (long) 1.95 else 1.12
            val angle = i * PI / 5 + t * if (long) .48 else -.36
            val point = center.clone().add(radial(side, up, angle, radius))
                .add(normal.clone().multiply(spread * if (long) .42 else 1.05))
            emit(point, when {
                age <= 1 -> Particle.FLAME
                long && age <= 3 -> Particle.SMALL_FLAME
                !long && age == 3 -> Particle.LARGE_SMOKE
                else -> Particle.SMOKE
            })
        }
        if (age in 2..4) emit(center.add(normal.clone().multiply(.18 * age)), Particle.SMOKE)
        return ++age <= 5
    }

    companion object {
        private fun perpendicular(axis: Vector) =
            axis.getCrossProduct(if (abs(axis.y) < .99) Vector(0, 1, 0) else Vector(1, 0, 0)).normalize()

        private fun radial(side: Vector, up: Vector, angle: Double, radius: Double) =
            side.clone().multiply(cos(angle) * radius).add(up.clone().multiply(sin(angle) * radius))

        fun launch(shooter: Player, origin: Location, direction: Vector) {
            if (origin.distanceSquared(shooter.eyeLocation) < .36) return
            val side = perpendicular(direction)
            val up = direction.getCrossProduct(side)
            for (i in 0 until 6) {
                val ray = radial(side, up, i * PI / 3, .27).add(direction)
                val spark = if (i == 0) Particle.FLAME else Particle.SMALL_FLAME
                origin.world.spawnParticle(spark, origin, 0, ray.x, ray.y, ray.z, .19)
            }
            origin.world.spawnParticle(Particle.SMOKE, origin, 2, .035, .035, .035, .015)
        }
    }
}
