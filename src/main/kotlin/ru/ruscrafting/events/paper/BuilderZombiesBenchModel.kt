package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.events.domain.ZombiesGear

internal val ZombiesGear.benchMaterial: Material
    get() = when (this) {
        ZombiesGear.WIRE -> Material.COBWEB
        ZombiesGear.WALL -> Material.STONE_BRICKS
        ZombiesGear.BENCH -> Material.SMITHING_TABLE
        ZombiesGear.TURRET -> Material.DISPENSER
        ZombiesGear.HE -> Material.FIRE_CHARGE
        ZombiesGear.AP -> Material.SPECTRAL_ARROW
        ZombiesGear.FRAG -> Material.TNT
        ZombiesGear.SMOKE -> Material.WIND_CHARGE
    }

/** The north-facing workbench uses the same sixteenth-block edges for rendering, occlusion and picking. */
internal object BuilderZombiesBenchModel {
    const val SURFACE = 15
    const val SAMPLE_HEIGHT = 11
    val columns = mapOf(ZombiesGear.WIRE to 24, ZombiesGear.WALL to 8, ZombiesGear.FRAG to -8, ZombiesGear.TURRET to -24)

    class Part(val material: Material, val gear: ZombiesGear?, val box: BoundingBox) {
        val pose = Transformation(box.min.toVector3f(), Quaternionf(),
            Vector3f(box.widthX.toFloat(), box.height.toFloat(), box.widthZ.toFloat()), Quaternionf())
    }

    val parts = buildList {
        fun block(material: Material, left: Int, bottom: Int, front: Int, right: Int, top: Int, back: Int,
                  gear: ZombiesGear? = null) {
            add(Part(material, gear, BoundingBox(left / 16.0, bottom / 16.0, front / 16.0,
                right / 16.0, top / 16.0, back / 16.0)))
        }

        // Two steel trestles, recessed olive drawers and a replaceable timber worktop.
        for (x in listOf(-33, 29)) block(Material.POLISHED_DEEPSLATE, x, 0, -7, x + 4, 12, 10)
        for (x in listOf(-29, 7)) {
            block(Material.GREEN_TERRACOTTA, x, 2, -6, x + 22, 12, 10)
            block(Material.CUT_COPPER, x + 7, 7, -7, x + 15, 9, -6)
        }
        block(Material.CRAFTING_TABLE, -7, 0, -7, 7, 12, 10)
        block(Material.POLISHED_DEEPSLATE, -34, 12, -8, 34, 13, 12)
        block(Material.STRIPPED_SPRUCE_LOG, -35, 13, -8, 35, SURFACE, 12)
        block(Material.CYAN_TERRACOTTA, -33, SURFACE, 9, 33, 26, 12)
        for (x in listOf(-32, 30)) block(Material.OCHRE_FROGLIGHT, x, 6, -8, x + 2, 11, -7)

        fun part(gear: ZombiesGear, material: Material, left: Int, low: Int, front: Int,
                 right: Int, high: Int, back: Int) {
            val x = columns.getValue(gear)
            block(material, x + left, SURFACE + low, front, x + right, SURFACE + high, back, gear)
        }

        for (x in listOf(-7, 5)) {
            part(ZombiesGear.WIRE, Material.STRIPPED_SPRUCE_LOG, x, 0, -3, x + 2, 9, 1)
        }
        part(ZombiesGear.WIRE, Material.STRIPPED_SPRUCE_LOG, -1, 0, -1, 1, 7, 1)
        for (y in listOf(2, 6)) part(ZombiesGear.WIRE, Material.IRON_BLOCK, -5, y, -2, 5, y + 1, -1)
        for (x in listOf(-4, 2)) part(ZombiesGear.WIRE, Material.IRON_BLOCK, x, 5, -3, x + 1, 8, -2)
        part(ZombiesGear.WIRE, Material.IRON_BLOCK, 0, 1, -3, 1, 4, -2)

        part(ZombiesGear.WALL, Material.POLISHED_DEEPSLATE, -7, 0, -4, 7, 2, 4)
        part(ZombiesGear.WALL, Material.STONE_BRICKS, -6, 2, -3, 6, 8, 3)
        part(ZombiesGear.WALL, Material.POLISHED_ANDESITE, -7, 8, -4, 7, 9, 4)
        for (x in listOf(-6, 5)) part(ZombiesGear.WALL, Material.YELLOW_TERRACOTTA, x, 2, -4, x + 1, 8, -3)

        part(ZombiesGear.FRAG, Material.TNT, -4, 0, -5, 4, 7, 3)
        part(ZombiesGear.FRAG, Material.POLISHED_BLACKSTONE, -2, 7, -4, 2, 9, 1)
        part(ZombiesGear.FRAG, Material.IRON_BLOCK, -5, 9, -3, 3, 10, 0)
        part(ZombiesGear.FRAG, Material.IRON_BLOCK, -6, 4, -3, -5, 10, 0)

        part(ZombiesGear.TURRET, Material.POLISHED_BLACKSTONE, -6, 0, -5, 4, 2, 5)
        part(ZombiesGear.TURRET, Material.CUT_COPPER, -4, 2, -3, 1, 5, 3)
        part(ZombiesGear.TURRET, Material.GREEN_TERRACOTTA, -6, 5, -4, 1, 10, 4)
        part(ZombiesGear.TURRET, Material.GOLD_BLOCK, -5, 10, -2, -2, 11, 2)
        part(ZombiesGear.TURRET, Material.REDSTONE_BLOCK, -4, 7, -5, -1, 9, -4)
        part(ZombiesGear.TURRET, Material.IRON_BLOCK, 1, 6, -2, 5, 8, 1)
        part(ZombiesGear.TURRET, Material.POLISHED_BLACKSTONE, 5, 5, -3, 7, 9, 2)
    }

    val samples = parts.filter { it.gear != null }.groupBy { requireNotNull(it.gear) }
    val centers = samples.mapValues { (_, parts) ->
        parts.map { it.box }.reduce { a, b -> a.clone().union(b) }.center
    }

    // Text grows upwards from the anchor. Keep the whole sign inside the depth of the alcove as it turns.
    fun labelPose(bounds: EventActionHudBounds): Transformation {
        val scale = minOf(.59, .96 / bounds.halfWidth, .24 / bounds.verticalRadius)
        return Transformation(Vector3f(), Quaternionf(), Vector3f(scale.toFloat()), Quaternionf())
    }

    data class Hit(val gear: ZombiesGear, val point: Vector)

    fun pick(eye: Vector, direction: Vector, reach: Double): Hit? {
        if (eye.z >= -.5 || direction.z <= 0 || reach <= 0) return null
        var distance = Double.POSITIVE_INFINITY
        var nearest: Hit? = null
        for (part in parts) {
            val point = part.box.rayTrace(eye, direction, reach)?.hitPosition ?: continue
            val squared = eye.distanceSquared(point)
            // A ray parallel to a box face can produce a non-finite Bukkit intersection.
            if (!squared.isFinite() || squared >= distance) continue
            distance = squared
            // A ray into the worktop or backboard is a miss, even at an oblique angle.
            nearest = part.gear?.let { Hit(it, point) }
        }
        return nearest
    }
}
