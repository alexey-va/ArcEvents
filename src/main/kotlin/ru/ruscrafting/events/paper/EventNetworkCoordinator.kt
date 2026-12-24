package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.network.BackendServerId
import ru.arc.paper.network.BackendTransfer
import ru.arc.paper.network.BackendTransferResult
import ru.arc.paper.redis.PaperRedisClient
import ru.arc.redis.network.RedisPresenceDirectory
import ru.arc.redis.network.RedisRequestReplyChannel
import ru.arc.redis.network.RedisRequestResult
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.config.PlayerStateMode
import ru.ruscrafting.events.domain.MatchEndReason
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.PlayerEventStats
import ru.ruscrafting.events.domain.TttTeam
import ru.ruscrafting.events.network.EventNetworkMessage
import ru.ruscrafting.events.network.EventNetworkSignal
import ru.ruscrafting.events.network.EventRoutePolicy
import ru.ruscrafting.events.network.HostNode
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.network.QueueJoinResult
import ru.ruscrafting.events.network.QueueLeaveResult
import ru.ruscrafting.events.network.QueueState
import ru.ruscrafting.events.network.RedisEventNetworkRepository
import ru.ruscrafting.events.network.ReservationBatch
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level

enum class ReservationStartResult {
    STARTED,
    ARENA_UNAVAILABLE,
    BUSY,
    INSUFFICIENT_PLAYERS,
    RECOVERY_PENDING,
    NETWORK_FAILURE,
    NOT_OWNER,
    CLIENT_UNSUPPORTED,
}

data class QueueControlSnapshot(
    val state: QueueState?,
    val ownerId: UUID?,
    val queueSize: Int = 0,
    val matchId: String? = null,
) {
    fun ownedBy(playerId: UUID): Boolean = ownerId == playerId
}

/** Remaining FIFO capacity on an already leased public TTT arena. Read on the Paper thread. */
data class TttRefill(val sessionId: UUID, val arenaId: String, val seats: IntRange)

