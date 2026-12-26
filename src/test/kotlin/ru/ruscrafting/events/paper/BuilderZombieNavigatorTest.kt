package ru.ruscrafting.events.paper

import com.destroystokyo.paper.entity.Pathfinder
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.plugin.Plugin

class BuilderZombieNavigatorTest : FunSpec({
    test("PEACEFUL may reject a player target without dropping the native path or spamming it") {
        val area = navigationArea()
        val mob = mockk<Zombie>(relaxed = true)
        val victim = mockk<Player>()
        val navigation = BuilderZombieNavigator(mockk<Plugin>(relaxed = true), area, { it === mob }, { it === victim })
        val finder = mockk<Pathfinder>(relaxed = true)
        val from = area.point(-7, 70, -34)
        val to = area.point(74, 79, -17)
        val path = mockk<Pathfinder.PathResult> { every { points } returns listOf(from, area.point(11, 70, -35)) }
        every { mob.location } returns from
        every { mob.target } returns null
        every { mob.pathfinder } returns finder
        every { finder.findPath(any<Location>()) } returns path
        every { finder.moveTo(path, 1.0) } returns true
        every { finder.hasPath() } returns true
        val route = navigation.initialize(mob)
        repeat(12) {
            navigation.beginPulse(1)
            navigation.pursue(mob, route, listOf(victim to to))
        }
        verify(exactly = 1) { mob.target = victim }
        verify(exactly = 1) { finder.findPath(any<Location>()) }
        verify(exactly = 1) { finder.moveTo(path, 1.0) }
        verify(exactly = 0) { mob.teleport(any<Location>()) }
        navigation.pursue(mob, route, emptyList())
        verify(exactly = 1) { finder.stopPathfinding() }
        navigation.close()
    }

    test("reject a native path through a private wreck and keep the next actor running") {
        val area = navigationArea()
        val navigation = BuilderZombieNavigator(mockk<Plugin>(relaxed = true), area, { true }, { true })
        val from = area.point(2, 70, -35)
        val to = area.point(14, 70, -40)
        val car = area.wrecks.vehicles.first().anchor
        val rejected = mockk<Pathfinder.PathResult> { every { points } returns listOf(from, car, to) }
        val accepted = mockk<Pathfinder.PathResult> { every { points } returns listOf(from, to) }
        val victim = mockk<Player>()
        val finder = mockk<Pathfinder>(relaxed = true)
        every { finder.findPath(any<Location>()) } returnsMany listOf(rejected, accepted)
        every { finder.moveTo(accepted, 1.0) } returns true
        navigation.beginPulse(2)
        repeat(2) {
            val mob = mockk<Zombie>(relaxed = true)
            every { mob.location } returns from
            every { mob.target } returns null
            every { mob.pathfinder } returns finder
            navigation.pursue(mob, navigation.initialize(mob), listOf(victim to to))
        }
        verify(exactly = 0) { finder.moveTo(rejected, any()) }
        verify(exactly = 1) { finder.moveTo(accepted, 1.0) }
        navigation.close()
    }

    test("only active members and two actors of this match may push an owned zombie") {
        val own = mockk<Zombie>()
        val peer = mockk<Zombie>()
        val otherMatch = mockk<Zombie>()
        val survivor = mockk<Player>()
        val spectator = mockk<Player>()
        var alive = true
        val navigation = BuilderZombieNavigator(mockk<Plugin>(relaxed = true), navigationArea(),
            { it === own || it === peer }, { it === survivor && alive })
        navigation.allowCollision(own, peer) shouldBe true
        navigation.allowCollision(own, otherMatch) shouldBe false
        navigation.allowCollision(otherMatch, peer) shouldBe false
        navigation.allowCollision(survivor, own) shouldBe true
        navigation.allowCollision(own, spectator) shouldBe false
        navigation.allowCollision(spectator, otherMatch) shouldBe true
        alive = false
        navigation.allowCollision(own, survivor) shouldBe false
        navigation.close()
    }
})

private fun navigationArea(): BuilderZombiesArea {
    val world = mockk<World> {
        every { name } returns "builder_flat"
        every { isChunkLoaded(any<Int>(), any<Int>()) } returns true
    }
    return BuilderZombiesArea(Location(world, -80.5, 70.0, -32.5))
}
