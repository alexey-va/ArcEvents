package ru.ruscrafting.events.paper

import org.bukkit.Sound
import ru.ruscrafting.events.domain.FirearmId
import kotlin.math.roundToInt

/** Visual sampling only. The reload owner remains authoritative for time, ammunition and cancellation. */
internal object FirearmReloadAnimation {
    const val FRAME_COUNT = 40
    val modelKeys = FirearmId.entries.flatMap { id -> (0 until FRAME_COUNT).map { model(id, it) } }.toSet()

    fun frame(elapsedTicks: Int, durationTicks: Int): Int {
        require(durationTicks > 0)
        if (durationTicks == 1) return FRAME_COUNT - 1
        val last = durationTicks - 1
        val tick = elapsedTicks.coerceIn(0, last)
        // Keep the large hand sweeps on consecutive samples. Retime the quieter middle of the pose.
        val edge = minOf(6, last / 4)
        if (tick <= edge) return tick
        if (tick >= last - edge) return FRAME_COUNT - 1 - (last - tick)
        return edge + ((tick - edge).toDouble() * (FRAME_COUNT - 1 - 2 * edge) / (last - 2 * edge)).roundToInt()
    }

    fun model(id: FirearmId, frame: Int): String =
        "arc:event_sights/${id.name.lowercase()}_reload_${frame.toString().padStart(2, '0')}"

    class Cue(progress: Double, val sound: Sound, val pitch: Float) {
        val frame = (progress * (FRAME_COUNT - 1)).roundToInt()
    }

    private fun mechanical(at: Double, pitch: Float = 1f) = Cue(at, Sound.ITEM_CROSSBOW_LOADING_MIDDLE, pitch)
    private fun close(at: Double, pitch: Float = 1f) = Cue(at, Sound.BLOCK_IRON_TRAPDOOR_CLOSE, pitch)
    private fun slide(at: Double, pitch: Float = 1f) = Cue(at, Sound.ITEM_CROSSBOW_LOADING_END, pitch)

    fun cues(id: FirearmId): List<Cue> = when (id) {
        FirearmId.FLINTLOCK -> listOf(mechanical(.24, .75f), mechanical(.51, .65f), mechanical(.65, .8f), close(.86, 1.5f))
        FirearmId.REVOLVER -> listOf(close(.20, 1.4f), mechanical(.32, 1.5f), mechanical(.63, 1.2f), close(.82, 1.6f))
        FirearmId.HAND_CANNON -> listOf(mechanical(.30, .6f), mechanical(.52, .5f), mechanical(.69, .65f), close(.88, .8f))
        FirearmId.DOUBLE_BARREL -> listOf(close(.22, .9f), mechanical(.54, 1.1f), mechanical(.63, 1.2f), close(.83, .95f))
        FirearmId.FIVE_SEVEN -> listOf(mechanical(.20, 1.6f), close(.63, 1.8f), slide(.83, 1.5f))
        FirearmId.G36 -> listOf(mechanical(.26, 1.2f), close(.65, 1.3f), slide(.86, 1.25f))
        FirearmId.AEK_971 -> listOf(mechanical(.24, .95f), close(.65, 1.05f), slide(.85, 1.1f))
        FirearmId.RPL_20 -> listOf(close(.21, .7f), mechanical(.33, .6f), close(.58, .75f), mechanical(.64, .9f), close(.77, .65f), slide(.90, .8f))
        FirearmId.VEPR_12 -> listOf(mechanical(.25, .8f), close(.68, .85f), slide(.88, .9f))
        FirearmId.M1_GARAND -> listOf(slide(.23, 1.35f), mechanical(.59, 1.5f), close(.77, 1.4f))
        FirearmId.VSS_VINTOREZ -> listOf(mechanical(.25, .85f), close(.65, .95f), slide(.84, .95f))
        FirearmId.MCMILLAN -> listOf(close(.18, .8f), slide(.28, .8f), mechanical(.39, .7f), close(.61, .85f), slide(.76, .8f), close(.87, .9f))
    }
}
