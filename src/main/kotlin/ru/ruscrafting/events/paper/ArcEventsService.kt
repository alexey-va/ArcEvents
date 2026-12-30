package ru.ruscrafting.events.paper

import ru.arc.paper.playerstate.PaperPlayerLoadout
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.title.Title
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.teleport.ScopedTeleportAuthorizer
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.config.PlayerStateMode
import ru.ruscrafting.events.config.TttSettings
import ru.ruscrafting.events.domain.MatchEndReason
import ru.ruscrafting.events.domain.MatchOutcome
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.EventRecoveryGate
import ru.ruscrafting.events.domain.ParticipantStatus
import ru.ruscrafting.events.domain.PlayerEventStats
import ru.ruscrafting.events.domain.CombatRecord
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.GunGameProgression
import ru.ruscrafting.events.domain.RosterEntry
import ru.ruscrafting.events.domain.RosterStatus
import ru.ruscrafting.events.domain.RoleAllocationSettings
import ru.ruscrafting.events.domain.QueuedPlayer
import ru.ruscrafting.events.domain.PracticeRoster
import ru.ruscrafting.events.domain.TttMatch
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.ArcadeMatch
import ru.ruscrafting.events.domain.ArcadeRules
import ru.ruscrafting.events.domain.TttMatchEngine
import ru.ruscrafting.events.domain.TttMatchRuntime
import ru.ruscrafting.events.domain.TttParticipant
import ru.ruscrafting.events.domain.TttRole
import ru.ruscrafting.events.domain.TttTeam
import ru.ruscrafting.events.domain.ZombieKind
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesStatus
import ru.ruscrafting.events.domain.team
import ru.ruscrafting.events.network.QueueEntry
import ru.ruscrafting.events.network.QueueState
import ru.ruscrafting.events.network.ReservationBatch
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import kotlin.math.ceil
import kotlin.math.max
import kotlin.random.Random

data class ServiceSnapshot(
    val serverId: String,
    val nodeMode: NodeMode,
    val hostServer: String,
    val redisConnected: Boolean,
    val hostAvailable: Boolean,
    val arenaReady: Boolean,
    val arenaId: String?,
    val queueSize: Int,
    val matchId: UUID?,
    val phase: MatchPhase?,
    val participants: Int,
    val alive: Int,
    val traitors: Int,
    val detectives: Int,
    val recoveryPending: Int,
    val secondsRemaining: Long,
)

internal data class EventAdminStatus(
    val phase: MatchPhase?,
    val players: Int,
    val queue: Int?,
    val recovery: Int?,
)

enum class AdminStopResult { MATCH, RESERVATION, NO_MATCH }

enum class DebugMutationResult {
    APPLIED,
    MUTATIONS_DISABLED,
    WRONG_NODE,
    ARENA_UNAVAILABLE,
    BUILDER_AREA_UNAVAILABLE,
    BUSY,
    INSUFFICIENT_PLAYERS,
    NO_MATCH,
    WRONG_PHASE,
    PLAYER_NOT_FOUND,
    NOT_PARTICIPANT,
    NOT_ALIVE,
    INVALID_ARGUMENT,
    ROLE_INVARIANT,
    INVENTORY_FULL,
    BODY_NOT_FOUND,
    GUEST_NOT_READY,
    GUEST_TOO_FAR,
    GUEST_INVITE_CANCELLED,
    GUEST_INVITE_EXPIRED,
    PRECONDITION_FAILED,
    INTERNAL_ERROR,
}