class EventNetworkCoordinator(
    private val plugin: Plugin,
    private val settings: () -> ArcEventsConfig,
    private val locale: ArcEventsLocale,
    private val repository: RedisEventNetworkRepository,
    private val redis: PaperRedisClient,
    private val transfer: BackendTransfer,
    private val debug: ArcEventsDebug,
    private val matchState: () -> Pair<UUID?, MatchPhase?>,
    private val arenaReady: () -> Boolean,
    private val readyArenaIds: () -> List<String>,
    private val onReservation: (ReservationBatch) -> Boolean,
    private val onArrival: (QueueEntry) -> Boolean,
    /** True while the service still owns durable escrow for a just-arrived player. */
    private val recoveryPending: (UUID) -> Boolean = { false },
    /** True only when this exact route still belongs to a live host participant. */
    private val activeMatchParticipant: (QueueEntry) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val onArrivalAsync: ((QueueEntry) -> CompletableFuture<Boolean>)? = null,
    initialFirearmSoundPreset: FirearmSoundPreset? = null,
    private val tttRefill: () -> TttRefill? = { null },
    private val localPracticeActive: (UUID) -> Boolean = { false },
    private val parkedPractice: (QueueEntry) -> Boolean = { false },
    private val currentReservation: () -> ReservationBatch? = { null },
    private val reconcileReservation: (ReservationBatch, List<QueueEntry>) -> Unit = { _, _ -> },
) : AutoCloseable {
    @Volatile
    var queueSize: Int = 0
        private set(value) {
            field = value
            queueUpdatedAtMs = clock()
        }
    @Volatile
    internal var queueUpdatedAtMs: Long? = null
        private set
    @Volatile
    private var nodes: List<HostNode> = emptyList()
    private var nodePresence: RedisPresenceDirectory<HostNode>? = null
    private var nodePresenceLeaseMillis: Long = 0L
    private var eventChannel: RedisRequestReplyChannel<EventNetworkMessage>? = null
    private var maintenanceTask: ScheduledTask? = null
    private var maintenancePeriodTicks = 0L
    private val statistics = ConcurrentHashMap<UUID, PlayerEventStats>()
    private data class ReturnRetry(val player: Player, val recovery: PlayerRecovery, val deadlineMs: Long)
    private val recoveredReturnRetries = ConcurrentHashMap<UUID, ReturnRetry>()
    private data class RecoveredReturnAttempt(val player: Player, val recovery: PlayerRecovery)
    private data class ReservationTransferRetry(
        val player: Player, val matchId: UUID, val destinationServer: String, val recovery: Boolean, val deadlineMs: Long,
    )
    private val reservationTransferRetries = ConcurrentHashMap<UUID, ReservationTransferRetry>()
    private val reservationTransferAttempts = ConcurrentHashMap.newKeySet<UUID>()
    private val recoveredReturnAttempts = ConcurrentHashMap<UUID, RecoveredReturnAttempt>()
    private data class SubmittedTransfer(val matchId: UUID, val destination: String, val retryAtMs: Long)
    /** Main-thread only. A receipt belongs to the exact Bukkit connection that sent the packet. */
    private val submittedTransfers = IdentityHashMap<Player, SubmittedTransfer>()
    private val startInFlight = AtomicBoolean(false)
    private class JoinAttempt(var cancelled: Boolean = false)
    private val joinAttempts = mutableMapOf<UUID, JoinAttempt>()
    private val firearmSoundLock = Any()
    private var firearmSoundRefresh = 0L
    private var firearmSoundLifecycle = Any()
    private val firearmSoundRefreshFailed = AtomicBoolean(false)
    @Volatile private var firearmSoundOverride: FirearmSoundPreset? = initialFirearmSoundPreset
    @Volatile
    private var started = false

    fun start() {
        check(!started)
        synchronized(firearmSoundLock) { firearmSoundLifecycle = Any() }
        val initial = settings()
        nodePresenceLeaseMillis = initial.network.heartbeatStaleSeconds * 1_000L
        nodePresence = repository.openNodes(
            originAllowed = { origin -> settings().let { origin == it.serverId || origin in it.network.allowedOrigins } },
            entryAllowed = { node -> node.heartbeatAtMs <= clock() + FUTURE_SKEW_MS },
            leaseMillis = nodePresenceLeaseMillis,
            clockMillis = clock,
        )
        eventChannel = repository.openMessages(
            originAllowed = { origin -> settings().let { origin != it.serverId && origin in it.network.allowedOrigins } },
            replyAllowed = ::replyAllowed,
            onReplyRejected = { reason -> debug.event("network_reply_rejected", "reason" to reason) },
            listener = ::receive,
        )
        started = true
        refresh()
        heartbeat()
        scheduleMaintenance(settings().network.heartbeatSeconds * 20L)
        redis.init()
        debug.event("network_started", "server" to settings().serverId, "mode" to settings().nodeMode)
    }

    /** Applies live queue/network timing changes without rebuilding Redis channels or presence ownership. */
    fun reconfigure() {
        check(started) { "ArcEvents network coordinator is not started" }
        scheduleMaintenance(settings().network.heartbeatSeconds * 20L)
        maintain()
    }

    /** In-memory, shared by event and ordinary-world shooters. */
    fun firearmSoundPreset(): FirearmSoundPreset = firearmSoundOverride ?: settings().weapons.soundPreset

    /** Completion follows the durable write and an authoritative read; it never waits on the gameplay thread. */
    fun selectFirearmSound(preset: FirearmSoundPreset): CompletableFuture<FirearmSoundPreset> {
        check(started) { "ArcEvents network coordinator is not started" }
        val lifecycle = synchronized(firearmSoundLock) { firearmSoundLifecycle }
        return repository.saveFirearmSoundPreset(preset).thenCompose {
            if (!started || synchronized(firearmSoundLock) { firearmSoundLifecycle !== lifecycle }) {
                CompletableFuture.failedFuture(IllegalStateException("ArcEvents network coordinator is closed"))
            } else {
                runCatching { publish(EventNetworkMessage.create(EventNetworkSignal.FIREARM_SOUND_CHANGED, nowMs = clock())) }
                    .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents firearm sound notification failed; heartbeat will reconcile", it) }
                refreshFirearmSound()
            }
        }.whenComplete { _, failure ->
            if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents global firearm sound selection failed preset=$preset", failure)
        }
    }

    private fun refreshFirearmSound(): CompletableFuture<FirearmSoundPreset> {
        val (request, lifecycle) = synchronized(firearmSoundLock) { ++firearmSoundRefresh to firearmSoundLifecycle }
        return repository.loadFirearmSoundPreset().thenApply { preset ->
            synchronized(firearmSoundLock) {
                check(started && firearmSoundLifecycle === lifecycle) { "ArcEvents network coordinator is closed" }
                if (firearmSoundRefresh == request) firearmSoundOverride = preset
            }
            preset ?: settings().weapons.soundPreset
        }.whenComplete { _, failure ->
            if (!started || synchronized(firearmSoundLock) { firearmSoundLifecycle !== lifecycle }) return@whenComplete
            if (failure != null && firearmSoundRefreshFailed.compareAndSet(false, true)) {
                plugin.logger.log(Level.WARNING, "ArcEvents global firearm sound refresh failed; retaining the current preset", failure)
            } else if (failure == null && firearmSoundRefreshFailed.compareAndSet(true, false)) {
                plugin.logger.info("ArcEvents global firearm sound refresh recovered")
            }
        }
    }

    fun join(player: Player, mode: EventMode = EventMode.TTT): CompletableFuture<Boolean> {
        val current = settings()
        val generation = eventChannel
        if (!started || generation == null || !hostAvailable(mode)) {
            player.sendEventMessage(locale.render("queue.unavailable", player))
            return CompletableFuture.completedFuture(false)
        }
        val completion = CompletableFuture<Boolean>()
        repository.joinQueue(
            player.uniqueId,
            player.name,
            current.serverId,
            clock(),
            current.network.queueEntrySeconds * 1_000L,
        ).whenComplete { result, failure ->
            Tasks.scheduler.runSync {
                if (!started || eventChannel !== generation || !player.isOnline) {
                    completion.complete(false)
                    return@runSync
                }
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents queue join failed", failure)
                    player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.network", player))))
                    completion.complete(false)
                    return@runSync
                }
                when (result) {
                    is QueueJoinResult.Joined -> completeQueueJoin(player, current, mode, generation, true, completion)
                    is QueueJoinResult.Existing -> if (result.entry.state == QueueState.QUEUED) {
                        completeQueueJoin(player, current, mode, generation, false, completion)
                    } else {
                        player.sendEventMessage(locale.render("queue.already", player))
                        completion.complete(false)
                    }
                    QueueJoinResult.Contended -> {
                        player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.contended", player))))
                        completion.complete(false)
                    }
                    null -> completion.complete(false)
                }
            }
        }
        return completion
    }

    private fun completeQueueJoin(
        player: Player,
        current: ArcEventsConfig,
        mode: EventMode,
        generation: RedisRequestReplyChannel<EventNetworkMessage>,
        joined: Boolean,
        completion: CompletableFuture<Boolean>,
    ) {
        repository.loadQueue(clock()).whenComplete { entries, failure ->
            Tasks.scheduler.runSync {
                if (!started || eventChannel !== generation || !player.isOnline) {
                    completion.complete(false)
                    return@runSync
                }
                if (failure != null || entries == null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents queue refresh failed after join", failure)
                    player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.network", player))))
                    completion.complete(false)
                    return@runSync
                }
                queueSize = entries.count { it.state == QueueState.QUEUED }
                publish(EventNetworkMessage.create(EventNetworkSignal.QUEUE_CHANGED, queueSize = queueSize))
                refreshNodes()
                val queued = entries.any {
                    it.playerId == player.uniqueId.toString() && it.originServer == current.serverId && it.state == QueueState.QUEUED
                }
                if (joined && queued) {
                    val rules = if (mode == EventMode.TTT) null else current.arcade.rules(mode)
                    player.sendEventMessage(locale.render("queue.joined", player, mapOf(
                        "queue" to locale.text(queueSize),
                        "minimum" to locale.text(rules?.minimumPlayers ?: current.ttt.minimumPlayers),
                    )))
                } else player.sendEventMessage(locale.render("queue.already", player))
                completion.complete(queued)
            }
        }
    }

    fun leave(player: Player) {
        revokeTransfers(player)
        repository.leaveQueue(player.uniqueId, clock()).whenComplete { result, failure ->
            Tasks.scheduler.runSync {
                if (!started || !player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player) return@runSync
                if (failure != null) {
                    player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.network", player))))
                    return@runSync
                }
                when (result) {
                    QueueLeaveResult.Left -> {
                        player.sendEventMessage(locale.render("queue.left", player))
                        refresh()
                    }
                    QueueLeaveResult.Missing -> player.sendEventMessage(locale.render("queue.not-queued", player))
                    is QueueLeaveResult.Reserved -> leaveRoute(player, result.entry)
                    QueueLeaveResult.Contended -> player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.contended", player))))
                    null -> Unit
                }
            }
        }
    }

    /** A stale button, delayed leave or failed transfer must never cancel a newer match. */
    internal fun leaveRoute(player: Player, entry: QueueEntry): CompletableFuture<Unit> {
        val id = player.uniqueId
        val matchId = UUID.fromString(requireNotNull(entry.matchId))
        val current = settings()
        if (!started || !player.isOnline || plugin.server.getPlayer(id) !== player || id.toString() != entry.playerId)
            return CompletableFuture.completedFuture(Unit)
        reservationTransferRetries[id]?.takeIf { it.matchId == matchId }?.let { reservationTransferRetries.remove(id, it) }
        if (submittedTransfers[player]?.matchId == matchId) submittedTransfers.remove(player)
        if (entry.state == QueueState.RESERVED) {
            return repository.cancelUnclaimed(entry).thenApply { cancelled ->
                Tasks.scheduler.runSync {
                    if (started && player.isOnline && plugin.server.getPlayer(id) === player) {
                        player.sendEventMessage(locale.render(if (cancelled) "queue.left" else "queue.leave-reserved", player))
                        if (cancelled) refresh()
                    }
                }
                Unit
            }.whenComplete { _, failure ->
                if (failure != null) plugin.logger.log(Level.SEVERE, "ArcEvents reservation cancellation failed player=$id match=$matchId", failure)
            }
        }
        if (entry.state == QueueState.RETURN_PENDING && current.serverId == entry.originServer) {
            return acknowledgePresent(entry).thenApply { acknowledged ->
                Tasks.scheduler.runSync {
                    if (started && player.isOnline && plugin.server.getPlayer(id) === player && acknowledged)
                        player.sendEventMessage(locale.render("queue.returned", player))
                }
                Unit
            }
        }
        player.sendEventMessage(locale.render("queue.leave-reserved", player))
        if (entry.state == QueueState.RETURN_PENDING) {
            if (current.nodeMode == NodeMode.HOST && !recoveryPending(id)) finishPendingReturn(player, entry)
            else reportReturn(entry)
        } else if (current.nodeMode == NodeMode.HOST && entry.destinationServer == current.serverId &&
            !activeMatchParticipant(entry) && !recoveryPending(id)) {
            recoverOrphanedArrival(player, entry)
        }
        // Only the host can release an arrived player. Its next heartbeat also repairs a lost result.
        return CompletableFuture.completedFuture(Unit)
    }

    private fun acknowledgePresent(entry: QueueEntry): CompletableFuture<Boolean> {
        val id = UUID.fromString(entry.playerId)
        return repository.acknowledgeReturn(id, UUID.fromString(entry.matchId), settings().serverId)
            .whenComplete { _, failure ->
                if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents return acknowledgement failed player=$id match=${entry.matchId}", failure)
            }
    }

    /** The player chose a different backend (e.g. /home). The origin still owns the acknowledgement. */
    private fun reportReturn(entry: QueueEntry) {
        publish(EventNetworkMessage.create(EventNetworkSignal.RETURN_OBSERVED, nowMs = clock(),
            matchId = UUID.fromString(entry.matchId), playerId = UUID.fromString(entry.playerId),
            destinationServer = entry.originServer))
    }

    fun reserveNow(requester: Player? = null, preferredArenaId: String? = null, mode: EventMode = EventMode.TTT): CompletableFuture<ReservationStartResult> {
        if (mode == EventMode.FISHING && requester == null) {
            return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        }
        if (requester != null) return queueRequesterThenReserve(requester, preferredArenaId, mode)
        val current = settings()
        val adminBypass = current.eventControls.adminOverrideEnabled
        return if (current.nodeMode == NodeMode.HOST) {
            reserveOnHost(null, bypassOwner = adminBypass, preferredArenaId = preferredArenaId, requesterOrigin = current.serverId, mode = mode)
        } else {
            requestHostStart(current, null, preferredArenaId, adminBypass = adminBypass, mode = mode)
        }
    }

    fun reserveZombiesSolo(requester: Player): CompletableFuture<ReservationStartResult> =
        queueRequesterThenReserve(requester, "zombies", EventMode.ZOMBIES, requesterOnly = true)

    fun reservePractice(requester: Player, mode: EventMode): CompletableFuture<ReservationStartResult> {
        if (!requester.hasPermission(ArcEventsListener.ADMIN_BYPASS_PERMISSION))
            return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        if (settings().networkModeDisabled(mode))
            return CompletableFuture.completedFuture(ReservationStartResult.ARENA_UNAVAILABLE)
        val generation = eventChannel
        if (!started || generation == null) return CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
        val result = CompletableFuture<ReservationStartResult>()
        val playerId = requester.uniqueId
        repository.loadQueueEntry(playerId).whenComplete { entry, error ->
            Tasks.scheduler.runSync {
                if (error != null) plugin.logger.log(Level.WARNING, "ArcEvents practice route lookup failed for $playerId", error)
                if (!started || eventChannel !== generation || error != null || !requester.isOnline ||
                    plugin.server.getPlayer(playerId) !== requester) {
                    result.complete(ReservationStartResult.NETWORK_FAILURE)
                } else if (!requester.hasPermission(ArcEventsListener.ADMIN_BYPASS_PERMISSION)) {
                    result.complete(ReservationStartResult.NOT_OWNER)
                } else if (entry != null && entry.state != QueueState.QUEUED) {
                    result.complete(resumeExistingRoute(requester, entry, retryOnHost = entry.practice && !recoveryPending(playerId)))
                } else {
                    val current = settings()
                    val start = if (current.nodeMode == NodeMode.HOST)
                        reserveOnHost(playerId, true, requesterOrigin = current.serverId, mode = mode, practicePlayerName = requester.name)
                    else requestHostStart(current, playerId, null, true, mode, practicePlayerName = requester.name)
                    start.whenComplete { outcome, failure ->
                        result.complete(if (failure == null && outcome != null) outcome else ReservationStartResult.NETWORK_FAILURE)
                    }
                }
            }
        }
        return result
    }

    private fun queueRequesterThenReserve(
        requester: Player,
        preferredArenaId: String?,
        mode: EventMode,
        requesterOnly: Boolean = false,
    ): CompletableFuture<ReservationStartResult> {
        val current = settings()
        val generation = eventChannel
        if (!started || generation == null) return CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
        // A disabled mode must not turn a stale start button into a transfer for a previous match.
        if (current.networkModeDisabled(mode))
            return CompletableFuture.completedFuture(ReservationStartResult.ARENA_UNAVAILABLE)
        val unavailable = startUnavailable(mode)
        val result = CompletableFuture<ReservationStartResult>()
        // A busy or preparing arena may still own this player's previous inventory and return route.
        // Read that route without creating a new queue place on an unavailable host.
        val request = if (unavailable != null) repository.loadQueueEntry(requester.uniqueId).thenApply { entry ->
            entry?.takeUnless { it.state == QueueState.QUEUED }?.let(QueueJoinResult::Existing)
        } else repository.joinQueue(
            requester.uniqueId,
            requester.name,
            current.serverId,
            clock(),
            current.network.queueEntrySeconds * 1_000L,
        )
        request.whenComplete { joinResult, failure ->
            Tasks.scheduler.runSync {
                if (!started || eventChannel !== generation || failure != null || joinResult == QueueJoinResult.Contended) {
                    if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents start requester queue failed", failure)
                    result.complete(ReservationStartResult.NETWORK_FAILURE)
                    return@runSync
                }
                if (joinResult == null) {
                    result.complete(unavailable ?: ReservationStartResult.NETWORK_FAILURE)
                    return@runSync
                }
                if ((mode == EventMode.FISHING || requesterOnly) && !requester.isOnline) {
                    val queued = when (joinResult) {
                        is QueueJoinResult.Joined -> joinResult.entry.state == QueueState.QUEUED
                        is QueueJoinResult.Existing -> joinResult.entry.state == QueueState.QUEUED
                        else -> false
                    }
                    if (queued) {
                        repository.leaveQueue(requester.uniqueId, clock()).whenComplete { _, leaveFailure ->
                            if (leaveFailure != null) {
                                plugin.logger.log(Level.WARNING, "ArcEvents offline solo requester could not leave queue", leaveFailure)
                            }
                            result.complete(ReservationStartResult.NETWORK_FAILURE)
                        }
                    } else result.complete(ReservationStartResult.NETWORK_FAILURE)
                    return@runSync
                }
                if (joinResult is QueueJoinResult.Existing && joinResult.entry.state != QueueState.QUEUED) {
                    result.complete(resumeExistingRoute(requester, joinResult.entry))
                    return@runSync
                }
                refresh()
                val controls = current.eventControls
                val bypassOwner = controls.adminOverrideEnabled &&
                    requester.hasPermission(ArcEventsListener.ADMIN_BYPASS_PERMISSION)
                val selectedArena = preferredArenaId.takeIf {
                    controls.creatorArenaSelectionEnabled || bypassOwner
                }
                if (current.nodeMode == NodeMode.HOST) {
                    reserveOnHost(
                        requester.uniqueId,
                        bypassOwner,
                        selectedArena,
                        requesterOrigin = current.serverId,
                        mode = mode,
                        requesterOnly = requesterOnly,
                    ).whenComplete { outcome, reserveFailure ->
                        result.complete(if (reserveFailure == null && outcome != null) outcome else ReservationStartResult.NETWORK_FAILURE)
                    }
                } else requestHostStart(
                    current,
                    requester.uniqueId,
                    selectedArena,
                    adminBypass = bypassOwner,
                    mode = mode,
                    requesterOnly = requesterOnly,
                ).whenComplete { outcome, reserveFailure ->
                    result.complete(if (reserveFailure == null && outcome != null) outcome else ReservationStartResult.NETWORK_FAILURE)
                }
            }
        }
        return result
    }

    /** A durable previous route must finish before this player can reserve another match. */
    internal fun resumeExistingRoute(player: Player, entry: QueueEntry, retryOnHost: Boolean = false): ReservationStartResult {
        if (!player.isOnline || entry.playerId != player.uniqueId.toString()) return ReservationStartResult.NETWORK_FAILURE
        val current = settings()
        if (entry.practice && current.nodeMode == NodeMode.HOST && recoveryPending(player.uniqueId))
            return ReservationStartResult.RECOVERY_PENDING
        when (entry.state) {
            QueueState.ARRIVED, QueueState.MATCHED -> {
                if (disposableHost(current) && !entry.practice) {
                    if (!activeMatchParticipant(entry)) preserveOrphanedRoute(player, entry)
                    return ReservationStartResult.RECOVERY_PENDING
                }
                val destination = entry.destinationServer ?: return ReservationStartResult.NETWORK_FAILURE
                if (retryOnHost && destination == current.serverId && current.nodeMode == NodeMode.HOST) {
                    if (!activeMatchParticipant(entry)) recoverOrphanedArrival(player, entry)
                    else if (entry.state == QueueState.ARRIVED) {
                        val arrival = onArrivalAsync?.invoke(entry) ?: CompletableFuture.completedFuture(onArrival(entry))
                        arrival.whenComplete { _, failure ->
                            if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents arrival retry failed for ${entry.playerId}", failure)
                        }
                    }
                }
                if (destination != current.serverId) {
                    if (!current.network.transferOnReservation || destination != current.hostServer ||
                        destination !in current.network.allowedOrigins) {
                        return ReservationStartResult.NETWORK_FAILURE
                    }
                    // Keep the row and the host's escrow intact. The service restores escrow on join
                    // before the network coordinator may acknowledge the return route.
                    val matchId = UUID.fromString(entry.matchId)
                    rememberReservationTransferRetry(player, matchId, destination, recovery = true)
                    val sent = runCatching { transferSent(player, matchId, destination) }
                        .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents recovery transfer failed for ${player.uniqueId}", it) }
                        .getOrDefault(false)
                    if (!sent) return ReservationStartResult.NETWORK_FAILURE
                }
            }
            QueueState.RESERVED -> route(EventNetworkMessage.create(
                signal = EventNetworkSignal.ROUTE_PLAYER,
                matchId = UUID.fromString(requireNotNull(entry.matchId)),
                playerId = player.uniqueId,
                destinationServer = requireNotNull(entry.destinationServer),
            ))
            QueueState.RETURN_PENDING -> when {
                entry.originServer == current.serverId -> finishPendingReturn(player, entry)
                disposableHost(current) && !entry.practice -> Unit
                retryOnHost && current.nodeMode == NodeMode.HOST && current.serverId == entry.destinationServer ->
                    finishPendingReturn(player, entry)
                current.serverId != entry.destinationServer -> handleJoin(player)
            }
            QueueState.QUEUED -> error("Queued entries require a new reservation")
        }
        return ReservationStartResult.RECOVERY_PENDING
    }

    private fun requestHostStart(
        current: ArcEventsConfig,
        requesterId: UUID?,
        preferredArenaId: String?,
        adminBypass: Boolean,
        mode: EventMode = EventMode.TTT,
        requesterOnly: Boolean = false,
        practicePlayerName: String? = null,
    ): CompletableFuture<ReservationStartResult> {
        if (mode == EventMode.FISHING && requesterId == null) {
            return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        }
        startUnavailable(mode)?.let { return CompletableFuture.completedFuture(it) }
        val request = EventNetworkMessage.create(
            signal = EventNetworkSignal.START_REQUEST,
            destinationServer = current.hostServer,
            requesterId = requesterId,
            preferredArenaId = preferredArenaId,
            adminBypass = adminBypass,
            mode = mode.id,
            requesterOnly = requesterOnly,
            practicePlayerName = practicePlayerName,
        )
        debug.event("start_requested", "origin" to current.serverId, "host" to current.hostServer, "request" to request.eventId)
        val channel = eventChannel ?: return CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
        return channel.request(request).thenApply { result ->
            when (result) {
                is RedisRequestResult.Reply -> {
                    val outcome = result.message.startResult
                        ?.let { runCatching { ReservationStartResult.valueOf(it) }.getOrNull() }
                        ?: ReservationStartResult.NETWORK_FAILURE
                    debug.event(
                        "start_result_received",
                        "host" to result.originServer,
                        "request" to request.eventId,
                        "result" to outcome,
                    )
                    outcome
                }
                is RedisRequestResult.InfrastructureFailure -> {
                    plugin.logger.log(Level.WARNING, "ArcEvents start request infrastructure failed", result.cause)
                    ReservationStartResult.NETWORK_FAILURE
                }
                else -> ReservationStartResult.NETWORK_FAILURE
            }
        }
    }

    private fun reserveOnHost(
        requesterId: UUID?,
        bypassOwner: Boolean = false,
        preferredArenaId: String? = null,
        requesterOrigin: String? = null,
        mode: EventMode = EventMode.TTT,
        requesterOnly: Boolean = false,
        practicePlayerName: String? = null,
    ): CompletableFuture<ReservationStartResult> {
        val current = settings()
        val generation = eventChannel
        if (!started || generation == null || current.nodeMode != NodeMode.HOST || requesterOnly && mode != EventMode.ZOMBIES) {
            return CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
        }
        if (practicePlayerName != null && !bypassOwner) return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        if (practicePlayerName != null && matchState().first != null) return CompletableFuture.completedFuture(ReservationStartResult.BUSY)
        val requesterBound = mode == EventMode.FISHING || requesterOnly || practicePlayerName != null
        if (requesterBound && (requesterId == null || requesterOrigin == null)) {
            return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        }
        startUnavailable(mode)?.let { return CompletableFuture.completedFuture(it) }
        val phase = matchState().second
        val refill = if (phase == MatchPhase.INTERMISSION && mode == EventMode.TTT && practicePlayerName == null)
            tttRefill() ?: return CompletableFuture.completedFuture(ReservationStartResult.BUSY)
        else null
        val effectivePreferredArena = if (mode.usesSharedArenas) preferredArenaId?.lowercase() else mode.primaryArenaId
        val explicitArena = effectivePreferredArena?.takeUnless { it == "auto" }
        if (explicitArena != null && (explicitArena !in selectableArenaIds(mode) || refill != null && explicitArena != refill.arenaId)) {
            return CompletableFuture.completedFuture(ReservationStartResult.ARENA_UNAVAILABLE)
        }
        if (!startInFlight.compareAndSet(false, true)) return CompletableFuture.completedFuture(ReservationStartResult.BUSY)
        if (current.eventControls.creatorControlsEnabled && requesterId == null && !bypassOwner) {
            startInFlight.set(false)
            return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
        }
        val requiredOwnerId = if (requesterBound) requesterId
        else requesterId.takeIf { current.eventControls.creatorControlsEnabled && !bypassOwner }
        val requiredOwnerOrigin = requesterOrigin.takeIf { requiredOwnerId != null }
        if (requesterBound) {
            if (requiredOwnerId == null || requiredOwnerOrigin == null) {
                startInFlight.set(false)
                return CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
            }
            return reserveOnHostInternal(
                requiredOwnerId,
                requiredOwnerOrigin,
                requesterId,
                effectivePreferredArena,
                mode,
                requesterOnly,
                practicePlayerName,
            ).whenComplete { _, _ -> if (eventChannel === generation) startInFlight.set(false) }
        }
        if (requiredOwnerId != null) {
            return repository.loadQueue(clock()).thenCompose { entries ->
                val owner = entries.firstOrNull { it.state == QueueState.QUEUED }
                if (!started || eventChannel !== generation) {
                    CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
                } else if (owner == null || owner.playerId != requiredOwnerId.toString() || owner.originServer != requiredOwnerOrigin) {
                    CompletableFuture.completedFuture(ReservationStartResult.NOT_OWNER)
                } else reserveOnHostInternal(requiredOwnerId, requiredOwnerOrigin, requesterId, effectivePreferredArena, mode,
                    refill = refill)
            }.whenComplete { _, _ -> if (eventChannel === generation) startInFlight.set(false) }
        }
        return reserveOnHostInternal(null, null, requesterId, effectivePreferredArena, mode,
            refill = refill)
    }

    private fun reserveOnHostInternal(
        requiredOwnerId: UUID?,
        requiredOwnerOrigin: String?,
        requesterId: UUID?,
        preferredArenaId: String?,
        mode: EventMode = EventMode.TTT,
        requesterOnly: Boolean = false,
        practicePlayerName: String? = null,
        refill: TttRefill? = null,
    ): CompletableFuture<ReservationStartResult> {
        val current = settings()
        val generation = eventChannel
        val result = CompletableFuture<ReservationStartResult>()
        val matchId = if (practicePlayerName == null) UUID.randomUUID() else QueueEntry.newPracticeMatchId()
        val reservationFuture = runCatching {
            if (practicePlayerName != null) {
                repository.reservePractice(
                    matchId, current.serverId, requireNotNull(requesterId), practicePlayerName,
                    requireNotNull(requiredOwnerOrigin), mode, clock(), current.network.reservationSeconds * 1_000L,
                )
            } else if (mode == EventMode.FISHING || requesterOnly) {
                repository.reserveForRequester(
                    matchId = matchId,
                    destinationServer = current.serverId,
                    requesterId = requireNotNull(requiredOwnerId),
                    requesterOrigin = requireNotNull(requiredOwnerOrigin),
                    nowMs = clock(),
                    reservationMs = current.network.reservationSeconds * 1_000L,
                    mode = mode.id,
                )
            } else repository.reserve(
                matchId,
                current.serverId,
                refill?.seats?.first ?: if (mode == EventMode.TTT) current.ttt.minimumPlayers else current.arcade.rules(mode).minimumPlayers,
                refill?.seats?.last ?: if (mode == EventMode.TTT) current.ttt.maximumPlayers else current.arcade.rules(mode).maximumPlayers,
                clock(),
                current.network.reservationSeconds * 1_000L,
                requiredOwnerId = requiredOwnerId,
                requiredOwnerOrigin = requiredOwnerOrigin,
                mode = mode.id,
            )
        }.getOrElse { failure ->
            startInFlight.set(false)
            plugin.logger.log(Level.WARNING, "ArcEvents roster reservation could not be submitted", failure)
            return CompletableFuture.completedFuture(ReservationStartResult.NETWORK_FAILURE)
        }
        reservationFuture.whenComplete { batch, failure ->
            Tasks.scheduler.runSync {
                if (!started || eventChannel !== generation) {
                    result.complete(ReservationStartResult.NETWORK_FAILURE)
                    return@runSync
                }
                startInFlight.set(false)
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents roster reservation failed", failure)
                    result.complete(ReservationStartResult.NETWORK_FAILURE)
                    return@runSync
                }
                if (batch == null) {
                    result.complete(if (practicePlayerName != null) ReservationStartResult.RECOVERY_PENDING
                        else if (mode == EventMode.FISHING || requesterOnly) ReservationStartResult.NETWORK_FAILURE
                        else ReservationStartResult.INSUFFICIENT_PLAYERS)
                    return@runSync
                }
                val ownedBatch = batch.copy(requesterId = requesterId, preferredArenaId = preferredArenaId, mode = mode,
                    continuingSessionId = refill?.sessionId)
                if (!onReservation(ownedBatch)) {
                    releaseReservation(batch)
                    result.complete(ReservationStartResult.BUSY)
                    return@runSync
                }
                ownedBatch.entries.forEach { entry ->
                    val message = EventNetworkMessage.create(
                        signal = EventNetworkSignal.ROUTE_PLAYER,
                        matchId = batch.matchId,
                        playerId = UUID.fromString(entry.playerId),
                        destinationServer = current.serverId,
                    )
                    publish(message)
                    route(message)
                }
                refresh()
                result.complete(ReservationStartResult.STARTED)
            }
        }
        return result
    }

    fun handleJoin(player: Player) {
        val joinAttempt = JoinAttempt()
        joinAttempts[player.uniqueId] = joinAttempt
        submittedTransfers.remove(player)
        reservationTransferRetries.remove(player.uniqueId)
        val current = settings()
        // A disposable-host recovery belongs to the join that initiated it. Do not let a
        // retry, or its still-pending async callback, redirect a later unrelated join.
        if (disposableHost(current)) {
            recoveredReturnRetries.remove(player.uniqueId)
            recoveredReturnAttempts.remove(player.uniqueId)
        }
        loadStats(player.uniqueId)
        repository.claimReservation(player.uniqueId, current.serverId, clock()).whenComplete { entry, failure ->
            Tasks.scheduler.runSync {
                if (!started) return@runSync
                if (joinAttempt.cancelled) {
                    // A claim may have won the Redis race while the player was already leaving.
                    // No inventory has been captured by this callback.
                    if (entry?.state == QueueState.ARRIVED && !recoveryPending(player.uniqueId) &&
                        currentReservation()?.matchId?.toString() == entry.matchId) {
                        repository.markReturnPending(entry).whenComplete { _, error ->
                            if (error != null) plugin.logger.log(Level.SEVERE, "ArcEvents cancelled arrival failed player=${entry.playerId}", error)
                        }
                    }
                    return@runSync
                }
                if (!player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player || joinAttempts[player.uniqueId] !== joinAttempt) return@runSync
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents reservation claim failed", failure)
                    return@runSync
                }
                when (entry?.state) {
                    QueueState.ARRIVED -> {
                        val arrival = if (current.nodeMode != NodeMode.HOST) CompletableFuture.completedFuture(false)
                            else runCatching { onArrivalAsync?.invoke(entry) ?: CompletableFuture.completedFuture(onArrival(entry)) }
                                .getOrElse { CompletableFuture.failedFuture(it) }
                        arrival.whenComplete { accepted, isolationFailure ->
                            if (started) Tasks.scheduler.runSync {
                                if (!started || !player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player || joinAttempts[player.uniqueId] !== joinAttempt) return@runSync
                                if (isolationFailure != null) plugin.logger.log(Level.WARNING, "ArcEvents arrival isolation failed", isolationFailure)
                                if (accepted != true && !recoveryPending(player.uniqueId) &&
                                    !(disposableHost(current) && activeMatchParticipant(entry))) {
                                    if (disposableHost(current)) preserveOrphanedRoute(player, entry)
                                    else recoverOrphanedArrival(player, entry)
                                }
                            }
                        }
                    }
                    QueueState.MATCHED -> when {
                        current.nodeMode == NodeMode.HOST && activeMatchParticipant(entry) -> Unit
                        disposableHost(current) -> preserveOrphanedRoute(player, entry)
                        else -> recoverOrphanedArrival(player, entry)
                    }
                    QueueState.RETURN_PENDING -> when {
                        entry.originServer == current.serverId -> finishPendingReturn(player, entry)
                        disposableHost(current) -> debug.event(
                            "stale_return_route_ignored",
                            "player" to player.uniqueId,
                            "match" to entry.matchId,
                            "origin" to entry.originServer,
                        )
                        else -> finishPendingReturn(player, entry)
                    }
                    else -> Unit
                }
            }
        }
    }

    fun stats(playerId: UUID): PlayerEventStats = statistics[playerId] ?: PlayerEventStats()

    fun queueEntry(playerId: UUID): CompletableFuture<QueueEntry?> =
        repository.loadQueueEntry(playerId).thenApply { entry ->
            entry?.takeUnless { it.isExpiredQueuePlace(clock()) }
        }

    fun queueState(playerId: UUID): CompletableFuture<QueueState?> = queueEntry(playerId).thenApply { it?.state }

    /** Joining an expedition on a chosen server is also proof of a completed arcade return. */
    fun queueStateForExpedition(playerId: UUID): CompletableFuture<QueueState?> {
        val player = plugin.server.getPlayer(playerId) ?: return CompletableFuture.failedFuture(IllegalStateException("Player left"))
        return queueEntry(playerId).thenCompose { entry ->
            if (entry?.state != QueueState.RETURN_PENDING) return@thenCompose CompletableFuture.completedFuture(entry?.state)
            val state = CompletableFuture<QueueState?>()
            Tasks.scheduler.runSync {
                if (!started || !player.isOnline || plugin.server.getPlayer(playerId) !== player || activeMatchParticipant(entry)) {
                    state.complete(entry.state)
                } else {
                    revokeTransfers(player)
                    if (entry.originServer != settings().serverId) {
                        reportReturn(entry)
                        state.complete(null)
                    } else acknowledgePresent(entry).whenComplete { acknowledged, failure ->
                        if (failure != null) state.completeExceptionally(failure)
                        else state.complete(if (acknowledged) null else entry.state)
                    }
                }
            }
            state
        }
    }

    fun queueControl(playerId: UUID): CompletableFuture<QueueControlSnapshot> = repository.loadQueue(clock()).thenApply { entries ->
        val queued = entries.filter { it.state == QueueState.QUEUED }
        val own = entries.firstOrNull { it.playerId == playerId.toString() }
        QueueControlSnapshot(
            state = own?.state,
            ownerId = queued.firstOrNull()?.playerId?.let(UUID::fromString),
            queueSize = queued.size,
            matchId = own?.matchId,
        )
    }

    fun selectableArenaIds(mode: EventMode = EventMode.TTT): List<String> {
        val current = settings()
        if (current.networkModeDisabled(mode)) return emptyList()
        if (current.nodeMode == NodeMode.HOST && mode == EventMode.BREACH && !current.canHostBreach) return emptyList()
        val ids = if (current.nodeMode == NodeMode.HOST) readyArenaIds()
            else nodes.firstOrNull { it.serverId == current.hostServer && it.supports(mode) }?.arenaIds.orEmpty()
        return ids.filter(mode::acceptsArena)
    }

    fun defaultArenaId(mode: EventMode): String? = mode.defaultArenaId(selectableArenaIds(mode), settings().defaultArenaId)

    fun advertisedArenaReady(): Boolean {
        val current = settings()
        if (current.nodeMode == NodeMode.HOST) return arenaReady()
        return nodes.firstOrNull { it.serverId == current.hostServer }?.arenaReady == true
    }

    fun loadStats(playerId: UUID) {
        repository.loadStats(playerId).whenComplete { value, failure ->
            if (failure == null && value != null) statistics[playerId] = value
        }
    }

    fun recordStats(playerId: UUID, transform: (PlayerEventStats) -> PlayerEventStats) {
        repository.updateStats(playerId, transform).whenComplete { update, failure ->
            if (failure == null && update != null) statistics[playerId] = update.after
            else if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents statistics update failed for $playerId", failure)
        }
    }

    fun announceStarted(matchId: UUID) = publish(
        EventNetworkMessage.create(EventNetworkSignal.MATCH_STARTED, matchId = matchId),
    )

    fun announceEnded(matchId: UUID, winner: TttTeam?, reason: MatchEndReason) = publish(
        EventNetworkMessage.create(EventNetworkSignal.MATCH_ENDED, matchId = matchId, winner = winner, endReason = reason),
    )

    fun releaseReservation(
        batch: ReservationBatch,
        playerIds: Collection<UUID> = batch.entries.map { UUID.fromString(it.playerId) },
    ): CompletableFuture<Int> {
        val transition = repository.releaseReservation(batch.matchId, playerIds)
        transition.whenComplete { released, failure ->
            Tasks.scheduler.runSync {
                if (!started) return@runSync
                if (failure != null) {
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not preserve return routes for ${batch.matchId}", failure)
                    return@runSync
                }
                released.orEmpty().forEach { entry ->
                    publishReturnRoute(entry)
                }
                refresh()
            }
        }
        return transition.thenApply { it.size }
    }

    fun releaseUnarrived(batch: ReservationBatch, arrivedPlayerIds: Collection<UUID>): CompletableFuture<Int> {
        val arrived = arrivedPlayerIds.toSet()
        val unarrived = batch.entries.map { UUID.fromString(it.playerId) }.filterNot(arrived::contains)
        return if (unarrived.isEmpty()) CompletableFuture.completedFuture(0) else releaseReservation(batch, unarrived)
    }

    fun completeReservation(matchId: UUID, playerIds: Collection<UUID>): CompletableFuture<Unit> {
        val expected = playerIds.distinct().size
        return repository.completeReservation(matchId, playerIds).thenApply { completed ->
            check(completed == expected) { "Completed $completed of $expected ArcEvents arrivals for $matchId" }
        }
    }

    /** Apocalypse owns its own ticket and receipt. Match returns carry their exact match ID below. */
    fun returnPlayer(player: Player, originServer: String): Boolean = returnPlayer(player, null, originServer)

    private fun returnPlayer(player: Player, matchId: UUID?, originServer: String): Boolean {
        val current = settings()
        if (!current.network.returnToOrigin || originServer == current.serverId) return true
        if (originServer !in current.network.allowedOrigins || !transferSent(player, matchId, originServer)) {
            player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.return-transfer", player))))
            return false
        }
        return true
    }

    /** The inventory is already restored. A chosen home or spawn replaces the automatic return. */
    fun finishTravel(player: Player, recovery: PlayerRecovery) {
        val id = player.uniqueId
        forgetRecoveredReturn(id, recovery)
        recoveredReturnAttempts[id]?.takeIf { it.recovery == recovery }?.let { recoveredReturnAttempts.remove(id, it) }
        repository.prepareRecoveredReturn(id, recovery.matchId).whenComplete { pending, failure ->
            if (failure != null) plugin.logger.log(Level.SEVERE, "ArcEvents travel release failed player=$id match=${recovery.matchId}", failure)
            else if (pending != null) Tasks.scheduler.runSync {
                if (!started) return@runSync
                if (pending.originServer == settings().serverId) acknowledgePresent(pending) else reportReturn(pending)
            }
        }
    }

    /** Invalidate pending reads as well as retries. A callback may hold a pre-cancellation snapshot. */
    private fun revokeTransfers(player: Player) {
        val id = player.uniqueId
        joinAttempts.put(id, JoinAttempt())?.cancelled = true
        reservationTransferRetries[id]?.takeIf { it.player === player }?.let { reservationTransferRetries.remove(id, it) }
        recoveredReturnRetries[id]?.takeIf { it.player === player }?.let { recoveredReturnRetries.remove(id, it) }
        recoveredReturnAttempts[id]?.takeIf { it.player === player }?.let { recoveredReturnAttempts.remove(id, it) }
        submittedTransfers.remove(player)
    }

    fun handleQuit(player: Player) {
        revokeTransfers(player)
        joinAttempts.remove(player.uniqueId)
    }

    fun cancelPendingTransfer(player: Player) {
        revokeTransfers(player)
        val id = player.uniqueId
        // The player can leave before the proxy even publishes the routing message.
        repository.loadQueueEntry(id).whenComplete { entry, failure ->
            if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents travel cancellation failed player=$id", failure)
            else if (entry != null && (entry.state == QueueState.QUEUED || entry.state == QueueState.RESERVED)) cancelWaiting(entry)
        }
    }

    private fun cancelWaiting(entry: QueueEntry) {
        repository.cancelUnclaimed(entry).whenComplete { _, failure ->
            if (failure != null) plugin.logger.log(Level.SEVERE, "ArcEvents could not cancel waiting player=${entry.playerId} match=${entry.matchId}", failure)
        }
    }

    fun returnRecoveredPlayer(player: Player, recovery: PlayerRecovery) {
        attemptRecoveredReturn(player, recovery)
    }

    fun hostAvailable(mode: EventMode = EventMode.TTT): Boolean = startUnavailable(mode) == null

    fun startUnavailable(mode: EventMode): ReservationStartResult? {
        val current = settings()
        if (current.networkModeDisabled(mode)) return ReservationStartResult.ARENA_UNAVAILABLE
        if (current.nodeMode == NodeMode.HOST) {
            val (matchId, phase) = matchState()
            if (matchId != null) return if (mode == EventMode.TTT && phase == MatchPhase.INTERMISSION && tttRefill() != null) null
            else ReservationStartResult.BUSY
            return if (arenaReady() && selectableArenaIds(mode).isNotEmpty()) null else ReservationStartResult.ARENA_UNAVAILABLE
        }
        val node = nodes.firstOrNull { it.serverId == current.hostServer && it.mode == NodeMode.HOST.name &&
            clock() - it.heartbeatAtMs in -FUTURE_SKEW_MS..current.network.heartbeatStaleSeconds * 1_000L &&
            it.supports(mode) } ?: return ReservationStartResult.ARENA_UNAVAILABLE
        if (node.matchId != null) return if (mode == EventMode.TTT && node.phase == MatchPhase.INTERMISSION) null else ReservationStartResult.BUSY
        return if (node.available && node.arenaIds.any(mode::acceptsArena)) null else ReservationStartResult.ARENA_UNAVAILABLE
    }

    fun nodeSnapshot(): List<HostNode> = nodes

    private fun publish(message: EventNetworkMessage) {
        requireNotNull(eventChannel) { "ArcEvents network coordinator is not started" }.publish(message)
    }

    private fun publishReturnRoute(entry: QueueEntry) {
        val matchId = entry.matchId?.let { value -> runCatching { UUID.fromString(value) }.getOrNull() } ?: return
        val message = EventNetworkMessage.create(
            signal = EventNetworkSignal.RETURN_PLAYER,
            matchId = matchId,
            playerId = UUID.fromString(entry.playerId),
            destinationServer = entry.originServer,
        )
        publish(message)
        routeReturn(message)
    }

    private fun attemptRecoveredReturn(player: Player, recovery: PlayerRecovery) {
        val attempt = RecoveredReturnAttempt(player, recovery)
        if (recoveredReturnAttempts.putIfAbsent(player.uniqueId, attempt) != null) return
        repository.prepareRecoveredReturn(player.uniqueId, recovery.matchId).whenComplete { pending, failure ->
            Tasks.scheduler.runSync {
                try {
                    if (!started || recoveredReturnAttempts[player.uniqueId] !== attempt ||
                        plugin.server.getPlayer(player.uniqueId) !== player || !player.isOnline
                    ) return@runSync
                    if (failure != null) {
                        rememberRecoveredReturn(player, recovery)
                        plugin.logger.log(Level.SEVERE, "ArcEvents could not preserve recovered return ${player.uniqueId}", failure)
                        return@runSync
                    }
                    if (pending == null) {
                        // The exact route has already been acknowledged, removed, or replaced.
                        forgetRecoveredReturn(player.uniqueId, recovery)
                        return@runSync
                    }
                    val current = settings()
                    val originServer = pending.originServer
                    if (!current.network.returnToOrigin || originServer == current.serverId) {
                        forgetRecoveredReturn(player.uniqueId, recovery)
                        repository.acknowledgeReturn(player.uniqueId, recovery.matchId).whenComplete { acknowledged, acknowledgeFailure ->
                            if (acknowledgeFailure != null || acknowledged != true) {
                                plugin.logger.log(
                                    Level.WARNING,
                                    "ArcEvents could not acknowledge recovered return ${player.uniqueId}",
                                    acknowledgeFailure,
                                )
                            }
                        }
                        return@runSync
                    }
                    // SENT confirms packet submission, not a completed proxy transfer. A return
                    // requested during backend join may be ignored until that connection is ready.
                    rememberRecoveredReturn(player, recovery)
                    returnPlayer(player, recovery.matchId, originServer)
                } finally {
                    recoveredReturnAttempts.remove(player.uniqueId, attempt)
                }
            }
        }
    }

    /** Allow one retry after a full heartbeat, then respect the player's current server. */
    private fun transferDeadline() = clock() + settings().network.heartbeatSeconds * 2_000L

    private fun forgetRecoveredReturn(playerId: UUID, recovery: PlayerRecovery) {
        recoveredReturnRetries[playerId]?.takeIf { it.recovery == recovery }?.let { recoveredReturnRetries.remove(playerId, it) }
    }

    private fun rememberRecoveredReturn(player: Player, recovery: PlayerRecovery) {
        val playerId = player.uniqueId
        val previous = recoveredReturnRetries[playerId]
        if (previous?.player === player && previous.recovery == recovery) return
        if (previous != null || recoveredReturnRetries.size < MAX_PENDING_RECOVERY_RETURNS) {
            recoveredReturnRetries[playerId] = ReturnRetry(player, recovery, transferDeadline())
        } else {
            plugin.logger.log(Level.SEVERE, "ArcEvents recovered return retry limit reached; route remains durable for $playerId")
        }
    }

    private fun retryRecoveredReturns() {
        recoveredReturnRetries.entries.toList().forEach { (playerId, retry) ->
            val player = plugin.server.getPlayer(playerId)?.takeIf(Player::isOnline)
            if (player !== retry.player) recoveredReturnRetries.remove(playerId, retry)
            else if (clock() >= retry.deadlineMs) {
                recoveredReturnRetries.remove(playerId, retry)
                plugin.logger.severe("ArcEvents return timed out player=$playerId match=${retry.recovery.matchId}")
            } else attemptRecoveredReturn(player, retry.recovery)
        }
    }

    private fun replyAllowed(request: EventNetworkMessage, reply: EventNetworkMessage, origin: String): Boolean {
        val current = settings()
        val now = clock()
        return request.signal == EventNetworkSignal.START_REQUEST &&
            reply.signal == EventNetworkSignal.START_RESULT &&
            origin == current.hostServer &&
            origin in current.network.allowedOrigins &&
            reply.destinationServer == current.serverId &&
            reply.occurredAtMs >= now - START_MESSAGE_MAX_AGE_MS &&
            reply.occurredAtMs <= now + START_FUTURE_SKEW_MS
    }

    private fun receive(message: EventNetworkMessage, origin: String) {
        if (!started) return
        val generation = eventChannel
        val current = settings()
        val now = clock()
        if (origin !in current.network.allowedOrigins || origin == current.serverId) return
        if (message.occurredAtMs < now - MESSAGE_MAX_AGE_MS || message.occurredAtMs > now + FUTURE_SKEW_MS) return
        if (message.signal in START_SIGNALS &&
            (message.occurredAtMs < now - START_MESSAGE_MAX_AGE_MS || message.occurredAtMs > now + START_FUTURE_SKEW_MS)
        ) return
        Tasks.scheduler.runSync {
            if (!started || eventChannel !== generation) return@runSync
            when (message.signal) {
                EventNetworkSignal.QUEUE_CHANGED -> {
                    queueSize = message.queueSize ?: queueSize
                    // The signal carries only the queued count; reconcile it with the
                    // durable map without publishing another signal back to the sender.
                    refreshQueue(announce = false)
                    refreshNodes()
                }
                EventNetworkSignal.FIREARM_SOUND_CHANGED -> refreshFirearmSound()
                EventNetworkSignal.ROUTE_PLAYER -> route(message)
                EventNetworkSignal.RETURN_PLAYER -> routeReturn(message)
                EventNetworkSignal.RETURN_OBSERVED -> if (message.destinationServer == current.serverId) {
                    repository.acknowledgeReturn(UUID.fromString(message.playerId), UUID.fromString(message.matchId), current.serverId)
                        .whenComplete { _, failure ->
                            if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents return receipt failed for ${message.playerId}", failure)
                        }
                }
                EventNetworkSignal.START_REQUEST -> handleStartRequest(message, origin)
                EventNetworkSignal.START_RESULT -> Unit
                EventNetworkSignal.NODE_PROBE -> publish(
                    EventNetworkMessage.create(EventNetworkSignal.NODE_ACK, replyTo = message.eventId),
                )
                EventNetworkSignal.NODE_ACK -> debug.event("node_ack", "origin" to origin, "reply" to message.replyTo)
                EventNetworkSignal.MATCH_STARTED, EventNetworkSignal.MATCH_ENDED -> refreshNodes()
            }
        }
    }

    private fun handleStartRequest(message: EventNetworkMessage, origin: String) {
        val current = settings()
        val generation = eventChannel
        if (current.nodeMode != NodeMode.HOST || message.destinationServer != current.serverId) return
        val requesterId = message.requesterId?.let(UUID::fromString)
        val mode = EventMode.fromId(message.mode) ?: return
        if (mode.id !in supportedModes()) return
        val bypass = (message.practicePlayerName != null || current.eventControls.adminOverrideEnabled) && message.adminBypass
        reserveOnHost(
            requesterId,
            bypassOwner = bypass,
            preferredArenaId = message.preferredArenaId.takeIf {
                current.eventControls.creatorArenaSelectionEnabled || bypass
            },
            requesterOrigin = origin,
            mode = mode,
            requesterOnly = message.requesterOnly == true,
            practicePlayerName = message.practicePlayerName,
        ).whenComplete { result, failure ->
            if (!started || eventChannel !== generation) return@whenComplete
            val outcome = if (failure == null && result != null) result else ReservationStartResult.NETWORK_FAILURE
            runCatching {
                publish(EventNetworkMessage.create(
                    signal = EventNetworkSignal.START_RESULT,
                    destinationServer = origin,
                    replyTo = message.eventId,
                    startResult = outcome.name,
                ))
            }.onSuccess {
                debug.event("start_request_resolved", "origin" to origin, "request" to message.eventId, "result" to outcome)
            }.onFailure { publishFailure ->
                plugin.logger.log(Level.WARNING, "ArcEvents start result could not be published", publishFailure)
            }
        }
    }

    private fun canTransferToMatch(entry: QueueEntry?, playerId: UUID, matchId: UUID, destination: String): Boolean {
        val mode = entry?.let { EventMode.fromId(it.mode) } ?: return false
        return !settings().networkModeDisabled(mode) && EventRoutePolicy.toMatch(entry, playerId, matchId, destination, clock())
    }

    private fun route(message: EventNetworkMessage) {
        val playerId = message.playerId?.let(UUID::fromString) ?: return
        val matchId = message.matchId?.let(UUID::fromString) ?: return
        val destination = message.destinationServer ?: return
        val player = plugin.server.getPlayer(playerId) ?: return
        val attempt = joinAttempts[playerId]
        repository.loadQueueEntry(playerId).whenComplete { entry, failure ->
            Tasks.scheduler.runSync {
                if (!started || localPracticeActive(playerId) || joinAttempts[playerId] !== attempt ||
                    !player.isOnline || plugin.server.getPlayer(playerId) !== player) return@runSync
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents route authorization failed for $playerId", failure)
                    return@runSync
                }
                if (!canTransferToMatch(entry, playerId, matchId, destination)) {
                    debug.event("route_rejected", "player" to playerId, "match" to matchId, "destination" to destination)
                    return@runSync
                }
                player.sendEventMessage(locale.render("queue.reserved", player))
                if (settings().serverId == destination) {
                    handleJoin(player)
                } else if (settings().network.transferOnReservation) {
                    val retry = reservationTransferRetries[playerId]
                    if (retry?.player === player && retry.matchId == matchId && retry.destinationServer == destination) return@runSync
                    rememberReservationTransferRetry(player, matchId, destination)
                    if (!transferSent(player, matchId, destination)) {
                        player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.transfer", player))))
                    }
                }
            }
        }
    }

    private fun routeReturn(message: EventNetworkMessage) {
        val playerId = message.playerId?.let(UUID::fromString) ?: return
        val matchId = message.matchId?.let(UUID::fromString) ?: return
        val origin = message.destinationServer ?: return
        val attemptAtRead = joinAttempts[playerId]
        repository.loadQueueEntry(playerId).whenComplete { entry, failure ->
            Tasks.scheduler.runSync {
                if (!started || joinAttempts[playerId] !== attemptAtRead) return@runSync
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents return authorization failed for $playerId", failure)
                    return@runSync
                }
                if (!EventRoutePolicy.toOrigin(entry, playerId, matchId, origin)) {
                    debug.event("return_route_rejected", "player" to playerId, "match" to matchId, "origin" to origin)
                    return@runSync
                }
                val current = settings()
                val player = plugin.server.getPlayer(playerId) ?: return@runSync
                if (current.serverId != origin && current.serverId != entry?.destinationServer) {
                    reportReturn(requireNotNull(entry))
                    return@runSync
                }
                if (disposableHost(current) && current.serverId != origin) {
                    val attempt = recoveredReturnAttempts[playerId]
                    if (attempt == null || attempt.player !== player ||
                        attempt.recovery != PlayerRecovery(matchId, origin) ||
                        recoveredReturnRetries[playerId]?.recovery != attempt.recovery
                    ) {
                        debug.event("stale_return_message_ignored", "player" to playerId, "match" to matchId, "origin" to origin)
                        return@runSync
                    }
                }
                if (current.serverId == origin || !current.network.returnToOrigin) {
                    if (current.serverId == origin && transferInFlight(player, matchId)) {
                        debug.event("return_waiting_for_transfer", "player" to playerId, "match" to matchId)
                        return@runSync
                    }
                    player.sendEventMessage(locale.render("queue.returned", player))
                    repository.acknowledgeReturn(playerId, matchId).whenComplete { acknowledged, acknowledgeFailure ->
                        if (acknowledgeFailure != null || acknowledged != true) {
                            plugin.logger.log(
                                Level.WARNING,
                                "ArcEvents could not acknowledge returned player $playerId for $matchId",
                                acknowledgeFailure,
                            )
                        }
                    }
                } else {
                    returnPlayer(player, matchId, origin)
                }
            }
        }
    }

    private fun recoverOrphanedArrival(player: Player, entry: QueueEntry) {
        repository.markReturnPending(entry).whenComplete { pending, failure ->
            Tasks.scheduler.runSync {
                if (!started || !player.isOnline) return@runSync
                if (failure != null || pending == null) {
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not recover orphaned arrival ${entry.playerId}", failure)
                    return@runSync
                }
                finishPendingReturn(player, pending)
            }
        }
    }

    /** Keep the origin bound to the route without transferring an unrelated disposable-host join. */
    private fun preserveOrphanedRoute(player: Player, entry: QueueEntry) {
        repository.markReturnPending(entry).whenComplete { pending, failure ->
            Tasks.scheduler.runSync {
                if (!started) return@runSync
                if (failure != null || pending == null) {
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not preserve stale route ${entry.playerId}", failure)
                    return@runSync
                }
                debug.event(
                    "stale_route_preserved",
                    "player" to entry.playerId,
                    "match" to entry.matchId,
                    "origin" to entry.originServer,
                    "state" to pending.state,
                )
                if (pending.originServer == settings().serverId) finishPendingReturn(player, pending)
            }
        }
    }

    private fun disposableHost(current: ArcEventsConfig): Boolean =
        current.nodeMode == NodeMode.HOST && current.playerStateMode == PlayerStateMode.DISPOSABLE

    private fun finishPendingReturn(player: Player, entry: QueueEntry) {
        val matchId = UUID.fromString(requireNotNull(entry.matchId))
        if (settings().serverId == entry.originServer || !settings().network.returnToOrigin) {
            player.sendEventMessage(locale.render("queue.returned", player))
            repository.acknowledgeReturn(player.uniqueId, matchId).whenComplete { acknowledged, failure ->
                if (failure != null || acknowledged != true) {
                    plugin.logger.log(Level.WARNING, "ArcEvents could not acknowledge returned player ${player.uniqueId} for $matchId", failure)
                }
            }
        } else {
            returnRecoveredPlayer(player, PlayerRecovery(matchId, entry.originServer))
        }
    }

    private fun transferSent(player: Player, matchId: UUID?, destination: String): Boolean {
        if (localPracticeActive(player.uniqueId)) return false
        val now = clock()
        val previous = submittedTransfers[player]
        if (previous != null && previous.matchId == matchId && previous.destination == destination && now < previous.retryAtMs) return true
        if (transfer.connect(player, BackendServerId.of(destination)) != BackendTransferResult.SENT) return false
        // A global heartbeat may follow the first packet by a single tick. Give this submission a full interval.
        if (matchId != null) submittedTransfers[player] = SubmittedTransfer(matchId, destination, now + settings().network.heartbeatSeconds * 1_000L)
        return true
    }

    private fun maintain() {
        if (!started) return
        val now = clock()
        submittedTransfers.entries.removeIf { (player, sent) ->
            now >= sent.retryAtMs || plugin.server.getPlayer(player.uniqueId) !== player || !player.isOnline
        }
        repository.expireReservations(now).whenComplete { expired, failure ->
            Tasks.scheduler.runSync {
                if (!started) return@runSync
                if (failure != null) {
                    plugin.logger.log(Level.WARNING, "ArcEvents expired reservation recovery failed", failure)
                } else {
                    expired.orEmpty().forEach {
                        plugin.logger.warning("ArcEvents arrival timed out match=${it.matchId} player=${it.playerId} from=${it.originServer} to=${it.destinationServer}")
                        publishReturnRoute(it)
                    }
                }
            }
        }
        repository.cleanup(now)
        if (!redis.isSubscriptionActive()) redis.init()
        retryReservationTransfers()
        retryRecoveredReturns()
        refresh(reconcile = true)
        heartbeat()
    }

    private fun rememberReservationTransferRetry(player: Player, matchId: UUID, destinationServer: String, recovery: Boolean = false) {
        val playerId = player.uniqueId
        if (reservationTransferRetries.containsKey(playerId) || reservationTransferRetries.size < MAX_PENDING_RESERVATION_TRANSFERS) {
            reservationTransferRetries[playerId] = ReservationTransferRetry(player, matchId, destinationServer, recovery, transferDeadline())
        } else {
            plugin.logger.log(Level.SEVERE, "ArcEvents reservation transfer retry limit reached; route remains durable for $playerId")
        }
    }

    private fun retryReservationTransfers() {
        reservationTransferRetries.entries.toList().forEach { (playerId, retry) ->
            if (plugin.server.getPlayer(playerId) !== retry.player || !retry.player.isOnline) {
                reservationTransferRetries.remove(playerId, retry)
                return@forEach
            }
            if (!reservationTransferAttempts.add(playerId)) return@forEach
            repository.loadQueueEntry(playerId).whenComplete { entry, failure ->
                Tasks.scheduler.runSync {
                    try {
                        if (!started) return@runSync
                        if (reservationTransferRetries[playerId] !== retry) return@runSync
                        if (failure != null) return@runSync
                        val ownsRoute = if (retry.recovery) entry?.matchId == retry.matchId.toString() &&
                            entry.playerId == playerId.toString() && entry.destinationServer == retry.destinationServer &&
                            entry.state in setOf(QueueState.ARRIVED, QueueState.MATCHED)
                        else canTransferToMatch(entry, playerId, retry.matchId, retry.destinationServer)
                        val player = plugin.server.getPlayer(playerId)
                        if (!ownsRoute || player !== retry.player || !player.isOnline) {
                            reservationTransferRetries.remove(playerId, retry)
                            return@runSync
                        }
                        if (clock() >= retry.deadlineMs) {
                            reservationTransferRetries.remove(playerId, retry)
                            plugin.logger.severe("ArcEvents transfer timed out player=$playerId match=${retry.matchId} destination=${retry.destinationServer}")
                            if (!retry.recovery) cancelWaiting(requireNotNull(entry))
                            return@runSync
                        }
                        // SENT only submitted a proxy packet. This same connection still owns the exact route.
                        runCatching { transferSent(player, retry.matchId, retry.destinationServer) }
                            .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents reservation transfer retry failed for $playerId", it) }
                    } finally {
                        reservationTransferAttempts.remove(playerId)
                    }
                }
            }
        }
    }

    private fun scheduleMaintenance(periodTicks: Long) {
        require(periodTicks > 0L)
        if (maintenanceTask != null && maintenancePeriodTicks == periodTicks) return
        val candidate = Tasks.scheduler.runTimer(periodTicks, periodTicks) { maintain() }
        maintenanceTask?.cancel()
        maintenanceTask = candidate
        maintenancePeriodTicks = periodTicks
    }

    private fun refresh(reconcile: Boolean = false) {
        refreshQueue(announce = true, reconcile = reconcile)
        refreshNodes()
        refreshFirearmSound()
    }

    private fun transferInFlight(player: Player, matchId: UUID): Boolean =
        submittedTransfers[player]?.let { it.matchId == matchId && clock() < it.retryAtMs } == true

    private fun refreshQueue(announce: Boolean, reconcile: Boolean = false) {
        val batch = if (reconcile) currentReservation() else null
        val generation = eventChannel
        repository.loadQueue(clock()).whenComplete { queue, failure ->
            if (reconcile && failure == null && queue != null) Tasks.scheduler.runSync {
                if (!started || eventChannel !== generation) return@runSync
                if (batch != null) reconcileReservation(batch, queue)
                reconcileRoutes(queue)
            }
            if (failure == null && queue != null) {
                queueSize = queue.count { it.state == ru.ruscrafting.events.network.QueueState.QUEUED }
                if (announce && started) {
                    publish(EventNetworkMessage.create(EventNetworkSignal.QUEUE_CHANGED, queueSize = queueSize))
                }
            }
        }
    }

    /** Reuse the regular queue read. Lost pub/sub messages and restarts must not strand an online player. */
    private fun reconcileRoutes(queue: List<QueueEntry>) {
        val current = settings()
        for (entry in queue) {
            if (entry.state == QueueState.QUEUED || entry.state == QueueState.RESERVED) continue
            val id = UUID.fromString(entry.playerId)
            val matchId = UUID.fromString(entry.matchId)
            if (entry.state == QueueState.RETURN_PENDING) {
                val player = plugin.server.getPlayer(id)?.takeIf(Player::isOnline) ?: continue
                if (transferInFlight(player, matchId) || recoveredReturnAttempts.containsKey(id) ||
                    recoveredReturnRetries.containsKey(id) || recoveryPending(id) || activeMatchParticipant(entry)) continue
                if (entry.originServer == current.serverId) acknowledgePresent(entry) else reportReturn(entry)
            } else if (current.nodeMode == NodeMode.HOST && entry.destinationServer == current.serverId &&
                !activeMatchParticipant(entry) && (!recoveryPending(id) || parkedPractice(entry))) {
                repository.markReturnPending(entry).whenComplete { pending, failure ->
                    if (failure != null) plugin.logger.log(Level.SEVERE, "ArcEvents stale match cleanup failed player=$id match=$matchId", failure)
                    else if (pending != null) plugin.logger.warning("ArcEvents closed orphaned ${entry.state} player=$id match=$matchId")
                }
            }
        }
    }

    private fun refreshNodes() {
        val current = settings()
        val leaseMillis = current.network.heartbeatStaleSeconds * 1_000L
        val presence = requireNotNull(nodePresence)
        if (leaseMillis != nodePresenceLeaseMillis) {
            nodePresenceLeaseMillis = leaseMillis
            presence.updateLeaseMillis(leaseMillis)
        }
        presence.refresh().whenComplete { refreshed, failure ->
            if (failure != null || refreshed == null) return@whenComplete
            nodes = refreshed.values.sortedBy(HostNode::serverId)
            if (refreshed.rejected.isNotEmpty()) {
                debug.event("node_presence_rejected", "reasons" to refreshed.rejected)
            }
        }
    }

    /** Constant-time in-memory gauge safe for runtime health sampling. */
    fun activeLeaseCount(): Int = nodePresence?.activeLeaseCount() ?: 0

    private fun supportedModes(): List<String> {
        val current = settings()
        return EventMode.entries.filter { mode ->
            !current.networkModeDisabled(mode) && (mode != EventMode.BREACH || current.nodeMode == NodeMode.RELAY || current.canHostBreach)
        }.map(EventMode::id)
    }

    private fun heartbeat() {
        val current = settings()
        val (matchId, phase) = matchState()
        val arenaReady = arenaReady()
        requireNotNull(nodePresence).publish(
            HostNode(
                serverId = current.serverId,
                mode = current.nodeMode.name,
                available = current.nodeMode == NodeMode.HOST && arenaReady && matchId == null,
                arenaReady = arenaReady,
                phase = if (phase == MatchPhase.INTERMISSION && tttRefill() == null) MatchPhase.RESOLVING else phase,
                matchId = matchId?.toString(),
                queueSize = queueSize,
                capacity = if (current.nodeMode == NodeMode.HOST) maxOf(
                    current.ttt.maximumPlayers, current.arcade.run { maxOf(gunGame.maximumPlayers, crown.maximumPlayers, breach.maximumPlayers, disasters.maximumPlayers) },
                ) else 0,
                heartbeatAtMs = clock(),
                arenaIds = if (current.nodeMode == NodeMode.HOST) {
                    readyArenaIds()
                } else {
                    emptyList()
                },
                supportedModes = supportedModes(),
            ),
        )
    }

    override fun close() {
        started = false
        synchronized(firearmSoundLock) { firearmSoundLifecycle = Any(); firearmSoundRefresh++ }
        joinAttempts.clear()
        maintenanceTask?.cancel()
        maintenanceTask = null
        maintenancePeriodTicks = 0L
        eventChannel?.close()
        eventChannel = null
        nodePresence?.close()
        nodePresence = null
        nodes = emptyList()
        recoveredReturnRetries.clear()
        reservationTransferRetries.clear()
        reservationTransferAttempts.clear()
        recoveredReturnAttempts.clear()
        submittedTransfers.clear()
        startInFlight.set(false)
    }

    companion object {
        private const val MESSAGE_MAX_AGE_MS = 15 * 60 * 1_000L
        private const val FUTURE_SKEW_MS = 60_000L
        private const val START_MESSAGE_MAX_AGE_MS = 10_000L
        private const val START_FUTURE_SKEW_MS = 2_000L
        private const val MAX_PENDING_RECOVERY_RETURNS = 256
        private const val MAX_PENDING_RESERVATION_TRANSFERS = 256
        private val START_SIGNALS = setOf(EventNetworkSignal.START_REQUEST, EventNetworkSignal.START_RESULT)
    }
}
