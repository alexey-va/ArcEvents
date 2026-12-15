package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketItemDisplay
import ru.ruscrafting.events.config.UiSettings
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private enum class GadgetLight(from: Int, to: Int, size: Float) {
    COMET(0xFFF2AC, 0xF28A2A, .72f),
    MINE(0x91EAE5, 0x24969D, .68f),
    FRAG(0xFFC276, 0xD9612D, .66f),
    ALERT(0xFF744B, 0xC83225, .85f);

    val dust = Particle.DustTransition(Color.fromRGB(from), Color.fromRGB(to), size)
}

internal enum class GadgetCue(val key: String, val fallback: Sound, val volume: Float) {
    THROW("arc:gadget_throw", Sound.ENTITY_SNOWBALL_THROW, .9f),
    COMET_THROW("arc:gadget_comet_throw", Sound.ENTITY_ALLAY_ITEM_THROWN, .9f),
    DEPLOY("arc:gadget_deploy", Sound.BLOCK_IRON_TRAPDOOR_CLOSE, .9f),
    LAND("arc:gadget_land", Sound.BLOCK_CHAIN_HIT, .78f),
    SMOKE("arc:gadget_smoke", Sound.BLOCK_FIRE_EXTINGUISH, 1.15f),
    BURST("arc:gadget_burst", Sound.ENTITY_GENERIC_EXPLODE, 2f),
    COMET_BURST("arc:gadget_comet_burst", Sound.ENTITY_FIREWORK_ROCKET_BLAST, 2f);

    fun play(at: Location, viewers: List<Player>) {
        for (viewer in viewers) {
            if (viewer.acceptsGadgetPack()) viewer.playSound(at, key, SoundCategory.PLAYERS, volume, 1f)
            else viewer.playSound(at, fallback, SoundCategory.PLAYERS, volume, 1f)
        }
    }
}

