package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.domain.ZombiesGear
import java.util.UUID
import kotlin.math.abs

class ZombiesGearVisualTest : StringSpec({
    "only the gunner switches perspective and a late viewer sees the mounted gun" {
        withTurret {
            val shared = parts.toList()
            shared.size shouldBe 8
            visual.setGunner(pilot)
            visual.setGunner(pilot)
            val privateView = parts.drop(8)
            privateView.size shouldBe 3
            val headOffset = Vector(0.0, pilot.eyeHeight - pilot.height, 0.0)
            shared.forEach { it.viewers shouldBe setOf(guest.uniqueId) }
            privateView.forEach {
                it.viewers shouldBe setOf(pilot.uniqueId)
                verify(exactly = 1) { it.display.billboard = Display.Billboard.CENTER }
                verify(exactly = 1) { it.display.followPlayerHead(pilot, headOffset) }
            }
            visual.showTo(emptyList())
            parts.all { it.viewers.isEmpty() } shouldBe true
            visual.showTo(listOf(guest))
            visual.setGunner(null)
            privateView.all { it.removed } shouldBe true
            shared.forEach { it.viewers shouldBe setOf(guest.uniqueId) }
            visual.showTo(listOf(pilot, guest))
            shared.forEach { it.viewers shouldBe setOf(guest.uniqueId, pilot.uniqueId) }
            visual.setGunner(pilot)
            visual.close()
            parts.forEach { verify(exactly = 1) { it.display.remove() } }
        }
    }

    "the crosshair stays clear from the roof to vertical aim without sending poses for every turn" {
        withTurret {
            visual.setGunner(pilot)
            val privateView = parts.drop(8)
            for (yaw in listOf(-170f, 0f, 90f, 170f)) for (pitch in listOf(-90f, 0f, 41.35f, 75f, 90f)) {
                eye.yaw = yaw
                eye.pitch = pitch
                visual.faceShot(eye.direction)
                val pivot = ZombiesGearVisual.gunPivot(base, eye.direction)
                val horizontal = pivot.toVector().subtract(base.toVector()).setY(0.0)
                (abs(horizontal.length() - .5) < 1e-6) shouldBe true
                (abs(pivot.y - base.y - 1.16) < 1e-6) shouldBe true
                parts[7].at.distanceSquared(pivot) shouldBe 0.0
                (parts[7].at.direction.dot(eye.direction) > .99999) shouldBe true
                val far = eye.clone().add(eye.direction.multiply(20.0))
                val flash = ZombiesGearVisual.gunnerMuzzle(eye, far).toVector().subtract(eye.toVector())
                val close = eye.clone().add(eye.direction.multiply(.9))
                val near = ZombiesGearVisual.gunnerMuzzle(eye, close).toVector().subtract(eye.toVector())
                (abs(near.dot(eye.direction) - .87) < 1e-6) shouldBe true
                val down = eye.clone().apply { this.pitch += 90f }.direction
                (flash.dot(down) > .3 && flash.dot(eye.direction) > 1.37) shouldBe true
            }
            privateView.forEach {
                (it.pose.translation.y + it.pose.scale.y < 0 && it.pose.translation.z + it.pose.scale.z < 0) shouldBe true
                verify(exactly = 1) { it.display.transformation = any() }
                verify(exactly = 0) { it.display.teleport(any()) }
            }
        }
    }

    "rapid fire alternates strokes and dismount mid shot restores the original automatic geometry" {
        withTurret {
            val original = parts.map { it.at to it.pose }
            visual.setGunner(pilot)
            val cap = parts.last()
            val rest = cap.pose.translation.z
            val pivot = ZombiesGearVisual.gunPivot(base, eye.direction)
            for (fire in listOf(true, true, true, false, true)) {
                val wasKicked = cap.pose.translation.z > rest
                visual.settleBarrel()
                visual.faceShot(eye.direction, recoil = fire)
                val kicked = fire && !wasKicked
                (cap.pose.translation.z > rest) shouldBe kicked
                (parts[7].at.distance(pivot) > .24) shouldBe kicked
            }
            visual.setGunner(null)
            visual.settleBarrel()
            parts.take(8).map { it.at to it.pose } shouldBe original
            parts.take(8).all { it.viewers.contains(pilot.uniqueId) } shouldBe true
        }
    }

    "the classic arena has no seat or driver view" {
        withTurret(GearModel.ARENA) {
            visual.setGunner(pilot)
            parts.size shouldBe 8
            parts.all { it.viewers.contains(pilot.uniqueId) } shouldBe true
        }
    }
})

private class TurretFixture(model: GearModel = GearModel.FIELD) {
    val base = Location(mockk<World>(relaxed = true), 61.5, 79.0, -31.5, 90f, 0f)
    val eye = base.clone().add(0.0, 1.6, 0.0)
    val pilot = mockk<Player>()
    val guest = mockk<Player>()
    val parts = mutableListOf<Part>()
    val visual: ZombiesGearVisual

    class Part(val material: Material, var at: Location) {
        val display = mockk<PacketBlockDisplay>(relaxed = true)
        val viewers = mutableSetOf<UUID>()
        lateinit var pose: Transformation
        var removed = false

        init {
            every { display.transformation = any() } answers { pose = firstArg() }
            every { display.teleport(any()) } answers { at = firstArg<Location>().clone() }
            every { display.showTo(any<UUID>()) } answers { viewers.add(firstArg()); Unit }
            every { display.hideFrom(any<UUID>()) } answers { viewers.remove(firstArg()); Unit }
            every { display.remove() } answers { removed = true; viewers.clear() }
        }
    }

    init {
        every { pilot.uniqueId } returns UUID.randomUUID()
        every { guest.uniqueId } returns UUID.randomUUID()
        every { pilot.eyeLocation } answers { eye.clone() }
        every { pilot.height } returns 1.8
        every { pilot.eyeHeight } returns 1.62
        val displays = mockk<PaperPacketDisplays>()
        every { displays.spawnBlock(any(), any()) } answers {
            Part(secondArg<BlockData>().material, firstArg<Location>().clone()).also(parts::add).display
        }
        visual = ZombiesGearVisual(displays, base, ZombiesGear.TURRET, model)
        visual.showTo(listOf(pilot, guest))
    }
}

private fun withTurret(model: GearModel = GearModel.FIELD, test: TurretFixture.() -> Unit) {
    MockBukkitTestRuntime.open().use {
        val f = TurretFixture(model)
        f.visual.use { f.test() }
    }
}
