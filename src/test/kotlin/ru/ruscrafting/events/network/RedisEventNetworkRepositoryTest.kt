package ru.ruscrafting.events.network

import io.kotest.core.spec.style.StringSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import com.google.gson.Gson
import com.google.gson.JsonParser
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.RedisOperations
import ru.arc.redis.ServerIdentity
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import ru.ruscrafting.events.domain.PlayerEventStats
import ru.ruscrafting.events.domain.TttRole
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.TttParticipant
import ru.ruscrafting.events.domain.TttTeam
import ru.ruscrafting.events.domain.ParticipantStatus
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RedisEventNetworkRepositoryTest : StringSpec({
    "the shared firearm preset survives repository recreation and original overwrites every previous choice" {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val spawn = RedisEventNetworkRepository(redis)
        spawn.loadFirearmSoundPreset().join() shouldBe null
        for (preset in FirearmSoundPreset.entries.reversed()) {
            spawn.saveFirearmSoundPreset(preset).join()
            RedisEventNetworkRepository(redis).loadFirearmSoundPreset().join() shouldBe preset
            redis.loadMap(RedisEventNetworkRepository.SETTINGS_KEY).join() shouldBe
                mapOf(RedisEventNetworkRepository.FIREARM_SOUND_FIELD to preset.name)
        }
    }

    "malformed stored firearm sound fails visibly instead of silently restoring a different preset" {
        val redis = InMemoryRedis()
        redis.saveMapEntries(RedisEventNetworkRepository.SETTINGS_KEY,
            RedisEventNetworkRepository.FIREARM_SOUND_FIELD, "UNKNOWN").join()
        val failure = shouldThrow<java.util.concurrent.CompletionException> {
            RedisEventNetworkRepository(redis).loadFirearmSoundPreset().join()
        }
        failure.cause!!::class shouldBe IllegalArgumentException::class
    }

    "one common FIFO queue reserves the selected mode across every entry" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        (1..4).forEach { index -> repository.joinQueue(uuid(index), "Player$index", "spawn", index.toLong(), 60_000).join() }
        val batch = requireNotNull(repository.reserve(uuid(99), "parkour", 4, 4, 10_000, 60_000, mode = EventMode.DISASTERS.id).join())
        batch.mode shouldBe EventMode.DISASTERS
        batch.entries.map { it.mode }.distinct() shouldBe listOf(EventMode.DISASTERS.id)
    }

    "fishing reserves the requester row even when another player is earlier in FIFO" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        val earlier = uuid(1)
        val requester = uuid(2)
        repository.joinQueue(earlier, "Earlier", "spawn", 1_000, 60_000).join()
        repository.joinQueue(requester, "Requester", "survival", 2_000, 60_000).join()

        val batch = requireNotNull(repository.reserveForRequester(
            matchId = uuid(90),
            destinationServer = "parkour",
            requesterId = requester,
            requesterOrigin = "survival",
            nowMs = 3_000,
            reservationMs = 60_000,
            mode = EventMode.FISHING.id,
        ).join())

        batch.mode shouldBe EventMode.FISHING
        batch.entries.map(QueueEntry::playerId) shouldBe listOf(requester.toString())
        repository.loadQueueEntry(earlier).join()?.state shouldBe QueueState.QUEUED
        repository.loadQueueEntry(requester).join()?.state shouldBe QueueState.RESERVED
    }

    "fishing rejects a missing or wrong origin without mutating any queued row" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        val requester = uuid(3)
        repository.joinQueue(requester, "Requester", "survival", 1_000, 60_000).join()

        repository.reserveForRequester(
            matchId = uuid(92),
            destinationServer = "parkour",
            requesterId = uuid(4),
            requesterOrigin = "survival",
            nowMs = 2_000,
            reservationMs = 60_000,
            mode = EventMode.FISHING.id,
        ).join() shouldBe null
        repository.reserveForRequester(
            matchId = uuid(91),
            destinationServer = "parkour",
            requesterId = requester,
            requesterOrigin = "spawn",
            nowMs = 2_000,
            reservationMs = 60_000,
            mode = EventMode.FISHING.id,
        ).join() shouldBe null
        repository.loadQueueEntry(requester).join()?.state shouldBe QueueState.QUEUED
    }

    "a private match reserves the tester atomically and preserves an outstanding return or another origin" {
        val repository = RedisEventNetworkRepository(InMemoryRedis())
        val tester = uuid(2)
        val match = QueueEntry.newPracticeMatchId()
        fun practice(origin: String) = repository.reservePractice(
            match, "parkour", tester, "Tester", origin, EventMode.GUN_GAME, 3_000, 60_000,
        ).join()
        repository.joinQueue(uuid(1), "Public", "spawn", 1_000, 60_000).join()
        repository.joinQueue(tester, "Tester", "survival", 2_000, 60_000).join()
        practice("spawn") shouldBe null
        practice("survival")?.practice shouldBe true
        repository.loadQueuedCount(3_001).join() shouldBe 1
        repository.reserve(uuid(91), "parkour", 2, 4, 3_001, 60_000).join() shouldBe null
        repository.releaseReservation(match).join()
        val returning = repository.loadQueueEntry(tester).join()
        returning?.state shouldBe QueueState.RETURN_PENDING
        practice("survival") shouldBe null
        repository.loadQueueEntry(tester).join() shouldBe returning
    }

    "generic FIFO reserve refuses fishing mode" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        shouldThrow<IllegalArgumentException> {
            repository.reserve(uuid(93), "parkour", 1, 1, 2_000, 60_000, mode = EventMode.FISHING.id)
        }
    }

    "solo Zombies reserves one exact requester and rejects duplicate or stale origin requests" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        val peer = uuid(1)
        val requester = uuid(2)
        repository.joinQueue(peer, "Peer", "spawn", 1_000, 60_000).join()
        repository.joinQueue(requester, "Requester", "survival", 2_000, 60_000).join()
        val peerBefore = repository.loadQueueEntry(peer).join()

        repository.reserveForRequester(uuid(90), "parkour", requester, "spawn", 3_000, 60_000, EventMode.ZOMBIES.id)
            .join() shouldBe null
        val batch = requireNotNull(repository.reserveForRequester(
            uuid(91), "parkour", requester, "survival", 3_000, 60_000, EventMode.ZOMBIES.id,
        ).join())
        batch.mode shouldBe EventMode.ZOMBIES
        batch.entries.map(QueueEntry::playerId) shouldBe listOf(requester.toString())
        repository.reserveForRequester(uuid(92), "parkour", requester, "survival", 3_001, 60_000, EventMode.ZOMBIES.id)
            .join() shouldBe null
        repository.loadQueueEntry(peer).join() shouldBe peerBefore
        repository.loadQueueEntry(requester).join()?.matchId shouldBe batch.matchId.toString()
    }

    "owner-aware network state is isolated while compatible statistics retain history" {
        RedisEventNetworkRepository.QUEUE_KEY shouldBe "arc:events:v2:queue"
        RedisEventNetworkRepository.NODES_KEY shouldBe "arc:events:v2:nodes"
        RedisEventNetworkRepository.EVENT_CHANNEL shouldBe "arc:events:v2:events"
        RedisEventNetworkRepository.STATS_KEY shouldBe "arc:events:v1:stats"
    }

    "queue join is idempotent and leave removes only a queued entry" {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val repository = RedisEventNetworkRepository(redis)
        val player = uuid(1)
        repository.joinQueue(player, "Player1", "spawn", 1_000, 60_000).join()::class shouldBe QueueJoinResult.Joined::class
        repository.joinQueue(player, "Player1", "spawn", 2_000, 60_000).join()::class shouldBe QueueJoinResult.Existing::class
        repository.loadQueue(2_000).join().map(QueueEntry::playerId) shouldBe listOf(player.toString())
        repository.loadQueueEntry(player).join()?.playerId shouldBe player.toString()
        repository.leaveQueue(player, 2_000).join() shouldBe QueueLeaveResult.Left
        repository.leaveQueue(player, 2_000).join() shouldBe QueueLeaveResult.Missing
        repository.loadQueueEntry(player).join() shouldBe null
    }

    "queued count reads shared state and excludes reservations" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        repository.joinQueue(uuid(1), "Player1", "spawn", 1_000, 60_000).join()
        repository.joinQueue(uuid(2), "Player2", "survival", 1_001, 60_000).join()

        repository.loadQueuedCount(2_000).join() shouldBe 2

        repository.reserve(uuid(9), "parkour", 1, 1, 2_001, 60_000).join()
        repository.loadQueuedCount(2_002).join() shouldBe 1
    }

    "queued player refreshes the current origin without losing FIFO position" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        val player = uuid(7)
        val joined = repository.joinQueue(player, "Player7", "survival", 1_000, 60_000).join() as QueueJoinResult.Joined

        val refreshed = repository.joinQueue(player, "Player7", "spawn", 2_000, 60_000).join() as QueueJoinResult.Existing

        refreshed.entry.originServer shouldBe "spawn"
        refreshed.entry.joinedAtMs shouldBe joined.entry.joinedAtMs
        refreshed.entry.expiresAtMs shouldBe joined.entry.expiresAtMs
        repository.loadQueue(2_000).join().single() shouldBe refreshed.entry
    }

    "earliest queued player owns the roster and ownership transfers on leave" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        repository.joinQueue(uuid(1), "Player1", "spawn", 1_000, 60_000).join()
        repository.joinQueue(uuid(2), "Player2", "survival", 2_000, 60_000).join()

        repository.loadQueue(3_000).join().first().playerId shouldBe uuid(1).toString()
        repository.leaveQueue(uuid(1), 3_000).join() shouldBe QueueLeaveResult.Left
        repository.loadQueue(3_001).join().first().playerId shouldBe uuid(2).toString()
    }

    "concurrent first joins elect one deterministic owner" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "spawn" }))
        val joins = listOf(3, 1, 2).map { index ->
            repository.joinQueue(uuid(index), "Player$index", "spawn", 1_000, 60_000)
        }
        CompletableFuture.allOf(*joins.toTypedArray()).join()

        val queue = repository.loadQueue(2_000).join()
        queue.size shouldBe 3
        queue.first().playerId shouldBe uuid(1).toString()
    }

    "owner reservation is bound to the backend that owns the queue entry" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        (1..4).forEach { index ->
            repository.joinQueue(uuid(index), "Player$index", "spawn", index.toLong(), 60_000).join()
        }

        repository.reserve(
            uuid(88),
            "parkour",
            minimum = 4,
            maximum = 4,
            nowMs = 5_000,
            reservationMs = 30_000,
            requiredOwnerId = uuid(1),
            requiredOwnerOrigin = "survival",
        ).join() shouldBe null
        repository.loadQueue(5_001).join().all { it.state == QueueState.QUEUED } shouldBe true

        repository.reserve(
            uuid(89),
            "parkour",
            minimum = 4,
            maximum = 4,
            nowMs = 5_002,
            reservationMs = 30_000,
            requiredOwnerId = uuid(1),
            requiredOwnerOrigin = "spawn",
        ).join()?.entries?.size shouldBe 4
    }

    "reserved player keeps the committed origin when another backend repeats join" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        (1..4).forEach { repository.joinQueue(uuid(it), "Player$it", "survival", it.toLong(), 60_000).join() }
        val matchId = uuid(99)
        repository.reserve(matchId, "parkour", 4, 4, 5_000, 30_000).join()!!

        val existing = repository.joinQueue(uuid(1), "Player1", "spawn", 6_000, 60_000).join() as QueueJoinResult.Existing

        existing.entry.state shouldBe QueueState.RESERVED
        existing.entry.originServer shouldBe "survival"
        existing.entry.matchId shouldBe matchId.toString()
    }

    "host reserves the oldest bounded roster and claims arrival idempotently only at its destination" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        (1..6).forEach { index ->
            repository.joinQueue(uuid(index), "Player$index", if (index % 2 == 0) "spawn" else "survival", index * 1_000L, 120_000).join()
        }
        val matchId = uuid(100)
        val batch = repository.reserve(matchId, "parkour", 4, 5, 10_000, 30_000).join()!!
        batch.entries shouldHavePlayerIds (1..5).map(::uuid)
        repository.leaveQueue(uuid(1), 11_000).join()::class shouldBe QueueLeaveResult.Reserved::class
        repository.claimReservation(uuid(1), "spawn", 11_000).join() shouldBe null
        val arrived = repository.claimReservation(uuid(1), "parkour", 11_000).join()!!
        arrived.playerId shouldBe uuid(1).toString()
        arrived.state shouldBe QueueState.ARRIVED
        repository.claimReservation(uuid(1), "parkour", 11_001).join() shouldBe arrived
        repository.loadQueue(11_000).join().count { it.state == QueueState.QUEUED } shouldBe 1
    }

    "cancelled reservation preserves every origin until return is acknowledged" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        (1..4).forEach { index ->
            repository.joinQueue(uuid(index), "Player$index", if (index % 2 == 0) "spawn" else "survival", index * 1_000L, 120_000).join()
        }
        val matchId = uuid(101)
        repository.reserve(matchId, "parkour", 4, 4, 10_000, 30_000).join()!!
        repository.claimReservation(uuid(1), "parkour", 11_000).join()?.state shouldBe QueueState.ARRIVED

        val released = repository.releaseReservation(matchId).join()
        released.size shouldBe 4
        released.all { it.state == QueueState.RETURN_PENDING && it.expiresAtMs == Long.MAX_VALUE } shouldBe true
        repository.loadQueue(Long.MAX_VALUE - 1).join().size shouldBe 4
        repository.claimReservation(uuid(1), "survival", 99_000).join()?.state shouldBe QueueState.RETURN_PENDING
        repository.acknowledgeReturn(uuid(1), matchId).join() shouldBe true
        repository.claimReservation(uuid(1), "parkour", 99_001).join() shouldBe null
        repository.loadQueue(99_001).join().map(QueueEntry::playerId).contains(uuid(1).toString()) shouldBe false
    }

    "durable escrow handoff keeps every origin until recovered return is acknowledged" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        (1..4).forEach { repository.joinQueue(uuid(it), "Player$it", "spawn", it.toLong(), 60_000).join() }
        val matchId = uuid(102)
        repository.reserve(matchId, "parkour", 4, 4, 5_000, 30_000).join()!!
        (1..4).forEach { repository.claimReservation(uuid(it), "parkour", 6_000).join()?.state shouldBe QueueState.ARRIVED }

        repository.completeReservation(matchId, (1..4).map(::uuid)).join() shouldBe 4
        repository.loadQueue(6_001).join().all { it.state == QueueState.MATCHED } shouldBe true
        repository.claimReservation(uuid(1), "parkour", 6_001).join()?.state shouldBe QueueState.MATCHED
        repository.completeReservation(matchId, (1..4).map(::uuid)).join() shouldBe 4
        repository.releaseReservation(matchId, listOf(uuid(2))).join().single().state shouldBe QueueState.RETURN_PENDING
        repository.claimReservation(uuid(1), "parkour", 6_001).join()?.state shouldBe QueueState.MATCHED
        repository.prepareRecoveredReturn(uuid(1), matchId).join()?.state shouldBe QueueState.RETURN_PENDING
        repository.claimReservation(uuid(1), "spawn", 6_002).join()?.state shouldBe QueueState.RETURN_PENDING
        repository.acknowledgeReturn(uuid(1), matchId).join() shouldBe true
        repository.loadQueue(6_003).join().map(QueueEntry::playerId).contains(uuid(1).toString()) shouldBe false
    }

    "matched route can only be claimed at its destination until return is prepared" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        val player = uuid(1)
        val matchId = uuid(103)
        repository.joinQueue(player, "Player1", "spawn", 1_000, 60_000).join()
        repository.reserve(matchId, "parkour", 1, 1, 2_000, 30_000).join()!!
        repository.claimReservation(player, "parkour", 2_001).join()?.state shouldBe QueueState.ARRIVED
        repository.completeReservation(matchId, listOf(player)).join() shouldBe 1

        repository.claimReservation(player, "spawn", 2_002).join() shouldBe null
        repository.loadQueueEntry(player).join()?.state shouldBe QueueState.MATCHED
        repository.prepareRecoveredReturn(player, matchId).join()?.state shouldBe QueueState.RETURN_PENDING
        repository.claimReservation(player, "spawn", 2_003).join()?.state shouldBe QueueState.RETURN_PENDING
    }

    "a late cancellation cannot steal a claimed seat or delete its replacement" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        val player = uuid(1)
        val matchId = uuid(103)
        repository.joinQueue(player, "Player1", "spawn", 1_000, 60_000).join()
        repository.reserve(matchId, "parkour", 1, 1, 2_000, 30_000).join()!!
        val original = requireNotNull(repository.loadQueueEntry(player).join())
        val arrived = repository.claimReservation(player, "parkour", 2_001).join()!!
        repository.cancelUnclaimed(original).join() shouldBe false
        repository.cancelUnclaimed(arrived).join() shouldBe false
        repository.loadQueueEntry(player).join() shouldBe arrived
        repository.prepareRecoveredReturn(player, matchId).join()
        repository.acknowledgeReturn(player, matchId, "survival").join() shouldBe false
        repository.acknowledgeReturn(player, matchId, "spawn").join() shouldBe true
        repository.joinQueue(player, "Player1", "spawn", 3_000, 60_000).join()
        repository.reserve(uuid(104), "parkour", 1, 1, 3_100, 30_000).join()!!
        repository.cancelUnclaimed(original).join() shouldBe false
        repository.loadQueueEntry(player).join()?.matchId shouldBe uuid(104).toString()
    }

    "expired reservation becomes a durable return route while queued expiry remains deletable" {
        val repository = RedisEventNetworkRepository(InMemoryRedis(ServerIdentity { "parkour" }))
        val reservedPlayer = uuid(1)
        val queuedPlayer = uuid(2)
        repository.joinQueue(reservedPlayer, "Reserved", "spawn", 1_000, 60_000).join()
        repository.joinQueue(queuedPlayer, "Queued", "spawn", 1_001, 5).join()
        val matchId = uuid(104)
        repository.reserve(matchId, "parkour", 1, 1, 2_000, 10).join()!!

        // A click between expiry and the maintenance tick must not overwrite the transfer's origin.
        val retained = requireNotNull(repository.loadQueueEntry(reservedPlayer).join())
        repository.leaveQueue(reservedPlayer, 2_011).join() shouldBe QueueLeaveResult.Reserved(retained)
        repository.joinQueue(reservedPlayer, "Reserved", "survival", 2_011, 60_000).join() shouldBe QueueJoinResult.Existing(retained)
        repository.loadQueue(2_011).join() shouldBe listOf(retained)
        val expired = repository.expireReservations(2_011).join()
        expired.map(QueueEntry::playerId) shouldBe listOf(reservedPlayer.toString())
        expired.single().state shouldBe QueueState.RETURN_PENDING
        repository.cleanup(2_011).join() shouldBe 1
        repository.loadQueueEntry(reservedPlayer).join()?.state shouldBe QueueState.RETURN_PENDING
        repository.loadQueueEntry(queuedPlayer).join() shouldBe null
    }

    "insufficient reservation leaves the queue intact" {
        val repository = RedisEventNetworkRepository(InMemoryRedis())
        (1..3).forEach { repository.joinQueue(uuid(it), "Player$it", "spawn", it.toLong(), 60_000).join() }
        repository.reserve(uuid(200), "parkour", 4, 16, 5_000, 30_000).join() shouldBe null
        repository.loadQueue(5_000).join().all { it.state == QueueState.QUEUED } shouldBe true
    }

    "partial reservation rollback preserves FIFO owner timestamps and expiry" {
        val redis = SelectiveCasRedis()
        val repository = RedisEventNetworkRepository(redis)
        (1..4).forEach { repository.joinQueue(uuid(it), "Player$it", "spawn", it * 1_000L, 120_000).join() }
        val before = repository.loadQueue(5_000).join()
        redis.rejectedField = uuid(2).toString()

        repository.reserve(
            uuid(201),
            "parkour",
            minimum = 4,
            maximum = 4,
            nowMs = 5_000,
            reservationMs = 30_000,
            requiredOwnerId = uuid(1),
        ).join() shouldBe null

        repository.loadQueue(5_001).join() shouldBe before
    }

    "host heartbeat repository returns validated advertisements and statistics update by CAS" {
        val repository = RedisEventNetworkRepository(InMemoryRedis())
        val presence = repository.openNodes(
            originAllowed = { true },
            entryAllowed = { true },
            leaseMillis = 60_000,
            clockMillis = { 10_000 },
        )
        presence.publish(HostNode("parkour", "HOST", true, true, null, null, 4, 16, 10_000)).join()
        presence.refresh().join().values.map(HostNode::serverId) shouldBe listOf("parkour")

        val participant = TttParticipant(uuid(9), "Player9", "spawn", TttRole.TRAITOR, ParticipantStatus.DEAD, 0, 2, 1)
        val matchId = uuid(900)
        val update = repository.updateStats(uuid(9)) { it.record(matchId, participant, TttTeam.TRAITORS) }.join()
        update.before.matches shouldBe 0
        update.after.matches shouldBe 1
        repository.loadStats(uuid(9)).join() shouldBe update.after
        repository.updateStats(uuid(9)) { it.record(matchId, participant, TttTeam.TRAITORS) }.join().after shouldBe update.after
        presence.close()
    }

    "legacy statistics JSON remains compatible without an idempotency field" {
        val legacy = Gson().fromJson(
            """{"revision":3,"matches":2,"wins":1,"traitorWins":1,"innocentWins":0,"kills":4,"deaths":2,"karma":900}""",
            PlayerEventStats::class.java,
        ).validated()
        legacy.lastMatchId shouldBe null
        legacy.matches shouldBe 2
        legacy.record(uuid(901), TttParticipant(uuid(9), "Player9", "spawn", TttRole.INNOCENT, ParticipantStatus.ALIVE, 0), TttTeam.INNOCENTS)
            .matches shouldBe 3
    }

    "network listener receives validated origin metadata" {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val repository = RedisEventNetworkRepository(redis)
        var received: Pair<EventNetworkMessage, String>? = null
        val bus = repository.openMessages(
            originAllowed = { it == "spawn" },
            replyAllowed = { _, _, _ -> true },
        ) { message, origin -> received = message to origin }
        val message = EventNetworkMessage.create(EventNetworkSignal.QUEUE_CHANGED, nowMs = 1_000, queueSize = 4)
        bus.publish(message)
        received shouldBe (message to "spawn")
        bus.close()
    }

    "ordinary envelopes retain the legacy closed field set while solo requests fail closed on old hosts" {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val repository = RedisEventNetworkRepository(redis)
        val received = mutableListOf<EventNetworkMessage>()
        val legacyCodec = BoundedJsonCodec(
            gson = Gson(),
            type = EventNetworkMessage::class.java,
            rootContract = JsonObjectContract(
                setOf("eventId", "signal", "occurredAtMs", "matchId", "playerId", "destinationServer", "queueSize",
                    "winner", "endReason", "replyTo", "startResult", "requesterId", "preferredArenaId", "adminBypass", "mode"),
                setOf("eventId", "signal", "occurredAtMs"),
            ),
            bounds = JsonResourceBounds(64_000),
            validate = EventNetworkMessage::validated,
        )
        repository.openMessages({ true }, { _, _, _ -> true }) { message, _ -> received += message }.use { bus ->
            val legacyRaw = """{"eventId":"00000000-0000-0000-0000-000000000001","signal":"START_REQUEST","occurredAtMs":1000,"destinationServer":"parkour","adminBypass":false,"mode":"zombies"}"""
            redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, legacyRaw, "survival")
            received.single().requesterOnly shouldBe null
            val regular = listOf(
                EventNetworkMessage.create(EventNetworkSignal.START_REQUEST, 1_001, destinationServer = "parkour", mode = EventMode.ZOMBIES.id),
                EventNetworkMessage.create(EventNetworkSignal.ROUTE_PLAYER, 1_002, matchId = uuid(90), playerId = uuid(2), destinationServer = "parkour"),
                EventNetworkMessage.create(EventNetworkSignal.START_RESULT, 1_003, destinationServer = "survival", replyTo = uuid(1).toString(), startResult = "STARTED"),
                EventNetworkMessage.create(EventNetworkSignal.NODE_ACK, 1_004, replyTo = uuid(1).toString()),
            )
            regular.forEach { message ->
                bus.publish(message)
                val raw = redis.getPublishedMessages().last().message
                JsonParser.parseString(raw).asJsonObject.has("requesterOnly") shouldBe false
                legacyCodec.decode(raw) shouldBe message
            }
            val solo = EventNetworkMessage.create(EventNetworkSignal.START_REQUEST, 1_005,
                destinationServer = "parkour", requesterId = uuid(2), mode = EventMode.ZOMBIES.id, requesterOnly = true)
            bus.publish(solo)
            received.last() shouldBe solo
            val soloRaw = redis.getPublishedMessages().last().message
            shouldThrow<IllegalArgumentException> { legacyCodec.decode(soloRaw) }
        }
    }

    "network listener rejects untrusted origins, malformed payloads, and replay" {
        val redis = InMemoryRedis(ServerIdentity { "spawn" })
        val repository = RedisEventNetworkRepository(redis)
        val received = mutableListOf<Pair<EventNetworkMessage, String>>()
        val bus = repository.openMessages(
            originAllowed = { it == "survival" },
            replyAllowed = { _, _, _ -> true },
        ) { message, origin -> received += message to origin }
        val message = EventNetworkMessage.create(EventNetworkSignal.QUEUE_CHANGED, nowMs = 1_000, queueSize = 4)

        bus.publish(message)
        val raw = redis.getPublishedMessages().single().message
        redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, raw, "evil")
        redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, "{not-json", "survival")
        redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, raw.replace("QUEUE_CHANGED", "FUTURE_UNKNOWN_SIGNAL"), "survival")
        redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, raw, "survival")
        redis.simulateExternalMessage(RedisEventNetworkRepository.EVENT_CHANNEL, raw, "survival")

        received shouldBe listOf(message to "survival")
        bus.close()
    }
}) {
    companion object {
        private class SelectiveCasRedis(
            private val delegate: InMemoryRedis = InMemoryRedis(),
        ) : RedisOperations by delegate {
            var rejectedField: String? = null

            override fun compareAndSetMapEntry(
                key: String,
                mapKey: String,
                expectedValue: String?,
                replacementValue: String?,
            ): CompletableFuture<Boolean> = if (mapKey == rejectedField) {
                CompletableFuture.completedFuture(false)
            } else {
                delegate.compareAndSetMapEntry(key, mapKey, expectedValue, replacementValue)
            }
        }

        private fun uuid(value: Int): UUID = UUID(0, value.toLong())

        private infix fun List<QueueEntry>.shouldHavePlayerIds(expected: List<UUID>) {
            map { UUID.fromString(it.playerId) } shouldBe expected
        }
    }
}
