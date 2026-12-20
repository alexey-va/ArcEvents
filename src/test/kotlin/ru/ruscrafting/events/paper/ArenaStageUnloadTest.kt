package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal interface DimensionServer {
    fun getLevelDirectory(): Path
}

class ArenaStageUnloadTest : FunSpec({
    test("only temporary imports bypass native spawn search in an empty world") {
        val generator = EmptyArenaChunkGenerator()
        val random = java.util.Random(1L)
        val world = mockk<World>()
        every { world.name } returns "${ArenaStagingFiles.PREFIX}fixture"
        generator.getFixedSpawnLocation(world, random)?.world shouldBe world
        every { world.name } returns "events_fishing"
        generator.getFixedSpawnLocation(world, random) shouldBe null
    }

    listOf("released", "dimension", "occupied", "replaced", "shutdown", "permanent veto").forEach { result ->
        test("native stage unload after a Paper veto: $result") {
            failOnUnsupportedMockBukkitOperation {
                MockBukkitTestRuntime.open().use { paper ->
                    val plugin = paper.createSimplePlugin("ArenaStageUnloadTest")
                    val root = Files.createDirectories(plugin.dataFolder.toPath()).toAbsolutePath().normalize()
                    val released = result == "released" || result == "dimension"
                    val level = when {
                        result == "dimension" -> root.resolve("custom")
                        Server::class.java.methods.any { it.name == "getLevelDirectory" } -> root.resolve("world")
                        else -> null
                    }
                    val container = level?.let { Files.createDirectories(it.resolve("dimensions/minecraft")) } ?: root
                    val stage = container.resolve("${ArenaStagingFiles.PREFIX}fixture")
                    val worldId = UUID.randomUUID()
                    val players = mutableListOf<Player>()
                    val world = mockk<World>(relaxed = true) {
                        every { uid } returns worldId
                        every { name } returns stage.fileName.toString()
                        every { worldFolder } returns stage.toFile()
                    }
                    every { world.players } answers { players }
                    var registered: World? = world
                    val nativeServer = if (level != null) mockk<Server>(relaxed = true, moreInterfaces = arrayOf(DimensionServer::class)) {
                        every { (this@mockk as DimensionServer).getLevelDirectory() } returns level
                    } else mockk<Server>(relaxed = true)
                    every { nativeServer.worldContainer } returns root.toFile()
                    every { nativeServer.worlds } returns emptyList()
                    every { nativeServer.getWorld(worldId) } answers { registered }
                    every { nativeServer.getWorld(stage.fileName.toString()) } answers { registered }
                    val owner = mockk<Plugin>(relaxed = true) {
                        every { server } returns nativeServer
                        every { dataFolder } returns root.toFile()
                    }
                    ArenaWorldPaths.from(owner.server).root shouldBe container
                    val scope = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                    val native = BudgetedTaskQueue(scope)
                    val runtime = RuntimeEventWork(mockk(), scope, native, mockk(), plugin.name)
                    val work = object : EventWork by runtime {
                        override fun <T> compute(action: () -> T) = CompletableFuture.completedFuture(action())
                    }
                    val provisioner = ArenaWorldProvisioner(owner)
                    val server = owner.server
                    val attempts = mutableListOf<Int>()
                    var tick = 0
                    every { server.unloadWorld(world, true) } answers {
                        attempts += tick
                        (released && attempts.size == 2).also { if (it) registered = null }
                    }
                    every { server.unloadWorld(world, false) } returns true
                    try {
                        provisioner.ensureLoadedAsync(mockk { every { arenas } returns emptyList() }, work).join()
                        provisioner.registerStageWorld(stage, world)
                        val unload = provisioner.unloadPreparedStage(stage, world, work)
                        while (!unload.isDone && tick < 300) {
                            tick++
                            paper.performTicks(1)
                            if (attempts.size == 1 && attempts.single() == tick) when (result) {
                                "occupied" -> players += mockk<Player>()
                                "replaced" -> registered = mockk<World>()
                                "shutdown" -> { work.beginShutdown(); provisioner.close() }
                            }
                        }
                        unload.isDone shouldBe true
                        unload.isCompletedExceptionally shouldBe !released
                        attempts.size shouldBe when (result) {
                            "released", "dimension" -> 2
                            "permanent veto" -> 40
                            else -> 1
                        }
                        attempts.distinct() shouldBe attempts
                        verify(exactly = 1) { world.save() }
                        verify(exactly = if (result == "shutdown") 1 else 0) { server.unloadWorld(world, false) }
                    } finally {
                        work.beginShutdown()
                        provisioner.close()
                        native.close()
                        scope.close()
                    }
                }
            }
        }
    }
})
