package ru.ruscrafting.events.paper

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import ru.arc.config.ConfigManager
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.network.BackendServerId
import ru.arc.paper.network.BackendTransferResult
import ru.arc.paper.network.BackendTransfer
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisOperations
import ru.arc.paper.redis.PaperRedisClient
import ru.arc.redis.ServerIdentity
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.network.EventNetworkMessage
import ru.ruscrafting.events.network.EventNetworkSignal
import ru.ruscrafting.events.network.HostNode
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.network.QueueState
import ru.ruscrafting.events.network.RedisEventNetworkRepository
import ru.ruscrafting.events.network.ReservationBatch
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class EventNetworkCoordinatorMockBukkitTest : FunSpec({
    test("shared firearm sound loads on startup propagates trusted invalidations and repairs missed messages") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.persistSound(FirearmSoundPreset.SHARP)
                fixture.start()
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.SHARP

                fixture.persistSound(FirearmSoundPreset.HEAVY)
                fixture.publishSoundChange("unknown")
                fixture.tick(2)
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.SHARP
                fixture.publishSoundChange("spawn")
                fixture.tick(2)
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY

                fixture.persistSound(FirearmSoundPreset.ECHO)
                fixture.coordinator.reconfigure()
                fixture.tick(2)
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.ECHO
            }
        }
    }

    test("firearm selection waits for durable completion and reads the authoritative value after reordered acknowledgements") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var controlled: ControlledFirearmSoundRedis
            EventNetworkCoordinatorFixture(repositoryRedis = { ControlledFirearmSoundRedis(it).also { value -> controlled = value } }).use { fixture ->
                fixture.start()
                controlled.delayWrites = true
                val first = fixture.coordinator.selectFirearmSound(FirearmSoundPreset.SHARP)
                controlled.awaitStoredWrite(0)
                val second = fixture.coordinator.selectFirearmSound(FirearmSoundPreset.HEAVY)
                controlled.awaitStoredWrite(1)
                first.isDone shouldBe false
                second.isDone shouldBe false
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.ORIGINAL
                controlled.writes[1].complete(Unit)
                second.join() shouldBe FirearmSoundPreset.HEAVY
                controlled.writes[0].complete(Unit)
                first.join() shouldBe FirearmSoundPreset.HEAVY
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY

                val failed = fixture.coordinator.selectFirearmSound(FirearmSoundPreset.ECHO)
                controlled.awaitStoredWrite(2)
                controlled.writes[2].completeExceptionally(IllegalStateException("Redis write failed"))
                failed.isCompletedExceptionally shouldBe true
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY
            }
        }
    }

    test("stale firearm refreshes and completions after close cannot overwrite the active sound") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var controlled: ControlledFirearmSoundRedis
            EventNetworkCoordinatorFixture(repositoryRedis = { ControlledFirearmSoundRedis(it).also { value -> controlled = value } }).use { fixture ->
                fixture.start()
                fixture.persistSound(FirearmSoundPreset.SHARP)
                controlled.delayReads = true
                fixture.coordinator.reconfigure()
                controlled.awaitReadCount(1)
                fixture.persistSound(FirearmSoundPreset.HEAVY)
                fixture.coordinator.reconfigure()
                controlled.awaitReadCount(2)
                controlled.completeRead(1)
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY
                controlled.completeRead(0)
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY

                val closedSelection = fixture.coordinator.selectFirearmSound(FirearmSoundPreset.ECHO)
                controlled.awaitReadCount(3)
                fixture.coordinator.close()
                controlled.completeRead(2)
                closedSelection.isCompletedExceptionally shouldBe true
                fixture.coordinator.firearmSoundPreset() shouldBe FirearmSoundPreset.HEAVY
            }
        }
    }

    test("an explicit local transfer check completes an orphaned match or an already pending return on a preserve host") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT
                for (alreadyReturning in listOf(false, true)) {
                    val player = fixture.addPlayer(if (alreadyReturning) "Returning" else "Orphaned")
                    val match = UUID.randomUUID()
                    fixture.seedMatched(player, match)
                    if (alreadyReturning) fixture.markReturnPending(player)
                    fixture.coordinator.resumeExistingRoute(player, requireNotNull(fixture.queueEntry(player)), retryOnHost = true)
                    fixture.tick(5)
                    val updated = requireNotNull(fixture.queueEntry(player))
                    updated.matchId shouldBe match.toString()
                    updated.state shouldBe QueueState.RETURN_PENDING
                    verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
                }
            }
        }
    }

    test("returning to the origin never forces a practice player back to the host") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("PracticeOrigin")
                val match = QueueEntry.newPracticeMatchId()
                fixture.seedMatched(player, match, "spawn")
                every { fixture.transfer.connect(player, BackendServerId.of("parkour")) } returns BackendTransferResult.SENT
                fixture.coordinator.handleJoin(player)
                fixture.tick(8)
                verify(exactly = 0) { fixture.transfer.connect(player, BackendServerId.of("parkour")) }
                fixture.queueEntry(player)?.state shouldBe QueueState.MATCHED
            }
        }
    }

    test("a fresh connection on the disposable host does not replay a private transfer") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT
                for (alreadyReturning in listOf(false, true)) {
                    val player = fixture.addPlayer(if (alreadyReturning) "PracticeReturn" else "PracticeMatch")
                    val match = QueueEntry.newPracticeMatchId()
                    fixture.seedMatched(player, match)
                    if (alreadyReturning) fixture.markReturnPending(player)
                    fixture.coordinator.handleJoin(player)
                    fixture.tick(8)
                    val entry = requireNotNull(fixture.queueEntry(player))
                    entry.practice shouldBe true
                    entry.state shouldBe QueueState.RETURN_PENDING
                    fixture.coordinator.resumeExistingRoute(player, entry, retryOnHost = true)
                    fixture.tick(8)
                    verify(exactly = 0) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
                }
            }
        }
    }

    test("disposable host preserves stale match routes for the origin without redirecting a later join") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DStale")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                fixture.coordinator.handleJoin(player)
                fixture.tick(4)
                requireNotNull(fixture.queueEntry(player)).state shouldBe QueueState.RETURN_PENDING

                // A subsequent unrelated backend join must not replay the old return transfer.
                fixture.coordinator.handleJoin(player)
                fixture.tick(4)
                requireNotNull(fixture.queueEntry(player)).let {
                    it.matchId shouldBe matchId.toString()
                    it.originServer shouldBe "spawn"
                    it.state shouldBe QueueState.RETURN_PENDING
                }
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("disposable host sends an explicit current recovery return") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DReturn")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                fixture.coordinator.returnRecoveredPlayer(player, PlayerRecovery(matchId, "spawn"))
                fixture.tick(4)

                requireNotNull(fixture.queueEntry(player)).let {
                    it.matchId shouldBe matchId.toString()
                    it.originServer shouldBe "spawn"
                    it.state shouldBe QueueState.RETURN_PENDING
                }
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
            }
        }
    }

    test("rapid disposable-host rejoin revokes a pending recovery return callback and retry") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DRapid")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                // Queue the async return callback, then model a new backend join before it runs.
                fixture.coordinator.returnRecoveredPlayer(player, PlayerRecovery(matchId, "spawn"))
                fixture.coordinator.handleJoin(player)
                fixture.tick(4)
                fixture.coordinator.reconfigure()
                fixture.tick(4)

                requireNotNull(fixture.queueEntry(player)).let {
                    it.matchId shouldBe matchId.toString()
                    it.originServer shouldBe "spawn"
                    it.state shouldBe QueueState.RETURN_PENDING
                }
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("disposable host acknowledges an exact return route when it is the origin") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DAck")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId, origin = "parkour")
                fixture.markReturnPending(player)

                fixture.coordinator.handleJoin(player)
                fixture.tick(4)

                fixture.queueEntry(player) shouldBe null
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("disposable host leaves an exact active match route alone") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var activeRoute: (QueueEntry) -> Boolean
            EventNetworkCoordinatorFixture(
                disposable = true,
                activeMatchParticipant = { entry -> activeRoute(entry) },
            ).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DActive")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                activeRoute = { entry -> entry.playerId == player.uniqueId.toString() && entry.matchId == matchId.toString() }
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                fixture.coordinator.handleJoin(player)
                fixture.tick(4)

                fixture.queueEntry(player)?.state shouldBe QueueState.MATCHED
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("disposable host converts an orphan arrival to a durable return without transferring") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true, onArrival = { false }).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DOrphan")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "parkour", origin = "spawn")
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                fixture.coordinator.handleJoin(player)
                fixture.tick(4)

                requireNotNull(fixture.queueEntry(player)).state shouldBe QueueState.RETURN_PENDING
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("disposable host ignores an old return message without a current recovery attempt") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DOldMsg")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                fixture.markReturnPending(player)
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                fixture.publishReturn(matchId, player, "spawn")
                fixture.tick(4)

                requireNotNull(fixture.queueEntry(player)).state shouldBe QueueState.RETURN_PENDING
                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("solo start on a relay resumes an old matched route without replacing escrow ownership") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("ReturningFisher")
                fixture.seedMatched(player, UUID.randomUUID())
                val before = fixture.queueEntry(player)
                every { fixture.transfer.connect(player, BackendServerId.of("parkour")) } returns BackendTransferResult.SENT

                repeat(2) {
                    fixture.await(fixture.coordinator.reserveNow(player, mode = EventMode.FISHING)) shouldBe ReservationStartResult.RECOVERY_PENDING
                }

                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("parkour")) }
                fixture.queueEntry(player) shouldBe before
                fixture.reservations shouldBe emptyList()
            }
        }
    }

    test("a failed recovery transfer preserves the old route and lets the solo player retry") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("RecoveryRetry")
                fixture.seedMatched(player, UUID.randomUUID())
                val before = fixture.queueEntry(player)
                every { fixture.transfer.connect(any(), any()) } returnsMany listOf(
                    BackendTransferResult.SEND_FAILED, BackendTransferResult.SENT,
                )

                fixture.await(fixture.coordinator.reserveNow(player, mode = EventMode.FISHING)) shouldBe ReservationStartResult.NETWORK_FAILURE
                fixture.queueEntry(player) shouldBe before
                fixture.await(fixture.coordinator.reserveNow(player, mode = EventMode.FISHING)) shouldBe ReservationStartResult.RECOVERY_PENDING
                fixture.queueEntry(player) shouldBe before
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("parkour")) }
                fixture.reservations shouldBe emptyList()
            }
        }
    }

    test("an unavailable new arena still routes a previous match through its owning host") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { fixture ->
                fixture.start() // This host only advertises Fishing.
                val player = fixture.addPlayer("OtherArena")
                fixture.seedMatched(player, UUID.randomUUID())
                val before = fixture.queueEntry(player)
                every { fixture.transfer.connect(player, BackendServerId.of("parkour")) } returns BackendTransferResult.SENT

                fixture.await(fixture.coordinator.reserveNow(player, mode = EventMode.TTT)) shouldBe ReservationStartResult.RECOVERY_PENDING
                fixture.advanceTime(5_000)
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("parkour")) }
                fixture.queueEntry(player) shouldBe before

                val fresh = fixture.addPlayer("FreshArena")
                fixture.await(fixture.coordinator.reserveNow(fresh, mode = EventMode.TTT)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                fixture.queueEntry(fresh) shouldBe null
            }
        }
    }

    test("fishing is restricted to its dedicated arena and never starts ownerless") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()

                fixture.coordinator.selectableArenaIds(EventMode.FISHING) shouldBe listOf("fishing")
                fixture.await(fixture.coordinator.reserveNow(mode = EventMode.FISHING)) shouldBe ReservationStartResult.NOT_OWNER
            }
        }
    }

    test("closed Zombies rejects stale solo, team and admin starts without creating or resuming a Parkour route") {
        failOnUnsupportedMockBukkitOperation {
            for (relay in listOf(true, false)) {
                EventNetworkCoordinatorFixture(
                    relay = relay, zombiesEnabled = false, combatArenas = if (relay) listOf("zombies") else listOf("test"),
                    advertisedModes = listOf(EventMode.ZOMBIES, EventMode.FISHING),
                ).use { f ->
                    f.start()
                    val player = f.addPlayer("ClosedZombies")
                    val network = f.coordinator
                    network.hostAvailable(EventMode.FISHING) shouldBe true
                    network.selectableArenaIds(EventMode.ZOMBIES) shouldBe emptyList()
                    f.await(network.join(player, EventMode.ZOMBIES)) shouldBe false
                    f.await(network.reserveZombiesSolo(player)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                    f.await(network.reserveNow(player, mode = EventMode.ZOMBIES)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                    f.queueEntry(player) shouldBe null
                    player.isOp = true
                    f.await(network.reservePractice(player, EventMode.ZOMBIES)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                    f.await(network.reserveNow(mode = EventMode.ZOMBIES)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                    if (relay) {
                        val late = f.addPlayer("DelayedZombie")
                        val oldMatch = UUID.randomUUID()
                        f.seedZombies(late, oldMatch)
                        f.queueEntry(late)?.state shouldBe QueueState.RESERVED
                        f.publishRoute(oldMatch, late, "parkour")
                        f.tick(5)
                        f.seedMatched(player, UUID.randomUUID())
                        val before = f.queueEntry(player)
                        f.await(network.reserveZombiesSolo(player)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                        f.await(network.reservePractice(player, EventMode.ZOMBIES)) shouldBe ReservationStartResult.ARENA_UNAVAILABLE
                        f.queueEntry(player) shouldBe before
                    } else {
                        f.queuePlayer(player, "survival")
                        f.publishSoloStart(player, "survival")
                        f.tick(5)
                        f.queueEntry(player)?.state shouldBe QueueState.QUEUED
                    }
                    f.reservations shouldBe emptyList()
                    verify(exactly = 0) { f.transfer.connect(any(), any()) }
                }
            }
        }
    }

    test("solo Zombies starts only the requester and repeated clicks keep queued peers untouched") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val peer = fixture.addPlayer("QueuedPeer")
                fixture.queuePlayer(peer)
                val peerBefore = fixture.queueEntry(peer)
                fixture.advanceTime(1)
                val requester = fixture.addPlayer("SoloZombies")

                fixture.await(fixture.coordinator.reserveZombiesSolo(requester)) shouldBe ReservationStartResult.STARTED
                fixture.await(fixture.coordinator.reserveZombiesSolo(requester)) shouldBe ReservationStartResult.RECOVERY_PENDING
                fixture.reservations.single().apply {
                    mode shouldBe EventMode.ZOMBIES
                    entries.map(QueueEntry::playerId) shouldBe listOf(requester.uniqueId.toString())
                }
                fixture.queueEntry(peer) shouldBe peerBefore
            }
        }
    }

    test("an admin starts a private match outside FIFO, and a repeated click keeps the same return route") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val peer = fixture.addPlayer("PublicPlayer")
                fixture.queuePlayer(peer)
                val before = fixture.queueEntry(peer)
                val tester = fixture.addPlayer("PrivateTester")
                fixture.await(fixture.coordinator.reservePractice(tester, EventMode.ZOMBIES)) shouldBe ReservationStartResult.NOT_OWNER
                fixture.queueEntry(tester) shouldBe null
                tester.isOp = true
                fixture.await(fixture.coordinator.reservePractice(tester, EventMode.ZOMBIES)) shouldBe ReservationStartResult.STARTED
                fixture.await(fixture.coordinator.reservePractice(tester, EventMode.ZOMBIES)) shouldBe ReservationStartResult.RECOVERY_PENDING
                fixture.reservations.single().apply {
                    practice shouldBe true
                    requesterId shouldBe tester.uniqueId
                    entries.map(QueueEntry::playerId) shouldBe listOf(tester.uniqueId.toString())
                }
                fixture.queueEntry(peer) shouldBe before
            }
        }
    }

    test("a relay practice request creates one private route from its authenticated origin") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val tester = UUID.randomUUID()
                val request = EventNetworkMessage.create(
                    EventNetworkSignal.START_REQUEST, nowMs = fixture.now(), destinationServer = "parkour",
                    requesterId = tester, adminBypass = true, mode = EventMode.GUN_GAME.id, practicePlayerName = "Tester",
                )
                fixture.publishMessage(request, "unknown")
                fixture.tick(3)
                fixture.queueEntry(tester) shouldBe null
                fixture.publishMessage(request.copy(eventId = UUID.randomUUID().toString()), "survival")
                fixture.tick(8)
                val batch = fixture.reservations.single()
                batch.practice shouldBe true
                batch.entries.single().originServer shouldBe "survival"
                batch.entries.single().playerId shouldBe tester.toString()
                batch.mode shouldBe EventMode.GUN_GAME
            }
        }
    }

    test("ordinary Zombies team starts retain the creator gate and consume the full roster") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val owner = fixture.addPlayer("ZombiesOwner")
                fixture.queuePlayer(owner)
                fixture.advanceTime(1)
                val teammate = fixture.addPlayer("ZombiesMember")

                fixture.await(fixture.coordinator.reserveNow(teammate, mode = EventMode.ZOMBIES)) shouldBe ReservationStartResult.NOT_OWNER
                fixture.reservations shouldBe emptyList()
                fixture.await(fixture.coordinator.reserveNow(owner, mode = EventMode.ZOMBIES)) shouldBe ReservationStartResult.STARTED
                fixture.reservations.single().entries.map(QueueEntry::playerId) shouldContainExactlyInAnyOrder
                    listOf(owner.uniqueId.toString(), teammate.uniqueId.toString())
            }
        }
    }

    test("solo requests bind the requester origin and ignore duplicate or stale messages") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val requester = fixture.addPlayer("RemoteSolo")
                val peer = fixture.addPlayer("RemotePeer")
                fixture.queuePlayer(peer, origin = "spawn")
                fixture.queuePlayer(requester, origin = "survival")
                val peerBefore = fixture.queueEntry(peer)
                fixture.publishSoloStart(requester, origin = "spawn")
                fixture.tick(5)
                fixture.reservations shouldBe emptyList()
                fixture.queueEntry(requester)?.state shouldBe QueueState.QUEUED

                fixture.publishSoloStart(requester, origin = "survival", ageMs = 10_001L)
                fixture.tick(5)
                fixture.reservations shouldBe emptyList()
                val request = fixture.publishSoloStart(requester, origin = "survival")
                fixture.tick(10)
                fixture.publishMessage(request, "survival")
                fixture.tick(5)
                fixture.reservations.size shouldBe 1
                fixture.reservations.single().entries.map(QueueEntry::playerId) shouldBe listOf(requester.uniqueId.toString())
                fixture.queueEntry(peer) shouldBe peerBefore
            }
        }
    }

    test("queue join completes with durable queued state and a matching queue control size") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("QueueJoin")
                fixture.await(fixture.coordinator.join(player)) shouldBe true
                fixture.coordinator.queueSize shouldBe 1
                fixture.await(fixture.coordinator.join(player)) shouldBe true
                fixture.coordinator.queueControl(player.uniqueId).get(5, TimeUnit.SECONDS).apply {
                    state shouldBe QueueState.QUEUED
                    ownerId shouldBe player.uniqueId
                    queueSize shouldBe 1
                }
                fixture.seedReserved(player, UUID.randomUUID(), "survival")
                fixture.await(fixture.coordinator.join(player)) shouldBe false
                fixture.reservations shouldBe emptyList()
            }
        }
    }

    test("queue join failure and a closed generation never report joined or start a session") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var redis: InMemoryRedis
            EventNetworkCoordinatorFixture(repositoryRedis = { it.also { value -> redis = value } }).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("FailedQueueJoin")
                redis.failOnSave = true
                fixture.await(fixture.coordinator.join(player)) shouldBe false
                redis.failOnSave = false
                fixture.queueEntry(player) shouldBe null
                fixture.coordinator.close()
                fixture.await(fixture.coordinator.join(player)) shouldBe false
                fixture.reservations shouldBe emptyList()
            }
        }
    }

    test("a failed authoritative refresh never completes queue admission as joined") {
        failOnUnsupportedMockBukkitOperation {
            var failRefresh = false
            EventNetworkCoordinatorFixture(repositoryRedis = { delegate ->
                object : RedisOperations by delegate {
                    override fun loadMap(key: String): CompletableFuture<Map<String, String>> =
                        if (failRefresh && key == RedisEventNetworkRepository.QUEUE_KEY) {
                            CompletableFuture.failedFuture(IllegalStateException("Queue refresh failed"))
                        } else delegate.loadMap(key)
                }
            }).use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("FailedRefresh")
                failRefresh = true

                fixture.await(fixture.coordinator.join(player)) shouldBe false
                fixture.queueEntry(player)?.state shouldBe QueueState.QUEUED
                fixture.reservations shouldBe emptyList()
            }
        }
    }

    test("queue join and solo continuations cannot cross a coordinator generation") {
        failOnUnsupportedMockBukkitOperation {
            for (solo in listOf(false, true)) {
                lateinit var controlled: ControlledQueueJoinRedis
                EventNetworkCoordinatorFixture(repositoryRedis = { ControlledQueueJoinRedis(it).also { value -> controlled = value } }).use { fixture ->
                    fixture.start()
                    val player = fixture.addPlayer("GenerationJoin")
                    controlled.delayWrites = true
                    val joining = if (solo) fixture.coordinator.reserveZombiesSolo(player) else fixture.coordinator.join(player)
                    controlled.stored.get(5, TimeUnit.SECONDS)
                    joining.isDone shouldBe false
                    fixture.coordinator.close()
                    fixture.start()
                    controlled.acknowledgement.complete(true)

                    fixture.await(joining) shouldBe if (solo) ReservationStartResult.NETWORK_FAILURE else false
                    fixture.reservations shouldBe emptyList()
                }
            }
        }
    }

    test("host availability follows the selected mode arena") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(combatArenas = emptyList()).use { fixture ->
                fixture.start()

                fixture.coordinator.hostAvailable(EventMode.TTT) shouldBe false
                fixture.coordinator.hostAvailable(EventMode.GUN_GAME) shouldBe false
                fixture.coordinator.hostAvailable(EventMode.BREACH) shouldBe false
                fixture.coordinator.hostAvailable(EventMode.FISHING) shouldBe true
                val player = fixture.addPlayer("UnavailableQueue")
                fixture.await(fixture.coordinator.join(player)) shouldBe false
                fixture.queueEntry(player) shouldBe null
            }
        }
    }

    test("host and relay offer the same mode maps and the host rejects a cross-mode remote request") {
        failOnUnsupportedMockBukkitOperation {
            val maps = listOf("deadwood", "inferno", "riot-in-prison", "ttt-minecraft-b5")
            for (relay in listOf(false, true)) {
                EventNetworkCoordinatorFixture(combatArenas = maps, relay = relay, advertisedModes = EventMode.entries).use { fixture ->
                    fixture.start()
                    fixture.coordinator.selectableArenaIds(EventMode.TTT) shouldBe listOf("inferno", "riot-in-prison", "ttt-minecraft-b5")
                    fixture.coordinator.selectableArenaIds(EventMode.GUN_GAME) shouldBe listOf("deadwood", "inferno", "ttt-minecraft-b5")
                    fixture.coordinator.defaultArenaId(EventMode.TTT) shouldBe "riot-in-prison"
                    fixture.coordinator.defaultArenaId(EventMode.GUN_GAME) shouldBe "deadwood"
                    fixture.coordinator.selectableArenaIds(EventMode.BREACH) shouldBe listOf("deadwood")
                    fixture.coordinator.defaultArenaId(EventMode.BREACH) shouldBe "deadwood"
                }
            }
            EventNetworkCoordinatorFixture(combatArenas = maps).use { fixture ->
                fixture.start()
                fixture.queueFourPlayers()
                fixture.await(fixture.coordinator.reserveNow(preferredArenaId = "riot-in-prison", mode = EventMode.GUN_GAME)) shouldBe
                    ReservationStartResult.ARENA_UNAVAILABLE

                val incompatible = EventNetworkMessage.create(EventNetworkSignal.START_REQUEST, fixture.now(),
                    destinationServer = "parkour", preferredArenaId = "riot-in-prison", mode = EventMode.GUN_GAME.id, adminBypass = true)
                fixture.publishMessage(incompatible, "spawn")
                fixture.startResult(incompatible) shouldBe ReservationStartResult.ARENA_UNAVAILABLE.name
                fixture.reservations shouldBe emptyList()

                val compatible = incompatible.copy(eventId = UUID.randomUUID().toString(), preferredArenaId = "deadwood")
                fixture.publishMessage(compatible, "spawn")
                fixture.startResult(compatible) shouldBe ReservationStartResult.STARTED.name
                fixture.reservations.single().preferredArenaId shouldBe "deadwood"
            }
        }
    }

    test("TTT intermission fills only free seats from the authorized FIFO and keeps a separate return batch") {
        failOnUnsupportedMockBukkitOperation {
            val session = UUID.randomUUID()
            EventNetworkCoordinatorFixture(matchState = { session to MatchPhase.INTERMISSION }, tttRefill = { TttRefill(session, "test", 1..2) }).use { f ->
                f.start()
                f.queueFourPlayers()
                f.advanceTime(100)
                f.coordinator.startUnavailable(EventMode.TTT) shouldBe null
                f.coordinator.startUnavailable(EventMode.GUN_GAME) shouldBe ReservationStartResult.BUSY
                val outsider = f.addPlayer("NotTheOwner")
                f.await(f.coordinator.reserveNow(outsider, mode = EventMode.TTT)) shouldBe ReservationStartResult.NOT_OWNER
                f.await(f.coordinator.reserveNow(mode = EventMode.TTT)) shouldBe ReservationStartResult.STARTED
                val batch = f.reservations.single()
                batch.continuingSessionId shouldBe session
                (batch.matchId == session) shouldBe false
                batch.entries.map { it.playerName } shouldBe listOf("Player1", "Player2")
                f.queueEntry(UUID.nameUUIDFromBytes("coordinator-3".toByteArray()))?.state shouldBe QueueState.QUEUED
            }
        }
    }

    test("only the authored Deadwood map with usable kits can advertise Breach") {
        failOnUnsupportedMockBukkitOperation {
            for ((template, weapons) in listOf("" to true, "deadwood-v1" to false)) {
                EventNetworkCoordinatorFixture(combatArenas = listOf("deadwood"), deadwoodTemplate = template,
                    weaponsEnabled = weapons).use { fixture ->
                    fixture.start()
                    fixture.coordinator.defaultArenaId(EventMode.BREACH) shouldBe null
                    fixture.coordinator.hostAvailable(EventMode.BREACH) shouldBe false
                    fixture.heartbeat().supports(EventMode.BREACH) shouldBe false
                    fixture.coordinator.defaultArenaId(EventMode.GUN_GAME) shouldBe "deadwood"
                }
            }
        }
    }

    test("host heartbeat and every mode reservation use their own player limits") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(combatArenas = listOf("test", "deadwood")).use { fixture ->
                fixture.start()
                fixture.heartbeat().apply {
                    capacity shouldBe 16
                    supportedModes shouldContainExactlyInAnyOrder EventMode.entries.map(EventMode::id)
                }
            }

            EventMode.entries.forEach { mode ->
                EventNetworkCoordinatorFixture(combatArenas = listOf("test", "deadwood")).use { fixture ->
                    fixture.start()
                    val requester = if (mode == EventMode.FISHING) fixture.addPlayer("FishingOwner") else null
                    fixture.queueFourPlayers()

                    fixture.await(fixture.coordinator.reserveNow(requester = requester, mode = mode)) shouldBe ReservationStartResult.STARTED
                    fixture.reservations.single().apply {
                        this.mode shouldBe mode
                        if (mode == EventMode.FISHING) {
                            entries.map { it.playerId } shouldBe listOf(requester!!.uniqueId.toString())
                            fixture.queueEntry(UUID.nameUUIDFromBytes("coordinator-1".toByteArray()))?.state shouldBe QueueState.QUEUED
                        } else {
                            entries.map { it.mode }.distinct() shouldBe listOf(mode.id)
                        }
                    }
                }
            }
        }
    }

    test("recovered player is not transferred until RETURN_PENDING is durable") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("Recovered")
                fixture.coordinator.returnRecoveredPlayer(player, PlayerRecovery(UUID.randomUUID(), "spawn"))
                fixture.tick(3)

                verify(exactly = 0) { fixture.transfer.connect(any(), any()) }
            }
        }
    }

    test("recovered player retries a failed return transfer while still online") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("RecoveredRetry")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                var transferCalls = 0
                every { fixture.transfer.connect(any(), any()) } answers {
                    transferCalls++
                    if (transferCalls == 1) BackendTransferResult.SEND_FAILED else BackendTransferResult.SENT
                }

                fixture.coordinator.returnRecoveredPlayer(player, PlayerRecovery(matchId, "spawn"))
                fixture.tick(3)
                transferCalls shouldBe 1

                fixture.coordinator.reconfigure()
                fixture.tick(3)
                transferCalls shouldBe 2
                fixture.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
            }
        }
    }

    test("a submitted return waits a full heartbeat across duplicate recovery signals and retries until departure") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("PendingReturn")
                val matchId = UUID.randomUUID()
                fixture.seedMatched(player, matchId)
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT

                val recovery = PlayerRecovery(matchId, "spawn")
                fixture.coordinator.returnRecoveredPlayer(player, recovery)
                fixture.tick(3)
                fixture.advanceTime(150)
                fixture.publishReturn(matchId, player, "spawn")
                fixture.coordinator.returnRecoveredPlayer(player, recovery)
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
                fixture.advanceTime(4_850)
                fixture.coordinator.reconfigure()
                fixture.tick(3)

                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
                fixture.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
                player.disconnect()
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("spawn")) }
            }
        }
    }

    test("reservation transfer retries while the player remains online") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("ReservationRetry")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "survival")
                var transferCalls = 0
                every { fixture.transfer.connect(any(), any()) } answers {
                    transferCalls++
                    if (transferCalls == 1) BackendTransferResult.SEND_FAILED else BackendTransferResult.SENT
                }

                fixture.publishRoute(matchId, player, "survival")
                fixture.tick(3)
                transferCalls shouldBe 1
                fixture.queueEntry(player)?.state shouldBe QueueState.RESERVED

                fixture.coordinator.reconfigure()
                fixture.tick(3)
                transferCalls shouldBe 2
                fixture.queueEntry(player)?.state shouldBe QueueState.RESERVED
            }
        }
    }

    test("stale reservation transfer retry is pruned before sending") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("StaleRetry")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "survival")
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SEND_FAILED

                fixture.publishRoute(matchId, player, "survival")
                fixture.tick(3)
                fixture.releaseReservation(player, matchId)
                fixture.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING

                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
            }
        }
    }

    test("a submitted reservation waits a full heartbeat across duplicate route messages and maintenance ticks") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("SubmittedRetry")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "survival", reservationMs = 30_000)
                every { fixture.transfer.connect(player, BackendServerId.of("survival")) } returns BackendTransferResult.SENT
                fixture.publishRoute(matchId, player, "survival")
                fixture.tick(3)

                fixture.advanceTime(150)
                fixture.publishRoute(matchId, player, "survival")
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.advanceTime(4_849)
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.advanceTime(1)
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.releaseReservation(player, matchId)
                fixture.coordinator.reconfigure()
                fixture.tick(3)
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
            }
        }
    }

    test("a replacement match can use the same connection and destination before the old transfer retry is due") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("NextMatch")
                val first = UUID.randomUUID()
                val next = UUID.randomUUID()
                every { fixture.transfer.connect(player, BackendServerId.of("survival")) } returns BackendTransferResult.SENT
                fixture.seedReserved(player, first, "survival")
                fixture.publishRoute(first, player, "survival")
                fixture.tick(3)
                fixture.releaseReservation(player, first)
                fixture.acknowledgeReturn(player, first) shouldBe true
                fixture.seedReserved(player, next, "survival")
                fixture.publishRoute(next, player, "survival")
                fixture.tick(3)
                verify(exactly = 2) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.queueEntry(player)?.matchId shouldBe next.toString()
            }
        }
    }

    test("a new backend join revokes the old connection's unsatisfied transfer retry") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("NextConnection")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "survival")
                every { fixture.transfer.connect(player, BackendServerId.of("survival")) } returns BackendTransferResult.SENT
                fixture.publishRoute(matchId, player, "survival")
                fixture.tick(3)
                fixture.coordinator.handleJoin(player)
                fixture.coordinator.reconfigure()
                fixture.tick(3)

                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
                fixture.queueEntry(player)?.state shouldBe QueueState.RESERVED
            }
        }
    }

    test("leave cancels an unclaimed reservation instead of recommending leave again") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("LeaveBeforeJoin")
                val matchId = UUID.randomUUID()
                f.seedReserved(player, matchId, "parkour", reservationMs = 30_000)
                f.coordinator.leave(player)
                f.tick(5)
                f.queueEntry(player) shouldBe null
                f.publishRoute(matchId, player, "parkour")
                f.tick(3)
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("leave on the original server acknowledges a missed return even without a new login") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("MissedReturn")
                f.seedMatched(player, UUID.randomUUID())
                f.markReturnPending(player)
                f.coordinator.leave(player)
                f.tick(5)
                f.queueEntry(player) shouldBe null
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("host reconciles orphaned matches without a player login and preserves a live participant") {
        failOnUnsupportedMockBukkitOperation {
            val live = UUID.randomUUID()
            EventNetworkCoordinatorFixture(disposable = true, activeMatchParticipant = { it.matchId == live.toString() }).use { f ->
                f.start()
                val player = f.addPlayer("Stale")
                val active = f.addPlayer("Playing")
                f.seedMatched(player, UUID.randomUUID())
                f.seedMatched(active, live)
                f.coordinator.reconfigure()
                f.tick(6)
                f.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
                f.queueEntry(active)?.state shouldBe QueueState.MATCHED
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("expedition entry clears a missed return on the origin but never skips a live match") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("Expedition")
                f.seedMatched(player, UUID.randomUUID())
                f.await(f.coordinator.queueStateForExpedition(player.uniqueId)) shouldBe QueueState.MATCHED
                f.markReturnPending(player)
                f.await(f.coordinator.queueStateForExpedition(player.uniqueId)) shouldBe null
                f.queueEntry(player) shouldBe null
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("a delayed route read cannot send a player after a home command") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var controlled: ControlledQueueJoinRedis
            EventNetworkCoordinatorFixture(relay = true, repositoryRedis = { ControlledQueueJoinRedis(it).also { gate -> controlled = gate } }).use { f ->
                f.start()
                val player = f.addPlayer("HomeRace")
                val match = UUID.randomUUID()
                f.seedReserved(player, match, "parkour", reservationMs = 45_000)
                controlled.delayNextRead = true
                f.publishRoute(match, player, "parkour")
                f.tick(4)
                controlled.readStarted.get(5, TimeUnit.SECONDS)
                f.coordinator.cancelPendingTransfer(player)
                f.tick(5)
                f.queueEntry(player) shouldBe null
                controlled.releaseRead.complete(Unit)
                f.tick(5)
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("a delayed claim cannot admit a player after leaving") {
        failOnUnsupportedMockBukkitOperation {
            lateinit var controlled: ControlledQueueJoinRedis
            var arrivals = 0
            EventNetworkCoordinatorFixture(onArrival = { arrivals++; true },
                repositoryRedis = { ControlledQueueJoinRedis(it).also { gate -> controlled = gate } }).use { f ->
                f.start()
                val player = f.addPlayer("ClaimRace")
                f.seedReserved(player, UUID.randomUUID(), "parkour", reservationMs = 45_000)
                controlled.delayWrites = true
                f.coordinator.handleJoin(player)
                controlled.stored.get(5, TimeUnit.SECONDS)
                f.coordinator.cancelPendingTransfer(player)
                controlled.delayWrites = false
                controlled.acknowledgement.complete(true)
                f.tick(5)
                f.coordinator.reconfigure()
                f.tick(5)
                arrivals shouldBe 0
                f.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
            }
        }
    }

    test("a failed transfer stops after one retry and releases the unclaimed seat") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("MissedHost")
                val match = UUID.randomUUID()
                f.seedReserved(player, match, "parkour", reservationMs = 45_000)
                every { f.transfer.connect(any(), any()) } returns BackendTransferResult.SENT
                f.publishRoute(match, player, "parkour")
                f.tick(3)
                repeat(4) { f.advanceTime(5000); f.coordinator.reconfigure(); f.tick(4) }
                f.queueEntry(player) shouldBe null
                verify(exactly = 2) { f.transfer.connect(player, BackendServerId.of("parkour")) }
            }
        }
    }

    test("return retries stop on the current connection without starting a new event") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(disposable = true).use { f ->
                f.start()
                val player = f.addPlayer("MissedOrigin")
                val match = UUID.randomUUID()
                f.seedMatched(player, match)
                every { f.transfer.connect(any(), any()) } returns BackendTransferResult.SEND_FAILED
                f.coordinator.returnRecoveredPlayer(player, PlayerRecovery(match, "spawn"))
                f.tick(3)
                repeat(4) { f.advanceTime(5000); f.coordinator.reconfigure(); f.tick(4) }
                f.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
                verify(exactly = 2) { f.transfer.connect(player, BackendServerId.of("spawn")) }
            }
        }
    }

    test("a home command cancels waiting before the route message and never replays a return") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("HomeNow")
                f.queuePlayer(player)
                f.coordinator.cancelPendingTransfer(player)
                f.tick(4)
                f.queueEntry(player) shouldBe null
                val match = UUID.randomUUID()
                f.seedReserved(player, match, "parkour", reservationMs = 45_000)
                f.coordinator.cancelPendingTransfer(player)
                f.tick(4)
                f.publishRoute(match, player, "parkour")
                f.tick(3)
                f.queueEntry(player) shouldBe null
                verify(exactly = 0) { f.transfer.connect(any(), any()) }
            }
        }
    }

    test("only parked private inventory can outlive a closed match without blocking the network") {
        failOnUnsupportedMockBukkitOperation {
            val parkedMatch = QueueEntry.newPracticeMatchId()
            EventNetworkCoordinatorFixture(disposable = true, recoveryPending = { true },
                parkedPractice = { it.matchId == parkedMatch.toString() }).use { f ->
                f.start()
                val parked = f.addPlayer("Parked")
                val locked = f.addPlayer("Locked")
                f.seedMatched(parked, parkedMatch)
                f.seedMatched(locked, QueueEntry.newPracticeMatchId())
                parked.disconnect()
                f.coordinator.reconfigure()
                f.tick(5)
                f.queueEntry(parked)?.state shouldBe QueueState.RETURN_PENDING
                f.queueEntry(locked)?.state shouldBe QueueState.MATCHED
            }
        }
    }

    test("a receipt from a different backend only closes the exact released match at the origin") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture(relay = true).use { f ->
                f.start()
                val player = f.addPlayer("Receipt")
                val match = UUID.randomUUID()
                fun receipt(id: UUID, server: String) {
                    f.publishMessage(EventNetworkMessage.create(EventNetworkSignal.RETURN_OBSERVED, f.now(), matchId = id,
                        playerId = player.uniqueId, destinationServer = "spawn"), server)
                    f.tick(3)
                }
                f.seedMatched(player, match)
                receipt(match, "survival")
                f.queueEntry(player)?.state shouldBe QueueState.MATCHED
                f.markReturnPending(player)
                receipt(UUID.randomUUID(), "survival")
                receipt(match, "unknown")
                f.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
                receipt(match, "survival")
                f.queueEntry(player) shouldBe null
            }
        }
    }

    test("expired reservation waits for the sent packet only until the next full heartbeat") {
        failOnUnsupportedMockBukkitOperation {
            EventNetworkCoordinatorFixture().use { fixture ->
                fixture.start()
                val player = fixture.addPlayer("DelayedTransfer")
                val matchId = UUID.randomUUID()
                fixture.seedReserved(player, matchId, "survival")
                every { fixture.transfer.connect(any(), any()) } returns BackendTransferResult.SENT
                fixture.publishRoute(matchId, player, "survival")
                fixture.tick(3)

                fixture.advanceTime(11L)
                fixture.coordinator.reconfigure()
                fixture.tick(5)

                fixture.queueEntry(player)?.state shouldBe QueueState.RETURN_PENDING
                fixture.advanceTime(5_001)
                fixture.coordinator.reconfigure()
                fixture.tick(5)
                fixture.queueEntry(player) shouldBe null
                verify(exactly = 1) { fixture.transfer.connect(player, BackendServerId.of("survival")) }
            }
        }
    }
})

