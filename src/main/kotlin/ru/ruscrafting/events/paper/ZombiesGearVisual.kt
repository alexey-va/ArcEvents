package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.domain.ZombiesGear
import java.util.UUID
import kotlin.math.hypot

internal enum class GearModel { ARENA, FIELD, PREVIEW }

/** Match-private gear anchored at the center of the supporting surface. */
internal class ZombiesGearVisual(
    private val displays: PaperPacketDisplays,
    location: Location,
    gear: ZombiesGear,
    model: GearModel = GearModel.ARENA,
) : AutoCloseable {
    private val parts = mutableListOf<PacketBlockDisplay>()
    private val turretHead = mutableListOf<PacketBlockDisplay>()
    private val turretBarrel = mutableListOf<PacketBlockDisplay>()
    private val turretAccents = mutableListOf<PacketBlockDisplay>()
    private val anchor = location.clone().also { it.pitch = 0f }
    private var support: PacketBlockDisplay? = null
    private var gunner: GunnerView? = null
    private var barrelAtRest: Location? = null
    private var audience = emptySet<UUID>()
    private var highlighted = false

    init {
        val pivot = anchor.clone().add(0.0, MUZZLE_HEIGHT, 0.0)

        // Sixteenths relative to the floor for fixed parts and the gun pivot for moving parts. +Z faces forward.
        fun block(material: Material, x: Int, y: Int, z: Int, width: Int, height: Int, depth: Int,
                  roll: Int = 0, mount: MutableList<PacketBlockDisplay>? = null): PacketBlockDisplay {
            val part = displays.spawnBlock(if (mount == null) anchor else pivot, material.createBlockData())
            parts += part
            mount?.add(part)
            part.isVisibleByDefault = false
            part.transformation = pose(x, y, z, width, height, depth, roll)
            part.viewRange = .7f
            if (model == GearModel.PREVIEW) {
                part.isGlowing = true
                part.glowColorOverride = AVAILABLE
                part.brightness = Display.Brightness(15, 15)
            } else if (model == GearModel.FIELD) {
                part.brightness = Display.Brightness(10, 0)
                if (mount != null) part.teleportDuration = 2
            }
            return part
        }

        try {
            if (model == GearModel.PREVIEW) {
                // A few translucent pieces are enough to identify an empty socket through the gate.
                val glass = Material.LIGHT_BLUE_STAINED_GLASS
                when (gear) {
                    ZombiesGear.TURRET -> {
                        block(glass, 0, 2, 0, 14, 4, 14)
                        block(glass, 0, 6, 0, 5, 4, 5)
                        block(glass, 0, 11, 0, 10, 6, 10)
                        block(glass, 0, 12, 9, 3, 3, 8)
                    }
                    ZombiesGear.WALL -> {
                        block(glass, 0, 3, 0, 46, 6, 10)
                        block(glass, 0, 11, 0, 42, 10, 6)
                    }
                    ZombiesGear.WIRE -> {
                        block(glass, -20, 6, 0, 3, 12, 3)
                        block(glass, 20, 6, 0, 3, 12, 3)
                        block(glass, 0, 6, 0, 40, 2, 2, 12)
                        block(glass, 0, 6, 0, 40, 2, 2, -12)
                    }
                    else -> error("No placement preview for $gear")
                }
            } else if (model == GearModel.FIELD && gear == ZombiesGear.WALL) {
                block(Material.POLISHED_DEEPSLATE, 0, 2, 0, 48, 4, 12)
                block(Material.TUFF_BRICKS, -12, 10, 0, 24, 12, 8)
                block(Material.POLISHED_TUFF, 12, 10, 0, 24, 12, 8)
                block(Material.POLISHED_ANDESITE, 0, 17, 0, 48, 2, 9)
                for (x in listOf(-19, 19)) block(Material.YELLOW_TERRACOTTA, x, 10, 0, 3, 12, 9)
            } else if (model == GearModel.FIELD && gear == ZombiesGear.WIRE) {
                for (x in listOf(-22, 0, 22)) block(Material.STRIPPED_SPRUCE_LOG, x, 7, 0, 3, 14, 3)
                for (x in listOf(-11, 11)) {
                    block(Material.IRON_CHAIN, x, 7, -1, 10, 24, 10, 68)
                    block(Material.IRON_CHAIN, x, 7, 1, 10, 24, 10, -68)
                }
            } else when (gear) {
                ZombiesGear.WIRE -> {
                    block(Material.STRIPPED_SPRUCE_LOG, -16, 7, 0, 3, 14, 3)
                    block(Material.STRIPPED_SPRUCE_LOG, 16, 7, 0, 3, 14, 3)
                    block(Material.IRON_CHAIN, -8, 7, -1, 10, 20, 10, 62)
                    block(Material.IRON_CHAIN, -8, 7, 1, 10, 20, 10, -62)
                    block(Material.IRON_CHAIN, 8, 7, -1, 10, 20, 10, 62)
                    block(Material.IRON_CHAIN, 8, 7, 1, 10, 20, 10, -62)
                    block(Material.POLISHED_ANDESITE, -8, 7, 2, 1, 6, 1, -30)
                    block(Material.POLISHED_ANDESITE, -8, 7, 1, 1, 5, 1, 46)
                    block(Material.POLISHED_ANDESITE, 8, 7, 2, 1, 6, 1, 30)
                    block(Material.POLISHED_ANDESITE, 8, 7, 1, 1, 5, 1, -46)
                }
                ZombiesGear.WALL -> {
                    block(Material.POLISHED_ANDESITE, 0, 2, 0, 38, 4, 12)
                    block(Material.STONE_BRICKS, -9, 9, 0, 18, 10, 8)
                    block(Material.CRACKED_STONE_BRICKS, 9, 9, 0, 18, 10, 8)
                    block(Material.SMOOTH_STONE, 0, 15, 0, 37, 2, 9)
                }
                ZombiesGear.TURRET -> {
                    block(Material.DEEPSLATE_TILES, -6, 2, -1, 5, 4, 18)
                    block(Material.DEEPSLATE_TILES, 6, 2, -1, 5, 4, 18)
                    turretAccents += block(TurretLevel.I.accent, 0, 4, -1, 15, 4, 15)
                    val post = block(Material.POLISHED_DEEPSLATE, 0, 8, 0, 8, 4, 8)
                    if (model == GearModel.FIELD) support = post
                    block(Material.GREEN_TERRACOTTA, 0, -1, -1, 12, 6, 12, mount = turretHead)
                    turretAccents += block(TurretLevel.I.accent, -2, 3, -2, 6, 2, 6, mount = turretHead)
                    if (model == GearModel.FIELD) {
                        block(Material.POLISHED_ANDESITE, 0, 0, 9, 3, 3, 14, mount = turretBarrel)
                        block(Material.POLISHED_BLACKSTONE, 0, 0, 16, 5, 5, 2, mount = turretBarrel)
                    } else {
                        block(Material.POLISHED_ANDESITE, 0, 0, 7, 3, 3, 10, mount = turretBarrel)
                        block(Material.POLISHED_BLACKSTONE, 0, 0, 12, 4, 4, 2, mount = turretBarrel)
                    }
                }
                else -> throw IllegalArgumentException("No placed visual for $gear")
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    fun highlight(aimed: Boolean) {
        if (highlighted == aimed) return
        highlighted = aimed
        parts.forEach { it.glowColorOverride = if (aimed) AIMED else AVAILABLE }
    }

    fun setTurretLevel(level: TurretLevel) {
        val accent = level.accent.createBlockData()
        turretAccents.forEach { it.blockData = accent }
    }

    /** Only the pilot changes perspective. The other participants keep their existing eight displays. */
    fun setGunner(player: Player?) {
        val post = support ?: return
        if (gunner?.player === player) return
        val next = player?.let { GunnerView(it, displays) }
        val old = gunner
        old?.close()
        if (old != null && old.player.uniqueId in audience) parts.forEach { it.showTo(old.player.uniqueId) }
        gunner = next
        barrelAtRest = null
        if (next != null) {
            val id = next.player.uniqueId
            if (id in audience) {
                parts.forEach { it.hideFrom(id) }
                next.parts.forEach { it.showTo(id) }
            }
            // Shift the post forwards to meet the raised receiver, leaving the seat on the copper plate.
            post.transformation = pose(0, -8, -4, 8, 10, 8)
            post.teleportDuration = 2
            faceShot(next.player.eyeLocation.direction)
        } else {
            post.transformation = pose(0, 8, 0, 8, 4, 8)
            post.teleportDuration = 0
            post.teleport(anchor)
            faceShot(anchor.direction)
        }
    }

    fun faceShot(direction: Vector, recoil: Boolean = false) {
        if (turretHead.isEmpty() || direction.lengthSquared() == 0.0) return
        val pilot = gunner
        val pivot = if (pilot == null) anchor.clone().add(0.0, MUZZLE_HEIGHT, 0.0)
            else gunPivot(anchor, pilot.player.eyeLocation.direction)
        pivot.direction = direction
        val kick = pilot?.stroke(recoil) ?: recoil
        val barrel = if (kick) {
            barrelAtRest = pivot.clone()
            pivot.clone().subtract(direction.clone().multiply(.25))
        } else {
            barrelAtRest = null
            pivot
        }
        turretBarrel.forEach { it.teleport(barrel) }
        pivot.pitch = 0f
        turretHead.forEach { it.teleport(pivot) }
        if (pilot != null) {
            support?.teleport(pivot)
            if (kick) pilot.recoil(true)
        }
    }

    /** The next two-tick field pulse completes the stroke even if the target or wave is gone. */
    fun settleBarrel() {
        val pivot = barrelAtRest ?: return
        barrelAtRest = null
        turretBarrel.forEach { it.teleport(pivot) }
        gunner?.recoil(false)
    }

    fun showTo(viewers: Collection<Player>) {
        if (parts.isEmpty()) return
        val next = viewers.mapTo(mutableSetOf()) { it.uniqueId }
        if (next == audience) return
        val removed = audience - next
        val added = next - audience
        fun visibleTo(id: UUID) = gunner?.takeIf { it.player.uniqueId == id }?.parts ?: parts
        for (id in removed) visibleTo(id).forEach { it.hideFrom(id) }
        for (id in added) visibleTo(id).forEach { it.showTo(id) }
        audience = next
    }

    override fun close() {
        gunner?.close()
        gunner = null
        support = null
        parts.forEach(PacketBlockDisplay::remove)
        parts.clear()
        turretHead.clear()
        turretBarrel.clear()
        turretAccents.clear()
        barrelAtRest = null
        audience = emptySet()
    }

    /**
     * The shared receiver crosses a seated player's sight line at about 41° down. Three private
     * pieces instead follow the stationary pilot's eye. Native CENTER owns yaw and pitch, with
     * local -Z forward. Mouse movement sends no per-part pose updates to this viewer.
     */
    private class GunnerView(val player: Player, displays: PaperPacketDisplays) : AutoCloseable {
        val parts = mutableListOf<PacketBlockDisplay>()
        private val barrel: PacketBlockDisplay
        private val muzzle: PacketBlockDisplay
        private var kicked = false

        init {
            val eye = player.eyeLocation
            val offset = Vector(0.0, player.eyeHeight - player.height, 0.0)
            fun piece(material: Material) = displays.spawnBlock(eye, material.createBlockData()).apply {
                parts += this
                isVisibleByDefault = false
                pauseWhenNotObserved = false
                billboard = Display.Billboard.CENTER
                brightness = Display.Brightness(10, 0)
                followPlayerHead(player, offset)
            }
            try {
                piece(Material.GREEN_TERRACOTTA).transformation = pose(0, -7, -9, 6, 5, 7)
                barrel = piece(Material.POLISHED_ANDESITE)
                muzzle = piece(Material.POLISHED_BLACKSTONE)
                barrel.interpolationDuration = 2
                muzzle.interpolationDuration = 2
                recoil(false)
            } catch (failure: Exception) {
                close()
                throw failure
            }
        }

        // Consecutive rounds arrive on the same pulses as the return stroke. Alternate them
        // so frame coalescing cannot leave the barrel permanently retracted during a long burst.
        fun stroke(fire: Boolean): Boolean {
            kicked = fire && !kicked
            return kicked
        }

        fun recoil(kick: Boolean) {
            val slide = if (kick) 3 else 0
            barrel.transformation = pose(0, -6, -16 + slide, 2, 2, 11)
            muzzle.transformation = pose(0, -6, -21 + slide, 3, 3, 2)
        }

        override fun close() = parts.forEach(PacketBlockDisplay::remove)
    }

    companion object {
        const val MUZZLE_HEIGHT = .85
        const val BARREL_LENGTH = 17.0 / 16.0
        private const val GUN_HEIGHT = 1.16

        /** The pilot's flash sits just ahead of the camera-relative cap, below the crosshair. */
        fun gunnerMuzzle(eye: Location, impact: Location): Location {
            val forward = eye.direction
            val depth = impact.toVector().subtract(eye.toVector()).dot(forward)
            // A nearby target can be closer than the camera model. Do not send the tracer back towards the pilot.
            val reach = (depth - .03).coerceIn(.0, 1.5)
            val down = eye.clone().apply { pitch += 90f }.direction
            return eye.clone().add(forward.multiply(reach)).add(down.multiply(reach / 4))
        }

        fun gunPivot(base: Location, look: Vector): Location {
            val horizontal = hypot(look.x, look.z)
            val forward = if (horizontal > 0) Vector(look.x / horizontal, 0.0, look.z / horizontal)
                else base.clone().apply { pitch = 0f }.direction
            return base.clone().add(.5 * forward.x, GUN_HEIGHT, .5 * forward.z)
        }

        private fun pose(x: Int, y: Int, z: Int, width: Int, height: Int, depth: Int, roll: Int = 0): Transformation {
            val size = Vector3f(width.toFloat(), height.toFloat(), depth.toFloat()).div(16f)
            val center = Vector3f(x.toFloat(), y.toFloat(), z.toFloat()).div(16f)
            val rotation = Quaternionf().rotationZ(Math.toRadians(roll.toDouble()).toFloat())
            val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(center)
            return Transformation(corner, rotation, size, Quaternionf())
        }

        private val AVAILABLE = Color.fromRGB(0x64D9F0)
        private val AIMED = Color.fromRGB(0xA6F568)
    }
}
