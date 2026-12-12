package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.domain.BreachSite
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Match-private markings. The round clock drives the two keyframes of each beacon pulse. */
internal class BreachMarkers(private val displays: PaperPacketDisplays, private val world: World) : AutoCloseable {
    private enum class Light(val material: Material, val ink: Int, panel: Int) {
        GREEN(Material.EMERALD_BLOCK, 0x8EFFB3, 0x103B29),
        VIOLET(Material.PURPLE_CONCRETE, 0xE2BDFF, 0x341854),
        ARMED(Material.WHITE_CONCRETE, 0xFFFFFF, 0xA61332);

        val background = Color.fromRGB(panel).setAlpha(210)
    }

    private val parts = mutableListOf<PacketDisplay>()
    private var audience = emptySet<UUID>()
    private var current: Marker? = null
    private var started = 0L
    private var rising = false
    private val markers = try {
        BreachSite.entries.associateWith(::Marker)
    } catch (failure: Exception) {
        close()
        throw failure
    }

    private fun <T : PacketDisplay> own(part: T): T = part.apply {
        parts += this
        isVisibleByDefault = false
        brightness = Display.Brightness(15, 15)
    }

    fun tick(viewers: List<Player>, active: BreachSite?, now: Long, particles: Boolean, sounds: Boolean) {
        if (parts.isEmpty()) return
        val present = viewers.filter { it.isOnline && it.world === world }
        val ids = present.mapTo(mutableSetOf(), Player::getUniqueId)
        if (ids != audience) {
            val removed = audience - ids
            val added = ids - audience
            for (part in parts) {
                removed.forEach(part::hideFrom)
                added.forEach(part::showTo)
            }
            audience = ids
        }

        val marker = active?.let(markers::getValue)
        val changed = marker !== current
        if (changed) {
            current?.arm(false)
            current = marker
            marker?.arm(true)
            started = now
            rising = false
        }
        if (marker == null) return
        val up = (now - started).coerceAtLeast(0) % BreachDial.PERIOD_MS < BreachDial.RISE_MS
        if (up == rising) return
        rising = up
        marker.pulse(up)
        if (!up || present.isEmpty()) return
        if (changed && particles) marker.flash(present)
        if (sounds) for (player in present) {
            if (changed) player.playSound(player.location, Sound.BLOCK_BEACON_ACTIVATE, .65f, 1.4f)
            else player.playSound(marker.center, Sound.BLOCK_NOTE_BLOCK_PLING, .45f, 1.3f)
        }
    }

    private inner class Marker(val site: BreachSite) {
        val center = BreachArena.center(world, site)
        val idle = if (site == BreachSite.A) Light.GREEN else Light.VIOLET
        val base = idle.material.createBlockData()
        val letter = own(displays.spawnText(center.clone().add(0.0, BreachDial.HEIGHT, 0.0), text(idle))).apply {
            isSeeThrough = true
            isShadowed = true
            billboard = Display.Billboard.CENTER
            viewRange = 1.6f
            backgroundColor = idle.background
            transformation = BreachDial.letter(false)
        }
        val ring = List(BreachDial.COUNT) { i ->
            own(displays.spawnBlock(center, base)).apply {
                viewRange = .5f
                transformation = BreachDial.dash(i, false)
            }
        }

        private fun text(light: Light) = Component.text(site.name, TextColor.color(light.ink))

        fun arm(on: Boolean) {
            val light = if (on) Light.ARMED else idle
            letter.text(text(light))
            letter.backgroundColor = light.background
            val fill = if (on) light.material.createBlockData() else base
            val accent = if (on) Material.RED_CONCRETE.createBlockData() else base
            ring.forEachIndexed { i, part -> part.block = if (BreachDial.cardinal(i)) accent else fill }
            if (!on) pulse(false, 0)
        }

        fun pulse(up: Boolean, duration: Int = BreachDial.ticks(up)) {
            letter.interpolationDuration = duration
            letter.transformation = BreachDial.letter(up)
            for (i in ring.indices) if (BreachDial.cardinal(i)) {
                ring[i].interpolationDuration = duration
                ring[i].transformation = BreachDial.dash(i, up)
            }
        }

        fun flash(players: List<Player>) {
            repeat(BreachDial.COUNT) { i ->
                val a = i * 2 * PI / BreachDial.COUNT
                world.spawnParticle<Any>(Particle.END_ROD, players, null,
                    center.x + BreachArena.RADIUS * cos(a), center.y + .12, center.z + BreachArena.RADIUS * sin(a),
                    0, 0.0, 1.0, 0.0, if (BreachDial.cardinal(i)) .14 else .065, null, false)
            }
        }
    }

    override fun close() {
        parts.forEach(PacketDisplay::remove)
        parts.clear()
        audience = emptySet()
        current = null
    }
}

internal object BreachDial {
    const val COUNT = 16
    const val HEIGHT = 3.8
    const val PERIOD_MS = 1_200
    const val RISE_MS = 300

    fun cardinal(i: Int) = i % (COUNT / 4) == 0
    fun ticks(up: Boolean) = (if (up) RISE_MS else PERIOD_MS - RISE_MS) / 50

    fun letter(up: Boolean): Transformation {
        val scale = if (up) 6.6f else 5f
        // Keep the centre of the ten-pixel text panel fixed as it grows.
        return Transformation(Vector3f(0f, -.125f * scale, 0f), Quaternionf(), Vector3f(scale), Quaternionf())
    }

    fun dash(i: Int, up: Boolean): Transformation {
        // Split the chord error across both sides of the true radius. The bright face straddles the boundary.
        val radius = BreachArena.RADIUS
        val mid = (radius * (1 + cos(PI / COUNT)) / 2).toFloat()
        val length = (2 * radius * sin(PI / COUNT) - .14).toFloat()
        val width = if (cardinal(i)) .25f else .17f
        val turn = Quaternionf().rotationY((i * 2 * PI / COUNT).toFloat())
        val corner = turn.transform(Vector3f(mid - width / 2, .012f, -length / 2))
        val height = if (up && cardinal(i)) .28f else .045f
        return Transformation(corner, turn, Vector3f(width, height, length), Quaternionf())
    }
}
