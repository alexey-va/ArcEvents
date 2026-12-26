package ru.ruscrafting.events.paper

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.dungeons.api.CompassStrip
import ru.ruscrafting.events.domain.FishingPhase
import ru.ruscrafting.events.domain.FishingProgress
import ru.ruscrafting.events.domain.FishingRules
import kotlin.math.atan2

/** The sidebar and compass must agree when a player changes from carrying a catch to fishing again. */
internal fun FishingProgress.objective(player: Player): String = when {
    phase != FishingPhase.CASTING -> phase.name.lowercase()
    bag.size == FishingRules.MAX_BAG -> "feed"
    bossBait -> "cast-boss"
    catchesNeeded == 0 -> "collect-bait"
    bag.isNotEmpty() && player.inventory.heldItemSlot == 4 -> "feed"
    else -> "casting"
}

/** Updated by the expedition's existing main-thread task. ARC selects its pack or text strip on the client. */
class FishingCompass(private val player: Player) : AutoCloseable {
    private val bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS)
    private var shown = false
    private var lastYaw = Float.NaN
    private var lastBearing: Double? = null
    private var lastGlyph = ""

    fun refresh(progress: FishingProgress, target: Location?) {
        if (progress.phase == FishingPhase.CLOSED || progress.phase == FishingPhase.COMPLETE) return close()
        val at = player.location
        val stage = FishingArenaStage.entries[progress.stage]
        val step = progress.objective(player)
        val current = target?.takeIf { it.world == at.world }
        fun fixed(point: FishingArenaPoint) = Location(at.world, point.x, point.y, point.z)
        val goal = when (step) {
            "casting", "cast-boss" -> fixed(FishingArenaGenerator.fishingZone(stage).center)
            "bite" -> current ?: fixed(FishingArenaGenerator.fishingZone(stage).center)
            "caught" -> fixed(FishingArenaGenerator.release(stage))
            "feed", "collect-bait", "trophy" -> current ?: fixed(FishingArenaGenerator.trader(stage))
            "travel" -> fixed(FishingArenaGenerator.exit(stage))
            else -> current
        }
        val underfoot = goal != null && kotlin.math.abs(goal.x - at.x) < 0.5 && kotlin.math.abs(goal.z - at.z) < 0.5
        val bearing = when {
            goal == null -> null
            underfoot -> at.yaw.toDouble()
            else -> Math.toDegrees(atan2(at.x - goal.x, goal.z - at.z))
        }
        val glyph = when {
            underfoot && (step == "caught" || step == "grounded") -> "↓"
            step == "creature" || step == "boss" -> "⚔"
            step == "travel" -> "⚑"
            else -> "◇"
        }
        if (shown && lastYaw == at.yaw && lastBearing == bearing && lastGlyph == glyph) return
        bar.name(if (bearing == null) CompassStrip.render(at.yaw, emptyList())
            else CompassStrip.render(at.yaw, bearing, glyph, 0xffcf70))
        if (!shown) player.showBossBar(bar)
        shown = true
        lastYaw = at.yaw
        lastBearing = bearing
        lastGlyph = glyph
    }

    override fun close() {
        if (shown) player.hideBossBar(bar)
        shown = false
    }
}
