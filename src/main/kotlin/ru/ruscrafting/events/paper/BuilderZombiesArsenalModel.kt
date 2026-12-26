package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.events.domain.ZombiesOffer
import ru.ruscrafting.events.domain.ZombiesOffer.MYSTERY
import ru.ruscrafting.events.domain.ZombiesOffer.POWER

/** South-facing alcove. All edges are in sixteenths from the centre of (74, 70, -51). */
internal object BuilderZombiesArsenalModel {
    private fun box(x: Int, y: Int, z: Int, x2: Int, y2: Int, z2: Int) =
        BoundingBox(x / 16.0, y / 16.0, z / 16.0, x2 / 16.0, y2 / 16.0, z2 / 16.0)

    class Part(val material: Material, val bounds: BoundingBox, val light: Int) {
        val pose = Transformation(bounds.min.toVector3f(), Quaternionf(),
            Vector3f(bounds.widthX.toFloat(), bounds.height.toFloat(), bounds.widthZ.toFloat()), Quaternionf())
    }

    val cabinet = buildList {
        fun part(material: Material, x: Int, y: Int, z: Int, x2: Int, y2: Int, z2: Int, light: Int = 10) {
            add(Part(material, box(x, y, z, x2, y2, z2), light))
        }
        // Low transport chest, brass clasps, felt-lined open lid and steel carrying handle.
        part(Material.POLISHED_DEEPSLATE, -38, 0, -8, 0, 3, 11)
        part(Material.GREEN_TERRACOTTA, -39, 3, -8, 1, 15, 11)
        part(Material.POLISHED_BLACKSTONE, -39, 15, -8, 1, 18, 12)
        part(Material.GREEN_TERRACOTTA, -39, 18, -8, 1, 34, -6)
        part(Material.LIGHT_GRAY_WOOL, -38, 18, -6, 0, 34, -4, 12)
        part(Material.OCHRE_FROGLIGHT, -39, 18, -6, -38, 34, -3, 15)
        part(Material.OCHRE_FROGLIGHT, 0, 18, -6, 1, 34, -3, 15)
        part(Material.CUT_COPPER, -35, 3, 11, -32, 15, 12)
        part(Material.CUT_COPPER, -6, 3, 11, -3, 15, 12)
        part(Material.GOLD_BLOCK, -36, 12, 12, -31, 17, 13, 12)
        part(Material.GOLD_BLOCK, -7, 12, 12, -2, 17, 13, 12)
        part(Material.POLISHED_DEEPSLATE, -26, 6, 11, -12, 11, 12)
        part(Material.IRON_BLOCK, -24, 8, 12, -14, 10, 14)
        // The narrow smithing stand has its own illuminated backing and price plate.
        part(Material.POLISHED_DEEPSLATE, 3, 0, -8, 23, 3, 12)
        part(Material.SMITHING_TABLE, 4, 3, -5, 22, 14, 11)
        part(Material.WAXED_OXIDIZED_CUT_COPPER, 3, 3, -8, 23, 34, -5, 12)
        part(Material.CUT_COPPER, 3, 14, -5, 23, 16, 12, 12)
        part(Material.SEA_LANTERN, 5, 16, -5, 21, 18, -4, 15)
        part(Material.CYAN_TERRACOTTA, -39, 34, -8, 1, 42, -3)
        part(Material.CYAN_TERRACOTTA, 3, 34, -8, 23, 42, -3)
    }
    val anvil = Part(Material.ANVIL, box(5, 16, -4, 21, 32, 12), 13)
    val gun = Vector(-17 / 16.0, 25 / 16.0, -1 / 16.0)
    val inputs = listOf(-29, -9, 13)
    val centers = mapOf(MYSTERY to gun, POWER to anvil.bounds.center)

    // Keep the FIXED model close to the lining. A forward lunge would carry the
    // VSS muzzle past the left light in perspective, even when its world bounds still fit.
    fun gunPose(lift: Float = 0f) = Transformation(Vector3f(0f, lift, 0f), Quaternionf(), Vector3f(.38f), Quaternionf())

    data class Hit(val offer: ZombiesOffer, val point: Vector)

    // The case and the smithing stand are individually actionable. Leave the gap between them empty.
    private val targets = listOf(
        MYSTERY to box(-39, 3, -8, 1, 18, 12),
        MYSTERY to box(-39, 18, -8, 1, 34, 8),
        MYSTERY to box(-39, 34, -8, 1, 42, -2),
        POWER to box(3, 3, -8, 23, 16, 12),
        POWER to box(3, 16, -8, 23, 42, -3),
        POWER to anvil.bounds,
    )

    fun pick(eye: Vector, direction: Vector, reach: Double): Hit? {
        if (eye.z <= .75 || direction.z >= 0 || reach <= 0.0) return null
        var distance = Double.POSITIVE_INFINITY
        var hit: Hit? = null
        for ((offer, bounds) in targets) {
            val point = bounds.rayTrace(eye, direction, reach)?.hitPosition ?: continue
            val squared = eye.distanceSquared(point)
            if (squared < distance) {
                hit = Hit(offer, point)
                distance = squared
            }
        }
        return hit
    }
}
