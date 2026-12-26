package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.util.Vector
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class BuilderZombiesWrecksTest : StringSpec({
    "four grounded wrecks leave the road, gate and sample chest clear" {
        val world = mockk<World> { every { name } returns "builder_flat" }
        val yard = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5)).wrecks
        yard.vehicles.size shouldBe 4
        for (vehicle in yard.vehicles) {
            val at = vehicle.anchor
            yard.occupied(at.blockX, at.blockZ) shouldBe true
            yard.blocks(at) shouldBe true
            vehicle.flames.size shouldBe 2
            val bounds = vehicle.solid.map { it.volume.bounds }
            (bounds.minOf { it.minY } in -.0001.. .0001) shouldBe true
            bounds.all { it.minX > -5 && it.maxX < 5 && it.minZ > -5 && it.maxZ < 5 && it.maxY < 3 } shouldBe true
        }
        for (x in -5..33) for (z in -37..-27) yard.occupied(x, z) shouldBe false
        for (x in -1..2) for (z in -45..-43) yard.occupied(x, z) shouldBe false
        yard.range(Location(world, -5.5, 71.62, -32.5), Vector(1, 0, 0), 44.0) shouldBe 44.0
    }

    "a shot strikes the turned door but passes through its open window and above the roof" {
        val world = mockk<World> { every { name } returns "builder_flat" }
        val yard = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5)).wrecks
        val car = yard.vehicles.first { it.model.parts.any { part -> part.material == Material.RED_TERRACOTTA } }
        val axis = car.solid.first().pose.leftRotation.transformPositiveZ(Vector3f())
        val across = Vector(axis.x, axis.y, axis.z)
        fun shoot(height: Double, range: Double): Double {
            val from = car.anchor.clone().add(0.0, height, 0.0).subtract(across.clone().multiply(3.0))
            return yard.range(from, across, range)
        }
        (shoot(.72, 6.0) in 2.11..2.12) shouldBe true
        shoot(.72, 1.0) shouldBe 1.0
        shoot(1.27, 6.0) shouldBe 6.0
        shoot(1.80, 6.0) shouldBe 6.0
    }

    "the match gate covers displays and fire particles, and closing retires each handle once" {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld("builder_flat")
            val area = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
            val center = area.wrecks.vehicles.first().center
            var at = area.anchor
            val member = mockk<Player>(relaxed = true)
            val outside = mockk<Player>(relaxed = true)
            val id = UUID.randomUUID()
            every { member.uniqueId } returns id
            every { member.location } answers { at.clone() }
            every { member.world } returns world
            every { member.x } answers { at.x }
            every { member.y } answers { at.y }
            every { member.z } answers { at.z }
            every { member.eyeLocation } answers { center.clone() }
            every { member.isChunkSent(any<Long>()) } returns false
            val gates = mutableListOf<(Player) -> Boolean>()
            val group = mockk<PacketDisplayAudienceGroup>(relaxed = true)
            val handle = mockk<PacketBlockDisplay>(relaxed = true)
            val displays = mockk<PaperPacketDisplays> {
                every { createDetailGroup(any(), any(), any(), null, capture(gates)) } returns group
                every { spawnBlock(any(), any()) } returns handle
            }
            var playing = true
            val scene = BuilderZombiesWrecks(area, displays) { playing && it === member }
            val viewers = listOf(member, outside)
            scene.tick(viewers, true)
            gates.size shouldBe 0
            at = center
            scene.tick(viewers, false)
            gates.size shouldBe 4
            gates.all { it(member) && !it(outside) } shouldBe true
            scene.tick(viewers, true)
            playing = false
            gates.none { it(member) } shouldBe true
            scene.tick(viewers, true)
            scene.close()
            scene.close()
            val count = wreckModels.sumOf { it.parts.size }
            verify(exactly = count) { handle.audienceGroup = group }
            verify(exactly = count) { handle.remove() }
            verify(exactly = 4) { group.close() }
            verify(exactly = 1) { member.spawnParticle(Particle.LARGE_SMOKE, any<Location>(), 1, any(), any(), any(), any()) }
            verify(exactly = 0) { outside.spawnParticle(any(), any<Location>(), any(), any(), any(), any(), any()) }
        }
    }
})