private class EventNetworkCoordinatorFixture(
    private val combatArenas: List<String> = listOf("test"),
    deadwoodTemplate: String = "deadwood-v1",
    weaponsEnabled: Boolean = true,
    zombiesEnabled: Boolean = true,
    private val relay: Boolean = false,
    private val advertisedModes: List<EventMode> = listOf(EventMode.FISHING),
    private val disposable: Boolean = false,
    private val onArrival: (QueueEntry) -> Boolean = { true },
    private val activeMatchParticipant: (QueueEntry) -> Boolean = { false },
    private val recoveryPending: (UUID) -> Boolean = { false },
    private val parkedPractice: (QueueEntry) -> Boolean = { false },
    private val matchState: () -> Pair<UUID?, MatchPhase?> = { null to null },
    private val tttRefill: () -> TttRefill? = { null },
    repositoryRedis: (InMemoryRedis) -> RedisOperations = { it },
) : AutoCloseable {
    private val paper = MockBukkitTestRuntime.open()
    private val plugin = paper.createSimplePlugin("ArcEventsNetworkCoordinatorTest")
    private val dataRoot = Files.createTempDirectory("arcevents-network-coordinator-")
    private var nowMs = 1_787_730_000_000L
    private val redisStore = InMemoryRedis(ServerIdentity { "parkour" })
    private val repository = RedisEventNetworkRepository(repositoryRedis(redisStore))
    val reservations = mutableListOf<ReservationBatch>()
    val transfer = mockk<BackendTransfer>(relaxed = true)
    private val settings: ArcEventsConfig
    private val locale: ArcEventsLocale
    val coordinator: EventNetworkCoordinator

    init {
        PaperArcRuntime.installScheduling(plugin)
        ConfigManager.clear()
        ArcEventsConfig.mergeMissing(dataRoot)
        val configPath = dataRoot.resolve("config.yml")
        val baseConfig = if (relay) Files.readString(configPath).replace("server-id: parkour", "server-id: spawn")
            else Files.readString(configPath).replace("node-mode: RELAY", "node-mode: HOST")
        val layout = if (relay || "deadwood" !in combatArenas) "" else "\n" + """
            arenas:
              deadwood:
                enabled: true
                world: arcevents_test_deadwood
                template: '$deadwoodTemplate'
                lobby: '43.5,68,47.5'
                spectator: '18.5,72,19.5'
                minimum: '0,63,0'
                maximum: '88,102,87'
                spawns: ['43.5,68,47.5']
        """.trimIndent() + "\n"
        val configured = baseConfig.replace("weapons:\n  enabled: true", "weapons:\n  enabled: $weaponsEnabled")
            .replace("      world: arcevents_zombies_store", "      enabled: $zombiesEnabled\n      world: arcevents_zombies_store") + layout
        Files.writeString(configPath, if (disposable) configured.replace("mode: PRESERVE", "mode: DISPOSABLE") else configured)
        copyResource("lang/ru.yml")
        copyResource("lang/en.yml")
        settings = ArcEventsConfig.inspect(dataRoot)
        locale = ArcEventsLocale(dataRoot) { settings }
        coordinator = EventNetworkCoordinator(
            plugin = plugin,
            settings = { settings },
            locale = locale,
            repository = repository,
            redis = mockk<PaperRedisClient>(relaxed = true),
            transfer = transfer,
            debug = ArcEventsDebug({ true }) {},
            matchState = matchState,
            tttRefill = tttRefill,
            arenaReady = { true },
            readyArenaIds = { combatArenas + listOf("fishing", "zombies", "disasters") },
            onReservation = { batch -> reservations += batch; true },
            onArrival = onArrival,
            activeMatchParticipant = activeMatchParticipant,
            recoveryPending = recoveryPending,
            parkedPractice = parkedPractice,
            clock = { nowMs },
        )
    }

    fun start() {
        if (relay) {
            repository.openNodes({ true }, { true }, 60_000L, { nowMs }).use { presence ->
                presence.publish(HostNode("parkour", "HOST", true, true, null, null, 0, 16, nowMs,
                    combatArenas + "fishing", advertisedModes.map(EventMode::id))).join()
            }
        }
        coordinator.start()
        tick(3)
    }

    fun addPlayer(name: String) = paper.addPlayer(name)

    fun queuePlayer(player: org.bukkit.entity.Player, origin: String = settings.serverId) {
        repository.joinQueue(player.uniqueId, player.name, origin, nowMs, 60_000L).get(5, TimeUnit.SECONDS)
    }

    fun publishSoloStart(player: org.bukkit.entity.Player, origin: String, ageMs: Long = 0): EventNetworkMessage {
        val message = EventNetworkMessage.create(EventNetworkSignal.START_REQUEST, nowMs - ageMs,
            destinationServer = "parkour", requesterId = player.uniqueId, mode = EventMode.ZOMBIES.id, requesterOnly = true)
        publishMessage(message, origin)
        return message
    }

    fun publishMessage(message: EventNetworkMessage, origin: String) {
        redisStore.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, Gson().toJson(message), origin)
    }

    fun startResult(request: EventNetworkMessage): String? {
        repeat(100) {
            val reply = redisStore.getPublishedMessages().asSequence().map { Gson().fromJson(it.message, EventNetworkMessage::class.java) }
                .firstOrNull { it.signal == EventNetworkSignal.START_RESULT && it.replyTo == request.eventId }
            if (reply != null) return reply.startResult
            tick(1)
        }
        error("Timed out waiting for host start reply")
    }

    fun tick(count: Int) {
        repeat(count) {
            paper.performTicks(1)
            Thread.sleep(2L)
        }
    }

    fun advanceTime(deltaMs: Long) {
        nowMs += deltaMs
    }

    fun now(): Long = nowMs

    fun persistSound(preset: FirearmSoundPreset) {
        redisStore.saveMapEntries(RedisEventNetworkRepository.SETTINGS_KEY,
            RedisEventNetworkRepository.FIREARM_SOUND_FIELD, preset.name).get(5, TimeUnit.SECONDS)
    }

    fun publishSoundChange(origin: String) {
        redisStore.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL,
            Gson().toJson(EventNetworkMessage.create(EventNetworkSignal.FIREARM_SOUND_CHANGED, nowMs)), origin)
    }

    fun seedZombies(player: org.bukkit.entity.Player, matchId: UUID) {
        queuePlayer(player)
        repository.reserveForRequester(matchId, "parkour", player.uniqueId, settings.serverId, nowMs, 45_000L,
            EventMode.ZOMBIES.id).get(5, TimeUnit.SECONDS)
    }

    fun seedMatched(player: org.bukkit.entity.Player, matchId: UUID, origin: String = "spawn") {
        repository.joinQueue(player.uniqueId, player.name, origin, nowMs, 60_000L).get(5, TimeUnit.SECONDS)
        repository.reserveForRequester(matchId, "parkour", player.uniqueId, origin, nowMs, 30_000L, EventMode.FISHING.id).get(5, TimeUnit.SECONDS)
        repository.claimReservation(player.uniqueId, "parkour", nowMs + 1).get(5, TimeUnit.SECONDS)
        repository.completeReservation(matchId, listOf(player.uniqueId)).get(5, TimeUnit.SECONDS)
    }

    fun seedReserved(player: org.bukkit.entity.Player, matchId: UUID, destination: String, origin: String = settings.serverId, reservationMs: Long = 10) {
        repository.joinQueue(player.uniqueId, player.name, origin, nowMs, 60_000L).get(5, TimeUnit.SECONDS)
        repository.reserve(matchId, destination, 1, 1, nowMs, reservationMs).get(5, TimeUnit.SECONDS)
    }

    fun publishRoute(matchId: UUID, player: org.bukkit.entity.Player, destination: String) {
        val message = EventNetworkMessage.create(
            signal = EventNetworkSignal.ROUTE_PLAYER,
            nowMs = nowMs,
            matchId = matchId,
            playerId = player.uniqueId,
            destinationServer = destination,
        )
        redisStore.simulateExternalMessage(
            RedisEventNetworkRepository.EVENT_CHANNEL,
            Gson().toJson(message),
            if (relay) "parkour" else "spawn",
        )
    }

    fun publishReturn(matchId: UUID, player: org.bukkit.entity.Player, origin: String) {
        val message = EventNetworkMessage.create(
            signal = EventNetworkSignal.RETURN_PLAYER,
            nowMs = nowMs,
            matchId = matchId,
            playerId = player.uniqueId,
            destinationServer = origin,
        )
        redisStore.simulateExternalMessage(
            RedisEventNetworkRepository.EVENT_CHANNEL,
            Gson().toJson(message),
            origin,
        )
    }

    fun queueEntry(player: org.bukkit.entity.Player): QueueEntry? = queueEntry(player.uniqueId)

    fun markReturnPending(player: org.bukkit.entity.Player) {
        repository.markReturnPending(requireNotNull(queueEntry(player))).get(5, TimeUnit.SECONDS)
    }

    fun queueEntry(playerId: UUID): QueueEntry? = repository.loadQueueEntry(playerId).get(5, TimeUnit.SECONDS)

    fun releaseReservation(player: org.bukkit.entity.Player, matchId: UUID) {
        repository.releaseReservation(matchId, listOf(player.uniqueId)).get(5, TimeUnit.SECONDS)
    }

    fun acknowledgeReturn(player: org.bukkit.entity.Player, matchId: UUID): Boolean =
        repository.acknowledgeReturn(player.uniqueId, matchId).get(5, TimeUnit.SECONDS)

    fun heartbeat(): HostNode = redisStore.loadMap(RedisEventNetworkRepository.NODES_KEY).get(5, TimeUnit.SECONDS)
        .getValue(settings.serverId)
        .let { Gson().fromJson(it, HostNode::class.java).validated() }

    fun queueFourPlayers() {
        (1..4).forEach { index ->
            repository.joinQueue(
                UUID.nameUUIDFromBytes("coordinator-$index".toByteArray()),
                "Player$index",
                settings.serverId,
                nowMs + index,
                60_000L,
            ).get(5, TimeUnit.SECONDS)
        }
    }

    fun <T> await(future: CompletableFuture<T>): T {
        repeat(100) {
            paper.performTicks(1)
            if (future.isDone) return future.get(5, TimeUnit.SECONDS)
            Thread.sleep(2L)
        }
        error("Timed out waiting for coordinator callback")
    }

    override fun close() {
        coordinator.close()
        Tasks.reset()
        ConfigManager.clear()
        paper.close()
        check(dataRoot.toFile().deleteRecursively()) { "Failed to delete $dataRoot" }
    }

    private fun copyResource(name: String) {
        val target = dataRoot.resolve(name)
        Files.createDirectories(requireNotNull(target.parent))
        requireNotNull(EventNetworkCoordinatorMockBukkitTest::class.java.getResourceAsStream("/$name")).use { source ->
            Files.copy(source, target)
        }
    }
}

