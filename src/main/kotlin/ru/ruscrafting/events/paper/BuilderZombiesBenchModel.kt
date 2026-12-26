package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.ruscrafting.events.domain.ZombiesGear
import kotlin.math.abs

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

/** North-facing cabinet. The same sixteenth-block edges drive drawing, occlusion and picking. */
internal object BuilderZombiesBenchModel {
    val columns = listOf(24, 8, -8, -24)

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
        // Reinforced worktop, tool drawers, two tier rack and the recessed readout between the shelves.
        for (x in listOf(-34, 30)) {
            block(Material.POLISHED_DEEPSLATE, x, 0, -7, x + 4, 9, 10)
            block(Material.POLISHED_DEEPSLATE, x, 11, 6, x + 4, 40, 10)
            block(Material.POLISHED_DEEPSLATE, x, 22, -6, x + 4, 30, 6)
            block(Material.OCHRE_FROGLIGHT, x + 1, 23, -7, x + 3, 29, -6)
        }
        for (x in listOf(-30, 7)) {
            block(Material.GREEN_TERRACOTTA, x, 1, -6, x + 23, 9, 9)
            block(Material.CUT_COPPER, x + 7, 5, -7, x + 16, 7, -6)
        }
        block(Material.CRAFTING_TABLE, -7, 0, -7, 7, 9, 9)
        block(Material.STRIPPED_SPRUCE_LOG, -36, 9, -8, 36, 11, 12)
        block(Material.CYAN_TERRACOTTA, -30, 11, 8, 30, 40, 10)
        block(Material.BLACK_CONCRETE, -30, 22, -7, 30, 30, 8)
        block(Material.POLISHED_DEEPSLATE, -35, 40, -5, 35, 42, 11)

        fun sample(gear: ZombiesGear, column: Int, bottom: Int) {
            val x = columns[column]
            fun part(material: Material, left: Int, low: Int, front: Int, right: Int, high: Int, back: Int) =
                block(material, x + left, bottom + low, front, x + right, bottom + high, back, gear)
            when (gear) {
                ZombiesGear.WIRE -> {
                    part(Material.STRIPPED_SPRUCE_LOG, -7, 0, -3, -5, 9, 1)
                    part(Material.STRIPPED_SPRUCE_LOG, 5, 0, -3, 7, 9, 1)
                    part(gear.benchMaterial, -5, 1, -3, 5, 8, 0)
                }
                ZombiesGear.WALL -> {
                    part(Material.POLISHED_ANDESITE, -7, 0, -4, 7, 2, 4)
                    part(gear.benchMaterial, -6, 2, -3, 6, 7, 3)
                    part(Material.SMOOTH_STONE, -7, 7, -4, 7, 8, 4)
                }
                ZombiesGear.BENCH -> {
                    part(gear.benchMaterial, -6, 0, -4, 6, 6, 5)
                    part(Material.GOLD_BLOCK, -2, 6, -2, 1, 8, 1)
                    part(Material.GOLD_BLOCK, -4, 8, -3, 3, 9, 2)
                }
                ZombiesGear.TURRET -> {
                    part(Material.POLISHED_BLACKSTONE, -6, 0, -4, 5, 2, 5)
                    part(Material.CUT_COPPER, -4, 2, -2, 1, 4, 4)
                    part(Material.GREEN_CONCRETE, -6, 4, -4, 2, 9, 5)
                    part(Material.IRON_BLOCK, 2, 5, -3, 5, 7, 0)
                    part(Material.POLISHED_BLACKSTONE, 5, 5, -4, 7, 8, 1)
                }
                ZombiesGear.FRAG -> {
                    part(gear.benchMaterial, -4, 0, -5, 4, 7, 3)
                    part(Material.POLISHED_BLACKSTONE, -2, 7, -4, 2, 9, 1)
                    part(Material.IRON_BLOCK, -5, 9, -3, 2, 10, 0)
                    part(Material.IRON_BLOCK, -6, 4, -3, -5, 10, 0)
                }
                ZombiesGear.SMOKE -> {
                    part(Material.LIGHT_GRAY_CONCRETE, -3, 0, -4, 3, 8, 2)
                    part(Material.LIGHT_BLUE_CONCRETE, -4, 2, -5, 4, 6, 3)
                    part(Material.POLISHED_BLACKSTONE, -2, 8, -3, 2, 10, 1)
                    part(Material.IRON_BLOCK, 2, 8, -2, 5, 9, 0)
                }
                ZombiesGear.HE -> {
                    part(Material.CUT_COPPER, -6, 0, -5, 6, 2, 4)
                    part(Material.IRON_BLOCK, -5, 4, -5, 5, 6, -4)
                    for (dx in listOf(-3, 3)) {
                        part(Material.RED_CONCRETE, dx - 2, 2, -4, dx + 2, 8, 2)
                        part(Material.ORANGE_CONCRETE, dx - 1, 8, -3, dx + 1, 9, 1)
                    }
                }
                ZombiesGear.AP -> {
                    part(Material.POLISHED_BLACKSTONE, -5, 0, -5, 5, 1, 4)
                    part(Material.CUT_COPPER, -3, 1, -4, 3, 6, 2)
                    part(Material.IRON_BLOCK, -2, 6, -3, 2, 9, 1)
                    part(Material.POLISHED_DEEPSLATE, -1, 9, -2, 1, 10, 0)
                }
            }
        }
        sample(ZombiesGear.WIRE, 0, 30)
        sample(ZombiesGear.WALL, 1, 30)
        sample(ZombiesGear.TURRET, 2, 30)
        sample(ZombiesGear.BENCH, 3, 30)
        sample(ZombiesGear.HE, 0, 11)
        sample(ZombiesGear.AP, 1, 11)
        sample(ZombiesGear.FRAG, 2, 11)
        sample(ZombiesGear.SMOKE, 3, 11)
    }

    val samples = parts.filter { it.gear != null }.groupBy { requireNotNull(it.gear) }
    val centers = samples.mapValues { (_, parts) ->
        parts.map { it.box }.reduce { a, b -> a.clone().union(b) }.center
    }

    // Shift the recipe towards the aimed sample so its far edge stays visible when looking down the rack.
    fun labelPose(gear: ZombiesGear?, bounds: EventActionHudBounds): Transformation {
        val x = gear?.let { centers.getValue(it).x / 2 } ?: 0.0
        val scale = minOf(.59, (1.80 - abs(x)) / bounds.halfWidth, .24 / bounds.verticalRadius)
        // The text faces north (yaw 180), so local X is reversed and text grows upwards from the origin.
        return Transformation(Vector3f((-x).toFloat(), (-bounds.originUp * scale).toFloat(), 0f),
            Quaternionf(), Vector3f(scale.toFloat()), Quaternionf())
    }

    data class Hit(val gear: ZombiesGear, val point: Vector)

    fun pick(eye: Vector, direction: Vector, reach: Double): Hit? {
        if (eye.z >= -7.0 / 16 || direction.z <= 0 || reach <= 0) return null
        var distance = Double.POSITIVE_INFINITY
        var nearest: Hit? = null
        for (part in parts) {
            val point = part.box.rayTrace(eye, direction, reach)?.hitPosition ?: continue
            val squared = eye.distanceSquared(point)
            if (squared >= distance) continue
            distance = squared
            // The cabinet itself obscures anything behind it, including far samples at oblique angles.
            nearest = part.gear?.let { Hit(it, point) }
        }
        return nearest
    }
}