internal const val GADGET_CONTACT_OFFSET = .2
private const val GADGET_FLIGHT_SCALE = .4f
private const val GADGET_BASE_Y = .875f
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
    private val bearing = velocity?.let { atan2(it.x, it.z).toFloat() } ?: 0f
    var onFloor = false
    var age = 0
    var pulse = -1
    lateinit var display: PacketItemDisplay

    fun discard() {
        if (::display.isInitialized) display.remove()
    }

    /** Two ticks of client interpolation between keys, then no transform traffic until the warning. */
    fun deploy() {
        when (age) {
            // A cold display can need several ticks to reach the viewer. Open on the second sound cue.
            0 -> minePose(.54f, .23f)
            4 -> minePose(.62f, .67f)
            6 -> minePose(.60f, .60f)
        }
    }

    private fun minePose(width: Float, height: Float) {
        // NONE centres the model at y=8. Matching linear translation to scale pins the base even between keys.
        val lift = height / 2 - GADGET_CONTACT_OFFSET.toFloat()
        display.transformation = Transformation(Vector3f(0f, lift, 0f), Quaternionf(), Vector3f(width, height, width), Quaternionf())
    }

    private fun pose() {
        when {
            mine && age == 0 -> deploy()
            mine && pulse in 0 until kind.delay -> minePose(.60f, if (pulse == 4) .57f else .65f)
            mine -> return
            pulse < 0 -> {
                val turn = Quaternionf().rotationY(bearing).rotateX(.26f + age * .53f).rotateZ(.16f * sin(age * .57f + .4f))
                display.transformation = Transformation(Vector3f(), turn, Vector3f(GADGET_FLIGHT_SCALE), Quaternionf())
            }
            pulse == 0 && kind == GadgetKind.SMOKE -> display.itemStack = ItemStack.empty()
            pulse == 0 -> {
                val lift = if (onFloor) GADGET_FLIGHT_SCALE * (8 - GADGET_BASE_Y) / 16 - GADGET_CONTACT_OFFSET.toFloat() else 0f
                display.transformation = Transformation(Vector3f(0f, lift, 0f), Quaternionf().rotationY(bearing),
                    Vector3f(GADGET_FLIGHT_SCALE), Quaternionf())
            }
        }
    }

    fun draw(viewers: List<Player>, ui: UiSettings) {
        if (kind == GadgetKind.DYNAMITE) return drawDynamite(viewers, ui)
        pose()
        if (viewers.isEmpty()) return
        if (ui.sounds) sounds(viewers)
        if (ui.particles) particles(viewers)
    }

    private fun sounds(viewers: List<Player>) {
        // Release and first contact can occur in the same tick.
        if (age == 0) {
            val cue = when (kind) {
                GadgetKind.CRYSTAL -> GadgetCue.DEPLOY
                GadgetKind.COMET -> GadgetCue.COMET_THROW
                else -> GadgetCue.THROW
            }
            cue.play(at, viewers)
        }
        when {
            pulse == kind.delay -> when (kind) {
                GadgetKind.SMOKE -> GadgetCue.SMOKE
                GadgetKind.COMET -> GadgetCue.COMET_BURST
                else -> GadgetCue.BURST
            }.play(at, viewers)
            pulse == 0 && !mine -> GadgetCue.LAND.play(at, viewers)
            pulse in 0 until kind.delay -> for (viewer in viewers) {
                viewer.playSound(at, Sound.BLOCK_NOTE_BLOCK_HAT, SoundCategory.PLAYERS, .35f, 1.05f + .09f * pulse)
            }
        }
    }

    private fun particles(viewers: List<Player>) {
        fun light(x: Double, y: Double, z: Double, color: GadgetLight) {
            at.world.spawnParticle(Particle.DUST_COLOR_TRANSITION, viewers, null, at.x + x, at.y + y, at.z + z,
                1, 0.0, 0.0, 0.0, 0.0, color.dust, false)
        }
        when {
            kind == GadgetKind.SMOKE && pulse >= 0 -> {
                val plume = at.clone().add(0.0, 1.0, 0.0)
                for (viewer in viewers) {
                    viewer.spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, at, 14, 1.25, .26, 1.25, .015)
                    viewer.spawnParticle(Particle.LARGE_SMOKE, plume, 30, 1.3, .65, 1.3, .018)
                }
            }
            pulse == kind.delay -> for (viewer in viewers) {
                if (kind == GadgetKind.COMET) {
                    viewer.spawnParticle(Particle.FIREWORK, at, 14, .16, .15, .16, .13)
                    viewer.spawnParticle(Particle.SMALL_FLAME, at, 8, .26, .12, .26, .055)
                } else {
                    viewer.spawnParticle(Particle.EXPLOSION, at, 1, .12, .09, .12, 0.0)
                    viewer.spawnParticle(if (mine) Particle.ELECTRIC_SPARK else Particle.CRIT, at, 12, .2, .14, .2, .17)
                    viewer.spawnParticle(Particle.LARGE_SMOKE, at, if (mine) 4 else 9, .42, .22, .42, .05)
                }
            }
            pulse >= 0 -> {
                val accent = when (kind) {
                    GadgetKind.CRYSTAL -> GadgetLight.MINE
                    GadgetKind.COMET -> GadgetLight.COMET
                    else -> GadgetLight.FRAG
                }
                // Four pairs converge towards red tips at the actual warning boundary.
                val gap = .11 - .009 * pulse
                repeat(4) { i ->
                    val a = i * PI / 2 + if (mine) PI / 4 else 0.0
                    light(cos(a - gap) * kind.radius, -.14, sin(a - gap) * kind.radius, accent)
                    light(cos(a + gap) * kind.radius, -.14, sin(a + gap) * kind.radius, accent)
                    light(cos(a) * (kind.radius - .16), -.12, sin(a) * (kind.radius - .16), GadgetLight.ALERT)
                }
                light(0.0, if (mine) .25 else .22, 0.0, GadgetLight.ALERT)
            }
            mine -> if (age > 0) light(0.0, .22, 0.0, GadgetLight.MINE)
            age > 0 && velocity != null -> {
                // The client is still interpolating towards this tick. Place the wake at the previous position.
                if (kind == GadgetKind.COMET) light(-velocity.x, -velocity.y, -velocity.z, GadgetLight.COMET)
                else if (age % 2 == 0) {
                    val tail = at.clone().subtract(velocity)
                    for (viewer in viewers) viewer.spawnParticle(Particle.SMOKE, tail, 1, .02, .02, .02, .01)
                }
            }
        }
    }

    private fun drawDynamite(viewers: List<Player>, ui: UiSettings) {
        val burst = pulse == kind.delay
        for (viewer in viewers) {
            if (ui.sounds && (burst || age == 0)) {
                val sound = if (burst) Sound.ENTITY_GENERIC_EXPLODE else Sound.ENTITY_SNOWBALL_THROW
                viewer.playSound(at, sound, SoundCategory.PLAYERS, if (burst) 1.6f else .65f, .9f)
            }
            if (!ui.particles) continue
            if (burst) {
                viewer.spawnParticle(Particle.EXPLOSION, at, 3, .45, .32, .45, 0.0)
                viewer.spawnParticle(Particle.LARGE_SMOKE, at, 16, .6, .3, .6, .06)
            } else viewer.spawnParticle(Particle.FLAME, at, 1, .02, .08, .02, .01)
        }
    }
}
