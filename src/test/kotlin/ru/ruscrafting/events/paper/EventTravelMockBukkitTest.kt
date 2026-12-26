package ru.ruscrafting.events.paper

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.command.CommandSender
import org.bukkit.command.PluginCommandUtils
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchPhase
import java.util.concurrent.CompletableFuture

class EventTravelMockBukkitTest : FunSpec({
    test("the recovery tick cannot take a Parkour arrival between isolation and joining the roster") {
        failOnUnsupportedMockBukkitOperation {
            val main = ArrayDeque<() -> Unit>()
            val work = queuedMainWork(main)
            TttRoundFixture(disposable = true, serviceWork = work).use { f ->
                val player = f.players.first()
                every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                val batch = f.startReservation(EventMode.FISHING)
                val arrival = f.service.onArrivalAsync(batch.entries.single())
                arrival.isDone shouldBe false
                f.paper.performTicks(20)
                while (main.isNotEmpty()) main.removeFirst().invoke()
                arrival.join() shouldBe true
                f.service.isParticipant(player.uniqueId) shouldBe true
                player.inventory.itemInMainHand.type shouldBe Material.FISHING_ROD
                f.escrow.pendingCount() shouldBe 0
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("a missing home leaves the player in the lobby even when the previous fishing world is still loaded") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { f ->
                val player = f.players.first() as PlayerMock
                val lobby = f.paper.addSimpleWorld("ordinary_lobby")
                lobby.setSpawnLocation(105, 70, 5)
                val oldWorld = f.paper.addSimpleWorld("arcevents_fishing_archipelago")
                val oldPosition = org.bukkit.Location(oldWorld, .5, 65.0, .5)
                f.reloadRuntime { it.replace("mode: DISPOSABLE", "mode: DISPOSABLE\n  lobby-world: ordinary_lobby") }
                val login = AsyncPlayerSpawnLocationEvent(mockk(relaxed = true), oldPosition.clone(), false)
                f.service.arenaLogin.login(login)
                login.spawnLocation shouldBe lobby.spawnLocation
                val calls = f.recordTravel(player)
                val batch = f.startReservation(EventMode.FISHING)
                every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                // A world manager can still replace the login position before the arrival callback.
                player.setLocation(oldPosition)
                f.service.onArrivalAsync(batch.entries.single()).join() shouldBe true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home")).isCancelled shouldBe true
                f.paper.performTicks(25)
                calls.single().command shouldBe "home"
                player.location shouldBe lobby.spawnLocation
                f.service.isParticipant(player.uniqueId) shouldBe false
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("Parkour fishing opens the home list in place, then leaves with no inventory journal or forced return") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { f ->
                val player = f.players.first()
                val calls = f.recordTravel(player)
                f.startActiveArcade(EventMode.FISHING)
                val matchId = requireNotNull(f.service.matchIdentity())
                player.inventory.itemInMainHand.type shouldBe Material.FISHING_ROD
                f.escrow.pendingCount() shouldBe 0
                for (command in listOf("/homes", "/homelist", "/huskhomes:homes 2")) {
                    f.paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe false
                }
                f.service.isParticipant(player.uniqueId) shouldBe true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home BirchHouse")).isCancelled shouldBe true
                f.paper.performTicks(25)
                calls.single().command shouldBe "home BirchHouse"
                calls.single().stillInEvent shouldBe false
                player.inventory.contents.filterNotNull() shouldBe emptyList()
                f.escrow.pendingCount() shouldBe 0
                f.arenaPool.active() shouldBe null
                verify(exactly = 1) { f.network.finishTravel(player, match { it.matchId == matchId }) }
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("a completed external transfer is not undone by the host's fallback return") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { f ->
                val player = f.players.first() as PlayerMock
                val home = org.bukkit.Location(f.paper.addSimpleWorld("home"), 45.5, 76.0, 89.5)
                every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                f.startReservation(EventMode.GUN_GAME)
                f.players.forEach { f.arrive(it) shouldBe true }
                f.advanceTime(1_000)
                player.setLocation(home)
                f.service.handleChangedWorld(player)
                f.paper.performTicks(25)
                player.location shouldBe home
                f.service.isParticipant(player.uniqueId) shouldBe false
                f.service.isParticipant(f.players[1].uniqueId) shouldBe true
                verify(exactly = 1) { f.network.finishTravel(player, PlayerRecovery(f.reservationMatchId(), "spawn")) }
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("a second home request after a failed recovery retries immediately and replaces the first destination") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val player = f.players.first()
                val calls = f.recordTravel(player)
                f.startReservation()
                f.arrive(player) shouldBe true
                f.rejectRecovery = true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home Mine")).isCancelled shouldBe true
                f.escrow.pendingCount() shouldBe 1
                f.rejectRecovery = false
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home Birch")).isCancelled shouldBe true
                f.paper.performTicks(2)
                f.escrow.pendingCount() shouldBe 0
                calls.single().command shouldBe "home Birch"
                f.paper.performTicks(20)
                calls.size shouldBe 1
            }
        }
    }

    for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) {
        for (command in listOf("/home BirchHouse", "/spawn")) {
            test("$mode $command runs once as the departing player after inventory restoration") {
                failOnUnsupportedMockBukkitOperation {
                    TttRoundFixture().use { f ->
                        val player = f.players.first()
                        player.isOp = mode == GameMode.CREATIVE
                        player.gameMode = mode
                        player.inventory.setItem(12, ItemStack.of(Material.ENDER_PEARL, 3))
                        val original = player.inventory.contents.map { it?.clone() }
                        val calls = f.recordTravel(player)
                        every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                        f.startReservation(EventMode.GUN_GAME)
                        val id = f.reservationMatchId()
                        f.players.forEach { f.arrive(it) shouldBe true }
                        f.advanceTime(1_000)
                        f.service.phase() shouldBe MatchPhase.ACTIVE
                        player.gameMode = mode
                        player.inventory.getItem(12)?.takeUnless { it.isEmpty } shouldBe null

                        for (other in listOf("/foo", "/spawnpoint")) {
                            f.paper.callEvent(PlayerCommandPreprocessEvent(player, other))
                            f.service.isParticipant(player.uniqueId) shouldBe true
                            f.escrow.pendingCount(id) shouldBe 4
                        }
                        f.paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe true
                        f.service.isParticipant(player.uniqueId) shouldBe false
                        f.service.isParticipant(f.players[1].uniqueId) shouldBe true
                        f.escrow.pendingCount(id) shouldBe 3
                        calls shouldBe emptyList()

                        f.paper.performTicks(2)
                        calls shouldBe listOf(TravelCall(player, command.drop(1), mode, original, false))
                        verify(exactly = 1) { f.network.finishTravel(player, PlayerRecovery(id, "spawn")) }
                        verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
                        verify(exactly = 0) { f.network.returnPlayer(player, any()) }
                    }
                }
            }
        }
    }

    for (command in listOf("/home", "/stuck", "/arcevents leave")) {
        test("remote $command returns to the host arrival point even if no subsequent teleport happens") {
            failOnUnsupportedMockBukkitOperation {
                TttRoundFixture(disposable = true).use { f ->
                    val player = f.players.first()
                    val hub = f.paper.addSimpleWorld("ordinary_hub")
                    val origin = org.bukkit.Location(hub, 40.5, 69.0, 62.5)
                    player.teleport(origin) shouldBe true
                    val calls = f.recordTravel(player)
                    every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                    f.startReservation(EventMode.GUN_GAME)
                    f.players.forEach { f.arrive(it) shouldBe true }
                    f.advanceTime(1_000)
                    f.service.withinArena(player.location) shouldBe true
                    if (command != "/arcevents leave") {
                        // Bukkit accepts /home even when HuskHomes reports that no home exists.
                        f.paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe true
                    } else f.service.leave(player)
                    f.paper.performTicks(2)
                    f.service.isParticipant(player.uniqueId) shouldBe false
                    player.location shouldBe origin
                    player.inventory.contents.filterNotNull() shouldBe emptyList()
                    calls.map { it.command } shouldBe when (command) {
                        "/home" -> listOf("home")
                        "/stuck" -> listOf("spawn")
                        else -> emptyList()
                    }
                }
            }
        }
    }

    test("a disposable host login in a released arena returns to normal spawn once") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { f ->
                val player = f.players.first() as PlayerMock
                every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                f.startReservation(EventMode.GUN_GAME)
                f.players.forEach { f.arrive(it) shouldBe true }
                f.advanceTime(1_000)
                f.service.withinArena(player.location) shouldBe true
                val mainWorld = f.paper.server.worlds.first()
                mainWorld.setSpawnLocation(105, 70, 5)
                val spawn = mainWorld.spawnLocation
                f.service.withinProtectedArena(spawn) shouldBe false
                player.disconnect() shouldBe true
                player.reconnect() shouldBe true
                f.paper.performTicks(3)
                f.service.isParticipant(player.uniqueId) shouldBe false
                player.location shouldBe spawn
                val elsewhere = org.bukkit.Location(mainWorld, 120.5, 70.0, 5.5)
                player.teleport(elsewhere) shouldBe true
                f.service.handleJoin(player)
                f.paper.performTicks(2)
                player.location shouldBe elsewhere
            }
        }
    }

    test("Paper places a saved arena login in the configured lobby before join, including repeated backend visits") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture(disposable = true).use { f ->
                val lobby = f.paper.addSimpleWorld("ordinary_lobby")
                lobby.setSpawnLocation(105, 70, 5)
                f.reloadRuntime { it.replace("mode: DISPOSABLE", "mode: DISPOSABLE\n  lobby-world: ordinary_lobby") }
                val arena = f.currentSettings().arenas.single { it.id == "fishing" }
                val point = arena.playerSpawn
                val world = requireNotNull(f.paper.server.getWorld(point.world))
                val island = org.bukkit.Location(world, point.x, point.y, point.z)
                f.service.withinProtectedArena(island) shouldBe true
                fun login(at: org.bukkit.Location): org.bukkit.Location {
                    val event = AsyncPlayerSpawnLocationEvent(mockk(relaxed = true), at.clone(), false)
                    f.service.arenaLogin.login(event)
                    return event.spawnLocation
                }
                repeat(2) {
                    val selected = login(island)
                    selected shouldBe lobby.spawnLocation
                    selected.add(4.0, 0.0, 0.0)
                }
                val outside = island.clone().apply { x = requireNotNull(arena.bounds).maximum.x + 1.0 }
                login(outside) shouldBe outside
                val ordinary = org.bukkit.Location(lobby, 140.5, 65.0, 7.0)
                login(ordinary) shouldBe ordinary
                f.service.arenaLogin.refresh(except = lobby)
                login(island) shouldBe island
                lobby.setSpawnLocation(120, 71, 8)
                f.service.arenaLogin.refresh()
                login(island) shouldBe lobby.spawnLocation
                world.setSpawnLocation(outside.blockX + 5, 65, outside.blockZ)
                f.reloadRuntime { it.replace("lobby-world: ordinary_lobby", "lobby-world: ${world.name}") }
                login(island) shouldBe world.spawnLocation
                world.setSpawnLocation(island.blockX, island.blockY, island.blockZ)
                f.service.arenaLogin.refresh()
                login(island) shouldBe island
            }
        }
    }

    for (outcome in listOf("available", "cancelled", "already moved")) {
        test("orphaned login prefers the configured lobby and guards a rejected return ($outcome)") {
            failOnUnsupportedMockBukkitOperation {
                TttRoundFixture(disposable = true).use { f ->
                    val player = f.players.first() as PlayerMock
                    val lobby = f.paper.addSimpleWorld("ordinary_lobby")
                    lobby.setSpawnLocation(105, 70, 5)
                    f.reloadRuntime { it.replace("mode: DISPOSABLE", "mode: DISPOSABLE\n  lobby-world: ordinary_lobby") }
                    val calls = f.recordTravel(player)
                    every { f.network.completeReservation(any(), any()) } returns CompletableFuture.completedFuture(Unit)
                    f.startReservation(EventMode.GUN_GAME)
                    f.players.forEach { f.arrive(it) shouldBe true }
                    f.advanceTime(1_000)
                    f.service.withinArena(player.location) shouldBe true
                    player.disconnect() shouldBe true
                    var attempts = 0
                    f.paper.server.pluginManager.registerEvents(object : Listener {
                        @EventHandler
                        fun onTeleport(event: PlayerTeleportEvent) {
                            if (event.player !== player || event.to != lobby.spawnLocation) return
                            attempts++
                            if (outcome != "available") event.isCancelled = true
                        }
                    }, f.paper.createSimplePlugin("LobbyTeleportProbe"))
                    player.reconnect() shouldBe true
                    f.paper.performTicks(2)
                    if (outcome == "already moved") player.teleport(org.bukkit.Location(lobby, 140.5, 65.0, 7.0)) shouldBe true
                    f.paper.performTicks(25)
                    f.service.isParticipant(player.uniqueId) shouldBe false
                    attempts shouldBe 1
                    if (outcome == "available") player.location shouldBe lobby.spawnLocation
                    calls.map { it.command } shouldBe if (outcome == "cancelled") listOf("spawn") else emptyList()
                    calls.all { it.sender === player && !it.stillInEvent } shouldBe true
                }
            }
        }
    }

    for (command in listOf("/arcevents leave", "/home BirchHouse", "/spawn")) {
        test("$command during the arrival commit waits for recovery and releases the reservation") {
            failOnUnsupportedMockBukkitOperation {
                val commit = CompletableFuture<Unit>()
                TttRoundFixture(escrowWork = delayedCommit(commit)).use { f ->
                    val player = f.players.first()
                    val original = player.inventory.contents.map { it?.clone() }
                    val calls = f.recordTravel(player)
                    f.paper.server.pluginManager.registerEvents(
                        EventStateProtection { f.escrow.isLocked(it.uniqueId) }, f.paper.createSimplePlugin("TravelProtection"),
                    )
                    f.startReservation()
                    val batch = requireNotNull(f.service.currentReservation())
                    val arrival = f.service.onArrivalAsync(batch.entries.first())
                    arrival.isDone shouldBe false
                    f.service.isParticipant(player.uniqueId) shouldBe false
                    f.escrow.isLocked(player.uniqueId) shouldBe true
                    f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/foo")).isCancelled shouldBe true
                    f.paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe true
                    f.paper.performTicks(2)
                    arrival.isDone shouldBe false
                    f.escrow.isLocked(player.uniqueId) shouldBe true
                    f.paper.playerDataSaveCount(player) shouldBe 0
                    calls shouldBe emptyList()
                    verify(exactly = 0) { f.network.finishTravel(player, any()) }
                    verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }

                    commit.complete(Unit)
                    arrival.isDone shouldBe true
                    arrival.join() shouldBe true
                    f.paper.performTicks(2)
                    f.assertOriginalPlayerStateRestored(listOf(player))
                    f.service.currentReservation() shouldBe null
                    f.arenaPool.active() shouldBe null
                    f.service.isParticipant(player.uniqueId) shouldBe false
                    f.escrow.isLocked(player.uniqueId) shouldBe false
                    f.escrow.pendingCount() shouldBe 0
                    val recovery = PlayerRecovery(batch.matchId, "spawn")
                    if (command == "/arcevents leave") {
                        calls shouldBe emptyList()
                        verify(exactly = 1) { f.network.returnRecoveredPlayer(player, recovery) }
                        verify(exactly = 0) { f.network.finishTravel(player, any()) }
                    } else {
                        calls shouldBe listOf(TravelCall(player, command.drop(1), GameMode.SURVIVAL, original, false))
                        verify(exactly = 1) { f.network.finishTravel(player, recovery) }
                        verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
                    }
                    verify(exactly = 0) { f.network.returnPlayer(player, any()) }
                    verify(exactly = 0) { f.network.cancelPendingTransfer(player) }
                }
            }
        }
    }

    test("a failed restore delays home until recovery succeeds") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val player = f.players.first()
                val calls = f.recordTravel(player)
                f.startReservation()
                f.arrive(player) shouldBe true
                f.rejectRecovery = true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home Mine")).isCancelled shouldBe true
                f.paper.performTicks(2)
                calls shouldBe emptyList()
                f.escrow.pendingCount() shouldBe 1
                verify(exactly = 0) { f.network.finishTravel(player, any()) }
                f.rejectRecovery = false
                f.paper.performTicks(21)
                f.escrow.pendingCount() shouldBe 0
                calls.single().command shouldBe "home Mine"
                calls.single().stillInEvent shouldBe false
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("a new match started on the same tick cannot inherit the old spawn command") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val player = f.players.first()
                val calls = f.recordTravel(player)
                f.startReservation()
                f.arrive(player) shouldBe true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/spawn")).isCancelled shouldBe true
                f.arenaPool.active() shouldBe null
                f.startReservation()
                f.arrive(player) shouldBe true
                f.paper.performTicks(2)
                calls shouldBe emptyList()
                f.service.isParticipant(player.uniqueId) shouldBe true
                f.escrow.pendingPlayers(f.reservationMatchId()) shouldBe setOf(player.uniqueId)
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }

    test("a quit and immediate reconnect cannot replay the previous connection travel") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val player = f.players.first() as PlayerMock
                val calls = f.recordTravel(player)
                f.startReservation()
                f.arrive(player) shouldBe true
                f.paper.callEvent(PlayerCommandPreprocessEvent(player, "/home Mine")).isCancelled shouldBe true
                f.escrow.pendingCount() shouldBe 0
                player.disconnect() shouldBe true
                player.reconnect() shouldBe true
                f.paper.performTicks(2)
                calls shouldBe emptyList()
                f.service.isParticipant(player.uniqueId) shouldBe false
                verify(exactly = 0) { f.network.returnRecoveredPlayer(player, any()) }
            }
        }
    }
})

