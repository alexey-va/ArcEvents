package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.entity.Zombie
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ZombiesDifficulty
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

class BuilderZombiesPracticeTest : FunSpec({
    test("flying above the builder site selects the floor without moving or modifying the input") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val world = f.builderSite()
                val air = Location(world, 58.458, 79.896663, -35.522, 31f, -23f)
                val original = air.clone()
                val area = requireNotNull(BuilderZombiesArea.create(air))
                area.anchor shouldBe Location(world, 58.5, 70.0, -35.5, 31f, -23f)
                air shouldBe original
                area.contains(air) shouldBe false
                area.canEnter(air) shouldBe true
                world.getBlockAt(58, 69, -36).type shouldBe Material.GRASS_BLOCK
            }
        }
    }

    test("closed paths are excluded and a flooded landing site fails without changing the map") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val world = f.builderSite()
                val start = Location(world, 58.5, 70.0, -35.5)
                for (z in -54..-18) world.getBlockAt(62, 70, z).type = Material.IRON_BARS
                val area = requireNotNull(BuilderZombiesArea.create(start))
                val lanes = area.spawnLocations(listOf(start))
                lanes.any { it.x < start.x } shouldBe true
                lanes.none { it.x > 62 } shouldBe true
                val spawns = requireNotNull(area.playerSpawns(1))
                for (offset in -5..5) for (side in listOf(-5, 5)) {
                    world.getBlockAt(58 + offset, 70, -36 + side).type = Material.IRON_BARS
                    world.getBlockAt(58 + side, 70, -36 + offset).type = Material.IRON_BARS
                }
                area.readyFor(spawns) shouldBe false
                for (x in 55..61) for (z in -39..-33) world.getBlockAt(x, 70, z).type = Material.WATER
                BuilderZombiesArea.create(start.clone().add(0.0, 10.0, 0.0)) shouldBe null
                world.getBlockAt(58, 70, -36).type shouldBe Material.WATER
            }
        }
    }

    test("Spawn starts all three only after both guests opt in and restores each guest independently") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val world = f.builderSite()
                val roster = f.players.take(3)
                val admin = roster.first()
                val guests = roster.drop(1)
                admin.isOp = true
                roster.forEachIndexed { index, player ->
                    player.teleport(Location(world, 58.15 + index, 70.0, -35.35)) shouldBe true
                }
                val original = roster.associateWith { it.location to it.inventory.contents.map { item -> item?.clone() } }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    fun start() = f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, guests).join()
                    f.service.toggleBuilderZombiesReady(guests.first())
                    start() shouldBe DebugMutationResult.GUEST_NOT_READY
                    f.service.isParticipant(admin.uniqueId) shouldBe false
                    f.service.toggleBuilderZombiesReady(guests.last())
                    start() shouldBe DebugMutationResult.APPLIED
                    roster.map { it.location }.distinct().size shouldBe 3
                    roster.forEach { it.gameMode shouldBe GameMode.ADVENTURE }
                    f.service.builderZombiesReadyNames(admin) shouldBe emptyList()
                    f.advanceTime(16_000)
                    f.service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
                    roster.map { it.location }.distinct().size shouldBe 3
                    f.service.leave(guests.first())
                    f.paper.performTicks(3)
                    f.service.isParticipant(guests.first().uniqueId) shouldBe false
                    f.service.isParticipant(guests.last().uniqueId) shouldBe true
                    f.service.stopZombiesPractice() shouldBe DebugMutationResult.APPLIED
                    f.paper.performTicks(4)
                    for (player in roster) {
                        player.gameMode shouldBe GameMode.SURVIVAL
                        player.location shouldBe original.getValue(player).first
                        player.inventory.contents.toList() shouldBe original.getValue(player).second
                        f.service.escrowPending(player.uniqueId) shouldBe false
                    }
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("starting easy in flight commits and restores the original creative position and inventory") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val admin = f.players.first()
                admin.isOp = true
                admin.gameMode = GameMode.CREATIVE
                admin.allowFlight = true
                admin.isFlying = true
                val location = Location(f.builderSite(), 58.458, 79.896663, -35.522, 31f, -23f)
                admin.teleport(location) shouldBe true
                val items = admin.inventory.contents.map { it?.clone() }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY).join() shouldBe DebugMutationResult.APPLIED
                    admin.location.y shouldBe 70.0
                    admin.gameMode shouldBe GameMode.ADVENTURE
                    f.service.leave(admin)
                    f.paper.performTicks(3)
                    admin.gameMode shouldBe GameMode.CREATIVE
                    admin.isFlying shouldBe true
                    admin.location shouldBe location
                    admin.inventory.contents.toList() shouldBe items
                    f.service.isParticipant(admin.uniqueId) shouldBe false
                    f.service.escrowPending(admin.uniqueId) shouldBe false
                } finally {
                    f.service.close()
                }
            }
        }
    }
})

private fun TttRoundFixture.builderSite(): World = object : WorldMock() {
    init { name = "builder_flat" }

    // MockBukkit does not implement vanilla actor flags such as removeWhenFarAway.
    override fun <T : Entity> spawn(location: Location, type: Class<T>, randomize: Boolean, function: Consumer<in T>?): T {
        if (type != Zombie::class.java) return super.spawn(location, type, randomize, function)
        val actor = mockk<Zombie>(relaxed = true)
        every { actor.uniqueId } returns UUID.randomUUID()
        every { actor.world } returns this
        every { actor.location } answers { location.clone() }
        every { actor.isValid } returns true
        every { actor.getPotionEffect(any()) } returns null
        return type.cast(actor).also { function?.accept(it) }
    }
}.also(paper.server::addWorld).apply {
    for (x in 40..76) for (z in -54..-18) {
        getBlockAt(x, 69, z).type = Material.GRASS_BLOCK
    }
    for (x in 2..4) for (z in -4..-2) loadChunk(x, z)
}
