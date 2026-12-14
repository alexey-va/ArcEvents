package ru.ruscrafting.events.paper.apocalypse

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.events.domain.apocalypse.ApocalypsePoint
import kotlin.math.atan2

/** One main-thread compass per expedition participant, using the same strip as the dungeon HUD. */
internal class ApocalypseCompass(private val player: Player) : AutoCloseable {
    private val bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS)
    private var previousLocation: Location? = null
    private var previousTarget: ApocalypsePoint? = null
    private var previousGuide: ApocalypseGuideSnapshot? = null
    private var shown = false
    private var heading = 0f
    private var marker: String? = null
    private var markerCell = -1
    private var markerBearing = 0.0

    fun refresh(guide: ApocalypseGuideSnapshot?) {
        if (guide?.tracked == null) {
            previousGuide = null
            previousTarget = null
            previousLocation = null
            return show(player.yaw)
        }
        val location = player.location
        val last = previousLocation
        if (last != null && previousGuide === guide && last.yaw == location.yaw &&
            last.x == location.x && last.z == location.z && last.blockY == location.blockY) return
        val sameBlock = last != null && last.blockX == location.blockX && last.blockZ == location.blockZ &&
            last.blockY == location.blockY
        val target = if (sameBlock && guide === previousGuide) previousTarget else
            guide.route(guide.tracked, ApocalypsePoint(location.blockX, location.blockY, location.blockZ))?.point
        previousLocation = location
        previousTarget = target
        previousGuide = guide
        val yaw = location.yaw
        if (target == null) return show(yaw)
        val dx = target.x + 0.5 - location.x
        val dz = target.z + 0.5 - location.z
        val nearby = dx * dx + dz * dz <= 4.0
        val glyph = when {
            nearby && target.y > location.blockY + 1 -> "↑"
            nearby && target.y < location.blockY - 1 -> "↓"
            else -> "◇"
        }
        val bearing = if (nearby) yaw.toDouble() else Math.toDegrees(atan2(-dx, dz))
        show(yaw, bearing, glyph)
    }

    private fun show(yaw: Float, bearing: Double = 0.0, glyph: String? = null) {
        val cell = if (glyph == null) -1 else CompassStrip.cellIndex(yaw, bearing)
        // Off-screen markers share -1, but may point in opposite directions. Re-render if their inputs change.
        val sameMarker = glyph == marker && (glyph == null || (cell >= 0 && cell == markerCell) ||
            (heading == yaw && markerBearing == bearing))
        if (shown && sameMarker && sameScale(yaw)) return
        bar.name(if (glyph == null) CompassStrip.render(yaw, emptyList())
            else CompassStrip.render(yaw, bearing, glyph, if (glyph == "◇") 0x9bd48d else 0xffcf70))
        if (!shown) player.showBossBar(bar)
        shown = true
        heading = yaw
        marker = glyph
        markerCell = cell
        markerBearing = bearing
    }

    // The dungeon strip's scale consists of the four cardinal cells. Keep the API's exact rounding at the edges.
    private fun sameScale(yaw: Float): Boolean {
        if (heading == yaw) return true
        for (degrees in 0 until 360 step 90) {
            val bearing = degrees.toDouble()
            if (CompassStrip.cellIndex(heading, bearing) != CompassStrip.cellIndex(yaw, bearing)) return false
        }
        return true
    }

    override fun close() = player.hideBossBar(bar)
}