private class ControlledQueueJoinRedis(private val delegate: InMemoryRedis) : RedisOperations by delegate {
    var delayWrites = false
    val stored = CompletableFuture<Unit>()
    val acknowledgement = CompletableFuture<Boolean>()
    var delayNextRead = false
    val readStarted = CompletableFuture<Unit>()
    val releaseRead = CompletableFuture<Unit>()

    override fun loadMapEntries(key: String, vararg mapKeys: String): CompletableFuture<List<String?>> {
        val read = delegate.loadMapEntries(key, *mapKeys)
        if (!delayNextRead || key != RedisEventNetworkRepository.QUEUE_KEY) return read
        delayNextRead = false
        return read.thenCompose { snapshot ->
            readStarted.complete(Unit)
            releaseRead.thenApply { snapshot }
        }
    }

    override fun compareAndSetMapEntry(
        key: String,
        mapKey: String,
        expectedValue: String?,
        replacementValue: String?,
    ): CompletableFuture<Boolean> {
        val write = delegate.compareAndSetMapEntry(key, mapKey, expectedValue, replacementValue)
        if (!delayWrites || key != RedisEventNetworkRepository.QUEUE_KEY) return write
        return write.thenCompose { accepted ->
            stored.complete(Unit)
            acknowledgement.thenApply { accepted }
        }
    }
}