class ArcEventsService(
    private val plugin: Plugin,
    private val settings: () -> ArcEventsConfig,
    private val locale: ArcEventsLocale,
    private val escrow: PlayerStateEscrow,
    private val items: TttItems,
    private val firearms: TttFirearms,
    private val hud: TttHud,
    private val lootScene: TttLootScene,
    private val smokeGrenades: TttSmokeGrenades,
    private val network: EventNetworkCoordinator,
    private val debug: ArcEventsDebug,
    private val redisConnected: () -> Boolean,
    private val arenaPool: ArenaPool,
    private val weaponPoints: ArenaWeaponPointEditor,
    private val lootSpawner: TttLootSpawner,
    private val packetDisplays: PaperPacketDisplays,
    private val clock: () -> Long = System::currentTimeMillis,
    private val clientProtocol: (Player) -> Int = ClientProtocolResolver()::resolve,
    private val work: EventWork? = null,
    private val scopes: TttScopes? = null,
    private val scopePreviewItemId: (ItemStack) -> String? = { null },
    chunkTickets: ru.arc.paper.chunk.PaperChunkTicketRegistry? = null,
    private val shots: FirearmShots = FirearmShots(packetDisplays, { settings().ui.particles }, { settings().ui.sounds },
        soundPreset = network::firearmSoundPreset),
) : ArcEventsGameplayBoundary, AutoCloseable {
    /** Another ArcEvents mode may own a durable inventory without joining the finite match roster. */
    internal var independentInventoryOwner: (UUID) -> Boolean = { false }
    internal var builderGuide: BuilderZombiesSidebar? = null
    private val manualRecoveryKey = NamespacedKey(plugin, "manual_recovery")
    private val builderReady = mutableSetOf<UUID>()
    private var builderOpening: BuilderOpening? = null
    private val localChat = TttLocalChat(plugin.server, settings, locale)
    private class BuilderOpening(
        val admin: Player,
        val difficulty: ZombiesDifficulty,
        val guests: List<Player>,
        val destination: World,
        val expiresAt: Long,
        val awaiting: MutableSet<UUID>,
    ) {
        val token: String = UUID.randomUUID().toString()
        val roster = listOf(admin) + guests
        val players = roster.mapTo(mutableSetOf(), Player::getUniqueId)
        val invited = awaiting.toSet()
        val result = CompletableFuture<DebugMutationResult>()
        var timeout: ScheduledTask? = null
    }
    private data class MapSpawnReturn(
        val matchId: UUID,
        val origin: Location,
        val movementToleranceSquared: Double,
        var secondsRemaining: Int,
        var task: ScheduledTask? = null,
    )

    private val runtime = TttMatchRuntime(engine = ::engine, clock = clock)
    private val match: TttMatch?
        get() = runtime.current
    private val arcade = ArcadeSession(plugin, settings, locale, items, firearms, arenaPool, network, escrow,
        ::teleport, ::recoverPlayer, { player, recovery -> completeRecovery(player, recovery) }, ::clearWeaponState,
        packetDisplays, clock, hud, work, practiceOpponent = { practiceFighters?.actor(it) }, crownHit = ::hitByCrownGadget, chunkTickets = chunkTickets)
    private var arcadeRules: ArcadeRules? = null
    private var nextDebugZombiesDifficulty = ZombiesDifficulty.CLASSIC
    private var reservation: ReservationBatch? = null
    private val lostReservations = mutableSetOf<UUID>()
    private var reservationTimeout: ScheduledTask? = null
    private var practice: PracticeRoster? = null
    private var practiceFighters: PracticeFighters? = null
    private var pendingPracticeAttack: Pair<UUID, UUID>? = null
    /** Gameplay and phase clocks are immutable for one reservation and its resulting match. */
    private var matchSettings: TttSettings? = null
    private val arrivals = linkedMapOf<UUID, QueueEntry>()
    private val arrivalOperations = mutableMapOf<UUID, CompletableFuture<Boolean>>()
    private val leaveOnArrival = mutableMapOf<UUID, Player>()
    private var preparingPlayers: UUID? = null
    private val eventRecoveries = mutableMapOf<UUID, PlayerRecovery>()
    private val disposableOrigins = mutableMapOf<UUID, EventLocation>()
    // Older Parkour versions journalled private practices. Finish those snapshots once,
    // without treating the restored inventory as a new, disposable kit.
    private val legacyPracticeMatches = if (settings().playerStateMode == PlayerStateMode.DISPOSABLE) {
        escrow.pendingPlayers().mapNotNullTo(mutableSetOf()) { escrow.pendingRecovery(it)?.matchId }
    } else emptySet()
    private val arrivalPlayers = java.util.concurrent.ConcurrentHashMap.newKeySet<UUID>()
    private val sessionTasks = mutableListOf<ScheduledTask>()
    private var mainTickTask: ScheduledTask? = null
    private val radarTasks = mutableMapOf<UUID, ScheduledTask>()
    private val teleportAuthorizer = ScopedTeleportAuthorizer()
    private var projectiles = linkedMapOf<UUID, Entity>()
    private val bodyRegistry = TttBodyRegistry(plugin, locale, packetDisplays, clock, work)
    private val firearmControls = FirearmControls(shots, clock)
    private val reloadTasks = mutableMapOf<UUID, ScheduledTask>()
    private val mapSpawnReturns = mutableMapOf<UUID, MapSpawnReturn>()
    private var pendingHit: PendingHitContext? = null
    private var roundReport: RoundReportView? = null
    private val projectileMatchKey = NamespacedKey(plugin, "projectile_match")
    private var cleanupRetryTask: ScheduledTask? = null
    private val recoveryReadFailures = mutableSetOf<UUID>()
    private var recoveryCatalogFailureLogged = false
    @Volatile
    private var started = false
    internal val arenaLogin = ArenaLoginSpawn(plugin.server, settings)

    fun start() {
        check(!started)
        arenaLogin.refresh()
        started = true
        plugin.server.onlinePlayers.forEach(::handleJoin)
        mainTickTask = Tasks.scheduler.runTimer(20L, 20L) { tick() }
    }

    fun snapshot(): ServiceSnapshot {
        val current = settings()
        val active = match
        val pendingReservation = reservation
        val arcadeMatch = arcade.current
        return ServiceSnapshot(
            serverId = current.serverId,
            nodeMode = current.nodeMode,
            hostServer = current.hostServer,
            redisConnected = redisConnected(),
            hostAvailable = network.hostAvailable(),
            arenaReady = network.advertisedArenaReady(),
            arenaId = arenaPool.active()?.id,
            queueSize = network.queueSize,
            matchId = active?.matchId ?: arcadeMatch?.matchId ?: pendingReservation?.matchId,
            phase = active?.phase ?: arcadeMatch?.phase ?: pendingReservation?.let { MatchPhase.RESERVED },
            participants = active?.participants?.size ?: arcadeMatch?.participants?.size ?: pendingReservation?.entries?.size ?: 0,
            alive = active?.let(::visibleAliveCount) ?: arcadeMatch?.participants?.values?.count { it.status == ParticipantStatus.ALIVE } ?: 0,
            traitors = active?.alive()?.count { it.role == TttRole.TRAITOR } ?: 0,
            detectives = active?.alive()?.count { it.role == TttRole.DETECTIVE } ?: 0,
            recoveryPending = totalPendingCount(),
            secondsRemaining = (if (arcadeMatch != null) arcade.secondsRemaining() else phaseRemainingSeconds(active)).toLong(),
        )
    }

    fun matchState(): Pair<UUID?, MatchPhase?> = match?.let { (it.sessionId ?: it.matchId) to it.phase }
        ?: arcade.current?.let { it.matchId to it.phase }
        ?: reservation?.let { it.matchId to MatchPhase.RESERVED }
        ?: (null to null)
    override fun currentMode(): EventMode? = if (match != null) EventMode.TTT else arcade.current?.mode ?: reservation?.mode
    fun arcadeSnapshot(): ArcadeMatch? = arcade.current
    fun currentMatch(): TttMatch? = match
    fun participant(playerId: UUID): TttParticipant? = match?.participant(playerId)
    fun ownsActiveRoute(entry: QueueEntry): Boolean {
        val playerId = runCatching { UUID.fromString(entry.playerId) }.getOrNull() ?: return false
        val matchId = entry.matchId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return false
        val pending = reservation
        if (pending?.matchId == matchId && pending.entries.any { it.playerId == entry.playerId }) return true
        val tttParticipant = match?.takeIf { it.recoveryId(playerId) == matchId }?.participant(playerId)
        if (tttParticipant?.status?.let { it != ParticipantStatus.RESTORED } == true) return true
        val arcadeParticipant = arcade.current?.takeIf { it.matchId == matchId }?.participants?.get(playerId)
        return arcadeParticipant?.status?.let { it != ParticipantStatus.RESTORED } == true
    }
    fun stats(playerId: UUID): PlayerEventStats = network.stats(playerId)
    fun queueEntry(playerId: UUID): CompletableFuture<QueueEntry?> = network.queueEntry(playerId)
    fun queueState(playerId: UUID): CompletableFuture<QueueState?> = network.queueState(playerId)
    fun queueControl(playerId: UUID): CompletableFuture<QueueControlSnapshot> = network.queueControl(playerId)
    fun modeUnavailable(mode: EventMode): ReservationStartResult? = network.startUnavailable(mode)

    /** A menu can outlive its match. Never let a stale click cancel the next one. */
    fun leaveRoute(player: Player, matchId: String): CompletableFuture<Unit> =
        network.queueEntry(player.uniqueId).thenCompose { entry -> onMain {
            val id = player.uniqueId
            if (!started || !player.isOnline || plugin.server.getPlayer(id) !== player || entry?.matchId != matchId || entry.playerId != id.toString() ||
                independentInventoryOwner(id) || isParticipant(id) || escrow.isLocked(id)) return@onMain CompletableFuture.completedFuture(Unit)
            if (hasPendingRecovery(id)) {
                if (id in pendingPlayers(UUID.fromString(matchId)).orEmpty()) {
                    recoverPlayer(player) { result -> result.onSuccess { recovery ->
                        if (recovery != null) completeRecovery(player, recovery)
                    }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents entry recovery failed for $id", it) } }
                }
                CompletableFuture.completedFuture(Unit)
            } else network.leaveRoute(player, entry)
        }.thenCompose { it } }
    fun selectableArenaIds(): List<String> = network.selectableArenaIds()
    fun selectableArenaIds(mode: EventMode): List<String> = network.selectableArenaIds(mode)
    fun defaultArenaId(mode: EventMode = EventMode.TTT): String? = network.defaultArenaId(mode)
    fun report(): RoundReportView? = roundReport
    fun bodyId(entityId: UUID): UUID? = bodyRegistry.bodyId(entityId)
    override fun isParticipant(playerId: UUID): Boolean =
        playerId in arrivalPlayers || arcade.isParticipant(playerId) || match?.participant(playerId)?.status?.let { it != ParticipantStatus.RESTORED } == true
    override fun isPracticeParticipant(playerId: UUID): Boolean = practice?.let { roster ->
        roster.ownerId == playerId && roster.matchId == matchIdentity() && isParticipant(playerId)
    } == true
    override fun isForeignPracticeLoot(playerId: UUID, item: Item): Boolean = practice?.let { roster ->
        roster.ownerId != playerId && roster.matchId == matchIdentity() && items.belongsTo(item.itemStack, roster.matchId.toString())
    } == true
    override fun choosingKit(playerId: UUID) = arcade.choosingKit(playerId)
    override fun interruptBreachHold(playerId: UUID, destination: Location?) = arcade.interruptBreachHold(playerId, destination)
    override fun isAlive(playerId: UUID): Boolean = arcade.isAlive(playerId) || participant(playerId)?.status == ParticipantStatus.ALIVE
    fun canViewNameplate(viewerId: UUID, targetId: UUID): Boolean {
        val current = match ?: return false
        if (current.phase !in LIVE_PHASES) return false
        val viewer = current.participant(viewerId) ?: return false
        val target = current.participant(targetId) ?: return false
        return viewer.status != ParticipantStatus.RESTORED && target.status in setOf(
            ParticipantStatus.RESERVED,
            ParticipantStatus.ALIVE,
        )
    }
    override fun matchIdentity(): UUID? = match?.matchId ?: matchState().first
    override fun phase(): MatchPhase? = match?.phase ?: arcade.current?.phase
        ?: reservation?.let { MatchPhase.RESERVED }
        ?: arrivalPlayers.takeIf { it.isNotEmpty() }?.let { MatchPhase.RESTORING }
    fun activeMatchId(): String? = matchIdentity()?.toString()
    fun arenaReady(): Boolean = arenaPool.anyReady()
    fun activeArenaId(): String? = arenaPool.active()?.id
    fun isPracticeMatch(matchId: UUID): Boolean = practice?.matchId == matchId
    fun arenaEntries(): List<ArenaPoolEntry> = arenaPool.entries()
    fun selectNextArena(id: String?): Boolean = arenaPool.selectNext(id)

    fun roster(viewerId: UUID): RosterView? {
        val current = match ?: return null
        if (current.phase != MatchPhase.ACTIVE) return null
        val viewer = current.participant(viewerId) ?: return null
        val discoveredVictims = bodyRegistry.records().filter(BodyRecord::discovered).map(BodyRecord::victimId).toSet()
        return RosterView(current.participants.values.sortedBy(TttParticipant::playerName).map { participant ->
            val status = when {
                participant.status == ParticipantStatus.DISCONNECTED -> RosterStatus.DISCONNECTED
                participant.status == ParticipantStatus.ALIVE || participant.status == ParticipantStatus.RESERVED -> RosterStatus.ALIVE
                participant.playerId in discoveredVictims -> RosterStatus.CONFIRMED_DEAD
                else -> RosterStatus.MISSING
            }
            val visibleRole = when {
                participant.playerId == viewerId -> participant.role
                participant.role == TttRole.DETECTIVE -> participant.role
                participant.playerId in discoveredVictims -> participant.role
                viewer.role == TttRole.TRAITOR && participant.role == TttRole.TRAITOR -> participant.role
                else -> null
            }
            RosterEntry(participant.playerId, participant.playerName, status, visibleRole)
        })
    }

    fun bodyEvidence(viewerId: UUID, bodyId: UUID): BodyEvidenceView? {
        val current = match ?: return null
        if (current.participant(viewerId) == null) return null
        val body = bodyRegistry.get(bodyId)?.takeIf { it.matchId == current.matchId && it.discovered } ?: return null
        return BodyEvidenceView(
            bodyId = body.bodyId,
            victimId = body.victimId,
            victimName = body.victimName,
            role = body.role,
            secondsSinceDeath = ((clock() - body.killedAtMs).coerceAtLeast(0) / 1_000L),
            weaponKey = body.weaponKey,
            finalDamage = body.finalDamage,
            headshot = body.headshot,
            dnaAvailable = body.killerId?.let { killerId ->
                clock() - body.killedAtMs <= settings().weapons.dnaSeconds * 1_000L && isAlive(killerId)
            } == true,
            detectiveCalled = body.detectiveCalled,
        )
    }

    /** FIFO refill uses only the remaining seats, and only while the existing session lacks a playable roster. */
    fun tttRefill(): TttRefill? {
        val waiting = match ?: return null
        if (waiting.phase != MatchPhase.INTERMISSION || waiting.sessionId == null || reservation != null || preparingPlayers != null) return null
        val retained = waiting.alive().size
        val rules = activeTtt()
        if (retained !in 1 until rules.minimumPlayers) return null
        val arena = arenaPool.active() ?: return null
        return TttRefill(waiting.sessionId, arena.id, (rules.minimumPlayers - retained)..(rules.maximumPlayers - retained))
    }

    fun onReservation(batch: ReservationBatch): Boolean {
        if (batch.continuingSessionId != null) {
            val available = tttRefill() ?: return false
            if (!started || settings().nodeMode != NodeMode.HOST || available.sessionId != batch.continuingSessionId ||
                batch.mode != EventMode.TTT || batch.practice || batch.entries.size !in available.seats ||
                batch.entries.any { isParticipant(UUID.fromString(it.playerId)) } ||
                batch.preferredArenaId !in setOf(null, "auto", available.arenaId)) return false
            awaitArrivals(batch)
            return true
        }
        if (!started || settings().nodeMode != NodeMode.HOST || match != null || arcade.current != null || reservation != null) {
            return false
        }
        if (batch.practice && (batch.requesterId == null || batch.entries.singleOrNull()?.playerId != batch.requesterId.toString())) return false
        val preferred = if (batch.mode.usesSharedArenas) batch.preferredArenaId else batch.mode.primaryArenaId
        if (arenaPool.reserve(batch.matchId, preferred, batch.mode) == null) return false
        matchSettings = settings().ttt.let { if (batch.practice && batch.mode == EventMode.TTT) it.copy(minimumPlayers = 4) else it }
        val ttt = activeTtt()
        practice = if (batch.practice) PracticeRoster.create(batch.matchId, batch.entries.single().queuedPlayer(), batch.mode,
            maxOf(ttt.minimumPlayers, minOf(ttt.detectiveMinimumPlayers, ttt.maximumPlayers, 6))) else null
        arcadeRules = batch.mode.takeUnless { it == EventMode.TTT }?.let { settings().arcade.rules(it) }
        awaitArrivals(batch)
        debug.event("reservation_created", "match" to batch.matchId, "players" to batch.entries.size)
        return true
    }

    private fun awaitArrivals(batch: ReservationBatch) {
        reservation = batch
        arrivals.clear()
        lostReservations.clear()
        reservationTimeout?.cancel()
        reservationTimeout = Tasks.scheduler.runLater(settings().network.reservationSeconds * 20L) {
            if (reservation === batch) startReservedRoster(timedOut = true)
        }
    }

    fun currentReservation(): ReservationBatch? = reservation

    fun reconcileReservation(batch: ReservationBatch, routes: List<QueueEntry>) {
        if (reservation !== batch) return
        val routed = routes.asSequence()
            .filter { it.matchId == batch.matchId.toString() && it.state != QueueState.RETURN_PENDING }
            .mapTo(mutableSetOf(), QueueEntry::playerId)
        batch.entries.filterNot { it.playerId in routed }.forEach(::reservationLost)
    }

    fun reservationLost(entry: QueueEntry) {
        val batch = reservation ?: return
        if (entry.matchId != batch.matchId.toString() || entry.mode != batch.mode.id || batch.entries.none {
                it.playerId == entry.playerId && it.originServer == entry.originServer && it.destinationServer == entry.destinationServer
            }) return
        val id = UUID.fromString(entry.playerId)
        if (id in arrivals || id in arrivalOperations || !lostReservations.add(id)) return
        plugin.logger.severe("ArcEvents route lost before arrival match=${batch.matchId} mode=${batch.mode.id} player=$id origin=${entry.originServer}")
        checkReservationRoster(batch)
    }

    private fun departReservation(playerId: UUID) {
        arrivals.remove(playerId)
        val batch = reservation ?: return
        if (batch.entries.none { it.playerId == playerId.toString() } || !lostReservations.add(playerId)) return
        checkReservationRoster(batch)
    }

    private fun checkReservationRoster(batch: ReservationBatch) {
        val remaining = batch.entries.size - lostReservations.size
        val minimum = when {
            batch.practice || batch.continuingSessionId != null -> 1
            batch.mode == EventMode.TTT -> activeTtt().minimumPlayers
            else -> requireNotNull(arcadeRules).minimumPlayers
        }
        if (remaining < minimum || arrivals.size == remaining) startReservedRoster()
    }

    /** Compatibility for synchronous adapters; production awaits onArrivalAsync. */
    fun onArrival(entry: QueueEntry): Boolean = onArrivalAsync(entry).let {
        check(it.isDone) { "Arrival isolation is asynchronous" }
        it.join()
    }

    fun onArrivalAsync(entry: QueueEntry): CompletableFuture<Boolean> {
        fun rejected() = CompletableFuture.completedFuture(false)
        if (independentInventoryOwner(UUID.fromString(entry.playerId))) return rejected()
        val batch = reservation ?: return rejected()
        if (entry.matchId != batch.matchId.toString() || entry.mode != batch.mode.id) return rejected()
        val playerId = UUID.fromString(entry.playerId)
        if (playerId in lostReservations) return rejected()
        if (batch.entries.none { it.playerId == entry.playerId && it.originServer == entry.originServer }) return rejected()
        val player = plugin.server.getPlayer(playerId)?.takeIf(Player::isOnline) ?: return rejected()
        if (batch.practice && !player.hasPermission("arcevents.admin")) return rejected()
        arrivalOperations[playerId]?.let { return it }
        if (escrow.pendingAnotherMatch(playerId, batch.matchId)) return rejected()
        if (playerId in arrivals) return CompletableFuture.completedFuture(true)
        if (playerId in arrivalPlayers) {
            val previous = eventRecoveries[playerId]
            if (previous == PlayerRecovery(batch.matchId, entry.originServer)) return CompletableFuture.completedFuture(true)
            if (hasPendingRecovery(playerId)) return rejected()
            clearDisposableArrival(playerId, previous?.matchId)
            if (playerId in arrivalPlayers) return rejected()
        }
        val disposable = disposablePlayerState(batch.matchId)
        val result = CompletableFuture<Boolean>()
        exitTravel.remove(playerId)
        arrivalOperations[playerId] = result
        commitPlayerMutation(batch.matchId, listOf(player), mapOf(playerId to entry.originServer), clock(),
            isCurrent = { started && reservation === batch && playerId !in lostReservations && player.isOnline && !independentInventoryOwner(playerId) },
        ) {
            arrivalPlayers += playerId
            eventRecoveries[playerId] = PlayerRecovery(batch.matchId, entry.originServer)
            rememberDisposableOrigin(player, batch.matchId)
            if (disposable) resetDisposablePlayer(player)
            items.clearForEvent(player, practice = batch.practice)
            if (!disposable) player.saveData()
            CompletableFuture.completedFuture(Unit)
        }.whenComplete { _, failure -> onMain {
            arrivalOperations.remove(playerId, result)
            val requestedExit = leaveOnArrival.remove(playerId) === player && started && player.isOnline &&
                plugin.server.getPlayer(playerId) === player
            if (failure != null) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not isolate arrival $playerId", failure)
                if (disposable) {
                    runCatching { resetDisposablePlayer(player) }
                    arrivalPlayers.remove(playerId)
                    eventRecoveries.remove(playerId)
                    disposableOrigins.remove(playerId)
                } else if (hasPendingRecovery(playerId)) arrivalPlayers += playerId
                if (requestedExit && playerId !in arrivalPlayers) {
                    departReservation(playerId)
                    val request = exitTravel[playerId]
                    if (request != null) {
                        network.finishTravel(player, PlayerRecovery(batch.matchId, entry.originServer))
                        resumeTravel(player, request)
                    }
                    result.complete(request != null)
                } else {
                    if (requestedExit) leave(player)
                    result.complete(requestedExit || playerId in arrivalPlayers)
                }
            } else if (requestedExit) {
                leave(player)
                result.complete(true)
            } else if (reservation === batch && playerId !in lostReservations && player.isOnline) {
                arrivals[playerId] = entry
                debug.event("reservation_arrival", "match" to batch.matchId, "player" to playerId, "arrived" to arrivals.size)
                checkReservationRoster(batch)
                result.complete(true)
            } else result.complete(playerId in arrivalPlayers || hasPendingRecovery(playerId))
        }.exceptionally { result.completeExceptionally(it); null } }
        return result
    }

    fun joinQueue(player: Player, mode: EventMode = EventMode.TTT): CompletableFuture<Boolean> {
        cancelBuilderOpening(player.uniqueId)
        if (isBuilderZombiesParticipant(player.uniqueId) || hasPendingRecovery(player.uniqueId)) {
            player.sendEventMessage(locale.render("match.restore-pending", player))
            return CompletableFuture.completedFuture(false)
        }
        return network.join(player, mode)
    }

    /** A null action means the transfer has already happened, so only the route needs releasing. */
    private data class ExitTravel(val player: Player, val action: (() -> Boolean)?)
    private val exitTravel = mutableMapOf<UUID, ExitTravel>()

    override fun pendingExit(playerId: UUID): Boolean = !independentInventoryOwner(playerId) &&
        (playerId in arrivalOperations || escrow.isLocked(playerId) || !isParticipant(playerId) && hasPendingRecovery(playerId))

    private fun cancelBuilderOpening(id: UUID): Boolean {
        val opening = builderOpening?.takeIf { id in it.players } ?: return false
        cancelBuilderOpening(opening)
        return true
    }

    private fun cancelBuilderOpening(opening: BuilderOpening, result: DebugMutationResult = if (opening.invited.isEmpty())
        DebugMutationResult.PRECONDITION_FAILED else DebugMutationResult.GUEST_INVITE_CANCELLED) {
        releaseBuilderOpening(opening)
        opening.result.complete(result)
    }

    private fun releaseBuilderOpening(opening: BuilderOpening) {
        builderOpening = null
        builderReady.removeAll(opening.players)
        opening.timeout?.cancel()
    }

    override fun cancelPendingTransfer(player: Player) {
        cancelBuilderOpening(player.uniqueId)
        // Some dispatchers also fire PlayerCommandPreprocessEvent for the resumed /home or /spawn.
        if (exitTravel[player.uniqueId]?.player !== player) network.cancelPendingTransfer(player)
    }

    // The Spawn alias delegates to a network warp, which can accept a same-server request without moving.
    override fun useLocalPracticeSpawn(player: Player): Boolean =
        settings().serverId == "spawn" && isBuilderZombiesWorld(player) &&
            (builderOpening?.players?.contains(player.uniqueId) == true || isBuilderZombiesParticipant(player.uniqueId) || pendingExit(player.uniqueId)) &&
            plugin.server.getPluginCommand("cmi") != null && player.hasPermission("cmi.command.spawn")

    override fun leaveForTravel(player: Player, travel: () -> Boolean) {
        val id = player.uniqueId
        if (!started || independentInventoryOwner(id) || !isParticipant(id) && !pendingExit(id)) return
        val request = ExitTravel(player, travel)
        val previous = exitTravel.put(id, request)
        // A failed attempt may still be waiting for a retry. Keep only the newest destination.
        if (previous != null && (id in arrivalOperations || escrow.isLocked(id))) return
        leave(player)
    }

    fun leaveQueue(player: Player) {
        if (cancelBuilderOpening(player.uniqueId)) {
            player.sendEventMessage(locale.render("zombies.builder-stopped", player))
            updateBuilderGuide(player)
        } else {
            if (builderReady.remove(player.uniqueId)) updateBuilderGuide(player)
            network.leave(player)
        }
    }

    override fun leave(player: Player) {
        val id = player.uniqueId
        if (id in arrivalOperations) {
            leaveOnArrival[id] = player
            return
        }
        if (isBuilderZombiesParticipant(id) && arcade.current?.phase == MatchPhase.PREPARING) {
            // Consent can be withdrawn until the starting roster has landed.
            arcade.cancel(MatchEndReason.ADMIN)
        }
        escrow.currentOperation(id)?.let { pending ->
            pending.whenComplete { _, _ -> onMain {
                if (started && player.isOnline && plugin.server.getPlayer(id) === player && (isParticipant(id) || hasPendingRecovery(id))) leave(player)
            } }
            return
        }
        clearExitWeapons(id)
        if ((id in arrivalPlayers || !isParticipant(id) && hasPendingRecovery(id)) &&
            participant(id)?.status in setOf(null, ParticipantStatus.RESTORED) && !arcade.isParticipant(id)) {
            departReservation(id)
            recoverPlayer(player) { recoveryResult -> recoveryResult.onSuccess { recovery ->
                if (recovery != null) completeRecovery(player, recovery, "match.evacuated")
            }.onFailure { plugin.logger.log(Level.SEVERE, "ArcEvents arrival evacuation failed player=${player.uniqueId}", it) } }
            return
        }
        if (arcade.isParticipant(player.uniqueId)) {
            runCatching {
                arcade.disconnect(player)
                if (practice?.ownerId == player.uniqueId) closePracticeFighters()
            }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents cleanup failed during evacuation for $id", it) }
            recoverPlayer(player) { recoveryResult -> recoveryResult.onSuccess { recovery ->
                if (recovery != null) completeRecovery(player, recovery, "match.evacuated")
            }.onFailure { plugin.logger.log(Level.SEVERE, "ArcEvents arcade evacuation failed", it) } }
            return
        }
        cancelMapSpawnReturn(player.uniqueId, notify = false)
        val current = match
        val participant = current?.participant(player.uniqueId)
        if (current == null || participant == null || participant.status == ParticipantStatus.RESTORED ||
            current.phase !in EVACUATION_PHASES
        ) {
            leaveQueue(player)
            return
        }

        if (current.phase == MatchPhase.COUNTDOWN) player.clearTitle()
        var changed = current
        var outcome: MatchOutcome = MatchOutcome.Continue
        if (current.phase in DISCONNECT_PHASES) {
            if (current.sessionId != null) arrivalPlayers += player.uniqueId
            val disconnected = runtime.disconnect(player.uniqueId)
            changed = disconnected.first
            outcome = disconnected.second
            debug.event("participant_evacuated", "match" to current.matchId, "player" to player.uniqueId, "phase" to current.phase)
        }

        if (outcome is MatchOutcome.Finished) resolve(changed)
        else if (isPracticeMatch(current.matchId) && current.phase in LIVE_PHASES) {
            cancel(MatchEndReason.ADMIN)
            return
        }
        hud.remove(player.uniqueId)
        recoverPlayer(player) { result ->
            val recovery = result.getOrElse { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents could not evacuate ${player.uniqueId}", failure)
                player.sendEventMessage(locale.render("match.restore-pending", player))
                return@recoverPlayer
            }
            if (recovery == null) {
                player.sendEventMessage(locale.render("match.restore-pending", player))
                return@recoverPlayer
            }
            completeRecovery(player, recovery, "match.evacuated")
            val live = match
            if (live?.matchId == changed.matchId && live.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN) &&
                !preRoundRosterViable(live)) cancel(MatchEndReason.INSUFFICIENT_PLAYERS)
            closeEmptyIntermission()
        }
    }

    fun requestMapSpawnReturn(player: Player) {
        if (arcade.isParticipant(player.uniqueId)) {
            player.sendEventMessage(locale.render("match.unavailable", player))
            return
        }
        val current = match
        val participant = current?.participant(player.uniqueId)
        val arena = arenaPool.active()
        if (current == null || current.phase !in LIVE_PHASES || participant == null ||
            participant.status in setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED) || arena == null
        ) {
            player.sendEventMessage(locale.render("match.spawn-return-unavailable", player))
            return
        }
        if (mapSpawnReturns.containsKey(player.uniqueId)) {
            player.sendEventMessage(locale.render("match.spawn-return-already", player))
            return
        }

        val gameplay = settings().gameplay
        val request = MapSpawnReturn(
            current.matchId,
            player.location.clone(),
            gameplay.spawnReturnMovementTolerance * gameplay.spawnReturnMovementTolerance,
            gameplay.spawnReturnSeconds,
        )
        mapSpawnReturns[player.uniqueId] = request
        player.sendEventMessage(locale.render(
            "match.spawn-return-requested",
            player,
            mapOf("seconds" to locale.text(gameplay.spawnReturnSeconds)),
        ))
        request.task = Tasks.scheduler.runTimer(20L, 20L) {
            val active = match
            val latest = mapSpawnReturns[player.uniqueId]
            if (!player.isOnline || latest !== request || active?.matchId != request.matchId ||
                active.phase !in LIVE_PHASES || arenaPool.active()?.id != arena.id
            ) {
                cancelMapSpawnReturn(player.uniqueId, notify = false)
                return@runTimer
            }
            if (request.origin.world !== player.location.world ||
                request.origin.distanceSquared(player.location) > request.movementToleranceSquared
            ) {
                cancelMapSpawnReturn(player.uniqueId)
                return@runTimer
            }
            request.secondsRemaining -= 1
            if (request.secondsRemaining > 0) {
                player.sendEventActionBar(locale.render(
                    "match.spawn-return-actionbar",
                    player,
                    mapOf("seconds" to locale.text(request.secondsRemaining)),
                ))
                return@runTimer
            }

            mapSpawnReturns.remove(player.uniqueId)
            request.task?.cancel()
            runCatching { teleport(player, arena.playerSpawn) }
                .onSuccess { player.sendEventMessage(locale.render("match.spawn-return-complete", player)) }
                .onFailure { failure ->
                    plugin.logger.log(Level.WARNING, "ArcEvents could not return ${player.uniqueId} to the map spawn", failure)
                    player.sendEventMessage(locale.render("match.spawn-return-unavailable", player))
                }
        }
    }

    override fun cancelMapSpawnReturn(playerId: UUID, notify: Boolean) {
        val request = mapSpawnReturns.remove(playerId) ?: return
        request.task?.let { task -> runCatching(task::cancel) }
        if (notify) {
            plugin.server.getPlayer(playerId)?.let { player ->
                player.sendEventActionBar(locale.render("match.spawn-return-cancelled", player))
            }
        }
    }

    override fun handleJoin(player: Player) {
        updateBuilderGuide(player)
        val recoveryAtJoin = hasPendingRecovery(player.uniqueId) || escrow.isLocked(player.uniqueId)
        Tasks.scheduler.runLater(1L) {
            if (!started || !player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player || independentInventoryOwner(player.uniqueId)) return@runLater
            if (recoveryAtJoin) {
                escrow.currentOperation(player.uniqueId)?.let { pending ->
                    pending.whenComplete { _, _ -> onMain { if (started) handleJoin(player) } }
                    return@runLater
                }
            }
            if (recoveryAtJoin && hasPendingRecovery(player.uniqueId)) {
                recoverPlayer(player) { result ->
                    result.onSuccess { recovery ->
                        if (recovery != null) completeRecovery(player, recovery, joining = true) else network.handleJoin(player)
                    }.onFailure {
                        plugin.logger.log(Level.SEVERE, "ArcEvents could not restore ${player.uniqueId} on join", it)
                        player.sendEventMessage(locale.render("match.restore-pending", player))
                    }
                }
                return@runLater
            }
            // A disconnect can leave the native player file pointing at the match world.
            // Paper rejects teleports in PlayerQuitEvent, so relocate only orphaned arena logins.
            if (orphanedArenaLogin(player) && !returnOutsideArena(player, null)) {
                val arena = player.world
                Tasks.scheduler.runLater(10L) fallback@{
                    if (!started || !player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player ||
                        player.world !== arena || !orphanedArenaLogin(player)) return@fallback
                    if (!runCatching { player.performCommand("spawn") }.getOrDefault(false)) {
                        plugin.logger.severe("ArcEvents spawn fallback failed player=${player.uniqueId} world=${arena.name}")
                    }
                }
            }
            network.handleJoin(player)
        }
    }

    override fun handleQuit(player: Player) {
        cancelBuilderOpening(player.uniqueId)
        leaveOnArrival.remove(player.uniqueId)
        exitTravel.remove(player.uniqueId)
        network.handleQuit(player)
        builderReady.remove(player.uniqueId)
        runCatching { builderGuide?.hide(player.uniqueId) }.onFailure {
            plugin.logger.log(Level.WARNING, "ArcEvents guide cleanup failed for ${player.uniqueId}", it)
        }
        clearExitWeapons(player.uniqueId)
        val quitRecovery = disposableRecovery(player.uniqueId)
        departReservation(player.uniqueId)
        if (player.uniqueId in arrivalPlayers && !arcade.isParticipant(player.uniqueId) && participant(player.uniqueId) == null) {
            recoverPlayer(player) { recoveryResult -> recoveryResult.onSuccess { recovery ->
                if (recovery != null) completeRecovery(player, recovery, departing = true)
            }.onFailure { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents could not restore departing arrival ${player.uniqueId}", failure)
            } }
            return
        }
        if (arcade.isParticipant(player.uniqueId)) {
            runCatching { arcade.disconnect(player) }.onFailure {
                plugin.logger.log(Level.SEVERE, "ArcEvents disconnect failed for ${player.uniqueId}", it)
            }
            quitRecovery?.let { recovery ->
                if (recovery.matchId == arcade.current?.matchId) completeRecovery(player, recovery, departing = true)
            }
            return
        }
        cancelMapSpawnReturn(player.uniqueId, notify = false)
        runCatching { hud.remove(player.uniqueId) }.onFailure {
            plugin.logger.log(Level.WARNING, "ArcEvents HUD cleanup failed for ${player.uniqueId}", it)
        }
        val current = match ?: return
        val departing = current.participant(player.uniqueId) ?: return
        if (departing.status == ParticipantStatus.RESTORED) return
        if (current.phase !in DISCONNECT_PHASES) {
            quitRecovery?.let { completeRecovery(player, it, departing = true) }
            return
        }
        if (current.sessionId != null) arrivalPlayers += player.uniqueId
        val (changed, outcome) = runtime.disconnect(player.uniqueId)
        debug.event("participant_disconnected", "match" to current.matchId, "player" to player.uniqueId, "phase" to current.phase)
        if (isPracticeMatch(changed.matchId)) {
            quitRecovery?.let { completeRecovery(player, it, departing = true) }
            // Paper refuses recovery teleports during quit. Any durable snapshot is reapplied on join.
            sessionTasks += Tasks.scheduler.runLater(1L) {
                if (match?.matchId == changed.matchId) cancel(MatchEndReason.ADMIN)
            }
        } else if (outcome is MatchOutcome.Finished) {
            resolve(changed)
            quitRecovery?.takeIf { it.matchId == changed.recoveryId(player.uniqueId) }?.let { completeRecovery(player, it, departing = true) }
        } else if (changed.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN) && !preRoundRosterViable(changed)) {
            quitRecovery?.takeIf { it.matchId == changed.recoveryId(player.uniqueId) }?.let { completeRecovery(player, it, departing = true) }
            cancel(MatchEndReason.INSUFFICIENT_PLAYERS)
        } else {
            quitRecovery?.takeIf { it.matchId == changed.recoveryId(player.uniqueId) }?.let { completeRecovery(player, it, departing = true) }
        }
        closeEmptyIntermission()
    }

    fun startFromQueue(
        requester: Player? = null,
        preferredArenaId: String? = null,
        mode: EventMode = EventMode.TTT,
    ): CompletableFuture<ReservationStartResult> {
        if ((mode == EventMode.FISHING && requester == null) ||
            (mode in setOf(EventMode.FISHING, EventMode.ZOMBIES) && requester != null && !supportsAdventureClient(requester))) {
            return CompletableFuture.completedFuture(ReservationStartResult.CLIENT_UNSUPPORTED)
        }
        if (requester != null && (isBuilderZombiesParticipant(requester.uniqueId) || hasPendingRecovery(requester.uniqueId))) {
            return CompletableFuture.completedFuture(ReservationStartResult.RECOVERY_PENDING)
        }
        return network.reserveNow(requester, preferredArenaId, mode)
    }

    fun startFishing(player: Player): CompletableFuture<ReservationStartResult> =
        startFromQueue(player, "fishing", EventMode.FISHING)

    fun startSoloTest(player: Player, mode: EventMode): CompletableFuture<ReservationStartResult> {
        val rejection = when {
            !player.hasPermission("arcevents.admin") -> ReservationStartResult.NOT_OWNER
            mode in setOf(EventMode.FISHING, EventMode.ZOMBIES) && !supportsAdventureClient(player) -> ReservationStartResult.CLIENT_UNSUPPORTED
            isBuilderZombiesParticipant(player.uniqueId) || independentInventoryOwner(player.uniqueId) ||
                hasPendingRecovery(player.uniqueId) -> ReservationStartResult.RECOVERY_PENDING
            else -> null
        }
        return if (rejection != null) CompletableFuture.completedFuture(rejection) else network.reservePractice(player, mode)
    }

    fun startZombiesSolo(player: Player): CompletableFuture<ReservationStartResult> {
        if (!supportsAdventureClient(player)) {
            return CompletableFuture.completedFuture(ReservationStartResult.CLIENT_UNSUPPORTED)
        }
        if (isBuilderZombiesParticipant(player.uniqueId) || hasPendingRecovery(player.uniqueId)) {
            return CompletableFuture.completedFuture(ReservationStartResult.RECOVERY_PENDING)
        }
        return network.reserveZombiesSolo(player)
    }

    private fun supportsAdventureClient(player: Player): Boolean =
        dialogFrontendSupported(settings().ui.dialogsEnabled, clientProtocol(player), EventsView.Fishing)

    fun modeAvailable(mode: EventMode): Boolean = network.hostAvailable(mode)

    override fun handleFishing(event: org.bukkit.event.player.PlayerFishEvent) = arcade.handleFish(event)
    override fun handleFishingDamage(event: org.bukkit.event.entity.EntityDamageEvent): Boolean = arcade.handleFishingDamage(event)
    override fun handleFishingInteract(event: org.bukkit.event.player.PlayerInteractEvent): Boolean = arcade.handleFishingInteract(event)
    override fun handleZombiesDamage(event: org.bukkit.event.entity.EntityDamageEvent): Boolean = arcade.handleZombiesDamage(event)
    override fun handleZombiesTarget(event: org.bukkit.event.entity.EntityTargetLivingEntityEvent): Boolean = arcade.handleZombiesTarget(event)
    override fun handleZombiesMove(event: org.bukkit.event.player.PlayerMoveEvent): Boolean = arcade.handleZombiesMove(event)
    override fun handleZombiesMelee(player: Player, entity: Entity): Boolean = arcade.handleZombiesMelee(player, entity)
    override fun zombiesAdventure(player: Player): ZombiesAdventure? = arcade.zombiesAdventure(player)
    override fun isZombiesParticipant(playerId: UUID): Boolean = currentMode() == EventMode.ZOMBIES && isParticipant(playerId)
    override fun isBuilderZombiesParticipant(playerId: UUID): Boolean = arcade.builderZombiesArea != null && arcade.isParticipant(playerId)
    override fun ownsBuilderZombiesMob(entity: Entity): Boolean = arcade.ownsBuilderMob(entity)
    override fun handleChangedWorld(player: Player) {
        val id = player.uniqueId
        val round = matchIdentity()
        if (round != null && isParticipant(id) && !escrow.isLocked(id)) {
            // Let the transfer finish before touching inventory or starting another teleport.
            Tasks.scheduler.runLater(1L) {
                if (started && matchIdentity() == round && plugin.server.getPlayer(id) === player) evacuateOutsideArena(player)
            }
        }
        cancelBuilderOpening(player.uniqueId)
        builderReady.remove(player.uniqueId)
        updateBuilderGuide(player)
    }
    override fun fishingAdventure(player: Player): FishingAdventure? = arcade.fishingAdventure(player)
    override fun isFishingParticipant(playerId: UUID): Boolean =
        currentMode() == EventMode.FISHING && isParticipant(playerId)

    /** Reconciles every live consumer after the plugin atomically swaps its settings snapshot. */
    fun reconfigureRuntime() {
        arenaLogin.refresh()
        scopes?.validate(::isScopeAuthorized)
        arenaPool.reconfigure()
        network.reconfigure()
        val current = match
        current?.participants?.values?.filter { it.status !in DEPARTED }?.mapNotNull { plugin.server.getPlayer(it.playerId) }?.forEach { player ->
            runCatching {
                val inventory = player.inventory
                val before = inventory.storageContents
                inventory.applyChangedSlots(before, before.map { it?.let { item -> firearms.refreshItem(item, player) } }.toTypedArray())
                val offHand = inventory.itemInOffHand
                val updated = firearms.refreshItem(offHand, player)
                if (updated != offHand) inventory.setItemInOffHand(updated)
            }.onFailure { failure ->
                plugin.logger.log(Level.WARNING, "ArcEvents could not refresh live items for ${player.uniqueId}", failure)
            }
        }
        lootScene.reconfigure()
        smokeGrenades.reconfigure()
        val visible = current?.takeIf { it.phase == MatchPhase.COUNTDOWN || it.phase == MatchPhase.ACTIVE }
        val matchTtt = activeTtt()
        val totalSeconds = when (visible?.phase) {
            MatchPhase.COUNTDOWN -> matchTtt.countdownSeconds
            MatchPhase.ACTIVE -> matchTtt.roundSeconds
            else -> 1
        }
        hud.reconfigure(visible, phaseRemainingSeconds(visible), totalSeconds)
    }

    fun stopByAdmin(): AdminStopResult {
        builderOpening?.let { opening ->
            cancelBuilderOpening(opening)
            return AdminStopResult.RESERVATION
        }
        if (arcade.current != null) { arcade.cancel(MatchEndReason.ADMIN); return AdminStopResult.MATCH }
        if (reservation?.continuingSessionId != null) cancelRefill()
        reservation?.let { pending ->
            val arrivedPlayers = arrivals.keys.mapNotNull(plugin.server::getPlayer)
            restoreReservationArrivals(pending, arrivedPlayers)
            reservation = null
            matchSettings = null
            arrivals.clear()
            arenaPool.release(pending.matchId)
            releaseRestoredReservation(pending)
            return AdminStopResult.RESERVATION
        }
        if (match?.phase !in LIVE_PHASES && match?.phase != MatchPhase.INTERMISSION) return AdminStopResult.NO_MATCH
        cancel(MatchEndReason.ADMIN)
        return AdminStopResult.MATCH
    }

    fun retryRecovery(): Int {
        var available = 0
        val pending = allPendingPlayers() ?: return 0
        plugin.server.onlinePlayers.forEach { player ->
            if (player.uniqueId !in pending) return@forEach
            available++
            recoverPlayer(player) { recoveryResult -> recoveryResult
                .onSuccess { recovery ->
                    if (recovery != null) {
                        completeRecovery(player, recovery)
                    }
                }
                .onFailure { plugin.logger.log(Level.SEVERE, "ArcEvents recovery retry failed for ${player.uniqueId}", it) } }
        }
        return available
    }

    fun escrowPending(playerId: UUID): Boolean = escrow.isLocked(playerId) || hasPendingRecovery(playerId)

    fun parkedPractice(entry: QueueEntry): Boolean {
        if (!entry.practice || settings().playerStateMode != PlayerStateMode.DISPOSABLE) return false
        val id = UUID.fromString(entry.playerId)
        return plugin.server.getPlayer(id) == null && !escrow.isLocked(id) &&
            pendingPlayers(UUID.fromString(entry.matchId))?.contains(id) == true
    }

    override fun recordAttack(victimId: UUID, attackerId: UUID?) {
        if (arcade.current != null) {
            arcade.recordAttack(victimId, attackerId, pendingFirearmHit(attackerId, victimId)?.firearmId)
        } else runtime.recordAttack(victimId, attackerId)
    }

    private fun pendingFirearmHit(attackerId: UUID?, victimId: UUID): PendingHitContext? =
        pendingHit?.takeIf { it.attackerId == attackerId && it.victimId == victimId }

    override fun damageMultiplier(attackerId: UUID?): Double {
        if (arcade.current != null) return 1.0
        val current = match ?: return 1.0
        if (isPracticeMatch(current.matchId)) return 1.0
        val attacker = attackerId?.let(current::participant) ?: return 1.0
        if (current.phase != MatchPhase.ACTIVE || attacker.status != ParticipantStatus.ALIVE) return 1.0
        return network.stats(attacker.playerId).damageMultiplier()
    }

    override fun recordDamage(victim: Player, attacker: Player?, finalDamage: Double, lethal: Boolean) {
        val bot = pendingPracticeAttack?.takeIf { it.second == victim.uniqueId }?.first
        val attackerId = attacker?.uniqueId ?: bot
        val hit = pendingFirearmHit(attackerId, victim.uniqueId)
        // The match accepts a lethal hit by scheduling elimination and cancelling native death.
        if (lethal && hit != null) hit.lethalElimination = true
        recordTttDamage(victim.uniqueId, attackerId, finalDamage, lethal,
            hit?.firearmId?.let { "firearm.${it.name.lowercase()}" } ?: if (bot != null) "melee" else weaponKey(attacker), hit?.headshot == true)
    }

    private fun recordTttDamage(victimId: UUID, attackerId: UUID?, finalDamage: Double, lethal: Boolean, weaponKey: String, headshot: Boolean) {
        val current = match ?: return
        if (current.phase != MatchPhase.ACTIVE || finalDamage <= 0.0 || !finalDamage.isFinite()) return
        val victimParticipant = current.participant(victimId) ?: return
        val attackerParticipant = attackerId?.let(current::participant)
        val friendly = attackerParticipant != null && attackerParticipant.role.team == victimParticipant.role.team
        val record = CombatRecord(
            sequence = runtime.nextCombatSequence(),
            occurredAtMs = clock(),
            attackerId = attackerParticipant?.playerId,
            attackerName = attackerParticipant?.playerName,
            victimId = victimParticipant.playerId,
            victimName = victimParticipant.playerName,
            weapon = weaponKey,
            finalDamage = finalDamage.coerceAtMost(100.0),
            friendly = friendly,
            headshot = headshot,
            lethal = lethal,
        ).validated()
        runtime.recordDamage(record, victimId, attackerParticipant?.playerId, finalDamage)
    }

    override fun shouldCancelDamage(victimId: UUID, attackerId: UUID?, projectile: Boolean, projectileMatchId: UUID?): Boolean {
        if (victimId in arrivalPlayers || (attackerId != null && attackerId in arrivalPlayers)) return true
        val arcadeMatch = arcade.current
        if (arcadeMatch != null) {
            val firearmHit = pendingFirearmHit(attackerId, victimId) != null
            if (attackerId != null && (arcade.isParticipant(victimId) || arcade.isParticipant(attackerId)) &&
                arcadeMatch.mode.isArcadePvp && !firearmHit && pendingPracticeAttack != (attackerId to victimId)) {
                if (arcadeMatch.mode != EventMode.GUN_GAME) return true
                val held = plugin.server.getPlayer(attackerId)?.inventory?.itemInMainHand
                if (arcadeMatch.participants[attackerId]?.stage != GunGameProgression.knifeStage ||
                    items.kind(held) != EventItemKind.ARCADE_KNIFE ||
                    !items.belongsTo(held, arcadeMatch.matchId.toString())
                ) return true
            }
            return arcade.shouldCancelDamage(victimId, attackerId, projectile, projectileMatchId)
        }
        val current = match
        if (projectileMatchId != null && projectileMatchId != current?.matchId) return true
        if (current == null) return false
        val victim = current.participant(victimId)?.takeUnless { it.status == ParticipantStatus.RESTORED }
        val attacker = attackerId?.let(current::participant)?.takeUnless { it.status == ParticipantStatus.RESTORED }
        if (victim == null && attacker == null) return projectileMatchId != null
        if (projectile && projectileMatchId != current.matchId) return true
        if (victim == null || victim.status != ParticipantStatus.ALIVE) return true
        if (attackerId != null && (attacker == null || attacker.status != ParticipantStatus.ALIVE)) return true
        if (current.phase == MatchPhase.INTERMISSION)
            return preparingPlayers == current.matchId || attacker == null || attackerId == victimId || projectile || pendingFirearmHit(attackerId, victimId) != null
        return current.phase != MatchPhase.ACTIVE
    }

    override fun useTraitorBlade(attacker: Player, victim: Player): Boolean {
        // A bullet keeps its accepted weapon even if the inventory later equips a knife.
        if (pendingFirearmHit(attacker.uniqueId, victim.uniqueId) != null) return false
        if (arcade.current != null) return arcade.useKnife(attacker, victim)
        val current = match ?: return false
        val attackerState = current.participant(attacker.uniqueId) ?: return false
        val victimState = current.participant(victim.uniqueId) ?: return false
        val held = attacker.inventory.itemInMainHand
        if (current.phase != MatchPhase.ACTIVE ||
            attackerState.status != ParticipantStatus.ALIVE ||
            attackerState.role != TttRole.TRAITOR ||
            victimState.status != ParticipantStatus.ALIVE ||
            items.kind(held) != EventItemKind.TRAITOR_BLADE ||
            !items.belongsTo(held, current.matchId.toString())
        ) return false

        runtime.recordAttack(victim.uniqueId, attacker.uniqueId)
        recordDamage(victim, attacker, victim.health.coerceAtLeast(0.1), lethal = true)
        consumeMainHand(attacker)
        eliminate(victim, attacker.uniqueId)
        return true
    }

    override fun eliminate(player: Player, killerId: UUID?) {
        clearFirearmScope(player.uniqueId)
        if (arcade.current != null) { arcade.eliminate(player, killerId); return }
        val current = match ?: return
        if (current.phase == MatchPhase.INTERMISSION && current.participant(player.uniqueId)?.status == ParticipantStatus.ALIVE) {
            equipWarmupPlayer(current, player)
            return
        }
        if (current.phase != MatchPhase.ACTIVE || current.participant(player.uniqueId)?.status != ParticipantStatus.ALIVE) return
        val elimination = runtime.eliminate(player.uniqueId, killerId)
        val lethal = runtime.combatRecords().lastOrNull { it.victimId == player.uniqueId && it.lethal }
        runCatching {
            bodyRegistry.spawn(
                current.matchId,
                player,
                requireNotNull(current.participant(player.uniqueId)),
                elimination.effectiveKillerId,
                lethal,
                activeTtt().bodyDespawnSeconds * 20L,
                privateViewer = player.takeIf { isPracticeMatch(current.matchId) },
            )
        }.onFailure { failure ->
            plugin.logger.log(Level.SEVERE, "ArcEvents could not spawn body evidence for ${player.uniqueId}", failure)
        }
        runCatching {
            player.gameMode = GameMode.SPECTATOR
            PaperPlayerLoadout.replace(player)
            player.showTitle(Title.title(
                locale.render("match.eliminated-title", player),
                locale.render("match.eliminated-subtitle", player),
                Title.Times.times(Duration.ofMillis(150), Duration.ofSeconds(3), Duration.ofMillis(400)),
            ))
            player.sendEventMessage(locale.render("match.spectator", player))
        }.onFailure { failure ->
            plugin.logger.log(Level.SEVERE, "ArcEvents could not apply elimination presentation for ${player.uniqueId}", failure)
        }
        debug.event(
            "player_eliminated",
            "match" to current.matchId,
            "victim" to player.uniqueId,
            "killer" to elimination.effectiveKillerId,
        )
        if (elimination.outcome is MatchOutcome.Finished) resolve(elimination.match)
    }

    override fun registerProjectile(projectile: Projectile): Boolean {
        val shooter = projectile.shooter as? Player ?: return true
        arcade.current?.let { active ->
            // Native fishing hooks are projectiles too. Permit only this solo player's issued rod.
            if (active.mode != EventMode.FISHING || projectile !is org.bukkit.entity.FishHook ||
                active.phase != MatchPhase.ACTIVE || !arcade.isAlive(shooter.uniqueId) ||
                items.kind(shooter.inventory.itemInMainHand) != EventItemKind.FISHING_ROD ||
                !items.belongsTo(shooter.inventory.itemInMainHand, active.matchId.toString())) return false
            projectile.persistentDataContainer.set(projectileMatchKey, PersistentDataType.STRING, active.matchId.toString())
            return true
        }
        val current = match ?: return false
        val participant = current.participant(shooter.uniqueId) ?: return true
        if (current.phase != MatchPhase.ACTIVE || participant.status != ParticipantStatus.ALIVE) return false
        projectile.persistentDataContainer.set(projectileMatchKey, PersistentDataType.STRING, current.matchId.toString())
        projectiles[projectile.uniqueId] = projectile
        return true
    }

    override fun projectileMatchId(projectile: Projectile): UUID? = projectile.persistentDataContainer
        .get(projectileMatchKey, PersistentDataType.STRING)
        ?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    override fun belongsToCurrentMatch(playerId: UUID, item: ItemStack?): Boolean {
        arcade.current?.let { return arcade.isParticipant(playerId) && items.belongsTo(item, it.matchId.toString()) }
        val current = match ?: return false
        return current.participant(playerId) != null && items.belongsTo(item, current.matchId.toString())
    }

    override fun handleProjectileHit(projectile: Projectile) {
        if (projectile is org.bukkit.entity.FishHook) return
        if (projectileMatchId(projectile) == null) return
        smokeGrenades.handleHit(projectile)
        projectiles.remove(projectile.uniqueId)
        Tasks.scheduler.runLater(1L) { if (projectile.isValid) projectile.remove() }
    }

    override fun handlesMatchChat(playerId: UUID): Boolean {
        if (playerId in arrivalPlayers) return true
        arcade.current?.let { return it.phase in CHAT_PHASES && arcade.isParticipant(playerId) }
        val current = match ?: return false
        return current.phase in CHAT_PHASES && current.participant(playerId)?.status?.let {
            it != ParticipantStatus.RESTORED
        } == true
    }

    override fun sendMatchChat(player: Player, message: Component) {
        if (participant(player.uniqueId) == null && !arcade.isParticipant(player.uniqueId) && player.uniqueId in arrivalPlayers) {
            player.sendEventMessage(locale.render("chat.self-message", player, mapOf("message" to message)))
            return
        }
        if (arcade.current != null) { arcade.sendChat(player, message); return }
        val current = match ?: return
        if (current.phase !in CHAT_PHASES) return
        localChat.send(current, player, message)
    }

    override fun inspectBody(player: Player, bodyId: UUID) {
        val body = bodyRegistry.get(bodyId) ?: return
        val current = match ?: return
        if (current.matchId != body.matchId || current.phase != MatchPhase.ACTIVE || !isAlive(player.uniqueId)) return
        if (!body.discovered) {
            body.discovered = true
            bodyRegistry.reveal(body.bodyId, locale.render("body.identified", player, mapOf(
                "player" to Component.text(body.victimName),
                "role" to roleName(body.role, player),
            )))
            broadcast("body.discovered", mapOf(
                "player" to Component.text(body.victimName),
                "role" to roleName(body.role, player),
            ))
        } else {
            player.sendEventMessage(locale.render("body.already", player, mapOf(
                "player" to Component.text(body.victimName),
                "role" to roleName(body.role, player),
            )))
        }
    }

    fun scanBody(player: Player, bodyId: UUID): Boolean {
        val body = bodyRegistry.get(bodyId) ?: return false
        val current = match ?: return false
        val inspector = current.participant(player.uniqueId) ?: return false
        if (body.matchId != current.matchId || !body.discovered || current.phase != MatchPhase.ACTIVE ||
            inspector.status != ParticipantStatus.ALIVE || inspector.role != TttRole.DETECTIVE
        ) {
            player.sendEventMessage(locale.render("body.scanner-detective-only", player))
            return false
        }
        val scanner = player.inventory.contents.any { item ->
            items.kind(item) == EventItemKind.DETECTIVE_SCANNER && items.belongsTo(item, current.matchId.toString())
        }
        if (!scanner) {
            player.sendEventMessage(locale.render("body.scanner-required", player))
            return false
        }
        val killer = body.killerId?.takeIf(::isAlive)?.let { id -> participantLocation(current, id) }
            ?.takeIf { (_, at) -> at.world == player.world && clock() - body.killedAtMs <= settings().weapons.dnaSeconds * 1_000L }
        if (killer == null) {
            player.sendEventMessage(locale.render("body.dna-lost", player))
            return false
        }
        player.compassTarget = killer.second
        player.sendEventMessage(locale.render("body.dna", player, mapOf(
            "killer" to Component.text(killer.first),
            "distance" to locale.text(ceil(player.location.distance(killer.second)).toInt()),
        )))
        return true
    }

    fun callDetective(player: Player, bodyId: UUID): Boolean {
        val body = bodyRegistry.get(bodyId) ?: return false
        val current = match ?: return false
        if (body.matchId != current.matchId || current.phase != MatchPhase.ACTIVE ||
            current.participant(player.uniqueId)?.status != ParticipantStatus.ALIVE || !body.discovered
        ) return false
        if (body.detectiveCalled) {
            player.sendEventMessage(locale.render("body.detective-already-called", player))
            return false
        }
        val living = current.alive().filter { it.role == TttRole.DETECTIVE }
        val detectives = living.mapNotNull { plugin.server.getPlayer(it.playerId) }
        val practiceCalled = living.any { practiceFighters?.investigate(it.playerId, body.location) == true }
        if (detectives.isEmpty() && !practiceCalled) {
            player.sendEventMessage(locale.render("body.no-detective", player))
            return false
        }
        body.detectiveCalled = true
        detectives.forEach { detective ->
            detective.compassTarget = body.location
            detective.sendEventMessage(locale.render("body.detective-called", detective, mapOf(
                "player" to Component.text(player.name),
                "victim" to Component.text(body.victimName),
                "x" to locale.text(body.location.blockX),
                "y" to locale.text(body.location.blockY),
                "z" to locale.text(body.location.blockZ),
            )))
            if (settings().ui.sounds) detective.playSound(detective.location, Sound.BLOCK_BELL_USE, 0.8f, 1.15f)
        }
        player.sendEventMessage(locale.render("body.detective-call-sent", player))
        return true
    }

    fun buy(player: Player, offer: ShopOffer): Boolean {
        val current = match
        if (current == null) {
            player.sendEventMessage(locale.render("shop.unavailable", player))
            return false
        }
        val participant = current.participant(player.uniqueId)
        if (current.phase != MatchPhase.ACTIVE || participant?.status != ParticipantStatus.ALIVE ||
            participant.role == TttRole.INNOCENT || offer !in offers(participant.role)
        ) {
            player.sendEventMessage(locale.render("shop.unavailable", player))
            return false
        }
        if (participant.credits < offer.cost) {
            player.sendEventMessage(locale.render("shop.insufficient", player))
            return false
        }
        val purchased = items.purchasedItem(offer.kind, player, current.matchId.toString())
        if (offer.kind == EventItemKind.DETECTIVE_ARMOR) {
            player.inventory.chestplate = purchased
        } else if (player.inventory.addItem(purchased).isNotEmpty()) {
            player.sendEventMessage(locale.render("shop.inventory-full", player))
            return false
        }
        val updated = participant.copy(credits = participant.credits - offer.cost)
        runtime.replace(current.copy(
            revision = current.revision + 1,
            participants = current.participants + (player.uniqueId to updated),
        ))
        player.sendEventMessage(locale.render("shop.bought", player, mapOf(
            "item" to locale.render(offer.nameKey, player),
            "credits" to locale.text(updated.credits),
        )))
        if (settings().ui.sounds) player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.65f, 1.25f)
        return true
    }

    override fun useSpecialItem(player: Player, kind: EventItemKind): Boolean {
        if (kind == EventItemKind.CROWN_GRENADE || kind == EventItemKind.CROWN_MINE) {
            return arcade.useCrownGadget(player, kind)
        }
        val current = match ?: return false
        val participant = current.participant(player.uniqueId) ?: return false
        if (current.phase != MatchPhase.ACTIVE || participant.status != ParticipantStatus.ALIVE ||
            !items.belongsTo(player.inventory.itemInMainHand, current.matchId.toString())
        ) return false
        return when (kind) {
            EventItemKind.TRAITOR_RADAR -> activateRadar(player, current)
            EventItemKind.TRAITOR_SMOKE -> activateSmoke(player)
            EventItemKind.DETECTIVE_MEDKIT -> activateMedkit(player)
            EventItemKind.GUIDE, EventItemKind.SHOP, EventItemKind.FIREARM, EventItemKind.AMMUNITION, EventItemKind.ROUND_REPORT,
            EventItemKind.ARCADE_KNIFE, EventItemKind.CROWN_GRENADE, EventItemKind.CROWN_MINE, EventItemKind.BREACH_UNIFORM,
            EventItemKind.DETECTIVE_SCANNER, EventItemKind.TRAITOR_BLADE, EventItemKind.DETECTIVE_ARMOR,
            EventItemKind.FISHING_ROD, EventItemKind.FISHING_WEAPON, EventItemKind.FISHING_DYNAMITE,
            EventItemKind.ZOMBIES_SUPPLY, EventItemKind.ZOMBIES_GEAR,
            EventItemKind.FISHING_LIVE_CATCH, EventItemKind.FISHING_CATCH_BAG -> false
        }
    }

    fun selectFirearmSound(preset: FirearmSoundPreset): CompletableFuture<FirearmSoundPreset> =
        network.selectFirearmSound(preset)

    override fun useFirearm(player: Player): Boolean {
        val state = authorizedFirearm(player) ?: return false
        if (arcade.crownFinished()) return false
        val matchId = state.matchId
        val held = player.inventory.itemInMainHand
        if (player.gameMode == GameMode.CREATIVE) reloadTasks.remove(player.uniqueId)?.cancel()
        if (player.uniqueId in reloadTasks) return false
        scopes?.cancelReload(player.uniqueId)
        val spec = firearms.tunedSpec(held, firearms.spec(state.id))
        val worldId = player.world.uid
        val breachRound = arcade.current?.breach?.round
        return firearmControls.fire(player, spec, firearms.selectedBurst(held, spec), state.loaded,
            { scopes?.isAiming(player.uniqueId) == true },
            valid = { settings().weapons.enabled && player.isOnline && !player.isDead && player.world.uid == worldId &&
                activeMatchId() == matchId && phase() == MatchPhase.ACTIVE && isAlive(player.uniqueId) &&
                arcade.current?.breach?.round == breachRound && !arcade.breachPaused() &&
                canUseSelectedFirearm(player, state.id, matchId) },
            target = { entity -> eventFirearmTarget(player, entity, matchId) },
            headshotMultiplier = settings().gameplay.headshotMultiplier,
            withLoaded = { item, rounds -> firearms.updateLoaded(item, player, rounds) },
            hasReserve = { firearms.reserveAmmo(player, matchId) > 0 }, reload = { reloadFirearm(player, automatic = true) },
            empty = {
                player.sendEventActionBar(locale.render("weapon.empty-actionbar", player))
                if (settings().ui.sounds) player.playSound(player.location, Sound.BLOCK_LEVER_CLICK, 0.7f, 1.7f)
            }, busy = { player.sendEventActionBar(locale.render("weapon.world-busy-actionbar", player)) },
            hit = { entity, position, damage -> hitByFirearm(player, state.id, entity, position, damage, matchId) },
        )
    }

    override fun reloadFirearm(player: Player): Boolean = reloadFirearm(player, automatic = false)

    private fun reloadFirearm(player: Player, automatic: Boolean): Boolean {
        firearmControls.cancel(player.uniqueId)
        val state = authorizedFirearm(player) ?: return false
        if (player.gameMode == GameMode.CREATIVE) {
            reloadTasks.remove(player.uniqueId)?.cancel()
            clearFirearmScope(player.uniqueId)
            val snapshot = player.inventory.itemInMainHand.clone()
            val slot = player.inventory.heldItemSlot
            val worldId = player.world.uid
            scopes?.animateReload(player, FirearmScopeTarget(state.matchId, state.id, slot), firearms.spec(state.id).reloadTicks,
                sounds = settings().ui.sounds, stillCurrent = {
                    player.gameMode == GameMode.CREATIVE && player.world.uid == worldId &&
                        player.inventory.heldItemSlot == slot && player.inventory.itemInMainHand == snapshot &&
                        authorizedFirearm(player) == state
                })
            return true
        }
        if (reloadTasks.containsKey(player.uniqueId)) return false
        val matchId = state.matchId
        val spec = firearms.spec(state.id)
        if (state.loaded >= spec.magazineSize) {
            player.sendEventActionBar(locale.render("weapon.magazine-full-actionbar", player))
            return false
        }
        if (firearms.reserveAmmo(player, state.matchId) == 0) {
            player.sendEventActionBar(locale.render("weapon.no-ammo-actionbar", player))
            return false
        }
        if (!automatic) clearFirearmScope(player.uniqueId)
        val snapshot = player.inventory.itemInMainHand.clone()
        val slot = player.inventory.heldItemSlot
        val worldId = player.world.uid
        var presentation: AutoCloseable? = null
        lateinit var owner: ScheduledTask
        val scheduled = Tasks.scheduler.runLater(spec.reloadTicks.toLong()) {
            if (!reloadTasks.remove(player.uniqueId, owner)) return@runLater
            try {
                val liveId = activeMatchId()
                val held = player.inventory.itemInMainHand
                val latest = firearms.state(held)
                if (!player.isOnline || player.isDead || player.gameMode == GameMode.CREATIVE || liveId != matchId ||
                    player.world.uid != worldId || player.inventory.heldItemSlot != slot || held != snapshot || latest != state ||
                    phase() != MatchPhase.ACTIVE || !isAlive(player.uniqueId) ||
                    !canUseSelectedFirearm(player, state.id, matchId)
                ) return@runLater
                val needed = spec.magazineSize - latest.loaded
                val consumed = firearms.consumeReserve(player, latest.matchId, needed)
                if (consumed <= 0) return@runLater
                player.inventory.updateHeldGun(firearms.updateLoaded(held, player, latest.loaded + consumed))
            } finally {
                presentation?.close()
            }
        }
        owner = object : ScheduledTask by scheduled {
            override fun cancel() {
                scheduled.cancel()
                presentation?.close()
            }
        }
        reloadTasks[player.uniqueId] = owner
        presentation = scopes?.animateReload(player, FirearmScopeTarget(matchId, state.id, slot), spec.reloadTicks,
            sounds = settings().ui.sounds, stillCurrent = {
                reloadTasks[player.uniqueId] === owner && player.gameMode != GameMode.CREATIVE &&
                    player.world.uid == worldId &&
                    player.inventory.heldItemSlot == slot && player.inventory.itemInMainHand == snapshot &&
                    authorizedFirearm(player) == state
            })
        return true
    }

    internal fun ammoHudState(player: Player): FirearmAmmoHudState? {
        if (phase() != MatchPhase.ACTIVE || !isAlive(player.uniqueId) || !settings().weapons.enabled ||
            currentMode() == EventMode.DISASTERS || arcade.breachPaused()
        ) return null
        val held = player.inventory.itemInMainHand
        if (held.amount != 1) return null
        val state = firearms.state(held) ?: return null
        if (state.matchId != activeMatchId() || !canUseSelectedFirearm(player, state.id, state.matchId)) return null
        val spec = firearms.spec(state.id)
        val reloading = player.uniqueId in reloadTasks || scopes?.isReloading(player.uniqueId) == true
        return FirearmAmmoHudState(
            loaded = state.loaded,
            capacity = spec.magazineSize,
            reserve = firearms.reserveAmmo(player, state.matchId),
            creative = player.gameMode == GameMode.CREATIVE,
            reloading = reloading,
            zoom = scopes?.projectedZoom(player.uniqueId) ?: 1f,
            burstSize = firearms.selectedBurst(held, spec),
            reloadProgress = if (reloading) scopes?.reloadProgress(player.uniqueId) else null,
        )
    }

    private fun authorizedFirearm(player: Player): FirearmState? {
        val matchId = activeMatchId()
        val state = firearms.state(player.inventory.itemInMainHand)
        if (!settings().weapons.enabled || player.gameMode == GameMode.SPECTATOR || phase() != MatchPhase.ACTIVE || !isAlive(player.uniqueId) ||
            currentMode() == EventMode.DISASTERS || arcade.breachPaused() || state == null || state.matchId != matchId ||
            !canUseSelectedFirearm(player, state.id, state.matchId)
        ) {
            clearFirearmScope(player.uniqueId)
            return null
        }
        val held = player.inventory.itemInMainHand
        if (held.amount != 1) {
            player.sendEventActionBar(locale.render("weapon.world-stacked-actionbar", player))
            clearFirearmScope(player.uniqueId)
            return null
        }
        if (held.maxStackSize != 1) player.inventory.setItemInMainHand(singleFirearm(held))
        return state
    }

    internal fun editableFirearmSpec(player: Player) = if (isParticipant(player.uniqueId)) {
        authorizedFirearm(player)?.let { firearms.spec(it.id) }
    } else null

    private fun scopeTarget(player: Player): FirearmScopeTarget? {
        val state = authorizedFirearm(player) ?: return null
        if (reloadTasks.containsKey(player.uniqueId)) return null
        return FirearmScopeTarget(state.matchId, state.id, player.inventory.heldItemSlot)
    }

    internal var worldScopeTarget: ((Player) -> FirearmScopeTarget?)? = null

    private fun previewScopeTarget(player: Player): FirearmScopeTarget? {
        if (isParticipant(player.uniqueId) || withinProtectedArena(player.location) ||
            !player.hasPermission(SCOPE_PREVIEW_PERMISSION)
        ) return null
        worldScopeTarget?.let { return it(player) }
        val held = player.inventory.itemInMainHand
        if (held.isEmpty || held.amount != 1 || items.kind(held) != null) return null
        val identity = scopePreviewItemId(held) ?: return null
        return packedScopeTarget(identity, player.inventory.heldItemSlot)
    }

    internal fun isScopeAuthorized(player: Player, target: FirearmScopeTarget): Boolean =
        (if (target.matchId == null) previewScopeTarget(player) else scopeTarget(player)) == target

    override fun toggleScopePreview(player: Player): Boolean {
        val target = previewScopeTarget(player) ?: run {
            if (scopes?.isPreview(player.uniqueId) == true) clearFirearmScope(player.uniqueId)
            return false
        }
        return scopes?.toggle(player, target) == true
    }

    override fun toggleFirearmScope(player: Player): Boolean {
        val target = scopeTarget(player)
        if (target == null) {
            clearFirearmScope(player.uniqueId)
            return false
        }
        return scopes?.toggle(player, target) == true
    }

    override fun clearFirearmScope(playerId: UUID) {
        firearmControls.cancel(playerId)
        reloadTasks.remove(playerId)?.cancel()
        scopes?.clear(playerId)
    }

    override fun isScopePreview(playerId: UUID): Boolean = scopes?.isPreview(playerId) == true

    override fun canDropLoot(player: Player, item: ItemStack?): Boolean {
        if (arcade.current?.mode == EventMode.FISHING && arcade.isParticipant(player.uniqueId)) return false
        val current = match ?: return false
        return lootAccessible(current.phase, current.participant(player.uniqueId)?.status) &&
            firearms.isLoot(item, current.matchId.toString())
    }

    override fun registerDroppedLoot(item: Item) {
        if (arcade.current?.mode == EventMode.FISHING) return item.remove()
        val current = match ?: return item.remove()
        if (!firearms.isLoot(item.itemStack, current.matchId.toString())) return item.remove()
        lootScene.register(item)
    }

    override fun canPickupLoot(player: Player, item: Item): Boolean {
        if (arcade.current?.mode == EventMode.FISHING && arcade.isParticipant(player.uniqueId)) return false
        val current = match ?: return false
        return lootAccessible(current.phase, current.participant(player.uniqueId)?.status) &&
            firearms.isLoot(item.itemStack, current.matchId.toString())
    }

    override fun handleLootPickup(player: Player, item: Item) {
        if (arcade.current?.mode == EventMode.FISHING) return
        val firearm = firearms.state(item.itemStack)
        lootScene.consume(item.uniqueId)
        val current = match ?: return
        if (firearm?.matchId != current.matchId.toString()) return
        val gameplay = settings().gameplay
        val rounds = pickupReserveRounds(
            firearms.spec(firearm.id).magazineSize,
            gameplay.pickupAmmoMagazines,
            gameplay.pickupAmmoMinimum,
            gameplay.pickupAmmoMaximum,
        )
        Tasks.scheduler.runLater(1L) {
            val active = match
            if (!player.isOnline || active?.matchId != current.matchId ||
                !lootAccessible(active.phase, active.participant(player.uniqueId)?.status)
            ) return@runLater
            val ammunition = firearms.ammunition(player, firearm.matchId, rounds)
            player.inventory.addItem(ammunition).values.forEach { remainder ->
                val dropped = player.world.dropItem(player.location, remainder)
                lootScene.register(dropped, pickupDelay = gameplay.pickupDelayTicks)
            }
            player.sendEventActionBar(locale.render(
                "weapon.pickup-ammo-actionbar",
                player,
                mapOf("rounds" to locale.text(rounds)),
            ))
        }
    }

    fun teamChat(player: Player, rawMessage: String) {
        val current = match
        val sender = current?.participant(player.uniqueId)
        if (current?.phase != MatchPhase.ACTIVE || sender?.status != ParticipantStatus.ALIVE || sender.role == TttRole.INNOCENT) {
            player.sendEventMessage(locale.render("team.unavailable", player))
            return
        }
        val message = Component.text(rawMessage.trim().take(180))
        val recipients = current.participants.values.filter { participant ->
            participant.status == ParticipantStatus.ALIVE && when (sender.role) {
                TttRole.TRAITOR -> participant.role == TttRole.TRAITOR
                TttRole.DETECTIVE -> participant.role == TttRole.DETECTIVE
                TttRole.INNOCENT -> false
            }
        }
        recipients.mapNotNull { plugin.server.getPlayer(it.playerId) }.forEach { recipient ->
            recipient.sendEventMessage(locale.render("team.message", recipient, mapOf(
                "player" to Component.text(player.name),
                "message" to message,
            )))
        }
    }

    fun status(player: Player) {
        if (arcade.current != null) { arcade.status(player); return }
        val current = match
        if (current == null || current.participant(player.uniqueId) == null) {
            player.sendEventMessage(locale.render("match.unavailable", player))
            return
        }
        player.sendEventMessage(locale.render("match.status", player, mapOf(
            "phase" to locale.render("phase.${current.phase.name.lowercase()}", player),
            "alive" to locale.text(visibleAliveCount(current)),
            "players" to locale.text(current.participants.size),
            "time" to locale.text(formatTime(phaseRemainingSeconds(current).toLong())),
        )))
    }

    /** Reads only cached state. The gameplay snapshot can revalidate arenas and inspect the recovery catalog. */
    internal fun adminStatus(): EventAdminStatus = EventAdminStatus(
        phase = phase(),
        players = match?.participants?.size ?: arcade.current?.participants?.size ?: reservation?.entries?.size ?: 0,
        queue = network.queueSize.takeIf { redisConnected() && network.queueUpdatedAtMs != null },
        recovery = escrow.recoveryBacklog().takeUnless { recoveryCatalogFailureLogged },
    )

    internal fun debugSnapshot(): String {
        val current = settings()
        val state = adminStatus()
        val now = clock()
        val nodes = network.nodeSnapshot()
        val host = nodes.getOrNull(nodes.binarySearchBy(current.hostServer) { it.serverId })
        return ArcEventsDebug.snapshot(
            "version" to plugin.pluginMeta.version,
            "ready" to started,
            "server" to current.serverId,
            "mode" to current.nodeMode,
            "player_state" to current.playerStateMode,
            "redis" to if (redisConnected()) "up" else "down",
            "host" to current.hostServer,
            "host_age_ms" to (host?.let { now - it.heartbeatAtMs } ?: "unknown"),
            "host_phase" to (host?.let { it.phase?.name ?: "idle" } ?: "unknown"),
            "host_arena_ready" to (host?.arenaReady ?: "unknown"),
            "queue" to (state.queue ?: "unknown"),
            "queue_age_ms" to (network.queueUpdatedAtMs?.let { now - it } ?: "unknown"),
            "game" to (currentMode()?.id ?: "-"),
            "phase" to (state.phase?.name ?: "idle"),
            "participants" to state.players,
            "reserved" to (reservation?.entries?.size ?: 0),
            "arrived" to arrivals.size,
            "arriving" to arrivalOperations.size,
            "preparing" to (preparingPlayers != null),
            "recovery" to (state.recovery ?: "unavailable"),
            "recovery_read_failures" to recoveryReadFailures.size,
            "cleanup_retry" to (cleanupRetryTask != null),
            "projectiles" to projectiles.size,
            "lab_actions" to current.debugMutationsAllowed,
        )
    }

    fun qaStatus(): String {
        val state = snapshot()
        val zombies = arcade.zombiesDirector()
        return ArcEventsDebug.qa(
            "server" to state.serverId,
            "mode" to state.nodeMode.name.lowercase(),
            "game" to (currentMode()?.id ?: "-"),
            "redis" to if (state.redisConnected) "up" else "down",
            "firearm_sound" to network.firearmSoundPreset().name.lowercase(),
            "host" to if (state.hostAvailable) "ready" else "unavailable",
            "arena" to if (state.arenaReady) "ready" else "disabled",
            "arena_id" to (state.arenaId ?: "-"),
            "phase" to (state.phase?.name?.lowercase() ?: "idle"),
            "match" to (state.matchId ?: "-"),
            "queue" to state.queueSize,
            "participants" to state.participants,
            "practice" to (state.matchId?.let(::isPracticeMatch) == true),
            "practice_fighters" to (practiceFighters?.count ?: 0),
            "crown_holder" to (arcade.current?.crownHolder?.let { arcade.participant(it)?.playerName } ?: "-"),
            "alive" to state.alive,
            "traitors" to state.traitors,
            "detectives" to state.detectives,
            "recovery" to state.recoveryPending,
            "remaining" to state.secondsRemaining,
            "loot" to lootScene.size,
            "combat" to runtime.combatRecordCount(),
            "zombies_wave" to (zombies?.wave ?: 0),
            "zombies_phase" to (zombies?.phase?.name?.lowercase() ?: "-"),
            "zombies_alive" to (zombies?.alive ?: 0),
            "zombies_pending" to (zombies?.pending ?: 0),
            "zombies_box" to arcade.zombiesBoxPhase(),
            "zombies_boards" to arcade.zombiesBarricadeBoards(),
        )
    }

    fun qaPlayer(playerName: String): String {
        val player = plugin.server.getPlayerExact(playerName)
        val participant = player?.uniqueId?.let(::participant)
        val arcadePlayer = player?.uniqueId?.let(arcade::participant)
        val zombiePlayer = arcade.zombiesDirector()?.players?.get(player?.uniqueId)
        val firearm = player?.let { firearms.state(it.inventory.itemInMainHand) }
        return ArcEventsDebug.qa(
            "server" to settings().serverId,
            "player" to (player?.name ?: playerName.take(16)),
            "online" to (player != null),
            "match" to (match?.matchId ?: arcade.current?.matchId ?: "-"),
            "phase" to (phase()?.name?.lowercase() ?: "idle"),
            "role" to (participant?.role?.name?.lowercase() ?: "-"),
            "status" to ((participant?.status ?: arcadePlayer?.status)?.name?.lowercase() ?: "none"),
            "zombies_status" to (zombiePlayer?.status?.name?.lowercase() ?: "-"),
            "zombies_copper" to (zombiePlayer?.copper ?: 0),
            "zombies_powder" to (zombiePlayer?.powder ?: 0),
            "zombies_iron" to (zombiePlayer?.iron ?: 0),
            "zombies_bench" to (zombiePlayer?.bench ?: 0),
            "zombies_points" to (zombiePlayer?.points ?: 0),
            "zombies_weapon" to (zombiePlayer?.weapon?.name?.lowercase() ?: "-"),
            "zombies_power" to (zombiePlayer?.power ?: 0),
            "zombies_self_revives" to (zombiePlayer?.selfRevives ?: 0),
            "credits" to (participant?.credits ?: 0),
            "kills" to (participant?.kills ?: arcadePlayer?.kills ?: 0),
            "score" to (arcadePlayer?.score ?: 0),
            "damage" to (participant?.damageDealt?.let { "%.1f".format(it) } ?: "0.0"),
            "friendly_damage" to (participant?.friendlyDamage?.let { "%.1f".format(it) } ?: "0.0"),
            "firearm" to (firearm?.id?.name?.lowercase() ?: "-"),
            "loaded" to (firearm?.loaded ?: 0),
            "reserve" to (player?.let { activeMatchId()?.let { matchId -> firearms.reserveAmmo(it, matchId) } } ?: 0),
            "reloading" to (player?.uniqueId in reloadTasks),
            "scope" to (player?.uniqueId?.let { scopes?.zoom(it) } ?: 0),
            "scope_preview" to (player?.uniqueId?.let { scopes?.isPreview(it) } == true),
            "aiming" to (player?.uniqueId?.let { scopes?.isAiming(it) } == true),
            "recovery" to (player?.let { hasPendingRecovery(it.uniqueId) } ?: false),
        )
    }

    fun qaNetwork(): List<String> = network.nodeSnapshot().map { node ->
        ArcEventsDebug.qa(
            "server" to node.serverId,
            "mode" to node.mode.lowercase(),
            "available" to node.available,
            "arena" to node.arenaReady,
            "phase" to (node.phase?.name?.lowercase() ?: "idle"),
            "match" to (node.matchId ?: "-"),
            "queue" to node.queueSize,
            "capacity" to node.capacity,
            "heartbeat" to node.heartbeatAtMs,
        )
    }

    fun qaArenas(): List<String> = arenaPool.entries().map { arena ->
        val arenaSettings = settings().arenas.first { it.id == arena.id }
        ArcEventsDebug.qa(
            "server" to settings().serverId,
            "arena" to arena.id,
            "world" to arena.world,
            "template" to arena.template,
            "ready" to arena.ready,
            "active" to arena.active,
            "next" to arena.next,
            "weapons" to arenaSettings.weaponCount,
            "guaranteed" to weaponPoints.points(arenaSettings).size,
        )
    }

    fun qaRecovery(): String {
        val pending = allPendingPlayers()
        return ArcEventsDebug.qa(
            "server" to settings().serverId,
            "pending" to (pending?.size ?: -1),
            "players" to (pending?.sortedBy(UUID::toString)?.joinToString(",")?.ifEmpty { "-" } ?: "unavailable"),
        )
    }

    fun debugStartLocal(players: List<Player>, arenaId: String? = null, mode: EventMode = EventMode.TTT): DebugMutationResult =
        debugStartLocalAsync(players, arenaId, mode).let {
            check(it.isDone) { "Match preparation is asynchronous" }
            it.join()
        }

    fun debugStartLocalAsync(players: List<Player>, arenaId: String? = null, mode: EventMode = EventMode.TTT): CompletableFuture<DebugMutationResult> {
        if (mode != EventMode.TTT) return startLocalArcadeAsync(players, arenaId, mode)
        val currentSettings = settings()
        if (!currentSettings.debugMutationsAllowed) return CompletableFuture.completedFuture(DebugMutationResult.MUTATIONS_DISABLED)
        if (currentSettings.nodeMode != NodeMode.HOST) return CompletableFuture.completedFuture(DebugMutationResult.WRONG_NODE)
        if (match != null || arcade.current != null || reservation != null) return CompletableFuture.completedFuture(DebugMutationResult.BUSY)
        val online = players.filter(Player::isOnline).distinctBy(Player::getUniqueId)
        if (online.size !in currentSettings.ttt.minimumPlayers..currentSettings.ttt.maximumPlayers) {
            return CompletableFuture.completedFuture(DebugMutationResult.INSUFFICIENT_PLAYERS)
        }
        val matchId = UUID.randomUUID()
        val arena = arenaPool.reserve(matchId, arenaId) ?: return CompletableFuture.completedFuture(DebugMutationResult.ARENA_UNAVAILABLE)
        matchSettings = currentSettings.ttt
        online.forEach { rememberDisposableOrigin(it, matchId) }
        val created = runtime.create(
            matchId,
            online.map { player -> QueuedPlayer(player.uniqueId, player.name, currentSettings.serverId, clock()) },
            RoleAllocationSettings(
                currentSettings.ttt.traitorPlayerRatio,
                currentSettings.ttt.detectiveMinimumPlayers,
                currentSettings.ttt.traitorCredits,
                currentSettings.ttt.detectiveCredits,
            ),
            seed = matchId.mostSignificantBits xor matchId.leastSignificantBits,
            nowMs = clock(),
        )
        var mutationAttempted = false
        runtime.clearTransientState()
        roundReport = null
        bodyRegistry.clear()
        cleanupProjectiles()
        cleanupLoot()
        val prepared = runtime.prepare(created)
        preparingPlayers = matchId
        return commitPlayerMutation(matchId, online, online.associate { it.uniqueId to currentSettings.serverId }, clock(),
            isCurrent = { started && match?.matchId == matchId && match?.phase == MatchPhase.PREPARING },
        ) {
            mutationAttempted = true
            applyEventStateAsync(online, prepared)
        }.handle { _, failure -> failure }.thenCompose { failure -> onMain {
            if (preparingPlayers == matchId) preparingPlayers = null
            if (failure == null) {
                debug.event("debug_match_preparing", "match" to matchId, "players" to online.size, "arena" to arena.id)
                DebugMutationResult.APPLIED
            } else {
                plugin.logger.log(Level.SEVERE, "ArcEvents debug bootstrap failed for $matchId", failure)
                if (match?.matchId == matchId) {
                    if (mutationAttempted) cancel(MatchEndReason.SHUTDOWN) else abortUnmutatedPreparation(online)
                } else {
                    arenaPool.release(matchId)
                    matchSettings = null
                }
                DebugMutationResult.INTERNAL_ERROR
            }
        } }
    }

    fun debugAdvance(): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        when (current.phase) {
            MatchPhase.PREPARING -> beginCountdown()
            MatchPhase.COUNTDOWN -> activateRound()
            MatchPhase.ACTIVE -> resolve(current.copy(
                revision = current.revision + 1,
                phase = MatchPhase.RESOLVING,
                winner = TttTeam.INNOCENTS,
                endReason = MatchEndReason.ADMIN,
            ))
            else -> return DebugMutationResult.WRONG_PHASE
        }
        return DebugMutationResult.APPLIED
    }

    fun debugEnd(team: TttTeam): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase !in LIVE_PHASES) return DebugMutationResult.WRONG_PHASE
        resolve(current.copy(
            revision = current.revision + 1,
            phase = MatchPhase.RESOLVING,
            winner = team,
            endReason = MatchEndReason.ADMIN,
        ))
        return DebugMutationResult.APPLIED
    }

    fun debugCredit(player: Player, amount: Int): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        if (amount !in -16..16) return DebugMutationResult.INVALID_ARGUMENT
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase !in LIVE_PHASES) return DebugMutationResult.WRONG_PHASE
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (participant.status !in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE)) {
            return DebugMutationResult.NOT_ALIVE
        }
        runtime.replace(current.copy(
            revision = current.revision + 1,
            participants = current.participants + (player.uniqueId to participant.copy(credits = (participant.credits + amount).coerceIn(0, 64))),
        ))
        return DebugMutationResult.APPLIED
    }

    fun debugRole(player: Player, role: TttRole): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase !in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE)) {
            return DebugMutationResult.WRONG_PHASE
        }
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (participant.status !in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE)) {
            return DebugMutationResult.NOT_ALIVE
        }
        val changed = current.copy(
            revision = current.revision + 1,
            participants = current.participants + (player.uniqueId to participant.copy(role = role)),
        )
        val ttt = activeTtt()
        val valid = runCatching { changed.validated(ttt.minimumPlayers, ttt.maximumPlayers) }.getOrNull()
            ?: return DebugMutationResult.ROLE_INVARIANT
        runtime.replace(valid)
        return DebugMutationResult.APPLIED
    }

    fun debugTimer(seconds: Int): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        if (seconds !in 1..3600) return DebugMutationResult.INVALID_ARGUMENT
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        runtime.replace(current.copy(revision = current.revision + 1, deadlineMs = clock() + seconds * 1_000L))
        return DebugMutationResult.APPLIED
    }

    fun debugHealth(player: Player, health: Double): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (participant.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        val maximum = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        if (!health.isFinite() || health !in 0.5..maximum) return DebugMutationResult.INVALID_ARGUMENT
        player.health = health
        return DebugMutationResult.APPLIED
    }

    fun debugWeapon(player: Player, firearm: FirearmId, loaded: Int?): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (participant.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        val rounds = loaded ?: firearms.spec(firearm).magazineSize
        if (rounds !in 0..firearms.spec(firearm).magazineSize) return DebugMutationResult.INVALID_ARGUMENT
        val item = firearms.firearmItem(firearm, player, current.matchId.toString(), rounds)
        if (!canFullyAdd(player, item)) return DebugMutationResult.INVENTORY_FULL
        return if (player.inventory.addItem(item).isEmpty()) DebugMutationResult.APPLIED else DebugMutationResult.INTERNAL_ERROR
    }

    fun debugAmmo(player: Player, amount: Int): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        if (amount !in 1..64) return DebugMutationResult.INVALID_ARGUMENT
        val current = match ?: return DebugMutationResult.NO_MATCH
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (participant.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        val item = firearms.ammunition(player, current.matchId.toString(), amount)
        if (!canFullyAdd(player, item)) return DebugMutationResult.INVENTORY_FULL
        return if (player.inventory.addItem(item).isEmpty()) DebugMutationResult.APPLIED else DebugMutationResult.INTERNAL_ERROR
    }

    fun debugItem(player: Player, kind: EventItemKind): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (participant.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        if (kind !in DEBUG_SPECIAL_ITEMS) return DebugMutationResult.INVALID_ARGUMENT
        val item = items.purchasedItem(kind, player, current.matchId.toString())
        if (kind == EventItemKind.DETECTIVE_ARMOR) {
            player.inventory.chestplate = item
            return DebugMutationResult.APPLIED
        }
        if (!canFullyAdd(player, item)) return DebugMutationResult.INVENTORY_FULL
        return if (player.inventory.addItem(item).isEmpty()) DebugMutationResult.APPLIED else DebugMutationResult.INTERNAL_ERROR
    }

    fun debugKill(victim: Player, killer: Player?): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val victimState = current.participant(victim.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (victimState.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        if (killer != null) {
            val killerState = current.participant(killer.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
            if (killerState.status != ParticipantStatus.ALIVE || killer.uniqueId == victim.uniqueId) {
                return DebugMutationResult.INVALID_ARGUMENT
            }
        }
        eliminate(victim, killer?.uniqueId)
        return DebugMutationResult.APPLIED
    }

    fun debugRevive(player: Player): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        val participant = current.participant(player.uniqueId) ?: return DebugMutationResult.NOT_PARTICIPANT
        if (participant.status != ParticipantStatus.DEAD) return DebugMutationResult.PRECONDITION_FAILED
        runtime.replace(current.copy(
            revision = current.revision + 1,
            participants = current.participants + (player.uniqueId to participant.copy(status = ParticipantStatus.ALIVE, deaths = 0)),
        ).let { changed ->
            val ttt = activeTtt()
            changed.validated(ttt.minimumPlayers, ttt.maximumPlayers)
        })
        bodyRegistry.removeVictim(player.uniqueId)
        player.gameMode = GameMode.ADVENTURE
        player.health = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        player.foodLevel = 20
        items.givePreparationLoadout(player, current.matchId.toString())
        items.revealRoleLoadout(player, participant.role, current.matchId.toString())
        teleport(player, requireNotNull(arenaPool.active()).playerSpawn)
        return DebugMutationResult.APPLIED
    }

    fun debugDiscover(viewer: Player, victim: Player): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        if (current.phase != MatchPhase.ACTIVE) return DebugMutationResult.WRONG_PHASE
        if (current.participant(viewer.uniqueId)?.status != ParticipantStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        val body = bodyRegistry.latest(current.matchId, victim.uniqueId)
            ?: return DebugMutationResult.BODY_NOT_FOUND
        inspectBody(viewer, body.bodyId)
        return DebugMutationResult.APPLIED
    }

    fun debugDna(viewer: Player, victim: Player): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val body = bodyRegistry.latest(current.matchId, victim.uniqueId)
            ?: return DebugMutationResult.BODY_NOT_FOUND
        return if (scanBody(viewer, body.bodyId)) DebugMutationResult.APPLIED else DebugMutationResult.PRECONDITION_FAILED
    }

    fun debugCallDetective(viewer: Player, victim: Player): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        val current = match ?: return DebugMutationResult.NO_MATCH
        val body = bodyRegistry.latest(current.matchId, victim.uniqueId)
            ?: return DebugMutationResult.BODY_NOT_FOUND
        return if (callDetective(viewer, body.bodyId)) DebugMutationResult.APPLIED else DebugMutationResult.PRECONDITION_FAILED
    }

    fun debugLootAsync(respawn: Boolean): CompletableFuture<DebugMutationResult> {
        if (!settings().debugMutationsAllowed) return CompletableFuture.completedFuture(DebugMutationResult.MUTATIONS_DISABLED)
        val current = match ?: return CompletableFuture.completedFuture(DebugMutationResult.NO_MATCH)
        if (current.phase !in LIVE_PHASES) return CompletableFuture.completedFuture(DebugMutationResult.WRONG_PHASE)
        val changed = if (respawn) spawnLootAsync(current) else cleanupLoot()
        return changed.thenApply { DebugMutationResult.APPLIED }
    }

    internal fun recordZombiesShot(playerId: UUID) {
        arcade.zombiesPracticeAdventure()?.recordShot(playerId)
    }

    internal fun debugZombiesLatency(action: String): String =
        arcade.zombiesPracticeAdventure()?.debugLatency(action)
            ?: ArcEventsDebug.snapshot("zombies_latency" to "idle")

    internal fun zombiesPracticeStatus(): String {
        val difficulty = arcade.zombiesPracticeDifficulty
        val current = arcade.current.takeIf { difficulty != null }
        val builderWorld = settings().builderZombiesWorld
        return ArcEventsDebug.qa(
            "server" to settings().serverId,
            "game" to EventMode.ZOMBIES.id,
            "match" to current?.matchId,
            "match_phase" to (current?.phase?.name?.lowercase() ?: "idle"),
            "participants" to current?.participants?.values?.filter { it.status !in DEPARTED }?.joinToString(",") { it.playerName },
            "active_difficulty" to difficulty?.name?.lowercase(),
            "next_debug_difficulty" to nextDebugZombiesDifficulty.name.lowercase(),
            "builder_world" to builderWorld,
            "builder_loaded" to builderWorld?.let { plugin.server.getWorld(it) != null },
        ) + arcade.zombiesPracticeAdventure()?.debugStatus()?.let { " $it" }.orEmpty()
    }

    internal fun zombiesPracticePlayerNames(): List<String> {
        val adventure = arcade.zombiesPracticeAdventure()?.takeIf { it.director.rules.practice } ?: return emptyList()
        return adventure.director.players.filterValues { it.status == ZombiesStatus.ALIVE }.keys.mapNotNull { id ->
            plugin.server.getPlayer(id)?.takeIf(adventure::belongsTo)?.name
        }
    }

    internal fun zombiesPracticeWaveNumbers(): List<String> {
        val rules = arcade.zombiesPracticeAdventure()?.director?.rules ?: return emptyList()
        return if (rules.practice) (1..rules.waves).map(Int::toString) else emptyList()
    }

    internal fun debugZombiesDifficulty(difficulty: ZombiesDifficulty): DebugMutationResult {
        val config = settings()
        if (!config.debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        if (config.nodeMode != NodeMode.HOST) return DebugMutationResult.WRONG_NODE
        nextDebugZombiesDifficulty = difficulty
        return DebugMutationResult.APPLIED
    }

    internal fun isBuilderZombiesWorld(player: Player): Boolean = player.world.name == settings().builderZombiesWorld

    internal fun canUseBuilderZombies(player: Player): Boolean {
        val config = settings()
        val builderWorld = config.builderZombiesWorld ?: return false
        return config.serverId == "spawn" || player.world.name == builderWorld
    }

    internal fun toggleBuilderZombiesReady(player: Player) {
        val id = player.uniqueId
        val opening = builderOpening?.takeIf { invitation -> invitation.guests.any { it === player } }
        if (opening != null && id in opening.awaiting) {
            answerBuilderInvitation(player, opening.token, accepted = true)
            return
        }
        val key = when {
            !canUseBuilderZombies(player) -> "zombies.builder-ready-spawn"
            isBuilderZombiesParticipant(id) -> "zombies.builder-ready-active"
            opening != null || builderReady.remove(id) -> {
                cancelBuilderOpening(id)
                "zombies.builder-ready-off"
            }
            else -> {
                builderReady.add(id)
                "zombies.builder-ready-on"
            }
        }
        player.sendEventMessage(locale.render(key, player))
        updateBuilderGuide(player)
    }

    internal fun builderZombiesGuestNames(player: Player): List<String> {
        if (!player.hasPermission("arcevents.admin") || settings().serverId != "spawn" || !canUseBuilderZombies(player)) return emptyList()
        return plugin.server.onlinePlayers.asSequence()
            .filter { it.isOnline && it.uniqueId != player.uniqueId && player.canSee(it) }
            .map(Player::getName).distinctBy(String::lowercase).toList()
    }

    internal fun answerBuilderInvitation(player: Player, token: String, accepted: Boolean) {
        val id = player.uniqueId
        val opening = builderOpening?.takeIf { it.token == token && id in it.invited && it.guests.any { guest -> guest === player } }
        if (opening == null || !player.isOnline || plugin.server.getPlayer(id) !== player) {
            player.sendEventMessage(locale.render("zombies.builder-invite-expired", player))
            return
        }
        if (opening.awaiting.isNotEmpty() && clock() >= opening.expiresAt) {
            cancelBuilderOpening(opening, DebugMutationResult.GUEST_INVITE_EXPIRED)
            player.sendEventMessage(locale.render("zombies.builder-invite-expired", player))
            return
        }
        if (!accepted) {
            cancelBuilderOpening(opening)
            player.sendEventMessage(locale.render("zombies.builder-invite-declined", player))
            return
        }
        if (opening.awaiting.remove(id)) {
            player.sendEventMessage(locale.render("zombies.builder-invite-accepted", player))
            if (opening.awaiting.isEmpty()) prepareBuilderOpening(opening)
        }
    }

    private fun updateBuilderGuide(player: Player) {
        val guide = builderGuide ?: return
        try {
            if (isBuilderZombiesWorld(player)) {
                guide.update(player, ready = player.uniqueId in builderReady,
                    playing = isBuilderZombiesParticipant(player.uniqueId), director = arcade.zombiesDirector())
            } else guide.hide(player.uniqueId)
        } catch (failure: LinkageError) {
            builderGuide = null
            plugin.logger.log(Level.SEVERE, "ArcEvents builder sidebar API unavailable; disabling the guide", failure)
        }
    }

    internal fun startZombiesPractice(player: Player, difficulty: ZombiesDifficulty): CompletableFuture<DebugMutationResult> =
        startZombiesPractice(player, difficulty, emptyList())

    internal fun startZombiesPractice(player: Player, difficulty: ZombiesDifficulty, guests: List<Player>): CompletableFuture<DebugMutationResult> {
        fun done(result: DebugMutationResult) = CompletableFuture.completedFuture(result)
        if (!player.hasPermission("arcevents.admin")) return done(DebugMutationResult.PRECONDITION_FAILED)
        val config = settings()
        if (config.nodeMode == NodeMode.HOST && !canUseBuilderZombies(player)) {
            if (guests.isNotEmpty()) return done(DebugMutationResult.WRONG_NODE)
            return startLocalArcadeAsync(listOf(player), null, EventMode.ZOMBIES, adminPracticeDifficulty = difficulty)
        }
        val world = config.builderZombiesWorld ?: return done(DebugMutationResult.WRONG_NODE)
        val destination = plugin.server.getWorld(world) ?: return done(DebugMutationResult.BUILDER_AREA_UNAVAILABLE)
        val roster = listOf(player) + guests
        if (roster.size > BuilderZombiesArea.MAX_PLAYERS || roster.distinctBy(Player::getUniqueId).size != roster.size)
            return done(DebugMutationResult.INVALID_ARGUMENT)
        if (builderOpening != null || matchState().first != null) return done(DebugMutationResult.BUSY)
        val awaiting = guests.mapTo(mutableSetOf(), Player::getUniqueId).apply { removeAll(builderReady) }
        val opening = BuilderOpening(player, difficulty, guests.toList(), destination, clock() + BUILDER_INVITE_SECONDS * 1000L, awaiting)
        if (!builderRosterCurrent(opening) || roster.any { pendingExit(it.uniqueId) }) return done(DebugMutationResult.PRECONDITION_FAILED)
        builderOpening = opening
        if (awaiting.isEmpty()) prepareBuilderOpening(opening) else {
            opening.timeout = Tasks.scheduler.runLater(BUILDER_INVITE_SECONDS * 20L) {
                if (builderOpening === opening && opening.awaiting.isNotEmpty()) {
                    cancelBuilderOpening(opening, DebugMutationResult.GUEST_INVITE_EXPIRED)
                }
            }
            val seconds = locale.text(BUILDER_INVITE_SECONDS)
            guests.filter { it.uniqueId in opening.invited }.forEach { guest ->
                val accept = locale.render("zombies.builder-invite-accept", guest)
                    .clickEvent(ClickEvent.runCommand("/events zombies accept ${opening.token}"))
                val decline = locale.render("zombies.builder-invite-decline", guest)
                    .clickEvent(ClickEvent.runCommand("/events zombies decline ${opening.token}"))
                guest.sendEventMessage(locale.render("zombies.builder-invite", guest, mapOf("seconds" to seconds, "accept" to accept, "decline" to decline)))
            }
            player.sendEventMessage(locale.render("zombies.builder-invite-sent", player, mapOf("seconds" to seconds)))
        }
        return opening.result
    }

    private fun builderRosterCurrent(opening: BuilderOpening): Boolean =
        started && opening.admin.hasPermission("arcevents.admin") && settings().playerStateMode == PlayerStateMode.PRESERVE &&
            settings().builderZombiesWorld == opening.destination.name && plugin.server.getWorld(opening.destination.name) === opening.destination &&
            opening.roster.all { it.isOnline && plugin.server.getPlayer(it.uniqueId) === it && !it.isDead &&
                !it.isInsideVehicle && !independentInventoryOwner(it.uniqueId) && canUseBuilderZombies(it) } &&
            opening.guests.all(opening.admin::canSee)

    private fun prepareBuilderOpening(opening: BuilderOpening) {
        fun done(result: DebugMutationResult) = CompletableFuture.completedFuture(result)
        opening.timeout?.cancel()
        if (!builderRosterCurrent(opening) || matchState().first != null) {
            cancelBuilderOpening(opening, DebugMutationResult.PRECONDITION_FAILED)
            return
        }
        // No reservation or inventory mutation while the signed entrance and the public queue are checked.
        val destination = opening.destination
        val routes = try {
            opening.roster.map { network.queueEntry(it.uniqueId) }
        } catch (failure: Exception) {
            plugin.logger.log(Level.WARNING, "ArcEvents could not check the practice roster queue", failure)
            cancelBuilderOpening(opening, DebugMutationResult.PRECONDITION_FAILED)
            return
        }
        val chunks = runCatching { BuilderZombiesArea.prepare(destination) }.getOrElse { CompletableFuture.failedFuture(it) }
        val ready = CompletableFuture.allOf(chunks, *routes.toTypedArray()).orTimeout(7L, TimeUnit.SECONDS)
        ready.handle { _, failure -> failure }.thenCompose { failure -> onMain {
            if (builderOpening !== opening) return@onMain done(DebugMutationResult.PRECONDITION_FAILED)
            releaseBuilderOpening(opening)
            if (failure != null) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare the tunnel entrance or check the queue in ${destination.name}", failure)
                return@onMain done(DebugMutationResult.BUILDER_AREA_UNAVAILABLE)
            }
            if (!builderRosterCurrent(opening) || routes.any { it.join() != null }) {
                return@onMain done(DebugMutationResult.PRECONDITION_FAILED)
            }
            val area = BuilderZombiesArea.create(destination, opening.roster.size) ?: run {
                plugin.logger.severe("ArcEvents tunnel start sign or safe approaches unavailable in ${destination.name} at -80 70 -33 for ${opening.roster.size} players")
                return@onMain done(DebugMutationResult.BUILDER_AREA_UNAVAILABLE)
            }
            startLocalArcadeAsync(opening.roster, null, EventMode.ZOMBIES, adminPracticeDifficulty = opening.difficulty,
                builderArea = area, builderAdmissionCurrent = { builderRosterCurrent(opening) })
        }.thenCompose { it } }.whenComplete { result, failure ->
            if (failure == null) opening.result.complete(result) else opening.result.completeExceptionally(failure)
        }
    }

    internal fun stopZombiesPractice(): DebugMutationResult {
        builderOpening?.let { opening ->
            cancelBuilderOpening(opening)
            return DebugMutationResult.APPLIED
        }
        if (settings().nodeMode != NodeMode.HOST && settings().builderZombiesWorld == null) return DebugMutationResult.WRONG_NODE
        if (arcade.zombiesPracticeDifficulty == null) return DebugMutationResult.NO_MATCH
        val phase = arcade.current?.phase
        if (phase !in LIVE_PHASES && phase != MatchPhase.RESOLVING) return DebugMutationResult.WRONG_PHASE
        arcade.cancel(MatchEndReason.ADMIN)
        return DebugMutationResult.APPLIED
    }

    internal fun zombiesPracticeWave(number: Int): DebugMutationResult = withZombiesPractice { adventure ->
        if (number !in 1..adventure.director.rules.waves) DebugMutationResult.INVALID_ARGUMENT
        else zombiesPracticeResult(adventure.debugWave(number))
    }

    internal fun zombiesPracticeSpawn(kind: ZombieKind): DebugMutationResult = withZombiesPractice { zombiesPracticeResult(it.debugSpawn(kind)) }
    internal fun zombiesPracticeAirdrop(): DebugMutationResult = withZombiesPractice { zombiesPracticeResult(it.debugAirdrop()) }
    internal fun zombiesPracticeGrant(player: Player): DebugMutationResult =
        withZombiesPractice(player) { zombiesPracticeResult(it.debugGrant(player)) }
    internal fun zombiesPracticeGear(player: Player, gear: ZombiesGear): DebugMutationResult =
        withZombiesPractice(player) { zombiesPracticeResult(it.debugGear(player, gear)) }

    private fun withZombiesPractice(player: Player? = null, action: (ZombiesAdventure) -> DebugMutationResult): DebugMutationResult {
        if (settings().nodeMode != NodeMode.HOST && settings().builderZombiesWorld == null) return DebugMutationResult.WRONG_NODE
        if (arcade.zombiesPracticeDifficulty == null) return DebugMutationResult.NO_MATCH
        val adventure = arcade.zombiesPracticeAdventure() ?: return DebugMutationResult.WRONG_PHASE
        if (player != null) {
            if (!adventure.belongsTo(player)) return DebugMutationResult.NOT_PARTICIPANT
            if (adventure.director.players[player.uniqueId]?.status != ZombiesStatus.ALIVE) return DebugMutationResult.NOT_ALIVE
        }
        return action(adventure)
    }

    private fun zombiesPracticeResult(applied: Boolean): DebugMutationResult =
        if (applied) DebugMutationResult.APPLIED else DebugMutationResult.PRECONDITION_FAILED

    fun debugCleanup(): DebugMutationResult {
        if (!settings().debugMutationsAllowed) return DebugMutationResult.MUTATIONS_DISABLED
        if (arcade.zombiesPracticeDifficulty != null) return stopZombiesPractice()
        if (match != null || arcade.current != null || reservation != null) return DebugMutationResult.BUSY
        bodyRegistry.clear()
        cleanupProjectiles()
        cleanupLoot()
        roundReport = null
        runtime.clearTransientState()
        return DebugMutationResult.APPLIED
    }

    fun qaBodies(): List<String> = bodyRegistry.records().sortedBy(BodyRecord::killedAtMs).map { body ->
        ArcEventsDebug.qa(
            "server" to settings().serverId,
            "body" to body.bodyId,
            "victim" to body.victimName,
            "role" to body.role.name.lowercase(),
            "killer" to (body.killerId ?: "-"),
            "discovered" to body.discovered,
            "called" to body.detectiveCalled,
            "age" to ((clock() - body.killedAtMs).coerceAtLeast(0) / 1_000L),
        )
    }

    override fun isInternalTeleport(playerId: UUID, destination: Location?): Boolean =
        teleportAuthorizer.isAuthorized(playerId, destination)

    override fun withinArena(location: Location): Boolean {
        arcade.builderZombiesArea?.let { return it.contains(location) }
        val bounds = arenaPool.active()?.bounds ?: return false
        return bounds.contains(location)
    }

    override fun withinProtectedArena(location: Location): Boolean {
        val config = settings()
        return location.world.name in config.retiredArenaWorlds || config.arenas.any { arena ->
            arena.enabled && arena.bounds?.contains(location) == true
        }
    }

    private fun EventBounds.contains(location: Location): Boolean =
        contains(location.world.name, location.x, location.y, location.z)

    fun arenaBounds(): EventBounds? = arenaPool.active()?.bounds

    private fun clearWeaponState(playerId: UUID) {
        clearFirearmScope(playerId)
        reloadTasks.remove(playerId)?.cancel()
        firearmControls.forget(playerId)
    }

    private fun startReservedArcade(batch: ReservationBatch, online: List<Player>) {
        val configured = arcadeRules ?: settings().arcade.rules(batch.mode)
        val solo = practice?.takeIf { it.matchId == batch.matchId }
        val rules = if (solo == null) configured else configured.copy(minimumPlayers = 1 + solo.bots.size)
        val entries = batch.entries.filter { entry -> online.any { it.uniqueId.toString() == entry.playerId } }
        val unsupportedAdventure = batch.mode in setOf(EventMode.FISHING, EventMode.ZOMBIES) && online.any { !supportsAdventureClient(it) }
        if (online.size + (solo?.bots?.size ?: 0) < rules.minimumPlayers || unsupportedAdventure) {
            if (unsupportedAdventure) online.forEach { it.sendEventMessage(locale.render("queue.start-client-unsupported", it)) }
            restoreReservationArrivals(batch, online)
            arenaPool.release(batch.matchId)
            releaseRestoredReservation(batch)
            return
        }
        val preparation = runCatching { arcade.start(batch.matchId, batch.mode, entries, online, rules, solo) }
            .getOrElse { CompletableFuture.failedFuture(it) }
        preparation.whenComplete { _, failure -> onMain {
            if (failure != null) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare arcade match", failure)
                if (arcade.current?.matchId == batch.matchId) arcade.cancel(MatchEndReason.SHUTDOWN) else arenaPool.release(batch.matchId)
                releaseRestoredReservation(batch)
            } else if (started && arcade.current?.matchId == batch.matchId && arcade.current?.phase == MatchPhase.PREPARING) {
                arrivalPlayers.removeAll(online.map(Player::getUniqueId).toSet())
                network.completeReservation(batch.matchId, online.map(Player::getUniqueId)).whenComplete { _, finalizeFailure -> onMain {
                    if (started && arcade.current?.matchId == batch.matchId && arcade.current?.phase == MatchPhase.PREPARING) {
                        if (finalizeFailure != null) {
                            plugin.logger.log(Level.SEVERE, "ArcEvents could not finalize arcade roster", finalizeFailure)
                            arcade.cancel(MatchEndReason.SHUTDOWN)
                            releaseRestoredReservation(batch)
                        } else if (!arcade.confirmRoster()) {
                            releaseRestoredReservation(batch)
                        } else {
                            if (online.size < batch.entries.size) releaseRestoredReservation(batch, online.mapTo(mutableSetOf(), Player::getUniqueId))
                            network.announceStarted(batch.matchId)
                        }
                    }
                } }
            }
        } }
    }

    private fun startLocalArcadeAsync(
        players: List<Player>, arenaId: String?, mode: EventMode, adminPracticeDifficulty: ZombiesDifficulty? = null,
        builderArea: BuilderZombiesArea? = null,
        builderAdmissionCurrent: () -> Boolean = { true },
    ): CompletableFuture<DebugMutationResult> {
        fun done(result: DebugMutationResult) = CompletableFuture.completedFuture(result)
        val config = settings()
        if (adminPracticeDifficulty == null && !config.debugMutationsAllowed) return done(DebugMutationResult.MUTATIONS_DISABLED)
        if (builderArea == null && config.nodeMode != NodeMode.HOST) return done(DebugMutationResult.WRONG_NODE)
        if (builderArea != null && (config.builderZombiesWorld != builderArea.anchor.world.name ||
                mode != EventMode.ZOMBIES || adminPracticeDifficulty == null)) return done(DebugMutationResult.WRONG_NODE)
        if (matchState().first != null) return done(DebugMutationResult.BUSY)
        val online = players.filter(Player::isOnline).distinctBy(Player::getUniqueId)
        val configuredRules = config.arcade.rules(mode)
        val rules = when {
            builderArea != null -> configuredRules.copy(minimumPlayers = 1, maximumPlayers = BuilderZombiesArea.MAX_PLAYERS, countdownSeconds = 0)
            adminPracticeDifficulty != null -> configuredRules.copy(minimumPlayers = 1)
            else -> configuredRules
        }
        val difficulty = (adminPracticeDifficulty ?: nextDebugZombiesDifficulty).takeIf { mode == EventMode.ZOMBIES }
        if (online.size !in rules.minimumPlayers..rules.maximumPlayers) return done(DebugMutationResult.INSUFFICIENT_PLAYERS)
        if (online.any { hasPendingRecovery(it.uniqueId) }) return done(DebugMutationResult.PRECONDITION_FAILED)
        if (difficulty != null && online.any { independentInventoryOwner(it.uniqueId) || escrow.isLocked(it.uniqueId) }) {
            return done(DebugMutationResult.PRECONDITION_FAILED)
        }
        if (mode in setOf(EventMode.FISHING, EventMode.ZOMBIES) && online.any { !supportsAdventureClient(it) }) return done(DebugMutationResult.PRECONDITION_FAILED)
        val id = if (difficulty == null) UUID.randomUUID() else QueueEntry.newPracticeMatchId()
        val preferred = if (mode.usesSharedArenas) arenaId else mode.primaryArenaId
        val arena = if (builderArea != null) {
            val anchor = builderArea.anchor.eventLocation()
            val spawns = builderArea.playerSpawns(online.size) ?: return done(DebugMutationResult.BUILDER_AREA_UNAVAILABLE)
            arenaPool.reserveBuilderPractice(id, ArenaSettings("builder-zombies", true, anchor.world, "", anchor, anchor,
                builderArea.bounds, spawns, emptyList()))
        } else arenaPool.reserve(id, preferred, mode)
        if (arena == null) return done(DebugMutationResult.ARENA_UNAVAILABLE)
        if (builderArea == null && difficulty != null && arena.template != ZombiesArenaGenerator.TEMPLATE) {
            arenaPool.release(id)
            return done(DebugMutationResult.ARENA_UNAVAILABLE)
        }
        val entries = online.map { QueueEntry(it.uniqueId.toString(), it.name, config.serverId, mode.id,
            joinedAtMs = clock(), expiresAtMs = clock() + 60_000L) }
        online.forEach { rememberDisposableOrigin(it, id) }
        val preparation = runCatching { arcade.start(id, mode, entries, online, rules,
            zombiesPracticeDifficulty = difficulty, builderArea = builderArea, builderAdmissionCurrent = builderAdmissionCurrent) }
            .getOrElse { CompletableFuture.failedFuture(it) }
        if (difficulty != null && adminPracticeDifficulty == null && arcade.current?.matchId == id) {
            nextDebugZombiesDifficulty = ZombiesDifficulty.CLASSIC
        }
        return preparation.handle { _, failure -> failure }.thenCompose { failure -> onMain {
            if (failure == null && arcade.current?.matchId == id && arcade.current?.phase == MatchPhase.PREPARING) {
                if (!arcade.confirmRoster()) return@onMain DebugMutationResult.INTERNAL_ERROR
                if (difficulty != null) debug.event("zombies_practice_started", "match" to id, "arena" to arena.id, "difficulty" to difficulty.name.lowercase())
                DebugMutationResult.APPLIED
            } else {
                plugin.logger.log(Level.SEVERE, "ArcEvents local arcade bootstrap failed on ${arena.id}", failure)
                if (arcade.current?.matchId == id) arcade.cancel(MatchEndReason.SHUTDOWN) else arenaPool.release(id)
                DebugMutationResult.INTERNAL_ERROR
            }
        } }
    }

    private fun startReservedRoster(timedOut: Boolean = false) {
        val batch = reservation ?: return
        if (timedOut) {
            val missing = batch.entries.filter { entry ->
                val id = UUID.fromString(entry.playerId)
                id !in lostReservations && (id !in arrivals || plugin.server.getPlayer(id)?.isOnline != true)
            }
            if (missing.isNotEmpty()) plugin.logger.severe("ArcEvents arrival timeout match=${batch.matchId} mode=${batch.mode.id} " +
                "missing=${missing.joinToString { "${it.playerId}@${it.originServer}" }}")
        }
        if (batch.continuingSessionId != null) { finishRefill(batch); return }
        reservationTimeout?.cancel()
        reservationTimeout = null
        reservation = null
        val online = arrivals.values.mapNotNull { entry -> plugin.server.getPlayer(UUID.fromString(entry.playerId)) }
            .filter(Player::isOnline).distinctBy(Player::getUniqueId)
        arrivals.clear()
        // Departures still finish their own recovery in leave/handleQuit.
        cleanupOfflineDisposableArrivals(batch, online.mapTo(mutableSetOf(), Player::getUniqueId) + lostReservations)
        val currentSettings = settings()
        val matchTtt = activeTtt()
        if (batch.mode != EventMode.TTT) { startReservedArcade(batch, online); return }
        val bots = practice?.takeIf { it.matchId == batch.matchId }?.bots.orEmpty()
        if (online.isEmpty() || online.size + bots.size < matchTtt.minimumPlayers) {
            restoreReservationArrivals(batch, online)
            arenaPool.release(batch.matchId)
            matchSettings = null
            releaseRestoredReservation(batch)
            debug.event("reservation_cancelled", "match" to batch.matchId, "arrived" to online.size)
            return
        }
        val entries = batch.entries.filter { entry -> online.any { it.uniqueId.toString() == entry.playerId } }
        var mutationAttempted = false
        try {
            runtime.clearTransientState()
            roundReport = null
            cleanupLoot()
            val created = runtime.create(
                batch.matchId,
                entries.map(QueueEntry::queuedPlayer) + bots,
                RoleAllocationSettings(
                    matchTtt.traitorPlayerRatio,
                    matchTtt.detectiveMinimumPlayers,
                    matchTtt.traitorCredits,
                    matchTtt.detectiveCredits,
                ),
                seed = batch.matchId.mostSignificantBits xor batch.matchId.leastSignificantBits,
                nowMs = clock(),
            ).copy(sessionId = batch.matchId.takeUnless { batch.practice })
            val prepared = runtime.prepare(created)
            preparingPlayers = batch.matchId
            commitPlayerMutation(batch.matchId, online, entries.associate { UUID.fromString(it.playerId) to it.originServer }, clock(),
                isCurrent = { started && match?.matchId == batch.matchId && match?.phase == MatchPhase.PREPARING },
            ) {
                mutationAttempted = true
                applyEventStateAsync(online, prepared)
            }.whenComplete { _, mutationFailure -> onMain {
                if (mutationFailure != null) {
                    if (preparingPlayers == batch.matchId) preparingPlayers = null
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare match ${batch.matchId}", mutationFailure)
                    releaseRestoredReservation(batch)
                    if (match?.matchId == batch.matchId) {
                        if (mutationAttempted) cancel(MatchEndReason.SHUTDOWN) else abortUnmutatedPreparation(online)
                    }
                } else if (started && match?.matchId == batch.matchId && match?.phase == MatchPhase.PREPARING) {
                    arrivalPlayers.removeAll(online.map(Player::getUniqueId).filter { match?.participant(it)?.status !in DEPARTED }.toSet())
                    network.completeReservation(batch.matchId, online.map(Player::getUniqueId)).whenComplete { _, failure -> onMain {
                        if (started && match?.matchId == batch.matchId && match?.phase == MatchPhase.PREPARING) {
                            if (preparingPlayers == batch.matchId) preparingPlayers = null
                            if (failure != null) {
                                plugin.logger.log(Level.SEVERE, "ArcEvents could not finalize roster ${batch.matchId}", failure)
                                releaseRestoredReservation(batch)
                                cancel(MatchEndReason.SHUTDOWN)
                            } else {
                                if (online.size < batch.entries.size) releaseRestoredReservation(batch, online.mapTo(mutableSetOf(), Player::getUniqueId))
                                network.announceStarted(batch.matchId)
                                debug.event("match_preparing", "match" to batch.matchId, "players" to online.size)
                            }
                        }
                    } }
                }
            } }

        } catch (failure: Throwable) {
            plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare match ${batch.matchId}", failure)
            releaseRestoredReservation(batch)
            if (match?.matchId == batch.matchId) {
                if (mutationAttempted) cancel(MatchEndReason.SHUTDOWN) else abortUnmutatedPreparation(online)
            } else {
                arenaPool.release(batch.matchId)
                matchSettings = null
            }
        }
    }

    private fun finishRefill(batch: ReservationBatch) {
        if (preparingPlayers == batch.matchId) return
        reservationTimeout?.cancel()
        reservationTimeout = null
        val candidates = arrivals.toMap()
        val ids = candidates.keys.filter { plugin.server.getPlayer(it)?.isOnline == true }
        if (ids.isEmpty()) { cancelRefill(); return }
        preparingPlayers = batch.matchId
        network.completeReservation(batch.matchId, ids).whenComplete { _, failure -> onMain {
            if (reservation !== batch) return@onMain
            if (preparingPlayers == batch.matchId) preparingPlayers = null
            val waiting = match
            if (failure != null || !started || waiting == null || waiting.sessionId != batch.continuingSessionId ||
                waiting.phase != MatchPhase.INTERMISSION || waiting.alive().isEmpty()) {
                if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents could not finalize TTT refill ${batch.matchId}", failure)
                cancelRefill()
                return@onMain
            }
            val accepted = ids.filter { id -> arrivals[id] == candidates[id] && plugin.server.getPlayer(id)?.isOnline == true &&
                eventRecoveries[id]?.matchId == batch.matchId }
            reservation = null
            arrivals.clear()
            releaseRestoredReservation(batch, accepted.toSet())
            if (accepted.isEmpty()) return@onMain
            try {
                val joined = runtime.joinIntermission(batch.matchId, accepted.map { candidates.getValue(it).queuedPlayer() })
                arrivalPlayers.removeAll(accepted.toSet())
                prepareWarmup(joined, accepted)
            } catch (problem: Throwable) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not admit TTT refill ${batch.matchId}", problem)
                cancel(MatchEndReason.SHUTDOWN)
            }
        } }
    }

    private fun cancelRefill() {
        val batch = reservation?.takeIf { it.continuingSessionId != null } ?: return
        reservation = null
        if (preparingPlayers == batch.matchId) preparingPlayers = null
        reservationTimeout?.cancel()
        reservationTimeout = null
        val admitted = arrivals.keys.mapNotNull(plugin.server::getPlayer)
        arrivals.clear()
        restoreReservationArrivals(batch, admitted)
        releaseRestoredReservation(batch)
    }

    private fun abortUnmutatedPreparation(players: List<Player>) {
        val current = match ?: return
        players.filter(Player::isOnline).forEach { player ->
            recoverPlayer(player) { result ->
                result.onFailure { failure ->
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not discard an unmutated recovery snapshot for ${player.uniqueId}", failure)
                }.onSuccess {
                    if (match?.matchId == current.matchId && current.participant(player.uniqueId) != null) {
                        runCatching { runtime.markRecoveryApplied(player.uniqueId) }.onFailure { failure ->
                            plugin.logger.log(Level.SEVERE, "ArcEvents could not mark unmutated state safe for ${player.uniqueId}", failure)
                        }
                    }
                }
            }
        }
        cancel(MatchEndReason.SHUTDOWN)
    }

    private fun releaseRestoredReservation(batch: ReservationBatch, retained: Set<UUID> = emptySet()): CompletableFuture<Int> {
        val pending = pendingPlayers(batch.matchId) ?: return CompletableFuture.completedFuture(0)
        val safe = batch.entries.map { UUID.fromString(it.playerId) }.filterNot { it in pending || it in retained || escrow.isLocked(it) }
        return network.releaseReservation(batch, safe)
    }

    private fun restoreReservationArrivals(batch: ReservationBatch, players: Collection<Player>) {
        players.filter(Player::isOnline).forEach { player ->
            recoverPlayer(player) { recoveryResult -> recoveryResult.onSuccess { recovery ->
                if (recovery != null) completeRecovery(player, recovery)
            }.onFailure { failure ->
                plugin.logger.log(
                    Level.SEVERE,
                    "ArcEvents could not restore cancelled arrival ${player.uniqueId} for ${batch.matchId}",
                    failure,
                )
            } }
        }
    }

    private fun applyEventStateAsync(players: List<Player>, current: TttMatch): CompletableFuture<Unit> {
        val arena = requireNotNull(arenaPool.active()) { "Match ${current.matchId} has no arena lease" }
        val pending = players.withIndex().iterator()
        val applyPlayer: (IndexedValue<Player>) -> Unit = apply@{ (slot, player) ->
            val preparing = match?.takeIf { it.matchId == current.matchId && it.phase == MatchPhase.PREPARING }
                ?: return@apply
            if (!player.isOnline || preparing.participant(player.uniqueId)?.status != ParticipantStatus.RESERVED) return@apply
            if (current.sessionId != null && current.matchId != current.sessionId) {
                if (player.uniqueId in arrivalPlayers) return@apply
                check(retainsAdmission(preparing, player)) { "TTT admission changed during preparation for ${player.uniqueId}" }
            }
            if (disposablePlayerState(current.matchId)) resetDisposablePlayer(player)
            player.closeInventory()
            player.activePotionEffects.forEach { player.removePotionEffect(it.type) }
            player.gameMode = GameMode.ADVENTURE
            player.isInvulnerable = false
            player.noDamageTicks = 0
            player.allowFlight = false
            player.isFlying = false
            player.velocity = Vector()
            player.fireTicks = 0
            player.fallDistance = 0f
            player.health = requireNotNull(player.getAttribute(Attribute.MAX_HEALTH)).value
            player.absorptionAmount = 0.0
            player.foodLevel = 20
            player.saturation = 20f
            player.level = 0
            player.exp = 0f
            items.givePreparationLoadout(player, current.matchId.toString(), forceClear = current.sessionId != null && current.sessionId != current.matchId)
            teleport(player, arena.spawnFor(slot, players.size))
            player.sendEventMessage(locale.render("match.preparing-guide", player))
            if (settings().ui.particles) {
                player.world.spawnParticle(Particle.END_ROD, player.location.add(0.0, 1.0, 0.0), 18, 0.7, 0.8, 0.7, 0.015)
            }
            if (!disposablePlayerState(current.matchId)) player.saveData()
        }
        val applied = if (work == null) {
            players.withIndex().forEach(applyPlayer)
            CompletableFuture.completedFuture(Unit)
        } else work.capture({
            started && match?.matchId == current.matchId && match?.phase == MatchPhase.PREPARING &&
                (current.sessionId != null && current.matchId != current.sessionId || players.all(Player::isOnline))
        }) {
            if (pending.hasNext()) applyPlayer(pending.next())
            !pending.hasNext()
        }
        return applied.thenCompose { onMain { spawnLootAsync(current) }.thenCompose { it } }.thenCompose { onMain {
            check(started && match?.matchId == current.matchId && match?.phase == MatchPhase.PREPARING) { "Match preparation superseded" }
        } }
    }

    private fun beginCountdown() {
        val current = match ?: return
        if (current.phase != MatchPhase.PREPARING || preparingPlayers == current.matchId) return
        if (!preRoundRosterViable(current)) {
            cancel(MatchEndReason.INSUFFICIENT_PLAYERS)
            return
        }
        val countdown = runtime.beginCountdown(activeTtt().countdownSeconds)
        revealRoles(countdown)
        hud.update(countdown, runtime.phaseSecondsRemaining(), activeTtt().countdownSeconds)
        debug.event("match_countdown", "match" to current.matchId, "seconds" to runtime.phaseSecondsRemaining())
    }

    private fun revealRoles(current: TttMatch) {
        val alive = current.alive()
        val traitorNames = alive.filter { it.role == TttRole.TRAITOR }.map(TttParticipant::playerName)
        val detectiveNames = alive.filter { it.role == TttRole.DETECTIVE }.map(TttParticipant::playerName)
        alive.forEach { participant ->
            val player = plugin.server.getPlayer(participant.playerId)?.takeIf(Player::isOnline) ?: return@forEach
            val role = participant.role.name.lowercase()
            items.revealRoleLoadout(player, participant.role, current.matchId.toString())
            player.showEventOpening(locale.render("role.$role-title", player), locale.render("opening.$role", player))
            if (participant.role == TttRole.TRAITOR) {
                val allies = traitorNames.filterNot { it == participant.playerName }
                if (allies.isNotEmpty()) player.sendEventMessage(locale.render("role.traitor-subtitle", player,
                    mapOf("allies" to Component.text(allies.joinToString(", ")))))
            }
            if (settings().ui.sounds) {
                val sound = when (participant.role) {
                    TttRole.INNOCENT -> Sound.BLOCK_AMETHYST_BLOCK_CHIME
                    TttRole.TRAITOR -> Sound.ENTITY_WITHER_AMBIENT
                    TttRole.DETECTIVE -> Sound.BLOCK_BELL_RESONATE
                }
                player.playSound(player.location, sound, 0.65f, 1.0f)
            }
            if (settings().ui.particles) {
                player.world.spawnParticle(Particle.END_ROD, player.location.add(0.0, 1.0, 0.0), 24, 0.65, 0.9, 0.65, 0.02)
            }
        }
        if (detectiveNames.isNotEmpty()) {
            broadcast("match.detectives-announced", mapOf("players" to Component.text(detectiveNames.joinToString(", "))))
        }
    }

    private fun activateRound() {
        val current = match ?: return
        if (current.phase != MatchPhase.COUNTDOWN) return
        if (!preRoundRosterViable(current)) {
            cancel(MatchEndReason.INSUFFICIENT_PLAYERS)
            return
        }
        val active = runtime.activate()
        active.alive().mapNotNull { plugin.server.getPlayer(it.playerId)?.takeIf(Player::isOnline) }.forEach { player ->
            if (settings().ui.sounds) player.playSound(player.location, Sound.ENTITY_ENDER_DRAGON_GROWL, 0.45f, 1.35f)
            if (settings().ui.particles) {
                player.world.spawnParticle(Particle.END_ROD, player.location.add(0.0, 1.0, 0.0), 32, 0.8, 1.0, 0.8, 0.035)
            }
        }
        hud.update(active, activeTtt().roundSeconds, activeTtt().roundSeconds)
        tickPracticeFighters()
        debug.event("match_active", "match" to current.matchId, "deadline" to active.deadlineMs)
    }

    private fun evacuateOutsideArena(player: Player) {
        val id = player.uniqueId
        val status = arcade.participant(id)?.status ?: participant(id)?.status ?: return
        if (status in DEPARTED || phase() !in ARENA_PHASES || !player.isOnline || player.isDead ||
            escrow.isLocked(id) || independentInventoryOwner(id) || withinArena(player.location)) return
        if (!withinProtectedArena(player.location)) exitTravel[id] = ExitTravel(player, null)
        leave(player)
    }

    private fun tick() {
        // Respawns, vehicles and other plugins can bypass both move and teleport listeners.
        if (phase() in ARENA_PHASES) {
            val roster = arcade.current?.participants?.keys ?: match?.participants?.keys.orEmpty()
            roster.mapNotNull(plugin.server::getPlayer).forEach(::evacuateOutsideArena)
        }
        if (builderGuide != null) settings().builderZombiesWorld?.let(plugin.server::getWorld)?.players?.forEach(::updateBuilderGuide)
        scopes?.validate(::isScopeAuthorized)
        if (practiceFighters != null && (phase() != MatchPhase.ACTIVE || practiceFighters?.roster?.matchId != matchIdentity())) closePracticeFighters()
        // Isolation registers the player before the main-thread callback can put them on the roster.
        // Only retry failed/cancelled arrivals once that operation has finished.
        arrivalPlayers.toList().filter {
            it !in arrivalOperations && it !in arrivals &&
                participant(it)?.status in setOf(null, ParticipantStatus.DISCONNECTED) && !arcade.isParticipant(it)
        }
            .mapNotNull(plugin.server::getPlayer).forEach { player ->
                recoverPlayer(player) { recoveryResult -> recoveryResult.onSuccess { recovery ->
                    if (recovery != null) completeRecovery(player, recovery)
                }.onFailure { failure ->
                    if (recoveryReadFailures.add(player.uniqueId)) plugin.logger.log(Level.SEVERE,
                        "ArcEvents arrival recovery retry failed player=${player.uniqueId}", failure)
                } }
            }
        if (arcade.current != null) {
            runCatching { arcade.tick(); tickPracticeFighters() }.onFailure { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents arcade tick failed", failure)
                arcade.cancel(MatchEndReason.SHUTDOWN)
            }
            return
        }
        val current = match ?: return
        when (current.phase) {
            MatchPhase.INTERMISSION -> {
                val roster = current.alive()
                if (!closeEmptyIntermission() && runtime.tickPhase().elapsed && reservation == null && preparingPlayers == null &&
                    roster.none { it.playerId in arrivalPlayers } && roster.size >= activeTtt().minimumPlayers) {
                    startNextTttRound(current)
                }
            }
            MatchPhase.PREPARING -> beginCountdown()
            MatchPhase.COUNTDOWN -> {
                val phaseTick = runtime.tickPhase()
                if (phaseTick.elapsed) {
                    activateRound()
                    return
                }
                hud.update(current, phaseTick.secondsRemaining, activeTtt().countdownSeconds)
                if (settings().ui.sounds && phaseTick.secondsRemaining in 1..3) {
                    current.alive().mapNotNull { plugin.server.getPlayer(it.playerId)?.takeIf(Player::isOnline) }.forEach { player ->
                            player.playSound(player.location, Sound.BLOCK_NOTE_BLOCK_HAT, 0.45f, 1.2f)
                        }
                }
            }
            MatchPhase.ACTIVE -> {
                val (changed, outcome) = runtime.tickActive()
                hud.update(changed, remainingSeconds(changed).toInt(), activeTtt().roundSeconds)
                if (outcome is MatchOutcome.Finished) resolve(changed) else tickPracticeFighters()
            }
            else -> Unit
        }
    }

    private fun resolve(current: TttMatch) {
        if (current.phase != MatchPhase.RESOLVING) return
        closePracticeFighters()
        scopes?.clearAll()
        runtime.replace(current)
        cancelMatchTasks(keepMainTick = true)
        runCatching(hud::close).onFailure { failure ->
            plugin.logger.log(Level.WARNING, "ArcEvents could not close HUD for ${current.matchId}", failure)
        }
        val title = if (current.winner == TttTeam.TRAITORS) "match.winner-traitors-title" else "match.winner-innocents-title"
        val subtitle = if (current.winner == TttTeam.TRAITORS) "match.winner-traitors-subtitle" else "match.winner-innocents-subtitle"
        roundReport = RoundReportView(
            matchId = current.matchId,
            winner = requireNotNull(current.winner),
            reason = requireNotNull(current.endReason),
            durationSeconds = ((clock() - (current.activeAtMs ?: current.createdAtMs)).coerceAtLeast(0L) / 1_000L),
            participants = current.participants.values.sortedByDescending(TttParticipant::kills).map { participant ->
                RoundParticipantView(
                    participant.playerId,
                    participant.playerName,
                    participant.role,
                    participant.kills,
                    participant.deaths,
                    participant.damageDealt,
                    participant.friendlyDamage,
                )
            },
            combat = runtime.combatRecords(),
        )
        current.participants.values.forEach { participant ->
            plugin.server.getPlayer(participant.playerId)?.takeIf { participant.status !in DEPARTED }?.let { player ->
                runCatching {
                    player.showTitle(Title.title(
                        locale.render(title, player),
                        locale.render(subtitle, player),
                        Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(4), Duration.ofMillis(750)),
                    ))
                    player.inventory.setItem(4, items.roundReport(player, current.matchId.toString()))
                    player.sendEventMessage(locale.render("report.ready", player))
                }.onFailure { failure ->
                    plugin.logger.log(Level.WARNING, "ArcEvents could not show the round report to ${participant.playerId}", failure)
                }
            }
            if (!isPracticeMatch(current.matchId)) runCatching {
                network.recordStats(participant.playerId) { it.record(current.matchId, participant, current.winner) }
                if (current.sessionId != null) ArcProductTelemetryBridge.completed(participant.playerId, "match:${current.matchId}:${participant.playerId}")
            }.onFailure { failure ->
                plugin.logger.log(Level.WARNING, "ArcEvents could not submit round statistics for ${participant.playerId}", failure)
            }
        }
        val continuing = current.sessionId != null && current.endReason in setOf(MatchEndReason.ELIMINATION, MatchEndReason.TIMEOUT)
        if (continuing) enterIntermission(current)
        else runCatching { Tasks.scheduler.runLater(activeTtt().postRoundSeconds * 20L) { beginRestoration() } }
            .onSuccess(sessionTasks::add)
            .onFailure { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents could not schedule restoration for ${current.matchId}", failure)
                beginRestoration()
            }
        runCatching { network.announceEnded(current.matchId, current.winner, requireNotNull(current.endReason)) }
            .onFailure { failure -> plugin.logger.log(Level.WARNING, "ArcEvents could not announce match end ${current.matchId}", failure) }
        debug.event("match_resolving", "match" to current.matchId, "winner" to current.winner, "reason" to current.endReason)
    }

    private fun enterIntermission(previous: TttMatch) {
        try {
            cancelMatchTasks(keepMainTick = true)
            hud.close()
            bodyRegistry.clear()
            cleanupProjectiles()
            cleanupLoot()
            radarTasks.values.forEach { it.cancel() }
            radarTasks.clear()
            val retained = previous.participants.values.filter { it.status !in DEPARTED && it.playerId !in arrivalPlayers &&
                plugin.server.getPlayer(it.playerId)?.isOnline == true }.mapTo(linkedSetOf(), TttParticipant::playerId)
            val waiting = runtime.beginIntermission(UUID.randomUUID(), retained, activeTtt().postRoundSeconds)
            if (!closeEmptyIntermission()) prepareWarmup(waiting, retained)
        } catch (problem: Throwable) {
            plugin.logger.log(Level.SEVERE, "ArcEvents could not open TTT warmup after ${previous.matchId}", problem)
            cancel(MatchEndReason.SHUTDOWN)
        }
    }

    private fun closeEmptyIntermission(): Boolean {
        val waiting = match ?: return false
        if (waiting.phase != MatchPhase.INTERMISSION || waiting.alive().isNotEmpty()) return false
        cancelRefill()
        beginRestoration()
        return true
    }

    private fun prepareWarmup(waiting: TttMatch, ids: Collection<UUID>) {
        preparingPlayers = waiting.matchId
        val pending = ids.iterator()
        val applyOne = {
            if (pending.hasNext()) {
                val id = pending.next()
                if (match?.participant(id)?.status == ParticipantStatus.ALIVE && id !in arrivalPlayers) {
                    plugin.server.getPlayer(id)?.takeIf(Player::isOnline)?.let { player ->
                        equipWarmupPlayer(waiting, player)
                        player.sendEventMessage(locale.render("match.intermission", player, mapOf(
                            "players" to locale.text(requireNotNull(match).alive().size), "minimum" to locale.text(activeTtt().minimumPlayers),
                        )))
                    }
                }
            }
            !pending.hasNext()
        }
        val ready = if (work != null) work.capture({ started && match?.matchId == waiting.matchId &&
            match?.phase == MatchPhase.INTERMISSION }, applyOne) else {
            while (!applyOne()) Unit
            CompletableFuture.completedFuture(Unit)
        }
        ready.whenComplete { _, failure -> onMain {
            if (match?.matchId != waiting.matchId || match?.phase != MatchPhase.INTERMISSION) return@onMain
            if (preparingPlayers == waiting.matchId) preparingPlayers = null
            if (failure != null) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not equip TTT warmup ${waiting.matchId}", failure)
                cancel(MatchEndReason.SHUTDOWN)
            }
        } }
    }

    private fun retainsAdmission(current: TttMatch, player: Player): Boolean {
        val id = player.uniqueId
        val admission = current.recoveryId(id) ?: return false
        return player.isOnline && !escrow.isLocked(id) && !independentInventoryOwner(id) &&
            (disposablePlayerState(admission) || id in requireNotNull(pendingPlayers(admission)))
    }

    private fun equipWarmupPlayer(waiting: TttMatch, player: Player) {
        if (!retainsAdmission(waiting, player)) return
        val arena = requireNotNull(arenaPool.active())
        resetDisposablePlayer(player)
        player.gameMode = GameMode.ADVENTURE
        items.givePreparationLoadout(player, waiting.matchId.toString(), forceClear = true)
        if (roundReport != null) player.inventory.setItem(4, items.roundReport(player, waiting.matchId.toString()))
        teleport(player, arena.spawnFor(waiting.participants.keys.indexOf(player.uniqueId), waiting.participants.size))
    }

    private fun startNextTttRound(waiting: TttMatch) {
        try {
            val players = waiting.alive().map { p ->
                val player = requireNotNull(plugin.server.getPlayer(p.playerId))
                check(retainsAdmission(waiting, player)) {
                    "TTT continuation lost player admission ${p.playerId}"
                }
                player
            }
            val rules = activeTtt()
            val prepared = runtime.prepareNextRound(UUID.randomUUID(), RoleAllocationSettings(
                rules.traitorPlayerRatio, rules.detectiveMinimumPlayers, rules.traitorCredits, rules.detectiveCredits,
            ))
            preparingPlayers = prepared.matchId
            roundReport = null
            applyEventStateAsync(players, prepared).whenComplete { _, failure -> onMain {
                if (match?.matchId != prepared.matchId || match?.phase != MatchPhase.PREPARING) return@onMain
                preparingPlayers = null
                if (failure != null) {
                    plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare consecutive TTT round ${prepared.matchId}", failure)
                    cancel(MatchEndReason.SHUTDOWN)
                } else network.announceStarted(prepared.matchId)
            } }
        } catch (problem: Throwable) {
            plugin.logger.log(Level.SEVERE, "ArcEvents could not continue TTT session ${waiting.sessionId}", problem)
            cancel(MatchEndReason.SHUTDOWN)
        }
    }

    private fun cancel(reason: MatchEndReason) {
        val current = match ?: return
        if (current.phase in setOf(MatchPhase.COMPLETED, MatchPhase.RESTORING)) return
        if (reason == MatchEndReason.INSUFFICIENT_PLAYERS && current.sessionId != null && current.matchId != current.sessionId &&
            current.phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN)) {
            enterIntermission(current)
            return
        }
        cancelRefill()
        closePracticeFighters()
        scopes?.clearAll()
        val cancelled = runCatching { runtime.cancel(reason) }.getOrElse {
            current.copy(revision = current.revision + 1, phase = MatchPhase.CANCELLED, endReason = reason)
        }
        runtime.replace(cancelled)
        cancelMatchTasks(keepMainTick = true)
        runCatching(hud::close).onFailure { failure ->
            plugin.logger.log(Level.WARNING, "ArcEvents could not close HUD for ${cancelled.matchId}", failure)
        }
        cancelled.participants.values.mapNotNull { plugin.server.getPlayer(it.playerId) }.forEach { player ->
            runCatching {
                player.showTitle(Title.title(
                    locale.render("match.cancelled-title", player),
                    locale.render("match.cancelled-subtitle", player),
                    Title.Times.times(Duration.ofMillis(150), Duration.ofSeconds(2), Duration.ofMillis(400)),
                ))
            }.onFailure { failure ->
                plugin.logger.log(Level.WARNING, "ArcEvents could not show cancellation to ${player.uniqueId}", failure)
            }
        }
        runCatching { network.announceEnded(cancelled.matchId, null, reason) }.onFailure { failure ->
            plugin.logger.log(Level.WARNING, "ArcEvents could not announce cancellation ${cancelled.matchId}", failure)
        }
        beginRestoration()
    }

    private fun beginRestoration() {
        val current = match ?: return
        if (current.phase !in setOf(MatchPhase.RESOLVING, MatchPhase.INTERMISSION, MatchPhase.CANCELLED)) return
        runtime.beginRestoring()
        bodyRegistry.clear()
        cleanupProjectiles()
        cleanupLoot()
        radarTasks.values.forEach { task -> runCatching(task::cancel) }
        radarTasks.clear()
        preparingPlayers = null
        val restoredOnline = restoreOnlineTtt(current)
        val currentPending = allPendingPlayers()?.count(current.participants::containsKey) ?: -1
        debug.event(
            "match_restoration",
            "match" to current.matchId,
            "restored" to restoredOnline,
            "pending" to currentPending,
            "pending_total" to totalPendingCount(),
        )
        finishCleanup()
    }

    private fun restoreOnlineTtt(current: TttMatch): Int {
        var restored = 0
        current.participants.values.forEach { participant ->
            if (participant.status == ParticipantStatus.RESTORED) return@forEach
            val player = plugin.server.getPlayer(participant.playerId)?.takeIf(Player::isOnline) ?: return@forEach
            if (escrow.isLocked(player.uniqueId) || escrow.pendingAnotherMatch(player.uniqueId, requireNotNull(current.recoveryId(player.uniqueId)))) return@forEach
            recoverPlayer(player) { recoveryResult -> recoveryResult
                .onSuccess { recovery ->
                    if (recovery != null) {
                        restored++
                        completeRecovery(player, recovery)
                    }
                }
                .onFailure {
                    if (recoveryReadFailures.add(player.uniqueId)) {
                        plugin.logger.log(Level.SEVERE, "ArcEvents could not restore ${player.uniqueId}", it)
                        player.sendEventMessage(locale.render("match.restore-pending", player))
                    }
                } }
        }
        return restored
    }

    private fun finishCleanup() {
        val current = match ?: return
        if (onlineRecoveryBlocked(current)) {
            cleanupRetryTask?.cancel()
            cleanupRetryTask = Tasks.scheduler.runLater(20L) {
                val restoring = match?.takeIf { it.matchId == current.matchId } ?: return@runLater
                // A quit can cancel preparation while escrow is still writing the roster.
                restoreOnlineTtt(restoring)
                finishCleanup()
            }
            return
        }
        cleanupRetryTask = null
        if (current.phase == MatchPhase.COMPLETED && current.sessionId == null && !isPracticeMatch(current.matchId)) {
            current.participants.values.forEach { participant ->
                ArcProductTelemetryBridge.completed(
                    participant.playerId,
                    "match:${current.matchId}:${participant.playerId}",
                )
            }
        }
        if (disposablePlayerState(current.matchId)) {
            current.participants.keys.forEach { clearDisposableArrival(it, current.recoveryId(it)) }
        }
        debug.event("match_released", "match" to current.matchId, "phase" to current.phase, "recovery" to totalPendingCount())
        arenaPool.release(current.sessionId ?: current.matchId)
        recoveryReadFailures.remove(current.matchId)
        runtime.release()
        preparingPlayers = null
        matchSettings = null
    }

    private fun markRecovered(player: Player, recovery: PlayerRecovery) {
        val playerId = player.uniqueId
        arcade.markRecovered(player, recovery)
        val current = match ?: return
        if (current.recoveryId(playerId) != recovery.matchId) return
        runtime.markRecoveryApplied(playerId)
    }

    /** Never replay a command from a previous connection or inside another teleport event. */
    private fun resumeTravel(player: Player, travel: ExitTravel) {
        val action = travel.action ?: return
        Tasks.scheduler.runLater(1L) {
            val id = player.uniqueId
            if (exitTravel[id] !== travel) return@runLater
            try {
                if (!started || !player.isOnline || plugin.server.getPlayer(id) !== player || isParticipant(id) ||
                    escrowPending(id) || independentInventoryOwner(id)) return@runLater
                if (!runCatching(action).getOrDefault(false))
                    player.sendEventMessage(locale.render("command.failed", player, mapOf("reason" to locale.render("reason.transfer", player))))
            } finally {
                exitTravel.remove(id, travel)
            }
        }
    }

    private fun completeRecovery(
        player: Player,
        recovery: PlayerRecovery,
        messageKey: String = "match.restored",
        departing: Boolean = false,
        joining: Boolean = false,
    ) {
        if (disposablePlayerState(recovery.matchId) && !ownsDisposableRecovery(player.uniqueId, recovery)) {
            debug.event("stale_disposable_recovery_ignored", "player" to player.uniqueId, "match" to recovery.matchId)
            return
        }
        val travel = exitTravel[player.uniqueId]?.takeIf { !departing && it.player === player }
        arrivalPlayers.remove(player.uniqueId)
        arrivals.remove(player.uniqueId)
        recoveryReadFailures.remove(player.uniqueId)
        eventRecoveries.remove(player.uniqueId, recovery)
        if (disposablePlayerState(recovery.matchId)) {
            runCatching { resetDisposablePlayer(player) }.onFailure { failure ->
                plugin.logger.log(Level.WARNING, "ArcEvents could not clear disposable state for ${player.uniqueId}", failure)
            }
            val localOrigin = disposableOrigins.remove(player.uniqueId)
            // A successful command dispatch or proxy send does not prove that the player moved.
            if (!departing && (travel == null || travel.action != null)) returnOutsideArena(player, localOrigin)
        } else {
            disposableOrigins.remove(player.uniqueId)
        }
        runCatching { markRecovered(player, recovery) }.onFailure { failure ->
            plugin.logger.log(Level.SEVERE, "ArcEvents could not record recovery for ${player.uniqueId}", failure)
        }
        if (!departing && (!player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player)) return
        if (!departing) runCatching {
            val key = when {
                recovery.manualReview -> "match.manual-recovery"
                disposablePlayerState(recovery.matchId) -> "match.left-disposable"
                else -> messageKey
            }
            player.sendEventMessage(locale.render(key, player))
        }
        val localBuilderRecovery = settings().nodeMode == NodeMode.RELAY && recovery.returnServer == settings().serverId && settings().builderZombiesWorld != null &&
            QueueEntry.isPracticeMatch(recovery.matchId)
        if (travel != null || departing && disposablePlayerState(recovery.matchId)) {
            if (travel?.action == null) exitTravel.remove(player.uniqueId)
            if (!localBuilderRecovery) runCatching { network.finishTravel(player, recovery) }.onFailure {
                plugin.logger.log(Level.SEVERE, "ArcEvents travel release failed for ${player.uniqueId}", it)
            }
            if (travel != null) resumeTravel(player, travel)
            return
        }
        // Parkour has its own inventory. A restored snapshot from a previous connection
        // must never redirect this join or consume its new reservation.
        if (joining && settings().playerStateMode == PlayerStateMode.DISPOSABLE && QueueEntry.isPracticeMatch(recovery.matchId)) {
            network.handleJoin(player)
            return
        }
        if (localBuilderRecovery) {
            if (started && !departing && arcade.builderZombiesArea == null) network.handleJoin(player)
            return
        }
        runCatching { network.returnRecoveredPlayer(player, recovery) }.onFailure { failure ->
            plugin.logger.log(Level.SEVERE, "ArcEvents could not prepare return for ${player.uniqueId}", failure)
            runCatching { network.handleJoin(player) }
        }
    }

    private fun onlineRecoveryBlocked(current: TttMatch): Boolean {
        val online = current.participants.keys.filterTo(mutableSetOf()) { playerId ->
            plugin.server.getPlayer(playerId)?.isOnline == true
        }
        if (online.isEmpty()) return false
        val pending = allPendingPlayers() ?: return true
        val recovered = current.participants.values.filter { it.status == ParticipantStatus.RESTORED }
            .mapTo(mutableSetOf(), TttParticipant::playerId)
        return EventRecoveryGate.blocked(online, pending, recovered)
    }

    private fun pendingPlayers(matchId: UUID): Set<UUID>? = runCatching { escrow.pendingPlayers(matchId) }
        .onSuccess { recoveryReadFailures.remove(matchId) }
        .onFailure { failure ->
            if (recoveryReadFailures.add(matchId)) {
                plugin.logger.log(Level.SEVERE, "ArcEvents could not read recovery state for $matchId", failure)
            }
        }
        .getOrNull()

    private fun hasPendingRecovery(playerId: UUID): Boolean = allPendingPlayers()?.contains(playerId) ?: true

    private fun totalPendingCount(): Int = allPendingPlayers()?.size ?: -1

    private fun allPendingPlayers(): Set<UUID>? = runCatching { escrow.pendingPlayers() }
        .onSuccess { recoveryCatalogFailureLogged = false }
        .onFailure { failure ->
            if (!recoveryCatalogFailureLogged) {
                recoveryCatalogFailureLogged = true
                plugin.logger.log(Level.SEVERE, "ArcEvents could not read the recovery catalog", failure)
            }
        }
        .getOrNull()

    override fun readBodyId(entity: Entity): UUID? = bodyRegistry.readBodyId(entity)

    private fun cleanupProjectiles() {
        runCatching(smokeGrenades::clear).onFailure { failure ->
            plugin.logger.log(Level.WARNING, "ArcEvents could not clear smoke grenades", failure)
        }
        val detached = projectiles
        projectiles = linkedMapOf()
        val iterator = detached.values.iterator()
        var failure: Throwable? = null
        val step = {
            if (iterator.hasNext()) runCatching { iterator.next().remove() }.onFailure { problem ->
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            }
            val done = !iterator.hasNext()
            if (done) failure?.let { throw it }
            done
        }
        if (work != null) work.cleanupNative(step)
        else while (!step()) Unit
    }

    private fun spawnLootAsync(current: TttMatch): CompletableFuture<Unit> {
        if (!settings().weapons.enabled) return CompletableFuture.completedFuture(Unit)
        val arena = arenaPool.active() ?: return CompletableFuture.completedFuture(Unit)
        return cleanupLoot().thenCompose { onMain {
            // A configuration reload can replace the snapshot with an equivalent arena during preparation.
            check(started && match?.matchId == current.matchId && arenaPool.active() == arena) { "Loot preparation superseded" }
            lootSpawner.spawnAsync(current, arena) { started && match?.matchId == current.matchId && arenaPool.active() == arena }
        }.thenCompose { it } }
    }

    private fun cleanupLoot(): CompletableFuture<Unit> {
        scopes?.clearAll()
        lootSpawner.cancel()
        val cleaned = runCatching { lootScene.clearAsync() }.getOrElse { CompletableFuture.failedFuture(it) }
        cleaned.whenComplete { _, failure ->
            if (failure != null) plugin.logger.log(Level.WARNING, "ArcEvents could not clear loot presentation", failure)
        }
        reloadTasks.values.forEach { task -> runCatching(task::cancel) }
        reloadTasks.clear()
        firearmControls.clear()
        return cleaned
    }

    private fun canUseSelectedFirearm(player: Player, firearmId: FirearmId, expectedMatchId: String): Boolean {
        if (arcade.current?.mode == EventMode.ZOMBIES && zombiesAdventure(player)?.isGunner(player) == true) return false
        if (arcade.current?.mode != EventMode.FISHING) return true
        if (activeMatchId() != expectedMatchId) return false
        return fishingAdventure(player)?.snapshot()?.equippedGear?.firearmId == firearmId
    }

    private fun tickPracticeFighters() {
        val roster = practice
        val mode = currentMode()
        if (roster == null || roster.matchId != matchIdentity() || phase() != MatchPhase.ACTIVE ||
            mode != EventMode.TTT && mode?.isArcadePvp != true) {
            closePracticeFighters()
            return
        }
        val owner = plugin.server.getPlayer(roster.ownerId)?.takeIf(Player::isOnline) ?: return
        val fighters = practiceFighters ?: PracticeFighters(plugin, roster, owner, requireNotNull(arenaPool.active()),
            firearms, clock, breach = if (mode == EventMode.BREACH) ({ arcade.current?.breach }) else null)
            .also { practiceFighters = it }
        try {
            fighters.tick(
                alive = { phase() == MatchPhase.ACTIVE && isAlive(it) },
                weapon = { if (mode == EventMode.TTT) FirearmId.REVOLVER.takeIf { settings().weapons.enabled }
                    else arcade.pvpFirearm(it) },
                enemy = { id, target, aggressor ->
                    if (mode != EventMode.TTT) true
                    else if (participant(id)?.role == TttRole.TRAITOR) participant(target)?.role?.team == TttTeam.INNOCENTS
                    else target == aggressor
                },
                attack = ::attackAsPracticeFighter,
            )
        } catch (failure: Exception) {
            plugin.logger.log(Level.SEVERE, "ArcEvents could not run practice fighters for ${roster.matchId}", failure)
            closePracticeFighters()
            if (mode == EventMode.TTT) cancel(MatchEndReason.ADMIN) else arcade.cancel(MatchEndReason.ADMIN)
        }
    }

    private fun attackAsPracticeFighter(attacker: UUID, victim: UUID, weapon: FirearmId?) {
        val fighters = practiceFighters ?: return
        if (phase() != MatchPhase.ACTIVE || !isAlive(attacker) || !isAlive(victim)) return
        val actor = fighters.actor(attacker) ?: return
        val target = fighters.actor(victim) ?: return
        val amount = weapon?.let { firearms.spec(it).damagePerPellet.coerceIn(2.0, 5.0) }
            ?: if (currentMode() == EventMode.GUN_GAME) target.health else 3.0
        if (target !is Player) {
            damagePracticeFighter(victim, attacker, amount, weapon)
            return
        }
        pendingPracticeAttack = attacker to victim
        pendingHit = weapon?.let { PendingHitContext(attacker, victim, it, false) }
        // These arenas are peaceful. A living non-player cause scales native damage to zero.
        // The direct carrier identifies the opponent to the listener; the match owns attribution.
        try { target.damage(amount, DamageSource.builder(DamageType.MOB_ATTACK).withDirectEntity(actor).build()) }
        finally { pendingPracticeAttack = null; pendingHit = null }
    }

    override fun practiceActorId(entity: Entity?): UUID? = practiceFighters?.identity(entity)

    override fun protectPracticeActor(event: org.bukkit.event.entity.EntityDamageEvent) {
        val fighters = practiceFighters ?: return
        val attacker = fighters.identity(event.damageSource.directEntity)
        if (fighters.identity(event.entity) != null || attacker != null && pendingPracticeAttack != (attacker to event.entity.uniqueId)) {
            event.isCancelled = true
        }
    }

    override fun handlePracticeMelee(player: Player, entity: Entity): Boolean {
        val fighters = practiceFighters ?: return false
        val victim = fighters.identity(entity) ?: return false
        val held = player.inventory.itemInMainHand
        if (items.kind(held) == EventItemKind.FIREARM && player.uniqueId == fighters.roster.ownerId) return false
        if (currentMode() == EventMode.CROWN || currentMode() == EventMode.BREACH) return true
        if (player.uniqueId != fighters.roster.ownerId || phase() != MatchPhase.ACTIVE || !isAlive(player.uniqueId) ||
            !isAlive(victim) || !fighters.beginMelee()) return true
        val kind = items.kind(held)
        val issued = items.belongsTo(held, fighters.roster.matchId.toString())
        if (currentMode() == EventMode.GUN_GAME && (!issued || kind != EventItemKind.ARCADE_KNIFE ||
                arcade.participant(player.uniqueId)?.stage != GunGameProgression.knifeStage)) return true
        val blade = issued && kind == EventItemKind.TRAITOR_BLADE && participant(player.uniqueId)?.role == TttRole.TRAITOR
        val damage = if (blade || currentMode() == EventMode.GUN_GAME) fighters.health(victim) ?: return true
            else player.getAttribute(Attribute.ATTACK_DAMAGE)?.value?.coerceIn(1.0, 20.0) ?: 1.0
        if (blade) consumeMainHand(player)
        damagePracticeFighter(victim, player.uniqueId, damage, null, blade = blade)
        return true
    }

    private fun damagePracticeFighter(victim: UUID, attacker: UUID, amount: Double, weapon: FirearmId?,
        headshot: Boolean = false, blade: Boolean = false): Boolean {
        val fighters = practiceFighters ?: return false
        if (fighters.roster.matchId != matchIdentity() || phase() != MatchPhase.ACTIVE ||
            !amount.isFinite() || amount <= 0.0 || !isAlive(attacker) || !isAlive(victim)) return false
        val at = fighters.actor(victim)?.location ?: return false
        val availableHealth = fighters.health(victim) ?: return false
        if (arcade.current?.mode?.isArcadePvp == true && arcade.shouldCancelDamage(victim, attacker, false, null)) return false
        val weaponKey = weapon?.let { "firearm.${it.name.lowercase()}" } ?: if (blade) "traitor-blade" else "melee"
        recordTttDamage(victim, attacker, minOf(availableHealth, amount), amount >= availableHealth, weaponKey, headshot)
        if (!fighters.damage(victim, attacker, amount)) return (fighters.health(victim) ?: availableHealth) < availableHealth
        val ttt = match
        if (ttt == null) {
            arcade.eliminatePracticeFighter(victim, attacker, weapon)
            if (phase() != MatchPhase.ACTIVE) closePracticeFighters()
            return true
        }
        val eliminated = runtime.eliminate(victim, attacker)
        runCatching { bodyRegistry.spawn(ttt.matchId, at, requireNotNull(ttt.participant(victim)), attacker,
            runtime.combatRecords().lastOrNull { it.victimId == victim && it.lethal }, activeTtt().bodyDespawnSeconds * 20L,
            privateViewer = plugin.server.getPlayer(fighters.roster.ownerId)) }
            .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents could not show practice body for $victim", it) }
        if (eliminated.outcome is MatchOutcome.Finished) resolve(eliminated.match)
        return true
    }

    private fun closePracticeFighters() {
        val fighters = practiceFighters
        practiceFighters = null
        fighters?.close()
    }

    private fun eventFirearmTarget(shooter: Player, entity: Entity, matchId: String): Boolean {
        if (activeMatchId() != matchId) return false
        val fighters = practiceFighters
        if (fighters != null && fighters.roster.matchId.toString() == matchId && fighters.identity(entity) != null) {
            return fighters.roster.ownerId == shooter.uniqueId && isAlive(shooter.uniqueId)
        }
        return if (currentMode() == EventMode.FISHING) {
            fishingAdventure(shooter)?.isFirearmTarget(shooter, entity, matchId) == true
        } else if (currentMode() == EventMode.ZOMBIES) {
            zombiesAdventure(shooter)?.isFirearmTarget(shooter, entity, matchId) == true
        } else entity is Player && entity.uniqueId != shooter.uniqueId && isAlive(entity.uniqueId) &&
            (currentMode() != EventMode.BREACH || !arcade.shouldCancelDamage(entity.uniqueId, shooter.uniqueId, false, null))
    }

    private fun hitByFirearm(
        shooter: Player,
        firearmId: FirearmId,
        entity: Entity,
        impact: FirearmHit,
        baseDamage: Double,
        matchId: String,
    ): Boolean {
        if (!baseDamage.isFinite() || baseDamage <= 0.0 || !eventFirearmTarget(shooter, entity, matchId)) return false
        val bot = practiceFighters?.identity(entity)
        if (bot != null) {
            return damagePracticeFighter(bot, shooter.uniqueId, baseDamage, firearmId, impact.headshot)
        }
        if (currentMode() == EventMode.ZOMBIES) {
            return zombiesAdventure(shooter)?.hitByFirearm(shooter, entity, impact, baseDamage, matchId) == true
        }
        if (currentMode() == EventMode.FISHING) {
            return fishingAdventure(shooter)?.hitByFirearm(shooter, entity, baseDamage, matchId, impact.position) == true
        }
        val target = entity as? Player ?: return false
        return applyMatchHit(shooter, target, baseDamage, firearmId, impact)
    }

    private fun hitByCrownGadget(owner: Player, victim: UUID, amount: Double): Boolean {
        if (arcade.current?.mode != EventMode.CROWN || !amount.isFinite() || amount <= 0 ||
            arcade.shouldCancelDamage(victim, owner.uniqueId, false, null)) return false
        val target = plugin.server.getPlayer(victim)
            ?: return damagePracticeFighter(victim, owner.uniqueId, amount, null)
        return applyMatchHit(owner, target, amount, null, null)
    }

    private fun applyMatchHit(shooter: Player, target: Player, baseDamage: Double, firearmId: FirearmId?, impact: FirearmHit?): Boolean {
        val context = PendingHitContext(shooter.uniqueId, target.uniqueId, firearmId, impact?.headshot == true)
        pendingHit = context
        return try {
            val damaged = target.takeFirearmDamage(baseDamage, shooter)
            impact?.matchElimination = context.lethalElimination
            damaged || context.lethalElimination
        } finally {
            pendingHit = null
        }
    }

    private fun weaponKey(attacker: Player?): String {
        if (attacker == null) return "environment"
        firearms.state(attacker.inventory.itemInMainHand)?.let { return "firearm.${it.id.name.lowercase()}" }
        return when (items.kind(attacker.inventory.itemInMainHand)) {
            EventItemKind.TRAITOR_BLADE -> "traitor-blade"
            else -> "melee"
        }
    }

    private fun activateRadar(player: Player, current: TttMatch): Boolean {
        val actor = current.participant(player.uniqueId) ?: return false
        val target = radarTarget(player, current, actor)
        if (target == null) {
            player.sendEventMessage(locale.render("shop.radar-empty", player))
            return false
        }
        consumeMainHand(player)
        player.compassTarget = target.second
        player.sendEventMessage(locale.render("shop.radar-active", player, mapOf("target" to Component.text(target.first))))
        radarTasks.remove(player.uniqueId)?.cancel()
        radarTasks[player.uniqueId] = Tasks.scheduler.runTimer(20L, 20L) {
            val active = match
            val participant = active?.participant(player.uniqueId)
            if (!player.isOnline || active?.phase != MatchPhase.ACTIVE || participant?.status != ParticipantStatus.ALIVE) {
                radarTasks.remove(player.uniqueId)?.cancel()
                return@runTimer
            }
            radarTarget(player, active, participant)?.let { player.compassTarget = it.second }
        }
        sessionTasks += Tasks.scheduler.runLater(settings().gameplay.radarDurationSeconds * 20L) {
            radarTasks.remove(player.uniqueId)?.cancel()
        }
        return true
    }

    private fun participantLocation(current: TttMatch, id: UUID): Pair<String, Location>? {
        val name = current.participant(id)?.playerName ?: return null
        val at = plugin.server.getPlayer(id)?.location ?: practiceFighters?.actor(id)?.location ?: return null
        return name to at
    }

    private fun radarTarget(player: Player, current: TttMatch, actor: TttParticipant): Pair<String, Location>? =
        current.alive().filter { it.role.team != actor.role.team }
            .mapNotNull { participantLocation(current, it.playerId) }
            .filter { it.second.world == player.world }
            .minByOrNull { it.second.distanceSquared(player.location) }

    private fun activateSmoke(player: Player): Boolean {
        val current = match ?: return false
        if (smokeGrenades.launch(player, current.matchId) == null) return false
        consumeMainHand(player)
        player.sendEventMessage(locale.render("shop.smoke-used", player))
        return true
    }

    private fun activateMedkit(player: Player): Boolean {
        val maximum = requireNotNull(player.getAttribute(Attribute.MAX_HEALTH)).value
        if (player.health >= maximum) {
            player.sendEventMessage(locale.render("shop.medkit-full", player))
            return false
        }
        consumeMainHand(player)
        player.health = (player.health + settings().gameplay.medkitHealing).coerceAtMost(maximum)
        if (settings().ui.sounds) player.playSound(player.location, Sound.ENTITY_PLAYER_LEVELUP, 0.55f, 1.4f)
        return true
    }

    private fun consumeMainHand(player: Player) {
        val item = player.inventory.itemInMainHand
        if (item.amount <= 1) player.inventory.setItemInMainHand(ItemStack.empty()) else item.amount -= 1
        player.updateInventory()
    }

    private fun offers(role: TttRole): List<ShopOffer> = when (role) {
        TttRole.TRAITOR -> items.traitorOffers
        TttRole.DETECTIVE -> items.detectiveOffers
        TttRole.INNOCENT -> emptyList()
    }

    private fun canFullyAdd(player: Player, item: ItemStack): Boolean {
        var remaining = item.amount
        player.inventory.storageContents.forEach { existing ->
            if (remaining <= 0) return true
            remaining -= when {
                existing == null || existing.isEmpty -> item.maxStackSize
                existing.isSimilar(item) -> (existing.maxStackSize - existing.amount).coerceAtLeast(0)
                else -> 0
            }
        }
        return remaining <= 0
    }

    private fun teleport(player: Player, target: EventLocation) {
        val world = requireNotNull(plugin.server.getWorld(target.world))
        val destination = Location(world, target.x, target.y, target.z, target.yaw, target.pitch)
        require(authorizedTeleport(player, destination))
    }

    private fun clearExitWeapons(id: UUID) {
        runCatching { clearWeaponState(id) }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents weapon cleanup failed for $id", it) }
    }

    private fun recoverPlayer(player: Player, complete: (Result<PlayerRecovery?>) -> Unit) {
        clearExitWeapons(player.uniqueId)
        if (escrow.isLocked(player.uniqueId)) return
        if (match?.sessionId != null && participant(player.uniqueId)?.status?.let { it != ParticipantStatus.RESTORED } == true)
            arrivalPlayers += player.uniqueId
        val id = player.uniqueId
        val pending = escrow.pendingRecovery(id)
        val localPractice = pending != null && QueueEntry.isPracticeMatch(pending.matchId) &&
            pending.returnServer == settings().serverId && settings().nodeMode == NodeMode.RELAY && settings().builderZombiesWorld != null
        val inMatch = arcade.isParticipant(id) || participant(id)?.status?.let { it != ParticipantStatus.RESTORED } == true
        val escaped = inMatch && !withinArena(player.location) && phase() != MatchPhase.PREPARING
        // A builder login may be redirected before join recovery. Keep the current position only for an observed live exit.
        val stayHere = if (localPractice) exitTravel[id]?.let { it.player === player && it.action == null } == true
            else escaped && !withinProtectedArena(player.location)
        // The last acknowledgement can race a disconnect. Never leave a roster lock with no snapshot to retry.
        if (pending == null && inMatch && (escaped || isBuilderZombiesParticipant(id)) && player.isOnline) {
            val owner = arcade.current?.matchId ?: match?.recoveryId(id)
            if (owner != null && !disposablePlayerState(owner)) {
                val origin = arcade.participant(id)?.originServer ?: participant(id)?.originServer ?: settings().serverId
                emergencyExit(player, PlayerRecovery(owner, origin), IllegalStateException("Missing event snapshot"), complete)
                return
            }
        }
        if (pending != null && player.persistentDataContainer.get(manualRecoveryKey, PersistentDataType.STRING) == pending.matchId.toString()) {
            archiveExit(player, pending, complete)
            return
        }
        val operation = runCatching {
            if (pending != null) escrow.recoverAsync(player, stayHere) { destination -> authorizedTeleport(player, destination) }
            else CompletableFuture.completedFuture(disposableRecovery(player.uniqueId))
        }.getOrElse { CompletableFuture.failedFuture(it) }
        // Escrow releases the lock and completes on Paper after the exact acknowledgement.
        // Mark that roster entry in the same turn, before a tick can mistake it for a lost snapshot.
        operation.whenComplete { recovery, failure -> onMain(inlineIfCurrent = pending != null && recovery != null) {
            val cause = (failure as? CompletionException)?.cause ?: failure
            if (cause is RecoveryDeferredUntilJoin) {
                // Only the next live connection can finish this journal; keep the route and its escrow intact.
                debug.event("recovery_deferred_until_join", "player" to player.uniqueId, "match" to cause.matchId)
            } else if (failure == null) {
                if (recovery == null) { arrivalPlayers.remove(player.uniqueId); arrivals.remove(player.uniqueId) }
                complete(Result.success(recovery))
            } else if (pending != null && (localPractice || escaped) && started && player.isOnline &&
                plugin.server.getPlayer(id) === player && !independentInventoryOwner(id) && !escrow.isLocked(id)) {
                emergencyExit(player, pending, failure, complete)
            } else complete(Result.failure(failure))
        } }
    }

    private fun emergencyExit(
        player: Player, pending: PlayerRecovery, failure: Throwable, complete: (Result<PlayerRecovery?>) -> Unit,
    ) {
        val id = player.uniqueId
        plugin.logger.log(Level.SEVERE, "ArcEvents emergency evacuation player=$id match=${pending.matchId}", failure)
        runCatching {
            val key = pending.matchId.toString()
            player.inventory.contents.forEachIndexed { slot, item ->
                if (items.belongsTo(item, key)) player.inventory.setItem(slot, null)
            }
            if (items.belongsTo(player.itemOnCursor, key)) player.setItemOnCursor(null)
            if (player.gameMode == GameMode.ADVENTURE || player.gameMode == GameMode.SPECTATOR) player.gameMode = GameMode.SURVIVAL
            player.isInvulnerable = false
            player.updateInventory()
        }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents emergency cleanup failed for $id", it) }
        runCatching {
            if (isBuilderZombiesWorld(player) || withinProtectedArena(player.location)) {
                val lobby = settings().lobbyWorld?.let(plugin.server::getWorld)
                    ?: plugin.server.worlds.firstOrNull { it.name != settings().builderZombiesWorld && !withinProtectedArena(it.spawnLocation) }
                check(lobby != null && authorizedTeleport(player, lobby.spawnLocation))
            }
        }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents emergency teleport failed for $id", it) }
        archiveExit(player, pending, complete)
    }

    private fun archiveExit(player: Player, pending: PlayerRecovery, complete: (Result<PlayerRecovery?>) -> Unit) {
        val id = player.uniqueId
        escrow.archiveForReview(id, pending).whenComplete { _, archiveFailure ->
            try {
                if (archiveFailure != null) {
                    plugin.logger.log(Level.SEVERE, "ArcEvents manual recovery archive failed for $id", archiveFailure)
                    // If the journal volume is unavailable, also prevent replay through the saved player file.
                    player.persistentDataContainer.set(manualRecoveryKey, PersistentDataType.STRING, pending.matchId.toString())
                    player.saveData()
                }
            } finally {
                complete(Result.success(pending.copy(manualReview = true)))
            }
        }
    }

    private fun <T> onMain(inlineIfCurrent: Boolean = false, action: () -> T): CompletableFuture<T> =
        if (work == null || inlineIfCurrent && work.isCurrent() && plugin.server.isPrimaryThread) {
            runCatching(action).fold(CompletableFuture<T>::completedFuture, CompletableFuture<T>::failedFuture)
        } else work.onMain(action)

    private fun disposableRecovery(playerId: UUID): PlayerRecovery? {
        val activeTtt = match
        val tttParticipant = activeTtt?.takeIf { it.phase != MatchPhase.COMPLETED }
            ?.participant(playerId)
            ?.takeIf { it.status != ParticipantStatus.RESTORED }
            ?.let { PlayerRecovery(requireNotNull(activeTtt.recoveryId(playerId)), it.originServer) }
        val activeArcade = arcade.current
        val arcadeParticipant = activeArcade
            ?.takeIf { it.phase != MatchPhase.COMPLETED }
            ?.participants?.get(playerId)
            ?.takeIf { it.status != ParticipantStatus.RESTORED }
            ?.let { PlayerRecovery(activeArcade.matchId, it.originServer) }
        val recovery = tttParticipant ?: arcadeParticipant ?: eventRecoveries[playerId]?.takeIf { playerId in arrivalPlayers }
        return recovery?.takeIf { disposablePlayerState(it.matchId) }
    }

    private fun cleanupOfflineDisposableArrivals(batch: ReservationBatch, online: Set<UUID>) {
        if (!disposablePlayerState(batch.matchId)) return
        batch.entries.asSequence()
            .map { UUID.fromString(it.playerId) }
            .filter { it !in online }
            .forEach { playerId ->
                if (eventRecoveries[playerId]?.matchId == batch.matchId) {
                    clearDisposableArrival(playerId, batch.matchId)
                }
            }
    }

    private fun clearDisposableArrival(playerId: UUID, matchId: UUID?) {
        val recovery = eventRecoveries[playerId]
        if (!disposablePlayerState(matchId ?: recovery?.matchId)) return
        if (recovery != null && matchId != null && recovery.matchId != matchId) return
        arrivalPlayers.remove(playerId)
        if (recovery != null) eventRecoveries.remove(playerId, recovery)
        disposableOrigins.remove(playerId)
        arrivals[playerId]?.takeIf { matchId == null || it.matchId == matchId.toString() }
            ?.let { arrivals.remove(playerId, it) }
    }

    private fun ownsDisposableRecovery(playerId: UUID, recovery: PlayerRecovery): Boolean {
        val tttParticipant = match
            ?.takeIf { it.recoveryId(playerId) == recovery.matchId }
            ?.participant(playerId)
        if (tttParticipant != null && tttParticipant.status != ParticipantStatus.RESTORED) return true

        val arcadeParticipant = arcade.current
            ?.takeIf { it.matchId == recovery.matchId }
            ?.participants?.get(playerId)
        if (arcadeParticipant != null && arcadeParticipant.status != ParticipantStatus.RESTORED) return true

        return playerId in arrivalPlayers && eventRecoveries[playerId] == recovery
    }

    private fun disposablePlayerState(matchId: UUID?): Boolean =
        settings().playerStateMode == PlayerStateMode.DISPOSABLE && matchId !in legacyPracticeMatches

    private fun commitPlayerMutation(
        matchId: UUID,
        players: List<Player>,
        returnServers: Map<UUID, String>,
        nowMs: Long,
        isCurrent: () -> Boolean,
        mutation: () -> CompletableFuture<Unit>,
    ): CompletableFuture<Unit> = try {
        val admitted = { isCurrent() && players.none { independentInventoryOwner(it.uniqueId) || escrow.pendingAnotherMatch(it.uniqueId, matchId) } }
        check(admitted()) { "Player inventory belongs to another ArcEvents mode" }
        if (disposablePlayerState(matchId)) {
            check(admitted()) { "Event player mutation superseded" }
            mutation()
        } else escrow.commitThenMutateStagesAsync(matchId, players, returnServers, nowMs, admitted) { mutation() }
            .thenApply { Unit }
    } catch (failure: Throwable) { CompletableFuture.failedFuture(failure) }

    private fun rememberDisposableOrigin(player: Player, matchId: UUID) {
        if (disposablePlayerState(matchId) && !withinProtectedArena(player.location)) {
            disposableOrigins[player.uniqueId] = player.location.eventLocation()
        }
    }

    private fun orphanedArenaLogin(player: Player): Boolean {
        val id = player.uniqueId
        return settings().playerStateMode == PlayerStateMode.DISPOSABLE && withinProtectedArena(player.location) &&
            !isParticipant(id) && !independentInventoryOwner(id) && !pendingExit(id) && id !in exitTravel &&
            reservation?.entries.orEmpty().none { it.playerId == id.toString() }
    }

    private fun returnOutsideArena(player: Player, origin: EventLocation?): Boolean {
        if (origin != null) {
            runCatching { teleport(player, origin) }
                .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents host return failed player=${player.uniqueId} world=${origin.world}", it) }
        }
        if (!withinProtectedArena(player.location)) return true
        // The first loaded world may be an arena or a world that rejects visitors.
        val lobby = settings().lobbyWorld
        val attempt = runCatching {
            val world = if (lobby != null) plugin.server.getWorld(lobby) else plugin.server.worlds.firstOrNull()
            val spawn = requireNotNull(world) { "Lobby world is not loaded" }.spawnLocation
            check(!withinProtectedArena(spawn)) { "Lobby spawn is inside an event arena" }
            authorizedTeleport(player, spawn) && !withinProtectedArena(player.location)
        }
        if (attempt.getOrDefault(false)) return true
        plugin.logger.log(Level.SEVERE,
            "ArcEvents lobby return failed player=${player.uniqueId} from=${player.world.name} lobby=${lobby ?: "primary"}",
            attempt.exceptionOrNull())
        return false
    }

    private fun resetDisposablePlayer(player: Player) {
        player.closeInventory()
        PaperPlayerLoadout.replace(player)
        player.activePotionEffects.forEach { player.removePotionEffect(it.type) }
        player.gameMode = GameMode.SURVIVAL
        player.isInvulnerable = false
        player.noDamageTicks = 0
        player.allowFlight = false
        player.isFlying = false
        player.velocity = Vector()
        player.fireTicks = 0
        player.fallDistance = 0f
        player.health = requireNotNull(player.getAttribute(Attribute.MAX_HEALTH)).value
        player.absorptionAmount = 0.0
        player.foodLevel = 20
        player.saturation = 20f
        player.level = 0
        player.exp = 0f
        player.totalExperience = 0
    }

    private fun authorizedTeleport(player: Player, destination: Location): Boolean =
        teleportAuthorizer.authorize(player.uniqueId, destination) { player.teleport(destination) }

    private fun roleName(role: TttRole, player: Player?): Component = locale.render(
        when (role) {
            TttRole.INNOCENT -> "role.innocent-name"
            TttRole.TRAITOR -> "role.traitor-name"
            TttRole.DETECTIVE -> "role.detective-name"
        },
        player,
    )

    private fun broadcast(path: String, values: Map<String, Component>) {
        match?.participants?.values
            ?.filter { it.status != ParticipantStatus.RESTORED }
            ?.mapNotNull { plugin.server.getPlayer(it.playerId) }
            ?.forEach { player ->
            player.sendEventMessage(locale.render(path, player, values))
        }
    }

    private fun engine(): TttMatchEngine {
        val ttt = activeTtt()
        return TttMatchEngine(ttt.minimumPlayers, ttt.maximumPlayers, ttt.roundSeconds * 1_000L)
    }

    private fun activeTtt(): TttSettings = matchSettings ?: settings().ttt

    private fun remainingSeconds(current: TttMatch?): Long {
        if (current?.phase != MatchPhase.ACTIVE) return 0
        return max(0L, (requireNotNull(current.deadlineMs) - clock() + 999L) / 1_000L)
    }

    private fun phaseRemainingSeconds(current: TttMatch?): Int = when (current?.phase) {
        MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.INTERMISSION -> runtime.phaseSecondsRemaining()
        MatchPhase.ACTIVE -> remainingSeconds(current).toInt()
        else -> 0
    }

    private fun visibleAliveCount(current: TttMatch): Int = current.participants.values.count {
        it.status in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE)
    }

    private fun formatTime(seconds: Long): String = "%d:%02d".format(seconds / 60, seconds % 60)

    private fun preRoundRosterViable(current: TttMatch): Boolean {
        val testing = practice?.takeIf { it.matchId == current.matchId }
        if (testing != null && plugin.server.getPlayer(testing.ownerId)?.isOnline != true) return false
        val playable = current.participants.values.filter { participant ->
            participant.status in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE) &&
                (plugin.server.getPlayer(participant.playerId)?.isOnline == true || testing?.bots?.any { it.playerId == participant.playerId } == true)
        }
        return playable.size >= activeTtt().minimumPlayers &&
            playable.any { it.role == TttRole.TRAITOR } &&
            playable.any { it.role.team == TttTeam.INNOCENTS }
    }

    private fun cancelMatchTasks(keepMainTick: Boolean) {
        mapSpawnReturns.keys.toList().forEach { playerId -> cancelMapSpawnReturn(playerId, notify = false) }
        sessionTasks.forEach { task -> runCatching(task::cancel) }
        sessionTasks.clear()
        if (!keepMainTick) {
            mainTickTask?.let { task -> runCatching(task::cancel) }
            mainTickTask = null
        }
    }

    override fun close() {
        builderOpening?.let { cancelBuilderOpening(it) }
        builderReady.clear()
        exitTravel.clear()
        leaveOnArrival.clear()
        if (!started) return
        started = false
        var failure: Throwable? = null
        fun detach(action: () -> Unit) {
            try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure.addSuppressed(problem)
            }
        }
        detach { scopes?.clearAll() }
        detach(::closePracticeFighters)
        detach(shots::close)
        detach { arcade.cancel(MatchEndReason.SHUTDOWN) }
        detach { reservation?.let { pending ->
            val arrivedPlayers = arrivals.keys.mapNotNull(plugin.server::getPlayer)
            restoreReservationArrivals(pending, arrivedPlayers)
            releaseRestoredReservation(pending).whenComplete { _, failure ->
                if (failure != null) plugin.logger.log(Level.SEVERE, "Could not preserve reservation returns for ${pending.matchId}", failure)
            }
        } }
        detach { reservationTimeout?.cancel() }
        reservationTimeout = null
        detach { arenaPool.clear() }
        reservation = null
        matchSettings = null
        arrivals.clear()
        detach { when (match?.phase) {
            MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE -> cancel(MatchEndReason.SHUTDOWN)
            MatchPhase.RESOLVING, MatchPhase.INTERMISSION, MatchPhase.CANCELLED -> beginRestoration()
            else -> Unit
        } }
        detach { cancelMatchTasks(keepMainTick = false) }
        detach(hud::close)
        detach(bodyRegistry::close)
        detach(::cleanupProjectiles)
        detach { cleanupLoot() }
        detach(lootSpawner::close)
        detach(smokeGrenades::close)
        detach(lootScene::close)
        radarTasks.values.forEach { task -> detach(task::cancel) }
        radarTasks.clear()
        detach { cleanupRetryTask?.cancel() }
        cleanupRetryTask = null
        // The plugin combines this failure with the actual host cleanup/worker drains.
        failure?.let { throw it }
    }

    private fun Location.eventLocation(): EventLocation = EventLocation(world.name, x, y, z, yaw, pitch)

    companion object {
        private const val BUILDER_INVITE_SECONDS = 30
        private val ARENA_PHASES = setOf(MatchPhase.COUNTDOWN, MatchPhase.ACTIVE, MatchPhase.RESOLVING, MatchPhase.INTERMISSION)
        private val LIVE_PHASES = setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE)
        private val DEPARTED = setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED)
        private val DISCONNECT_PHASES = LIVE_PHASES + setOf(MatchPhase.RESOLVING, MatchPhase.INTERMISSION)
        private val EVACUATION_PHASES = DISCONNECT_PHASES + setOf(
            MatchPhase.RESOLVING,
            MatchPhase.CANCELLED,
            MatchPhase.RESTORING,
        )
        private val DEBUG_SPECIAL_ITEMS = setOf(
            EventItemKind.TRAITOR_BLADE,
            EventItemKind.TRAITOR_RADAR,
            EventItemKind.TRAITOR_SMOKE,
            EventItemKind.DETECTIVE_SCANNER,
            EventItemKind.DETECTIVE_MEDKIT,
            EventItemKind.DETECTIVE_ARMOR,
        )
        private val CHAT_PHASES = setOf(
            MatchPhase.PREPARING,
            MatchPhase.COUNTDOWN,
            MatchPhase.ACTIVE,
            MatchPhase.RESOLVING,
            MatchPhase.INTERMISSION,
            MatchPhase.CANCELLED,
            MatchPhase.RESTORING,
        )
    }
}

internal fun pickupReserveRounds(
    magazineSize: Int,
    magazines: Int = 3,
    minimum: Int = 12,
    maximum: Int = 48,
): Int = (magazineSize * magazines).coerceIn(minimum, maximum)

internal fun lootAccessible(phase: MatchPhase?, status: ParticipantStatus?): Boolean =
    phase in setOf(MatchPhase.PREPARING, MatchPhase.COUNTDOWN, MatchPhase.ACTIVE) &&
        status in setOf(ParticipantStatus.RESERVED, ParticipantStatus.ALIVE)