internal fun queuedMainWork(main: ArrayDeque<() -> Unit>) =
    object : EventWork by delayedCommit(CompletableFuture.completedFuture(Unit)) {
        override fun <T> onMain(action: () -> T): CompletableFuture<T> {
            val turn = CompletableFuture<Unit>()
            main.addLast { turn.complete(Unit) }
            return turn.thenApply { action() }
        }
    }

private fun delayedCommit(gate: CompletableFuture<Unit>) = object : EventWork {
    override fun <T> compute(action: () -> T) = gate.thenApply { action() }
    override fun <T> onMain(action: () -> T) = CompletableFuture.completedFuture(Unit).thenApply { action() }
    override fun capture(isCurrent: () -> Boolean, step: () -> Boolean): CompletableFuture<Unit> = onMain {
        do {
            check(isCurrent())
        } while (!step())
    }
    override fun isCurrent() = true
}

private data class TravelCall(
    val sender: CommandSender,
    val command: String,
    val mode: GameMode,
    val inventory: List<ItemStack?>,
    val stillInEvent: Boolean,
)

private fun TttRoundFixture.recordTravel(player: Player): List<TravelCall> {
    val calls = mutableListOf<TravelCall>()
    val plugin = paper.createSimplePlugin("TravelProbe")
    for (name in listOf("home", "spawn")) {
        val command = PluginCommandUtils.createPluginCommand(name, plugin)
        command.setExecutor { sender, _, label, args ->
            calls += TravelCall(sender, (listOf(label) + args).joinToString(" "), player.gameMode,
                player.inventory.contents.map { it?.clone() }, service.isParticipant(player.uniqueId) || service.escrowPending(player.uniqueId))
            true
        }
        paper.server.commandMap.register("travelprobe", command) shouldBe true
    }
    return calls
}
