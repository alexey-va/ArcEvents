package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketItemDisplay
import ru.ruscrafting.events.config.UiSettings
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class CrownSpark(from: Int, to: Int, size: Float) {
    SUN(0xFFF9BD, 0xFFA421, 1.45f),
    FLARE(0xFF9841, 0xF62578, 1.12f),
    ROSE(0xFF437D, 0x9322D0, .8f),
    ICE(0x65FFF1, 0x13BDEE, 1.3f),
    IRIS(0xC47AFF, 0x692CE4, 1.12f);

    val dust = Particle.DustTransition(Color.fromRGB(from), Color.fromRGB(to), size)
}

internal const val CROWN_PULSE_TICKS = 10
internal const val CROWN_RUNE_RADIUS = 2.6
internal const val CROWN_COMET_RADIUS = 3.5

internal enum class GadgetKind(val itemId: String, val radius: Double, val power: Double, val delay: Int = CROWN_PULSE_TICKS) {
    COMET("arc:crown_grenade", CROWN_COMET_RADIUS, 8.0),
    CRYSTAL("arc:crown_mine", CROWN_RUNE_RADIUS, 6.0),
    FRAG("arc:frag_grenade", 3.0, 8.0),
    SMOKE("arc:smoke_grenade", 0.0, 0.0, 0),
    DYNAMITE("arc:fishing_dynamite", 4.0, 8.0, 20),
}

internal class CrownGadget(val owner: Player, val kind: GadgetKind, var at: Location, val velocity: Vector?) {
    val mine = velocity == null
    var age = 0
    var pulse = -1
    lateinit var display: PacketItemDisplay

    fun discard() {
        if (::display.isInitialized) display.remove()
    }

    fun draw(viewers: List<Player>, ui: UiSettings) {
        if (kind != GadgetKind.COMET && kind != GadgetKind.CRYSTAL) {
            drawSupply(viewers, ui)
            return
        }
        val burst = pulse == CROWN_PULSE_TICKS
        if (!burst && (age == 0 || pulse >= 0)) {
            val size = when {
                pulse >= 0 -> if (pulse == 4) .39f else .72f
                mine -> .6f
                else -> .34f
            }
            val lift = if (mine || pulse >= 0) size / 2 - .16f else 0f
            display.transformation = Transformation(Vector3f(0f, lift, 0f), Quaternionf(), Vector3f(size), Quaternionf())
        }
        if (viewers.isEmpty()) return
        if (ui.sounds && (pulse >= 0 || age == 0)) {
            val sound = when {
                burst -> if (mine) Sound.BLOCK_AMETHYST_CLUSTER_BREAK else Sound.ENTITY_FIREWORK_ROCKET_BLAST
                pulse >= 0 -> Sound.BLOCK_NOTE_BLOCK_BELL
                mine -> Sound.BLOCK_AMETHYST_BLOCK_CHIME
                else -> Sound.ENTITY_ALLAY_ITEM_THROWN
            }
            val pitch = if (burst) .94f else 1.15f + .08f * pulse
            viewers.forEach { it.playSound(at, sound, SoundCategory.PLAYERS, if (burst) .95f else .55f, pitch) }
        }
        if (!ui.particles) return
        fun spark(x: Double, y: Double, z: Double, light: CrownSpark) {
            at.world.spawnParticle(Particle.DUST_COLOR_TRANSITION, viewers, null, at.x + x, at.y + y, at.z + z,
                1, 0.0, 0.0, 0.0, 0.0, light.dust, false)
        }
        if (velocity != null && pulse < 0) {
            if (age == 0) return
            spark(0.0, 0.0, 0.0, CrownSpark.SUN)
            spark(-velocity.x * .35, -velocity.y * .35, -velocity.z * .35, CrownSpark.FLARE)
            spark(-velocity.x * .7, -velocity.y * .7, -velocity.z * .7, CrownSpark.ROSE)
        } else crownGroundSparks(mine, pulse, ::spark)
    }

    private fun drawSupply(viewers: List<Player>, ui: UiSettings) {
        val smoke = kind == GadgetKind.SMOKE
        val burst = pulse == kind.delay
        if (smoke && burst) display.itemStack = org.bukkit.inventory.ItemStack.empty()
        for (viewer in viewers) {
            if (ui.sounds && (burst || age == 0)) {
                val sound = when {
                    !burst -> Sound.ENTITY_SNOWBALL_THROW
                    smoke -> Sound.BLOCK_FIRE_EXTINGUISH
                    else -> Sound.ENTITY_GENERIC_EXPLODE
                }
                viewer.playSound(at, sound, SoundCategory.PLAYERS, if (burst) 1.6f else .65f, .9f)
            }
            if (!ui.particles) continue
            when {
                smoke && pulse >= 0 -> {
                    viewer.spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, at, 14, 1.25, .26, 1.25, .015)
                    viewer.spawnParticle(Particle.LARGE_SMOKE, at.clone().add(0.0, 1.0, 0.0), 30, 1.3, .65, 1.3, .018)
                }
                burst -> {
                    viewer.spawnParticle(Particle.EXPLOSION, at, 3, .45, .32, .45, 0.0)
                    viewer.spawnParticle(Particle.LARGE_SMOKE, at, 16, .6, .3, .6, .06)
                }
                kind == GadgetKind.DYNAMITE -> viewer.spawnParticle(Particle.FLAME, at, 1, .02, .08, .02, .01)
                else -> viewer.spawnParticle(Particle.SMOKE, at, 1, .02, .02, .02, .01)
            }
        }
    }
}

/** Offsets relative to the same contact point used for gameplay. The native dust owns the fade. */
internal fun crownGroundSparks(mine: Boolean, pulse: Int, emit: (Double, Double, Double, CrownSpark) -> Unit) {
    val bright = if (mine) CrownSpark.ICE else CrownSpark.SUN
    val edge = if (mine) CrownSpark.IRIS else CrownSpark.FLARE
    fun point(angle: Double, radius: Double, y: Double, color: CrownSpark) =
        emit(cos(angle) * radius, y, sin(angle) * radius, color)

    when {
        pulse < 0 -> { // A four-pointed seal tucked under the crystal.
            repeat(4) { i ->
                val a = i * PI / 2
                point(a, .74, -.14, bright)
                point(a + PI / 4, .34, -.14, edge)
            }
        }
        pulse < CROWN_PULSE_TICKS -> {
            val radius = if (mine) CROWN_RUNE_RADIUS else CROWN_COMET_RADIUS
            // Stagger the outer dashes while the inner tips pull into the star.
            repeat(12) { i -> point((i + pulse / 12.0) * PI / 6, radius, -.13, edge) }
            repeat(4) { i -> point(i * PI / 2, 1.1 - .1 * pulse, .02 * pulse, bright) }
        }
        mine -> { // Alternating tall and short facets open upwards.
            repeat(6) { i ->
                val a = i * PI / 3
                val height = if (i % 2 == 0) 1.48 else .85
                repeat(4) { j -> point(a, .38 + j * .23, height * j / 3, if (j == 3) bright else edge) }
            }
        }
        else -> { // Gold ribbons curl outwards and shed rose-coloured tips.
            repeat(7) { i ->
                val a = i * PI * 2 / 7
                point(a, .42, .38, bright)
                point(a + .12, .9, .8, bright)
                point(a + .24, 1.46, 1.0, edge)
                point(a + .36, 2.1, .68, CrownSpark.ROSE)
            }
        }
    }
}
