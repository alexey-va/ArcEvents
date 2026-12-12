package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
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
        fun emit(at: Vector, particle: Particle, dust: Particle.DustTransition? = null) {
            if (at.distanceSquared(eye) < .64 || !claim()) return
            world.spawnParticle(particle, viewers, shooter, at.x, at.y, at.z, 1, 0.0, 0.0, 0.0, 0.0, dust, true)
        }

        if (age == 0) {
            val side = perpendicular(direction)
            val up = direction.getCrossProduct(side)
            // Phase follows distance across sweep boundaries. Leave the near camera and the contact face clear.
            for (i in 0 until 8) {
                val along = .25 + i * .5
                if (along >= length - .16) break
                val distance = travelled + along
                if (distance < 2.0 || distance < 5.0 && i % 2 == 0) continue
                val center = start.toVector().add(direction.clone().multiply(along))
                val radius = min(.24, .045 * distance)
                if (contact != null && center.clone().subtract(contact).dot(normal) < radius + .035) continue
                val curl = radial(side, up, distance * .97, radius)
                emit(center.clone().add(curl), Particle.DUST_COLOR_TRANSITION, CORAL)
                emit(center.clone().subtract(curl), Particle.DUST_COLOR_TRANSITION, AQUA)
                if (i == 2 || i == 6) emit(center, Particle.SMOKE)
                if (i == 7) emit(center, Particle.SMALL_FLAME)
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
            val dust = if (age == 0) GOLD else if (long) CORAL else AQUA
            emit(point, Particle.DUST_COLOR_TRANSITION, dust)
            if (long && age in 1..3) {
                val glint = point.clone().subtract(center).multiply(.5 + .12 * age).add(center)
                emit(glint, Particle.DUST_COLOR_TRANSITION, GOLD)
            }
            if (long && age == 2 || !long && age == 4) emit(point, Particle.ELECTRIC_SPARK)
        }
        if (age in 2..4) emit(center.add(normal.clone().multiply(.18 * age)), Particle.SMOKE)
        return ++age <= 5
    }

    companion object {
        private val CORAL = Particle.DustTransition(Color.fromRGB(0xFF8040), Color.fromRGB(0xC52B56), 1.7f)
        private val AQUA = Particle.DustTransition(Color.fromRGB(0x72FFF3), Color.fromRGB(0x3970CA), 1.25f)
        private val GOLD = Particle.DustTransition(Color.fromRGB(0xFFF9BD), Color.fromRGB(0xFF9B35), 1.95f)

        private fun perpendicular(axis: Vector) =
            axis.getCrossProduct(if (abs(axis.y) < .99) Vector(0, 1, 0) else Vector(1, 0, 0)).normalize()

        private fun radial(side: Vector, up: Vector, angle: Double, radius: Double) =
            side.clone().multiply(cos(angle) * radius).add(up.clone().multiply(sin(angle) * radius))

        fun launch(shooter: Player, origin: Location, direction: Vector) {
            if (origin.distanceSquared(shooter.eyeLocation) < .36) return
            val side = perpendicular(direction)
            val up = direction.getCrossProduct(side)
            for (i in 0 until 6) {
                val ray = radial(side, up, i * PI / 3, .46).add(direction)
                val spark = if (i % 2 == 0) Particle.ELECTRIC_SPARK else Particle.SMALL_FLAME
                origin.world.spawnParticle(spark, origin, 0, ray.x, ray.y, ray.z, .19)
            }
            origin.world.spawnParticle(Particle.SMOKE, origin, 2, .035, .035, .035, .015)
        }
    }
}
