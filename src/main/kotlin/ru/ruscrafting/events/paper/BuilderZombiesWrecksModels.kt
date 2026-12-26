package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import ru.arc.paper.display.DisplayOrientedVolume

/** Coordinates use the signed entrance survey. The intact road and both kerbs stay outside the hulls. */
internal val wreckModels = listOf(
    WreckModel(10, -44, -38.0).apply { tank(-22.0) },
    WreckModel(6, -23, 145.0).apply { car(Material.RED_TERRACOTTA) },
    WreckModel(21, -20, 91.0).apply { tank(65.0, hatchFire = true) },
    WreckModel(23, -46, 31.0).apply { car(Material.WEATHERED_COPPER) },
)

/** Local +X is the nose. Rotate around the hull centre, then offset the block's corner from its centre. */
internal class WreckModel(val x: Int, val z: Int, heading: Double) {
    class Part(val material: Material, val pose: Transformation, val center: Vector3f, val light: Int) {
        val volume = DisplayOrientedVolume(Vector3d(center), Vector3d(pose.leftRotation.transformPositiveX(Vector3f())),
            Vector3d(pose.leftRotation.transformPositiveY(Vector3f())), Vector3d(pose.leftRotation.transformPositiveZ(Vector3f())),
            Vector3d(pose.scale).mul(.5))
    }

    private val bearing = Math.toRadians(heading).toFloat()
    val parts = mutableListOf<Part>()

    private fun plate(
        material: Material, x: Double, y: Double, z: Double, length: Double, height: Double, width: Double,
        slope: Double = 0.0, turn: Double = 0.0, light: Int = 8,
    ) {
        val rotation = Quaternionf().rotationY(bearing + Math.toRadians(turn).toFloat())
        val center = rotation.transform(Vector3f(x.toFloat(), y.toFloat(), z.toFloat()))
        rotation.rotateZ(Math.toRadians(slope).toFloat())
        val size = Vector3f(length.toFloat(), height.toFloat(), width.toFloat())
        val corner = rotation.transform(Vector3f(size).mul(-.5f)).add(center)
        parts += Part(material, Transformation(corner, rotation, size, Quaternionf()), center, light)
    }

    private fun fire(x: Double, y: Double, z: Double, size: Double) {
        plate(Material.MAGMA_BLOCK, x, y, z, size * .93, .11, size * .82, light = 13)
        plate(Material.FIRE, x, y + size * .55, z, size, size * 1.1, size * .86, light = 15)
    }

    fun tank(turret: Double, hatchFire: Boolean = false) {
        val armor = Material.GREEN_TERRACOTTA
        val tread = Material.POLISHED_BLACKSTONE
        plate(Material.GRAY_CONCRETE, 0.0, .69, 0.0, 5.26, .68, 2.21)
        for (side in listOf(-1, 1)) {
            val track = side * 1.24
            plate(tread, 0.0, .43, track, 4.93, .86, .57)
            for (end in listOf(-1, 1)) {
                plate(tread, end * 2.47, .54, track, .65, .71, .55, slope = end * 32.0)
            }
            for (wheel in -2..2) {
                plate(Material.POLISHED_TUFF, wheel * .96, .44, side * 1.53, .68, .68, .10)
                plate(Material.GRAY_CONCRETE, wheel * .96, .44, side * 1.59, .36, .36, .07)
            }
            plate(armor, -.12, .98, track, 5.39, .29, .73)
            plate(Material.YELLOW_TERRACOTTA, 1.70, .98, side * 1.61, .22, .27, .04)
            plate(Material.GRAY_TERRACOTTA, -2.04, 1.27, side * 1.29, 1.29, .36, .12)
        }
        plate(armor, -.37, 1.22, 0.0, 4.83, .48, 2.56)
        plate(armor, 2.31, 1.16, 0.0, 1.05, .34, 2.49, slope = -28.0)
        plate(Material.BLACKSTONE, -2.04, 1.47, 0.0, 1.27, .15, 2.12)
        plate(Material.GRAY_CONCRETE, 0.0, 1.51, 0.0, 1.79, .19, 1.70)
        plate(armor, -.15, 1.89, 0.0, 2.53, .63, 1.75, turn = turret)
        plate(armor, 1.11, 1.88, 0.0, .54, .58, 1.64, slope = -31.0, turn = turret)
        plate(Material.BLACK_CONCRETE, 1.00, 2.14, -.47, .31, .12, .41, turn = turret)
        plate(Material.GRAY_TERRACOTTA, -.31, 2.23, .18, .80, .16, .79, turn = turret)
        plate(Material.POLISHED_TUFF, -.68, 2.54, .18, .70, .10, .72, slope = -63.0, turn = turret)
        plate(Material.GRAY_CONCRETE, 1.48, 1.90, 0.0, .61, .43, .52, turn = turret)
        plate(Material.POLISHED_TUFF, 3.09, 1.90, 0.0, 2.77, .22, .22, turn = turret)
        plate(tread, 4.48, 1.90, 0.0, .43, .33, .33, turn = turret)
        plate(Material.BLACK_CONCRETE, 4.70, 1.90, 0.0, .02, .21, .21, turn = turret)
        fire(-2.01, 1.56, .34, 1.13)
        if (hatchFire) fire(.16, 2.26, -.21, .71) else fire(-2.27, 1.55, -.56, .68)
    }

    fun car(paint: Material) {
        val rubber = Material.BLACK_CONCRETE
        val steel = Material.POLISHED_TUFF
        val char = Material.GRAY_TERRACOTTA
        plate(Material.GRAY_CONCRETE, -.03, .39, 0.0, 4.12, .29, 1.60)
        plate(paint, -.50, .72, 0.0, 3.19, .45, 1.77)
        plate(char, 1.58, .69, 0.0, 1.05, .40, 1.73)
        for (side in listOf(-1, 1)) {
            for (end in listOf(-1, 1)) {
                val axle = end * 1.37
                plate(rubber, axle, .35, side * .84, .70, .70, .29)
                plate(steel, axle, .35, side * .98, .36, .36, .06)
            }
            // Hollow windows leave sight lines between the bent pillars.
            plate(paint, -1.17, 1.19, side * .78, .16, .69, .13, slope = -28.0)
            plate(char, .68, 1.18, side * .78, .12, .76, .13, slope = 39.0)
            plate(char, -.38, 1.19, side * .78, .10, .57, .12)
            plate(Material.REDSTONE_BLOCK, -2.10, .77, side * .66, .05, .16, .32)
        }
        plate(paint, -.27, 1.48, 0.0, 1.58, .13, 1.71, slope = -2.0)
        plate(rubber, -.32, 1.03, 0.0, .23, .36, 1.29, slope = 8.0)
        plate(steel, -2.12, .44, 0.0, .19, .17, 1.84)
        plate(steel, 2.11, .38, 0.0, .17, .18, 1.84, slope = -9.0)
        plate(rubber, 2.10, .67, 0.0, .09, .28, .81)
        plate(Material.END_STONE, 2.12, .75, .65, .07, .19, .33, light = 10)
        plate(Material.COAL_BLOCK, 2.12, .75, -.65, .08, .20, .33)
        plate(char, 1.35, 1.14, 0.0, 1.09, .10, 1.60, slope = 27.0)
        fire(1.71, .91, -.12, .87)
        fire(1.91, .90, .53, .45)
    }
}
