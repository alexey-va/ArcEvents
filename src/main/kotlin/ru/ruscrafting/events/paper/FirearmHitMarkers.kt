package ru.ruscrafting.events.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Color
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import java.util.UUID

/** One private, camera-facing mark per shooter. Another hit refreshes the same display. */
internal class FirearmHitMarkers(
    private val displays: PaperPacketDisplays,
    private val scopeZoom: (UUID) -> Float?,
) : AutoCloseable {
    private class Marker(val player: Player, val display: PacketTextDisplay, var until: Long) {
        val worldId = player.world.uid
        val entityId = player.entityId
        fun current() = player.isOnline && !player.isDead && player.world.uid == worldId && player.entityId == entityId
    }

    private val active = mutableMapOf<UUID, Marker>()

    fun show(player: Player, tick: Long, critical: Boolean) {
        val cross = if (critical) CRITICAL_CROSS else CROSS
        val previous = active[player.uniqueId]
        if (previous != null) {
            if (previous.player === player && previous.current()) {
                previous.display.text(cross)
                previous.display.textOpacity = -1
                previous.until = tick + VISIBLE_TICKS
                return
            }
            previous.display.remove()
            active.remove(player.uniqueId)
        }
        val display = displays.spawnText(player.location, cross)
        try {
            display.isVisibleByDefault = false
            display.pauseWhenNotObserved = false
            display.billboard = Display.Billboard.CENTER
            display.brightness = Display.Brightness(15, 15)
            display.isShadowed = true
            display.isSeeThrough = true
            display.isDefaultBackground = false
            display.backgroundColor = Color.fromARGB(0)
            display.transformation = transform(player)
            display.attachTo(player)
            display.showTo(player)
            active[player.uniqueId] = Marker(player, display, tick + VISIBLE_TICKS)
        } catch (failure: Exception) {
            display.remove()
            throw failure
        }
    }

    fun advance(tick: Long): Boolean {
        val iterator = active.values.iterator()
        while (iterator.hasNext()) {
            val marker = iterator.next()
            if (tick >= marker.until || !marker.current()) {
                marker.display.remove()
                iterator.remove()
            } else {
                marker.display.transformation = transform(marker.player)
                marker.display.textOpacity = if (marker.until - tick == 1L) 115 else -1
            }
        }
        return active.isNotEmpty()
    }

    private fun transform(player: Player): Transformation {
        val eye = scopeLaserCameraEyeOffset((player.eyeHeight - player.height).toFloat(), player.eyeLocation.pitch)
        // Preserve the original angular size. At 16 blocks the translation and rotation in vanilla
        // bobView largely cancel, and a delayed eye-height correction moves the mark four times less.
        val scale = .29f * DEPTH / (scopeZoom(player.uniqueId) ?: 1f)
        // At .025 blocks/font pixel the bitmap centre sits (.5, 5.5) px above the display origin.
        val translation = eye.add(-.0125f * scale, -.1375f * scale, -DEPTH)
        return Transformation(translation, Quaternionf(), Vector3f(scale), Quaternionf())
    }

    override fun close() {
        active.values.forEach { it.display.remove() }
        active.clear()
    }

    companion object {
        private const val VISIBLE_TICKS = 4L
        private const val DEPTH = 16f
        // Keep the 5×5 vanilla bitmap even with the client's uniform font option enabled.
        private val CROSS = Component.text("×", TextColor.color(0xFFF3DF)).font(Key.key("minecraft:include/default"))
        private val CRITICAL_CROSS = CROSS.color(TextColor.color(0xFF8950))
    }
}
