package ru.ruscrafting.events.paper

import com.destroystokyo.paper.entity.Pathfinder
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Pillager
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.domain.BreachSite
import ru.ruscrafting.events.domain.BreachStage
import ru.ruscrafting.events.domain.BreachState
import ru.ruscrafting.events.domain.BreachTeam
import ru.ruscrafting.events.domain.PracticeRoster
import ru.ruscrafting.events.domain.QueuedPlayer
import java.util.UUID
import java.util.function.Consumer

class PracticeFightersBreachTest : StringSpec({
    "the practice opponent waits for a safe round start, alternates attack sites and disarms without a living player" {
        MockBukkitTestRuntime.open().use {
            val fixture = BreachPracticeFixture()
            val a = BreachArena.center(fixture.world, BreachSite.A)
            val b = BreachArena.center(fixture.world, BreachSite.B)
            val attackSpawn = BreachArena.spawn(fixture.world, attacking = true, index = 0)
            val defenseSpawn = BreachArena.spawn(fixture.world, attacking = false, index = 0)

            fixture.tick()
            fixture.fighters.count shouldBe 0
            fixture.state = fixture.state.copy(stage = BreachStage.LIVE)
            fixture.tick()
            fixture.fighters.count shouldBe 0
            verify(exactly = 0) { fixture.world.getBlockAt(any<Location>()) }

            fixture.chunkLoaded = true
            fixture.tick()
            fixture.spawns.single() shouldBe attackSpawn
            verify(exactly = 1) { fixture.pathfinder.moveTo(a, any()) }
            fixture.mobLocation = a
            fixture.tick()
            verify(exactly = 1) { fixture.pathfinder.stopPathfinding() }

            val attacker = fixture.mobs.single()
            fixture.state = fixture.state.copy(round = 2, stage = BreachStage.READY)
            fixture.tick()
            fixture.fighters.count shouldBe 0
            verify(exactly = 1) { attacker.remove() }
            verify(exactly = 1) { fixture.pathfinder.stopPathfinding() }

            fixture.state = fixture.state.copy(stage = BreachStage.LIVE)
            fixture.tick()
            fixture.spawns.last() shouldBe defenseSpawn
            fixture.state = fixture.state.copy(stage = BreachStage.ARMED, site = BreachSite.B)
            fixture.ownerAlive = false
            fixture.tick()
            verify(exactly = 1) { fixture.pathfinder.moveTo(b, any()) }
            fixture.mobLocation = b
            fixture.tick()
            verify(exactly = 2) { fixture.pathfinder.stopPathfinding() }

            val defender = fixture.mobs.last()
            fixture.state = fixture.state.copy(round = 3, stage = BreachStage.LIVE, site = null)
            fixture.ownerAlive = true
            fixture.tick()
            fixture.fighters.count shouldBe 0
            verify(exactly = 1) { defender.remove() }
            fixture.tick()
            fixture.spawns shouldBe listOf(attackSpawn, defenseSpawn, attackSpawn)
            verify(exactly = 2) { fixture.pathfinder.moveTo(b, any()) }
        }
    }
})

private class BreachPracticeFixture {
    private val ownerId = UUID.randomUUID()
    private val bot = QueuedPlayer(UUID.randomUUID(), "Bot_Kedr", "parkour", 0L)
    var state = BreachState(mapOf(ownerId to BreachTeam.AZURE, bot.playerId to BreachTeam.AMBER))
    var ownerAlive = true
    var chunkLoaded = false
    val world = mockk<World> {
        every { name } returns "breach"
        every { isChunkLoaded(any<Int>(), any<Int>()) } answers { chunkLoaded }
    }
    private val origin = BreachArena.spawn(world, attacking = true, index = 0)
    var mobLocation = origin
    val spawns = mutableListOf<Location>()
    val mobs = mutableListOf<Pillager>()
    val pathfinder = mockk<Pathfinder>(relaxed = true)
    val fighters: PracticeFighters

    init {
        val floor = mockk<Block> { every { type } returns Material.STONE }
        val feet = mockk<Block> {
            every { isPassable } returns true
            every { getRelative(0, 1, 0) } returns this@mockk
            every { getRelative(0, -1, 0) } returns floor
        }
        every { world.getBlockAt(any<Location>()) } returns feet
        every { world.spawn(any<Location>(), Pillager::class.java, any<Consumer<Pillager>>()) } answers {
            mobLocation = firstArg<Location>().also(spawns::add)
            mockk<Pillager>(relaxed = true) {
                every { isValid } returns true
                every { location } answers { mobLocation }
                every { pathfinder } returns this@BreachPracticeFixture.pathfinder
            }.also(mobs::add)
        }
        val owner = mockk<Player>(relaxUnitFun = true) {
            every { uniqueId } returns ownerId
            every { world } returns this@BreachPracticeFixture.world
            every { location } answers {
                BreachArena.spawn(this@BreachPracticeFixture.world, attacking = state.round % 2 == 0, index = 0)
            }
        }
        val server = mockk<Server> { every { getWorld("breach") } returns world }
        val plugin = mockk<Plugin> { every { getServer() } returns server }
        val arena = ArenaSettings("breach", true, "breach", "breach", null, null,
            EventBounds(EventLocation("breach", -128.0, -64.0, -128.0), EventLocation("breach", 128.0, 128.0, 128.0)),
            listOf(EventLocation("breach", origin.x, origin.y, origin.z)), emptyList())
        fighters = PracticeFighters(plugin, PracticeRoster(UUID.randomUUID(), ownerId, listOf(bot)), owner, arena,
            mockk<TttFirearms>(), { 0L }, breach = { state })
    }

    fun tick() = fighters.tick(alive = { it == bot.playerId || it == ownerId && ownerAlive },
        weapon = { null }, enemy = { _, _, _ -> true }, attack = { _, _, _ -> error("Unexpected combat") })
}
