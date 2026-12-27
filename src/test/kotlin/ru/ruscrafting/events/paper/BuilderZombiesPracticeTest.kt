package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Sign
import org.bukkit.block.data.type.Slab
import org.bukkit.block.sign.Side
import org.bukkit.command.PluginCommandUtils
import org.bukkit.entity.Entity
import org.bukkit.entity.Zombie
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.playerstate.NativePaperItemStackBinaryCodec
import ru.arc.paper.playerstate.PaperItemStackBinaryCodec
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ZombiesDifficulty
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

class BuilderZombiesPracticeTest : FunSpec({
    test("the start sign anchors the party even if the host is flying above the far side of the map") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val world = f.builderSite()
                val air = Location(world, 58.458, 79.896663, -35.522, 31f, -23f)
                val original = air.clone()
                val area = requireNotNull(BuilderZombiesArea.create(world, 1))
                area.anchor shouldBe Location(world, -80.5, 70.0, -32.5, -90f, 0f)
                air shouldBe original
                // This point is now on the falling arc outside the balcony. It is not a rally point.
                area.contains(air) shouldBe true
                area.atDefensePoint(air) shouldBe false
                val far = air.clone().apply { x = 25.5 }
                area.contains(far) shouldBe false
                area.canEnter(far) shouldBe true
                area.canEnter(air) shouldBe true
                world.getBlockAt(58, 69, -36).type shouldBe Material.GRASS_BLOCK
            }
        }
    }

    test("actors round the wreck over the half slab and the entrance fails closed if the path or sign disappears") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val world = f.builderSite()
                val area = requireNotNull(BuilderZombiesArea.create(world, 1))
                val target = area.anchor
                // Joining at the sign only requires the entrance. No yard chunks, no supply flight.
                area.dropLocations() shouldBe emptyList()
                for (entry in area.spawnLocations(listOf(target))) {
                    var position = entry
                    var crossed = false
                    repeat(130) {
                        position = area.routePoint(position, 1) ?: return@repeat
                        if (position.blockX == -80 && position.blockZ == -29 && position.y == 70.5) crossed = true
                    }
                    crossed shouldBe true
                    (position.distance(target) <= 1.45) shouldBe true
                }
                val bridge = world.getBlockAt(-80, 70, -29)
                bridge.type shouldBe Material.COBBLESTONE_SLAB
                val saved = bridge.blockData
                bridge.type = Material.FIRE
                area.ready() shouldBe false
                bridge.type shouldBe Material.FIRE
                bridge.blockData = saved
                area.ready() shouldBe true
                val marker = world.getBlockAt(-80, 70, -33)
                marker.type = Material.AIR
                area.ready() shouldBe false
                BuilderZombiesArea.create(world, 1) shouldBe null
                marker.type shouldBe Material.AIR
            }
        }
    }

    test("a leave while the tunnel is loading invalidates only this attempt and never captures the player") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                val player = f.players.first()
                player.isOp = true
                val home = Location(f.builderSite(), 58.5, 70.0, -35.5)
                player.teleport(home) shouldBe true
                val waiting = CompletableFuture<QueueEntry?>()
                every { f.network.queueEntry(any()) } returns waiting
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    val request = f.service.startZombiesPractice(player, ZombiesDifficulty.EASY)
                    request.isDone shouldBe false
                    f.service.leave(player)
                    waiting.complete(null)
                    request.join() shouldBe DebugMutationResult.PRECONDITION_FAILED
                    f.service.escrowPending(player.uniqueId) shouldBe false
                    f.service.matchState().first shouldBe null
                    player.location shouldBe home
                    f.service.startZombiesPractice(player, ZombiesDifficulty.EASY).join() shouldBe DebugMutationResult.APPLIED
                    player.location shouldBe Location(home.world, -80.5, 70.0, -32.5, -90f, 0f)
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("Spawn starts three players across worlds after the last click and restores each origin independently") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val world = f.builderSite()
                val roster = f.players.take(3).map { it as PlayerMock }
                val admin = roster.first()
                val guests = roster.drop(1)
                admin.isOp = true
                val originWorlds = listOf(f.paper.addSimpleWorld("rc_lobby"), world, f.paper.addSimpleWorld("rc_other"))
                roster.forEachIndexed { index, player ->
                    player.teleport(Location(originWorlds[index], 58.15 - index * 47, 70.0, -35.35)) shouldBe true
                }
                val original = roster.associateWith { it.location to it.inventory.contents.map { item -> item?.clone() } }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    val hidden = f.players.last()
                    admin.hidePlayer(f.paper.createSimplePlugin("HiddenPlayers"), hidden)
                    f.service.builderZombiesGuestNames(admin).toSet() shouldBe guests.map { it.name }.toSet()
                    f.service.builderZombiesGuestNames(guests.first()) shouldBe emptyList()
                    val start = f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, guests)
                    val token = guests.first().invitationToken("accept")
                    guests.last().invitationToken("accept") shouldBe token
                    f.service.answerBuilderInvitation(hidden, token, accepted = true)
                    f.service.answerBuilderInvitation(guests.first(), token, accepted = true)
                    start.isDone shouldBe false
                    roster.forEach {
                        it.location shouldBe original.getValue(it).first
                        f.service.escrowPending(it.uniqueId) shouldBe false
                    }
                    f.service.answerBuilderInvitation(guests.last(), token, accepted = true)
                    start.getNow(null) shouldBe DebugMutationResult.APPLIED
                    roster.map { it.location }.toSet() shouldBe (0..2).map { Location(world, -80.5, 70.0, -32.5 + it, -90f, 0f) }.toSet()
                    f.service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
                    roster.forEach {
                        it.gameMode shouldBe GameMode.ADVENTURE
                        it.inventory.heldItemSlot shouldBe 0
                        it.inventory.getItem(0)?.isEmpty shouldBe false
                        it.inventory.getItem(1) shouldBe null
                        it.inventory.getItem(4) shouldBe null
                        (requireNotNull(it.inventory.getItem(9)).amount > 0) shouldBe true
                    }
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, guests).getNow(null) shouldBe DebugMutationResult.BUSY
                    val advanced = Location(world, -79.5, 70.0, -32.5, -90f, 0f)
                    admin.teleport(advanced) shouldBe true
                    f.advanceTime(16_000)
                    f.service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
                    admin.location shouldBe advanced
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

    test("expired and declined invitations cannot open a newer practice; ready remains available outside builder_flat") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn").replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]") }
                f.builderSite()
                val admin = f.players.first().apply { isOp = true }
                val guest = f.players[1] as PlayerMock
                val home = f.paper.addSimpleWorld("rc_guest_home").spawnLocation
                guest.teleport(home) shouldBe true
                val items = guest.inventory.contents.map { it?.clone() }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                f.paper.performTicks(2)
                try {
                    fun start() = f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, listOf(guest))
                    val expired = start()
                    val oldToken = guest.invitationToken("accept")
                    f.advanceTime(31_000)
                    f.service.answerBuilderInvitation(guest, oldToken, accepted = true)
                    expired.getNow(null) shouldBe DebugMutationResult.GUEST_INVITE_EXPIRED

                    val declined = start()
                    val newToken = guest.invitationToken("decline")
                    f.service.answerBuilderInvitation(guest, oldToken, accepted = true)
                    declined.isDone shouldBe false
                    f.service.answerBuilderInvitation(guest, newToken, accepted = false)
                    declined.getNow(null) shouldBe DebugMutationResult.GUEST_INVITE_CANCELLED

                    val stopped = start()
                    guest.invitationToken("accept")
                    f.service.stopByAdmin() shouldBe AdminStopResult.RESERVATION
                    stopped.getNow(null) shouldBe DebugMutationResult.GUEST_INVITE_CANCELLED

                    val left = start()
                    val leftToken = guest.invitationToken("accept")
                    guest.disconnect() shouldBe true
                    left.getNow(null) shouldBe DebugMutationResult.GUEST_INVITE_CANCELLED
                    guest.reconnect() shouldBe true
                    f.paper.performTicks(2)
                    f.service.answerBuilderInvitation(guest, leftToken, accepted = true)
                    f.service.matchState().first shouldBe null
                    f.service.escrowPending(guest.uniqueId) shouldBe false
                    guest.location shouldBe home
                    guest.inventory.contents.toList() shouldBe items

                    f.service.toggleBuilderZombiesReady(guest)
                    start().getNow(null) shouldBe DebugMutationResult.APPLIED
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("a rejected cross-world teleport rolls back the whole committed starting roster") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn").replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]") }
                val arena = f.builderSite()
                val admin = f.players.first().apply { isOp = true }
                val guest = f.players[1]
                val roster = listOf(admin, guest)
                val originals = roster.associateWith { it.location to it.inventory.contents.map { item -> item?.clone() } }
                f.paper.server.pluginManager.registerEvents(object : Listener {
                    @EventHandler
                    fun rejectGuest(event: PlayerTeleportEvent) {
                        if (event.player === guest && event.to.world === arena) {
                            roster.all { f.service.escrowPending(it.uniqueId) } shouldBe true
                            admin.world shouldBe arena
                            event.isCancelled = true
                        }
                    }
                }, f.paper.createSimplePlugin("RejectedArrival"))
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                f.paper.performTicks(2)
                try {
                    f.service.toggleBuilderZombiesReady(guest)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, listOf(guest)).getNow(null) shouldBe DebugMutationResult.INTERNAL_ERROR
                    f.paper.performTicks(4)
                    roster.forEach {
                        it.location shouldBe originals.getValue(it).first
                        it.inventory.contents.toList() shouldBe originals.getValue(it).second
                        f.service.isParticipant(it.uniqueId) shouldBe false
                        f.service.escrowPending(it.uniqueId) shouldBe false
                    }
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("a guest whose login was redirected still recovers their original world from the practice journal") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn").replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]") }
                val arena = f.builderSite()
                val admin = f.players.first().apply { isOp = true }
                val guest = f.players[1] as PlayerMock
                val home = Location(f.paper.addSimpleWorld("rc_guest_home"), 17.5, 70.0, -33.5, 31f, -23f)
                guest.teleport(home) shouldBe true
                val original = guest.inventory.contents.map { it?.clone() }
                val redirected = f.paper.addSimpleWorld("rc_login_lobby").spawnLocation
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                f.paper.performTicks(2)
                try {
                    f.service.toggleBuilderZombiesReady(guest)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, listOf(guest)).getNow(null) shouldBe DebugMutationResult.APPLIED
                    guest.world shouldBe arena
                    guest.disconnect() shouldBe true
                    f.service.escrowPending(guest.uniqueId) shouldBe true
                    guest.reconnect() shouldBe true
                    guest.setLocation(redirected)
                    f.paper.performTicks(4)
                    guest.location shouldBe home
                    guest.inventory.contents.toList() shouldBe original
                    f.service.escrowPending(guest.uniqueId) shouldBe false
                    f.service.isParticipant(guest.uniqueId) shouldBe false
                    f.service.isParticipant(admin.uniqueId) shouldBe true
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("an actual world exit or a missed same-world move releases only the escaped Spawn guest") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val world = f.builderSite()
                val spawn = f.paper.addSimpleWorld("rc_origin_spawn").spawnLocation
                val admin = f.players.first()
                admin.isOp = true
                val guests = f.players.drop(1).take(2).map { it as PlayerMock }
                guests.last().gameMode = GameMode.CREATIVE
                (guests + admin).forEach { it.teleport(Location(world, 58.5, 70.0, -35.5)) shouldBe true }
                val originals = guests.map { it.inventory.contents.map { item -> item?.clone() } }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    guests.forEach(f.service::toggleBuilderZombiesReady)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, guests).join() shouldBe DebugMutationResult.APPLIED
                    f.advanceTime(16_000)
                    fun checkItems(player: PlayerMock, blocked: Boolean) {
                        val item = player.world.dropItem(player.location, ItemStack.of(Material.DIRT))
                        f.paper.callEvent(PlayerDropItemEvent(player, item)).isCancelled shouldBe blocked
                        f.paper.callEvent(EntityPickupItemEvent(player, item, 0)).isCancelled shouldBe blocked
                    }
                    val first = guests.first()
                    checkItems(first, true)
                    first.teleport(spawn, org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.ENDER_PEARL) shouldBe false
                    f.paper.performTicks(2)
                    f.service.isParticipant(first.uniqueId) shouldBe true
                    first.setLocation(spawn)
                    f.paper.callEvent(PlayerChangedWorldEvent(first, world))
                    f.paper.performTicks(2)
                    f.service.isParticipant(first.uniqueId) shouldBe false
                    f.service.escrowPending(first.uniqueId) shouldBe false
                    first.location shouldBe spawn
                    first.inventory.contents.toList() shouldBe originals.first()
                    checkItems(first, false)
                    val second = guests.last()
                    checkItems(second, true)
                    val outside = Location(world, 80.5, 70.0, -35.5)
                    second.setLocation(outside)
                    f.paper.performTicks(21)
                    f.service.isParticipant(second.uniqueId) shouldBe false
                    second.gameMode shouldBe GameMode.CREATIVE
                    second.inventory.contents.toList() shouldBe originals.last()
                    checkItems(second, false)
                    f.service.isParticipant(admin.uniqueId) shouldBe true
                    f.service.arcadeSnapshot()?.phase shouldBe MatchPhase.ACTIVE
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("unreadable event inventory never traps a guest or overwrites later items on restart") {
        failOnUnsupportedMockBukkitOperation {
            var broken = false
            val codec = PaperPlayerStateCodec(object : PaperItemStackBinaryCodec by NativePaperItemStackBinaryCodec {
                override fun decodeItems(payload: ByteArray): List<ItemStack?> {
                    check(!broken) { "Injected native item failure" }
                    return NativePaperItemStackBinaryCodec.decodeItems(payload)
                }
            })
            TttRoundFixture(stateCodec = codec).use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val world = f.builderSite()
                val spawn = f.paper.addSimpleWorld("rc_origin_spawn").spawnLocation
                val admin = f.players.first()
                val guest = f.players[1] as PlayerMock
                admin.isOp = true
                listOf(admin, guest).forEach { it.teleport(Location(world, 58.5, 70.0, -35.5)) shouldBe true }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    f.service.toggleBuilderZombiesReady(guest)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY, listOf(guest)).join() shouldBe DebugMutationResult.APPLIED
                    val match = requireNotNull(f.service.arcadeSnapshot()).matchId
                    f.paper.server.pluginManager.registerEvents(
                        EventStateProtection { f.service.pendingExit(it.uniqueId) },
                        f.paper.createSimplePlugin("ExitGuard"),
                    )
                    guest.inventory.setItem(3, f.items.arcadeKnife(guest, match.toString()))
                    guest.inventory.setItem(5, ItemStack.of(Material.STONE, 2))
                    broken = true
                    guest.setLocation(spawn)
                    f.paper.callEvent(PlayerChangedWorldEvent(guest, world))
                    f.paper.performTicks(3)
                    f.service.isParticipant(guest.uniqueId) shouldBe false
                    f.service.pendingExit(guest.uniqueId) shouldBe false
                    f.service.escrowPending(guest.uniqueId) shouldBe false
                    guest.gameMode shouldBe GameMode.SURVIVAL
                    guest.location shouldBe spawn
                    guest.inventory.getItem(3)?.takeUnless { it.isEmpty } shouldBe null
                    guest.inventory.getItem(5) shouldBe ItemStack.of(Material.STONE, 2)
                    val item = guest.world.dropItem(spawn, ItemStack.of(Material.DIRT))
                    f.paper.callEvent(PlayerDropItemEvent(guest, item)).isCancelled shouldBe false
                    f.paper.callEvent(EntityPickupItemEvent(guest, item, 0)).isCancelled shouldBe false
                    f.escrow.pendingPlayers(match) shouldBe setOf(admin.uniqueId)
                    val archive = f.manualArchive(match, guest.uniqueId)
                    val record = com.google.gson.Gson().fromJson(Files.readString(archive), RecoveryBatch::class.java)
                    broken = false
                    codec.decode(record.states.single().envelope).playerId shouldBe guest.uniqueId
                    guest.inventory.setItem(7, ItemStack.of(Material.APPLE, 4))
                    f.restartAfterCrash()
                    f.paper.performTicks(4)
                    guest.inventory.getItem(7) shouldBe ItemStack.of(Material.APPLE, 4)
                    f.service.escrowPending(guest.uniqueId) shouldBe false
                    f.service.escrowPending(admin.uniqueId) shouldBe false
                    Files.exists(archive) shouldBe true
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("the last survivor is released on acknowledgement before the next restoration tick") {
        failOnUnsupportedMockBukkitOperation {
            val main = ArrayDeque<() -> Unit>()
            val work = queuedMainWork(main)
            fun drain() { while (main.isNotEmpty()) main.removeFirst().invoke() }
            TttRoundFixture(escrowWork = work, serviceWork = work).use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val admin = f.players.first()
                admin.isOp = true
                val home = Location(f.builderSite(), 58.5, 70.0, -35.5)
                admin.teleport(home) shouldBe true
                val original = admin.inventory.contents.map { it?.clone() }
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    drain()
                    val start = f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY)
                    drain()
                    start.getNow(null) shouldBe DebugMutationResult.APPLIED
                    val id = requireNotNull(f.service.arcadeSnapshot()).matchId
                    f.service.leave(admin)
                    // Finish the exact journal acknowledgement, then let the roster tick win the next turn.
                    while (f.escrow.isLocked(admin.uniqueId)) main.removeFirst().invoke()
                    f.escrow.pendingCount(id) shouldBe 0
                    admin.location shouldBe home
                    f.paper.performTicks(22)
                    drain()
                    f.paper.performTicks(21)
                    drain()
                    admin.location shouldBe home
                    admin.inventory.contents.toList() shouldBe original
                    f.service.isParticipant(admin.uniqueId) shouldBe false
                    f.service.arcadeSnapshot() shouldBe null
                    Files.exists(f.manualArchive(id, admin.uniqueId)) shouldBe false
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("Spawn replays the local spawn once as the departing player after restoring their inventory") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("server-id: parkour", "server-id: spawn")
                    .replace("node-mode: HOST", "node-mode: RELAY")
                    .replace(Regex("""allowed-origins:\s+- parkour"""), "allowed-origins: [parkour, spawn]")
                }
                val admin = f.players.first()
                admin.isOp = true
                admin.gameMode = GameMode.CREATIVE
                val initial = Location(f.builderSite(), 58.5, 70.0, -35.5)
                admin.teleport(initial) shouldBe true
                val original = admin.inventory.contents.map { it?.clone() }
                val spawn = f.paper.addSimpleWorld("rc_origin_spawn").spawnLocation
                val cmi = PluginCommandUtils.createPluginCommand("cmi", f.paper.createSimplePlugin("CMI"))
                var calls = 0
                cmi.setExecutor { sender, _, _, args ->
                    calls++
                    sender shouldBe admin
                    args.toList() shouldBe listOf("spawn")
                    f.service.isParticipant(admin.uniqueId) shouldBe false
                    f.service.escrowPending(admin.uniqueId) shouldBe false
                    admin.gameMode shouldBe GameMode.CREATIVE
                    admin.inventory.contents.toList() shouldBe original
                    admin.teleport(spawn)
                }
                f.paper.server.commandMap.register("cmi", cmi) shouldBe true
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    f.service.useLocalPracticeSpawn(admin) shouldBe false
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY).join() shouldBe DebugMutationResult.APPLIED
                    f.paper.callEvent(PlayerCommandPreprocessEvent(admin, "/spawn")).isCancelled shouldBe true
                    f.paper.performTicks(4)
                    calls shouldBe 1
                    admin.location shouldBe spawn
                    f.service.useLocalPracticeSpawn(admin) shouldBe false
                } finally {
                    f.service.close()
                }
            }
        }
    }

    test("one white progress strip respects other owners and retires when leaving builder practice") {
        failOnUnsupportedMockBukkitOperation {
            TttRoundFixture().use { f ->
                f.reloadRuntime { it.replace("bossbar: false", "bossbar: true") }
                val admin = f.players.first()
                admin.isOp = true
                admin.teleport(Location(f.builderSite(), 58.5, 70.0, -35.5)) shouldBe true
                val other = BossBar.bossBar(Component.text("Other"), 1f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS)
                admin.showBossBar(other)
                every { f.network.queueEntry(any()) } returns CompletableFuture.completedFuture(null)
                f.service.start()
                try {
                    f.paper.performTicks(2)
                    f.service.startZombiesPractice(admin, ZombiesDifficulty.EASY).join() shouldBe DebugMutationResult.APPLIED
                    val strip = admin.activeBossBars().single { it !== other }
                    strip.color() shouldBe BossBar.Color.WHITE
                    strip.overlay() shouldBe BossBar.Overlay.PROGRESS
                    val text = PlainTextComponentSerializer.plainText().serialize(strip.name())
                    text.contains("🂠") shouldBe true
                    text.contains("🂡") shouldBe true
                    text.contains("·") shouldBe false
                    f.advanceTime(1_000)
                    (admin.activeBossBars().single { it !== other } === strip) shouldBe true
                    f.service.leave(admin)
                    f.paper.performTicks(3)
                    admin.activeBossBars().single() shouldBe other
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
                    admin.location shouldBe Location(location.world, -80.5, 70.0, -32.5, -90f, 0f)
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

private fun PlayerMock.invitationToken(action: String): String {
    val prefix = "/events zombies $action "
    val command = generateSequence(::nextComponentMessage)
        .flatMap { it.iterable(ComponentIteratorType.DEPTH_FIRST).asSequence() }
        .mapNotNull { (it.clickEvent()?.payload() as? ClickEvent.Payload.Text)?.value() }
        .first { it.startsWith(prefix) }
    return command.removePrefix(prefix)
}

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
    getBlockAt(58, 69, -36).type = Material.GRASS_BLOCK
    loadChunk(3, -3)
    for (x in -6..-4) for (z in -3..-2) loadChunk(x, z)
    // Surveyed entrance, x = -83..-55 and z = -38..-26. Obstacles outside the path are solid.
    val entrance = listOf(
        "#############################",
        "#!!.....rc............r......",
        "!!!!.#######..######....###.r",
        "#!!r.!#C##!...######....#C#..",
        "###..!!##..!..##.###.r..###.r",
        "##.S!!!...!!!...!.......###..",
        "##.!......!!!.c!!!!....c###c.",
        "##.!!.####.!c!#!!!!.....###..",
        "##...######!###!c!..r..r....#",
        "##.bt###C#######!...........#",
        "###...r.....!.c..r........r.#",
        "##.r......r............r.....",
        "#############################",
    )
    entrance.forEachIndexed { row, cells ->
        cells.forEachIndexed { col, cell ->
            val x = col - 83
            val z = row - 38
            getBlockAt(x, 69, z).type = if (cell == '!') Material.MAGMA_BLOCK else Material.BLACK_CONCRETE
            val feet = getBlockAt(x, 70, z)
            when (cell) {
                '.', '!' -> Unit
                'S' -> {
                    feet.type = Material.OAK_SIGN
                    val sign = feet.state as Sign
                    sign.getSide(Side.FRONT).line(0, Component.text("старт"))
                    check(sign.update(true, false))
                }
                'b', 't' -> feet.blockData = (Material.COBBLESTONE_SLAB.createBlockData() as Slab).apply {
                    type = if (cell == 'b') Slab.Type.BOTTOM else Slab.Type.TOP
                }
                'r' -> feet.type = Material.REDSTONE_WIRE
                else -> feet.type = Material.STONE
            }
        }
    }
}
