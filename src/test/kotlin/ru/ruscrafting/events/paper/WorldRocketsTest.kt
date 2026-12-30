package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class WorldRocketsTest : FunSpec({
    test("aim at feet for height, behind for travel, with falloff and a horizontal speed cap") {
        val direct = requireNotNull(rocketImpulse(Vector(0.0, -.06, 0.0), Vector()))
        direct shouldBe Vector(0.0, 2.39, 0.0)
        var height = 0.0
        var velocity = direct.y
        while (velocity > 0) {
            height += velocity
            velocity = (velocity - .08) * .98
        }
        height shouldBe (27.14 plusOrMinus .01)
        val angled = requireNotNull(rocketImpulse(Vector(0, 0, 1), Vector(0.0, -.4, .2)))
        angled.z shouldBe (1.224 plusOrMinus .001)
        angled.y shouldBe (direct.y * .8 plusOrMinus .001)
        rocketImpulse(Vector(1, 0, 0), Vector(10, 0, 0))!!.x shouldBe (1.55 plusOrMinus .001)
        rocketImpulse(Vector(0, -1, 0), Vector()) shouldBe null
        rocketImpulse(Vector(0, 0, 3), Vector()) shouldBe null
    }

    test("one heart, no second hit on return to the floor, no immunity below it or after teleport") {
        val world = mockk<World>(relaxed = true)
        val player = mockk<Player>(relaxed = true)
        val feet = Location(world, .5, 65.0, .5)
        val id = UUID.randomUUID()
        every { player.uniqueId } returns id
        every { player.location } answers { feet.clone() }
        every { player.velocity } returns Vector()
        every { player.gameMode } returns GameMode.SURVIVAL
        every { player.world } returns world
        every { player.isOnline } returns true
        every { player.ticksLived } returns 100
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns null
        var falls = 0f
        every { player.fallDistance } answers { falls }
        every { player.fallDistance = any() } answers { falls = firstArg() }
        var craters = 0
        val rockets = WorldRockets({ _, _ -> craters++ }, { false })
        rockets.detonate(player, feet.clone().add(0.0, .06, 0.0))
        verify(exactly = 1) { player.damage(2.0) }
        verify(exactly = 1) { player.velocity = Vector(0.0, 2.39, 0.0) }
        craters shouldBe 1
        fun descend(from: Double): Float {
            falls = 12f
            rockets.move(PlayerMoveEvent(player, Location(world, .5, from, .5), Location(world, .5, from - .6, .5)))
            return falls
        }
        // A full-height jump crosses takeoff level on tick 53.
        every { player.ticksLived } returns 153
        descend(65.5) shouldBe 0f
        descend(59.0) shouldBe 6f
        rockets.teleport(PlayerTeleportEvent(player, feet, feet.clone().add(0.0, 8.0, 0.0)))
        descend(67.0) shouldBe 12f
        every { player.gameMode } returns GameMode.CREATIVE
        rockets.detonate(player, feet)
        verify(exactly = 1) { player.damage(2.0) }
        verify(exactly = 2) { player.velocity = any() }
        every { world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns RayTraceResult(Vector())
        rockets.detonate(player, feet.clone().add(1.0, 0.0, 0.0))
        rockets.detonate(player, feet.clone().add(7.0, 0.0, 0.0))
        verify(exactly = 2) { player.velocity = any() }
        craters shouldBe 4
    }

    test("the crater respects claim boundaries, event edits, hard blocks, feature protection and container contents") {
        MockBukkitTestRuntime.open().use { paper ->
            val w = paper.addSimpleWorld("vanilla")
            w.loadChunk(-1, 0)
            w.loadChunk(0, 0)
            val player = paper.addPlayer("Rocketeer")
            val at = Location(w, -.38, 65.06, 8.5)
            player.teleport(at)
            for (x in -4..3) for (z in 5..11) w.getBlockAt(x, 64, z).type = Material.DIRT
            w.getBlockAt(-2, 64, 8).type = Material.STONE
            w.getBlockAt(-1, 64, 7).type = Material.CHEST
            w.getBlockAt(-1, 64, 9).type = Material.OBSIDIAN
            val outOfRange = w.getBlockAt(-4, 64, 5)
            val removed = w.getBlockAt(-2, 64, 8)
            val blocked = w.getBlockAt(-2, 64, 9)
            var denied = false
            var cancel = false
            var events = 0
            val crater = RocketTerrain({ false }, { _, x, _ -> x < 0 && !denied },
                { it != blocked }, { it.z == 6 }) { event ->
                events++
                event.yield shouldBe 0f
                event.blockList().all { it.x < 0 && it.z != 6 && it != blocked } shouldBe true
                event.blockList().none { it.type == Material.CHEST || it.type == Material.OBSIDIAN } shouldBe true
                event.blockList().remove(removed)
                event.blockList().add(outOfRange)
                if (events == 2) denied = true
                !cancel
            }
            cancel = true
            crater.detonate(player, at)
            w.getBlockAt(-1, 64, 8).type shouldBe Material.DIRT
            cancel = false
            crater.detonate(player, at)
            w.getBlockAt(-1, 64, 8).type shouldBe Material.DIRT
            denied = false
            crater.detonate(player, at)
            events shouldBe 3
            w.getBlockAt(-1, 64, 8).type shouldBe Material.AIR
            w.getBlockAt(0, 64, 8).type shouldBe Material.DIRT
            w.getBlockAt(-1, 64, 7).type shouldBe Material.CHEST
            w.getBlockAt(-1, 64, 9).type shouldBe Material.OBSIDIAN
            removed.type shouldBe Material.STONE
            blocked.type shouldBe Material.DIRT
            outOfRange.type shouldBe Material.DIRT
            crater.detonate(player, Location(w, .1, 65.06, 8.5))
            events shouldBe 3
        }
    }

    test("arenas, lobby worlds and unloaded chunks never query block state") {
        val player = mockk<Player>()
        val w = mockk<World>()
        every { w.name } returns "rc_origin_spawn"
        every { w.minHeight } returns -64
        every { w.maxHeight } returns 320
        every { w.isChunkLoaded(any<Int>(), any<Int>()) } returns false
        var arena = false
        val terrain = RocketTerrain({ arena }, { _, _, _ -> error("no claim query") }, { true })
        val at = Location(w, 16.0, 64.0, -16.0)
        terrain.detonate(player, at)
        every { w.name } returns "world_iris_survival"
        arena = true
        terrain.detonate(player, at)
        arena = false
        terrain.detonate(player, at)
        verify(exactly = 0) { w.getBlockAt(any<Int>(), any<Int>(), any<Int>()) }
    }
})
