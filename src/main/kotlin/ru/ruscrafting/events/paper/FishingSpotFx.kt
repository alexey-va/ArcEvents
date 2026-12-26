package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Private guidance on the adventure's existing tick. Native particles finish their own short paths. */
internal object FishingSpotFx {
    const val RELEASE_INTERVAL = 12

    private val current = Particle.DustTransition(Color.fromRGB(0x54FFE2), Color.fromRGB(0x08A9C6), 1.35f)
    private val foam = Particle.DustTransition(Color.fromRGB(0xF5FFFF), Color.fromRGB(0x72FFE8), 1.45f)
    private val glint = Particle.DustTransition(Color.fromRGB(0xFFF0A3), Color.fromRGB(0xFFAC40), 1.2f)
    private val pearl = Color.fromRGB(0xD5FFF9)
    private val gold = Color.fromRGB(0xFFB32E)
    private val highlight = Color.fromRGB(0xFFF3AC)

    fun tick(player: Player, stage: FishingArenaStage, tick: Int) {
        if (tick % 4 != 0) return
        val zone = FishingArenaGenerator.fishingZone(stage)
        val center = zone.center
        if (!near(player, center)) return
        val y = zone.waterSurfaceY + 1.0
        // Three foam crests leave short turquoise wakes. After 96 ticks the next crest takes over.
        val turn = tick.mod(96) * PI / 144
        repeat(3) { crest ->
            repeat(5) { tail ->
                val angle = turn + crest * 2 * PI / 3 - tail * PI / 9
                val radius = 2.45 - tail * .045
                val dust = when {
                    tail != 0 -> current
                    tick % 32 == 0 -> glint
                    else -> foam
                }
                player.spawnParticle(Particle.DUST_COLOR_TRANSITION,
                    center.x + cos(angle) * radius, y, center.z + sin(angle) * radius, 1, .0, .0, .0, .0, dust)
            }
        }
        if (tick % 48 != 0) return
        player.spawnParticle(Particle.SPLASH, center.x, y, center.z, 4, .12, .02, .12, .025)
        // The client carries this ripple out to the rim in one second, without a server-side redraw.
        repeat(24) { i ->
            val angle = i * PI / 12
            val dx = cos(angle)
            val dz = sin(angle)
            player.trail(center.x + dx * .45, y, center.z + dz * .45, center.x + dx * 2.3, center.z + dz * 2.3, pearl, 21)
        }
    }

    fun release(player: Player, stage: FishingArenaStage, tick: Int) {
        val at = FishingArenaGenerator.release(stage)
        if (!near(player, at)) return
        val y = at.y + .055
        // Fixed corners, with just the short arms opening and closing inside the indicated block.
        val opening = tick % (2 * RELEASE_INTERVAL) == 0
        for (sx in -1..1 step 2) for (sz in -1..1 step 2) {
            val x = at.x + sx * .44
            val z = at.z + sz * .44
            player.trail(x, y, z, x, z, highlight, RELEASE_INTERVAL + 1)
            for (step in 1..3) {
                val from = step * if (opening) .07 else .10
                val to = step * if (opening) .10 else .07
                player.trail(x - sx * from, y, z, x - sx * to, z, gold, RELEASE_INTERVAL + 1)
                player.trail(x, y, z - sz * from, x, z - sz * to, gold, RELEASE_INTERVAL + 1)
            }
        }
    }

    private fun near(player: Player, at: FishingArenaPoint): Boolean {
        val dx = player.x - at.x
        val dz = player.z - at.z
        return dx * dx + dz * dz <= 28.0 * 28.0
    }

    private fun Player.trail(x: Double, y: Double, z: Double, endX: Double, endZ: Double, color: Color, ticks: Int) {
        spawnParticle(Particle.TRAIL, x, y, z, 1, .0, .0, .0, .0, Particle.Trail(Location(world, endX, y, endZ), color, ticks))
    }
}
