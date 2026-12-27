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

internal enum class GearModel { ARENA, FIELD, PREVIEW }

/** Match-private gear anchored at the center of the supporting surface. */
internal class ZombiesGearVisual(
    displays: PaperPacketDisplays,
    location: Location,
    gear: ZombiesGear,
    model: GearModel = GearModel.ARENA,
) : AutoCloseable {
    private val parts = mutableListOf<PacketBlockDisplay>()
    private val turretHead = mutableListOf<PacketBlockDisplay>()
    private val turretBarrel = mutableListOf<PacketBlockDisplay>()
    private val turretAccents = mutableListOf<PacketBlockDisplay>()
    private var barrelAtRest: Location? = null
    private var audience = emptySet<UUID>()
    private var highlighted = false

    init {
        val anchor = location.clone().also { it.pitch = 0f }
        val pivot = anchor.clone().add(0.0, MUZZLE_HEIGHT, 0.0)

        // Sixteenths relative to the floor for fixed parts and the gun pivot for moving parts. +Z faces forward.
        fun block(material: Material, x: Int, y: Int, z: Int, width: Int, height: Int, depth: Int,
                  roll: Int = 0, mount: MutableList<PacketBlockDisplay>? = null): PacketBlockDisplay {
            val size = Vector3f(width.toFloat(), height.toFloat(), depth.toFloat()).div(16f)
            val center = Vector3f(x.toFloat(), y.toFloat(), z.toFloat()).div(16f)
            val rotation = Quaternionf().rotationZ(Math.toRadians(roll.toDouble()).toFloat())
            val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(center)
            val part = displays.spawnBlock(if (mount == null) anchor else pivot, material.createBlockData())
            parts += part
            mount?.add(part)
            part.isVisibleByDefault = false
            part.transformation = Transformation(corner, rotation, size, Quaternionf())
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
                    block(Material.POLISHED_DEEPSLATE, 0, 8, 0, 8, 4, 8)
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

    fun faceShot(direction: Vector, recoil: Boolean = false) {
        val pivot = turretHead.firstOrNull()?.location ?: return
        if (direction.lengthSquared() == 0.0) return
        pivot.direction = direction
        val barrel = if (recoil) {
            barrelAtRest = pivot.clone()
            pivot.clone().subtract(direction.clone().multiply(.25))
        } else pivot
        turretBarrel.forEach { it.teleport(barrel) }
        pivot.pitch = 0f
        turretHead.forEach { it.teleport(pivot) }
    }

    /** The next two-tick field pulse completes the stroke even if the target or wave is gone. */
    fun settleBarrel() {
        val pivot = barrelAtRest ?: return
        barrelAtRest = null
        turretBarrel.forEach { it.teleport(pivot) }
    }

    fun showTo(viewers: Collection<Player>) {
        if (parts.isEmpty()) return
        val next = viewers.mapTo(mutableSetOf()) { it.uniqueId }
        if (next == audience) return
        val removed = audience - next
        val added = next - audience
        for (part in parts) {
            removed.forEach(part::hideFrom)
            added.forEach(part::showTo)
        }
        audience = next
    }

    override fun close() {
        parts.forEach(PacketBlockDisplay::remove)
        parts.clear()
        turretHead.clear()
        turretBarrel.clear()
        turretAccents.clear()
        barrelAtRest = null
        audience = emptySet()
    }

    companion object {
        const val MUZZLE_HEIGHT = .85
        const val BARREL_LENGTH = 17.0 / 16.0
        private val AVAILABLE = Color.fromRGB(0x64D9F0)
        private val AIMED = Color.fromRGB(0xA6F568)
    }
}