private class ControlledFirearmSoundRedis(private val delegate: InMemoryRedis) : RedisOperations by delegate {
    var delayWrites = false
    var delayReads = false
    val writes = java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<Unit>>()
    private val storedWrites = java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<*>>()
    private val reads = java.util.concurrent.CopyOnWriteArrayList<Pair<List<String?>, CompletableFuture<List<String?>>>>()

    override fun saveMapEntries(key: String, vararg keyValuePairs: String?): CompletableFuture<*> {
        val persisted = delegate.saveMapEntries(key, *keyValuePairs)
        if (key != RedisEventNetworkRepository.SETTINGS_KEY) return persisted
        storedWrites += persisted
        if (!delayWrites) return persisted
        val acknowledgement = CompletableFuture<Unit>().also(writes::add)
        return persisted.thenCompose { acknowledgement }
    }

    override fun loadMapEntries(key: String, vararg mapKeys: String): CompletableFuture<List<String?>> {
        val delayed = key == RedisEventNetworkRepository.SETTINGS_KEY && delayReads
        return delegate.loadMapEntries(key, *mapKeys).thenCompose { snapshot ->
            if (delayed) {
                CompletableFuture<List<String?>>().also { reads += snapshot to it }
            } else CompletableFuture.completedFuture(snapshot)
        }
    }

    fun awaitStoredWrite(index: Int) {
        storedWrites[index].get(5, TimeUnit.SECONDS)
    }

    fun awaitReadCount(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (reads.size < count && System.nanoTime() < deadline) Thread.sleep(1)
        check(reads.size >= count) { "Expected $count controlled reads, received ${reads.size}" }
    }

    fun completeRead(index: Int) {
        val (snapshot, result) = reads[index]
        result.complete(snapshot)
    }
}
