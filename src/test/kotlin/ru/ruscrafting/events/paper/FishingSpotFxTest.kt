package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.entity.Player
import ru.arc.paper.testing.MockBukkitTestRuntime
import kotlin.math.abs
import kotlin.math.hypot

class FishingSpotFxTest : StringSpec({
    "private ripples cross open fishing water and the release brackets stay on one dry block" {
        MockBukkitTestRuntime.open().use { runtime ->
            val world = runtime.addSimpleWorld("harbour")
            val stage = FishingArenaStage.VOLCANO
            val spawn = FishingArenaGenerator.spawn(stage)
            val zone = FishingArenaGenerator.fishingZone(stage)
            val player = mockk<Player>()
            every { player.world } returns world
            every { player.x } returns spawn.x
            every { player.z } returns spawn.z
            val points = mutableListOf<Location>()
            val trails = mutableListOf<Particle.Trail>()
            var splashes = 0
            every {
                player.spawnParticle(any(), any<Double>(), any<Double>(), any<Double>(), 1, .0, .0, .0, .0, any<Any>())
            } answers {
                points += Location(world, arg(1), arg(2), arg(3))
                (arg<Any>(9) as? Particle.Trail)?.let(trails::add)
                Unit
            }
            every {
                player.spawnParticle(Particle.SPLASH, zone.center.x, zone.waterSurfaceY + 1.0, zone.center.z,
                    any<Int>(), any<Double>(), any<Double>(), any<Double>(), any<Double>())
            } answers { splashes += arg<Int>(4) }

            repeat(48) { FishingSpotFx.tick(player, stage, it) }
            check(splashes > 0 && points.size + splashes <= 216)
            fun radius(p: Location) = hypot(p.x - zone.center.x, p.z - zone.center.z)
            check(points.any { radius(it) > 2.0 } && points.any { radius(it) < .6 })
            check(points.all { it.y == zone.waterSurfaceY + 1.0 && it.blockX in zone.minX..zone.maxX &&
                it.blockZ in zone.minZ..zone.maxZ && radius(it) in .4..2.5 })
            check(trails.isNotEmpty() && trails.all { radius(it.target) in 2.0..2.5 && it.duration in 2..24 })

            points.clear()
            trails.clear()
            FishingSpotFx.release(player, stage, 0)
            val at = FishingArenaGenerator.release(stage)
            check(trails.size in 12..32)
            check((points + trails.map { it.target }).all {
                it.y in at.y..(at.y + .1) && maxOf(abs(it.x - at.x), abs(it.z - at.z)) in 0.4..0.5
            })
            check(trails.all { it.duration == FishingSpotFx.RELEASE_INTERVAL + 1 })

            points.clear()
            splashes = 0
            every { player.x } returns spawn.x + 40
            FishingSpotFx.tick(player, stage, 0)
            FishingSpotFx.release(player, stage, 0)
            points.size + splashes shouldBe 0
        }
    }
})
