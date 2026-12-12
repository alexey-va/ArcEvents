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

    fun emitTrail(shooter: Player, claim: () -> Boolean) {
        val world = start.world
        val anchor = contact?.toLocation(world) ?: start
        if (!world.isChunkLoaded(anchor.blockX shr 4, anchor.blockZ shr 4)) return
        val viewers = viewers(anchor, shooter)
        val eye = shooter.eyeLocation.toVector()
        fun emit(at: Vector, particle: Particle, exhaust: Double = 0.0) {
            if (at.distanceSquared(eye) < .64 || !claim()) return
            // count=0 emits one sprite with the supplied velocity, directed back along the flight path.
            world.spawnParticle(particle, viewers, shooter, at.x, at.y, at.z,
                0, -direction.x, -direction.y, -direction.z, exhaust, null, true)
        }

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

    companion object {
        // The rocket can travel 100 blocks. Keep its owner in the audience beyond the local radius.
        private fun viewers(at: Location, shooter: Player) =
            at.world.getNearbyPlayers(at, 64.0).toMutableList().apply { if (shooter !in this) add(shooter) }

        fun impact(shooter: Player, point: Location, normal: Vector, claim: () -> Boolean) {
            val world = point.world
            if (!world.isChunkLoaded(point.blockX shr 4, point.blockZ shr 4)) return
            val viewers = viewers(point, shooter)
            fun emit(at: Vector, particle: Particle, speed: Double = 0.0) {
                if (claim()) world.spawnParticle(particle, viewers, shooter, at.x, at.y, at.z,
                    1, 0.0, 0.0, 0.0, speed, null, true)
            }

            // Each native cloud animates itself. EXPLOSION_EMITTER would scatter 48 across both sides of the face.
            val center = point.toVector()
            emit(center, Particle.EXPLOSION)
            val side = perpendicular(normal)
            val up = normal.getCrossProduct(side)
            for (i in 0 until 5) {
                val puff = radial(side, up, i * 2.4, if (i % 2 == 0) 1.1 else .8)
                    .add(normal.clone().multiply(.38 + .20 * i)).add(center)
                emit(puff, Particle.EXPLOSION)
                emit(puff, Particle.FLAME, .11)
                emit(puff, Particle.LARGE_SMOKE, .035)
            }
        }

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
