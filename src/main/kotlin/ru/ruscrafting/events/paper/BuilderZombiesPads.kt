package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.domain.ZombiesGear
import java.util.UUID
import kotlin.math.abs

/** Private previews on the surveyed pads. A click always checks the live floor, sight line and lease again. */
internal class BuilderZombiesPads(
    private val area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val occupied: (Location) -> Boolean,
) : AutoCloseable {
    private fun pad(x: Int, y: Int, z: Int) = area.point(x, y, z).apply { yaw = 90f }
    private val guns = area.gunPads()
    // Stagger the road centre and the flanks so the team cannot seal a whole cross-section.
    private val gates = listOf(
        pad(61, 70, -37), pad(61, 70, -27), pad(45, 70, -35), pad(45, 70, -29), pad(28, 70, -32),
    )
    private val previews = mutableMapOf<UUID, Preview>()

    private class Preview(val kind: ZombiesGear) {
        val ghosts = mutableMapOf<Location, ZombiesGearVisual>()
    }

    private fun sites(kind: ZombiesGear) = when (kind) {
        ZombiesGear.TURRET -> guns
        ZombiesGear.WALL, ZombiesGear.WIRE -> gates
        else -> emptyList()
    }

    private fun free(at: Location): Boolean {
        if (occupied(at) || !area.contains(at)) return false
        val world = at.world
        // The roof is above the ground navigation grid. The side gates need all three cells.
        val width = if (at in gates) 1 else 0
        for (z in at.blockZ - width..at.blockZ + width) {
            val x = at.blockX
            val y = at.blockY
            if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
            val floor = world.getBlockAt(x, y - 1, z).type
            if (!floor.isOccluding || floor == Material.MAGMA_BLOCK ||
                !world.getBlockAt(x, y, z).type.isAir || !world.getBlockAt(x, y + 1, z).type.isAir) return false
        }
        return true
    }

    private fun aimed(eye: Location, at: Location): Boolean {
        if (eye.world !== at.world || eye.distanceSquared(at) > 49.0) return false
        val center = at.toVector().add(Vector(0.0, .56, 0.0))
        val box = if (at in gates) BoundingBox.of(center, .45, .56, 1.5)
        else BoundingBox.of(center.add(Vector(-.12, 0.0, 0.0)), .72, .56, .60)
        val hit = box.rayTrace(eye.toVector(), eye.direction, 5.0) ?: return false
        return area.clearLine(eye, hit.hitPosition.toLocation(at.world))
    }

    fun target(player: Player, kind: ZombiesGear): Location? {
        val eye = player.eyeLocation
        return sites(kind).firstOrNull { aimed(eye, it) && free(it) }?.clone()
    }

    fun tick(viewers: List<Player>, heldGear: (Player) -> ZombiesGear?) {
        for (id in previews.keys.toList()) if (viewers.none { it.uniqueId == id }) forget(id)
        for (player in viewers) {
            val id = player.uniqueId
            val gear = heldGear(player)
            if (previews[id]?.kind != gear) forget(id)
            if (gear == null || sites(gear).isEmpty()) continue
            val view = previews.getOrPut(id) { Preview(gear) }
            val eye = player.eyeLocation
            for (at in sites(gear)) {
                if (eye.world !== at.world || eye.distanceSquared(at) > 32.0 * 32.0 || !free(at)) {
                    view.ghosts.remove(at)?.close()
                    continue
                }
                val ghost = view.ghosts.getOrPut(at) {
                    ZombiesGearVisual(displays, at, gear, GearModel.PREVIEW).also { it.showTo(listOf(player)) }
                }
                ghost.highlight(aimed(eye, at))
            }
        }
    }

    fun installed(owner: UUID, at: Location) {
        forget(owner)
        previews.values.forEach { it.ghosts.remove(at)?.close() }
    }

    fun forget(owner: UUID) {
        previews.remove(owner)?.ghosts?.values?.forEach(ZombiesGearVisual::close)
    }

    override fun close() {
        previews.keys.toList().forEach(::forget)
    }

    companion object {
        // The pad spans three Z cells. Include the approaching actor's half-width in the contact test.
        fun touching(at: Location, gate: Location): Boolean =
            at.world === gate.world && abs(at.y - gate.y) < 1.25 &&
                abs(at.x - gate.x) <= 1.20 && abs(at.z - gate.z) <= 1.85

        fun crosses(from: Location, to: Location, gate: Location): Boolean {
            if (from.world !== gate.world || to.world !== gate.world || abs(to.y - gate.y) >= 1.25) return false
            val dx = to.x - from.x
            val dz = to.z - from.z
            if (dx == 0.0 && dz == 0.0) return false
            val x = from.x - gate.x
            val z = from.z - gate.z
            // A wall placed around a mob must let it retreat. Sweeping also catches a long knockback step.
            if (abs(x) <= .65 && abs(z) <= 1.8) return x * dx < 0 && abs(z + dz) <= 1.8
            if (minOf(from.x, to.x) > gate.x + .65 || maxOf(from.x, to.x) < gate.x - .65 ||
                minOf(from.z, to.z) > gate.z + 1.8 || maxOf(from.z, to.z) < gate.z - 1.8) return false
            val step = Vector(dx, 0.0, dz)
            return BoundingBox(-.65, -1.0, -1.8, .65, 1.0, 1.8)
                .rayTrace(Vector(x, 0.0, z), step, step.length()) != null
        }
    }
}
