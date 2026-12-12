package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.entity.Player
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.domain.BreachSite
import java.util.UUID
import kotlin.math.hypot

class BreachMarkersTest : StringSpec({
    "the real boundary runs through every floor dash including its ends and raised pose" {
        for (i in 0 until BreachDial.COUNT) for (up in listOf(false, true)) {
            val pose = BreachDial.dash(i, up)
            for (along in listOf(0f, .5f, 1f)) {
                fun radius(across: Float): Double {
                    val v = Vector3f(across, 0f, along).mul(pose.scale)
                    pose.leftRotation.transform(v).add(pose.translation)
                    (v.y > 0f && v.y + pose.scale.y < .3f) shouldBe true
                    return hypot(v.x.toDouble(), v.z.toDouble())
                }
                (BreachArena.RADIUS in radius(0f)..radius(1f)) shouldBe true
            }
        }
    }

    "only participants see the dials and each launch flashes once without recreating the scene" {
        MockBukkitTestRuntime.open().use {
            val world = mockk<World>(relaxed = true)
            val player = mockk<Player>(relaxed = true)
            val other = mockk<Player>(relaxed = true)
            val playerId = UUID.randomUUID()
            every { player.uniqueId } returns playerId
            every { player.isOnline } returns true
            every { player.world } returns world
            every { player.location } returns BreachArena.center(world, BreachSite.A)
            every { other.isOnline } returns true
            every { other.world } returns mockk<World>()
            val blocks = mockk<PacketBlockDisplay>(relaxed = true)
            val letters = mutableListOf<PacketTextDisplay>()
            val displays = mockk<PaperPacketDisplays> {
                every { spawnBlock(any(), any()) } returns blocks
                every { spawnText(any(), any()) } answers { mockk<PacketTextDisplay>(relaxed = true).also { letters += it } }
            }
            val viewers = listOf(player, other)
            val scene = BreachMarkers(displays, world)
            scene.use {
                scene.tick(viewers, null, 0, true, true)
                scene.tick(viewers, BreachSite.A, 100, true, true)
                scene.tick(viewers, BreachSite.A, 200, true, true)
                scene.tick(viewers, BreachSite.A, 400, true, true)
                scene.tick(viewers, BreachSite.A, 1300, true, true)
                scene.tick(viewers, BreachSite.B, 1400, false, false)
                scene.tick(emptyList(), null, 1500, true, true)
            }
            scene.close()
            scene.tick(viewers, BreachSite.A, 1600, true, true)
            letters.size shouldBe 2
            for (letter in letters) {
                verify(exactly = 1) { letter.isVisibleByDefault = false }
                verify(exactly = 1) { letter.isSeeThrough = true }
                verify(exactly = 1) { letter.showTo(any<UUID>()) }
                verify(exactly = 1) { letter.hideFrom(playerId) }
                verify(exactly = 1) { letter.remove() }
            }
            verify(exactly = 2 * BreachDial.COUNT) { blocks.isVisibleByDefault = false }
            verify(exactly = 2 * BreachDial.COUNT) { blocks.remove() }
            verify(exactly = 1) { player.playSound(any<Location>(), Sound.BLOCK_BEACON_ACTIVATE, any(), any()) }
            verify(exactly = 1) { player.playSound(any<Location>(), Sound.BLOCK_NOTE_BLOCK_PLING, any(), any()) }
            verify(exactly = BreachDial.COUNT) {
                world.spawnParticle<Any>(Particle.END_ROD, listOf(player), null, any(), any(), any(), 0, 0.0, 1.0, 0.0, any(), null, false)
            }
        }
    }
})
