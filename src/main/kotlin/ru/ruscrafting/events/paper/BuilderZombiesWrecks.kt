package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import org.joml.Intersectionf
import org.joml.Vector2f
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PaperVisualAudience
import kotlin.math.abs

/** Private scenery. The client animates the fire texture, no block fires or server entities are created. */
internal class BuilderZombiesWrecks(
    area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val participant: (Player) -> Boolean,
) : AutoCloseable {
    private val vehicles = area.wrecks.vehicles
    private val handles = mutableListOf<PacketBlockDisplay>()
    private val groups = mutableMapOf<Vehicle, PacketDisplayAudienceGroup>()
    private var tick = 0L
    private var closed = false

    /** Called by the match effects loop every two ticks. Assemble each vehicle once as the party approaches. */
    fun tick(viewers: Collection<Player>, particles: Boolean) {
        if (closed) return
        tick += 2
        for (player in viewers) {
            if (!participant(player)) continue
            val at = player.location
            for ((index, vehicle) in vehicles.withIndex()) {
                val center = vehicle.center
                if (center.world !== at.world || at.distanceSquared(center) > 52.0 * 52.0) continue
                if (vehicle !in groups) show(vehicle)
                if (!particles) continue
                val phase = tick + index * 2
                val audience = vehicle.audience
                if (!audience.updateDue(audience.detail(player, center, RADIUS), phase)) continue
                val fire = vehicle.flames[if (phase % 6L == 0L) 1 else 0]
                player.spawnParticle(Particle.LARGE_SMOKE, fire, 1, .19, .13, .19, .028)
                if (phase % 6L == 0L) player.spawnParticle(Particle.FLAME, fire, 2, .15, .12, .15, .037)
                if (phase % 14L == 0L) player.spawnParticle(Particle.LAVA, fire, 1, .11, .0, .11, .0)
                if (phase % 18L == 0L) player.spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, fire, 1, .16, .08, .16, .004)
            }
        }
    }

    private fun show(vehicle: Vehicle) {
        val group = displays.createDetailGroup(vehicle.audience, vehicle.center, RADIUS, predicate = participant)
        groups[vehicle] = group
        val data = vehicle.model.parts.map { it.material }.distinct().associateWith { it.createBlockData() }
        for (part in vehicle.model.parts) {
            displays.spawnBlock(vehicle.anchor, data.getValue(part.material)).also(handles::add).apply {
                audienceGroup = group
                transformation = part.pose
                brightness = Display.Brightness(part.light, part.light)
                pauseWhenNotObserved = false
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handles.forEach(PacketBlockDisplay::remove)
        groups.values.forEach(PacketDisplayAudienceGroup::close)
        handles.clear()
        groups.clear()
    }

    internal class Vehicle(val anchor: Location, val model: WreckModel) {
        val center = anchor.clone().add(0.0, 1.25, 0.0)
        val audience = PaperVisualAudience(18.0, 32.0, 52.0)
        val flames = model.parts.filter { it.material == Material.FIRE }.map { part ->
            anchor.clone().add(part.center.x.toDouble(), part.center.y.toDouble() + .36, part.center.z.toDouble())
        }
        val solid = model.parts.filter { it.material != Material.FIRE }

        fun intersects(x: Double, y: Double, z: Double, radius: Double, height: Double): Boolean {
            val dx = x - anchor.x
            val dz = z - anchor.z
            if (abs(dx) > RADIUS + radius || abs(dz) > RADIUS + radius) return false
            val dy = y - anchor.y
            val box = BoundingBox(dx - radius, dy, dz - radius, dx + radius, dy + height, dz + radius)
            return solid.any { it.volume.overlaps(box) }
        }
    }

    /** Route cells, player clearance and shot limits use the exact same rotated boxes as the displays. */
    internal class Layout(area: BuilderZombiesArea) {
        val vehicles = wreckModels.map { Vehicle(area.point(it.x, 70, it.z), it) }
        private val occupied = buildSet {
            for (vehicle in vehicles) {
                val at = vehicle.anchor
                for (x in at.blockX - 5..at.blockX + 5) for (z in at.blockZ - 5..at.blockZ + 5) {
                    if (vehicle.intersects(x + .5, at.y, z + .5, .5, 3.0)) add(key(x, z))
                }
            }
        }

        private fun key(x: Int, z: Int) = x.toLong().shl(32) or (z.toLong() and 0xffffffffL)

        fun occupied(x: Int, z: Int): Boolean = key(x, z) in occupied

        fun blocks(at: Location): Boolean = vehicles.any {
            it.anchor.world === at.world && it.intersects(at.x, at.y, at.z, .3, 1.8)
        }

        fun range(start: Location, direction: Vector, maximum: Double): Double {
            if (maximum <= 0.0 || direction.lengthSquared() == 0.0) return maximum
            val ray = Vector3f(direction.x.toFloat(), direction.y.toFloat(), direction.z.toFloat()).normalize()
            val origin = Vector3f()
            val offset = Vector3f()
            val local = Vector3f()
            val hit = Vector2f()
            var limit = maximum
            for (vehicle in vehicles) {
                val at = vehicle.anchor
                if (at.world !== start.world) continue
                origin.set((start.x - at.x).toFloat(), (start.y - at.y).toFloat(), (start.z - at.z).toFloat())
                if (!Intersectionf.intersectRayAab(origin, ray, LOW, HIGH, hit) || hit.x > limit) continue
                for (part in vehicle.solid) {
                    val pose = part.pose
                    pose.leftRotation.transformInverse(origin.sub(pose.translation, offset))
                    pose.leftRotation.transformInverse(ray, local)
                    if (Intersectionf.intersectRayAab(offset, local, ZERO, pose.scale, hit)) {
                        limit = minOf(limit, hit.x.toDouble().coerceAtLeast(0.0))
                    }
                }
            }
            return limit
        }
    }

    private companion object {
        const val RADIUS = 5.0
        val ZERO = Vector3f()
        val LOW = Vector3f(-5f, -.1f, -5f)
        val HIGH = Vector3f(5f, 3f, 5f)
    }
}
