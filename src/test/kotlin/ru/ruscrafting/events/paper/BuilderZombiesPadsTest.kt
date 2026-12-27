package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Player
import org.mockbukkit.mockbukkit.block.BlockMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.domain.ZombiesGear

class BuilderZombiesPadsTest : FunSpec({
    test("aim from the road and deck at every emplacement and reserve only the turret columns from walkers") {
        MockBukkitTestRuntime.open().use {
            val world = mockk<World>()
            val player = mockk<Player>()
            val floor = BlockMock(Material.STONE_BRICKS)
            val air = BlockMock(Material.AIR)
            val occupied = mutableSetOf<Location>()
            var obstruction: Pair<Int, Int>? = null
            every { world.name } returns "builder_flat"
            every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
            every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers {
                val x = firstArg<Int>()
                val y = secondArg<Int>()
                val z = thirdArg<Int>()
                val top = if (x == 58 && z in listOf(-40, -24)) 79 else 78
                if (y == 69 || y == top || y == 70 && x to z == obstruction) floor else air
            }
            every { world.rayTraceBlocks(any(), any(), any<Double>(), FluidCollisionMode.NEVER, true) } returns null
            val area = BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
            val pads = BuilderZombiesPads(area, mockk(), occupied::contains)
            fun aim(site: Location, from: Location, gear: ZombiesGear): Location? {
                val eye = from.clone().add(0.0, 1.62, 0.0)
                eye.direction = site.clone().add(0.0, .5, 0.0).subtract(eye).toVector()
                every { player.eyeLocation } returns eye
                return pads.target(player, gear)
            }
            val guns = listOf(
                area.point(61, 79, -32) to area.point(64, 79, -32),
                area.point(58, 80, -40) to area.point(58, 79, -43),
                area.point(58, 80, -24) to area.point(58, 79, -21),
            ) + listOf(38, 57).flatMap { x ->
                listOf(-37, -27).map { z -> area.point(x, 70, z) to area.point(x + 3, 70, z) }
            }
            for ((site, from) in guns) {
                site.yaw = 90f
                aim(site, from, ZombiesGear.TURRET) shouldBe site
                area.safePathNode(site) shouldBe false
                area.allowsMove(site, .42) shouldBe false
                occupied += site
                pads.target(player, ZombiesGear.TURRET) shouldBe null
            }
            for ((x, z) in listOf(28 to -32, 45 to -35, 45 to -29, 61 to -37, 61 to -27)) {
                val site = area.point(x, 70, z).apply { yaw = 90f }
                val from = area.point(x + 3, 70, z)
                area.safePathNode(site) shouldBe true
                aim(site, from, ZombiesGear.WALL) shouldBe site
                pads.target(player, ZombiesGear.WIRE) shouldBe site
                obstruction = x to z + 1
                pads.target(player, ZombiesGear.WIRE) shouldBe null
                obstruction = null
                occupied += site
                pads.target(player, ZombiesGear.WALL) shouldBe null
            }
            pads.close()
        }
    }
})
