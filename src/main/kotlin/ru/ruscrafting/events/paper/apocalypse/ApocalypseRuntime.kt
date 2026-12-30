package ru.ruscrafting.events.paper.apocalypse

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent
import com.google.gson.Gson
import net.kyori.adventure.text.event.ClickEvent
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.block.Barrel
import org.bukkit.block.Container
import org.bukkit.block.Chest
import org.bukkit.inventory.DoubleChestInventory
import org.bukkit.entity.*
import org.bukkit.event.*
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.entity.*
import org.bukkit.event.inventory.*
import org.bukkit.event.player.*
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.Inventory
import org.bukkit.loot.LootContext
import ru.ruscrafting.events.domain.apocalypse.source.ApocalypseSourceLootDrop
import ru.ruscrafting.events.domain.apocalypse.source.ApocalypseSourceItemIdentity
import ru.ruscrafting.events.domain.apocalypse.source.ApocalypseWorkbenchRecipes
import ru.ruscrafting.events.domain.apocalypse.source.ApocalypseWorkbenchStation
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.network.BackendTransfer
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.chunk.PaperChunkTicketRegistry
import ru.arc.paper.playerstate.PaperPlayerLoadout
import ru.arc.paper.playerstate.PaperPlayerStateService
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.paper.playerstate.PaperPlayerStateEnvelope
import ru.arc.paper.playerstate.PaperPlayerStateSnapshot
import ru.arc.paper.playerstate.PaperLocationSnapshot
import ru.arc.persistence.DurableRecordJournal
import ru.arc.redis.RedisOperations
import ru.ruscrafting.events.config.*
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.apocalypse.*
import ru.ruscrafting.events.network.QueueState
import ru.ruscrafting.events.paper.EventWork
import ru.ruscrafting.events.paper.ArenaStagingFiles
import ru.ruscrafting.events.paper.ArenaWorldPaths
import ru.ruscrafting.events.paper.ARENA_TEMPLATE_MARKER
import ru.ruscrafting.events.paper.TttFirearms
import ru.ruscrafting.events.paper.applyChangedSlots
import ru.ruscrafting.events.paper.canManageEventMenus
import ru.ruscrafting.events.paper.isArcEventsCommandLabel
import ru.ruscrafting.events.paper.eventTravelCommand
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import kotlin.math.*
import kotlin.random.Random

private data class ApocalypseCheckpoint(
    val format: Int = 1,
    val seed: Long,
    val survival: ApocalypseSurvivalState = ApocalypseSurvivalState(),
    val hordes: Map<String, ApocalypseSurvivalState> = emptyMap(),
    val infections: Map<String, ApocalypseInfectionState> = emptyMap(),
    val switches: Set<String> = emptySet(),
    val spawners: Map<String, ApocalypseBunkerSpawnerState> = emptyMap(),
    val looted: Set<String> = emptySet(),
    val objectives: ApocalypseObjectivesState? = null,
)

private data class PreparedApocalypseWorld(
    val journal: DurableRecordJournal<ApocalypseCheckpoint>, val checkpoint: ApocalypseCheckpoint,
    val objectiveSites: ApocalypseObjectiveSites, val folder: Path,
)

private data class ApocalypseGuideRoutes(
    val supplies: List<GuideRoute>, val exit: GuideRoute?, val city: GuideRoute?, val weapons: GuideRoute?,
    val structure: GuideRoute?, val workbench: GuideRoute?,
)

internal fun starterBarrelHasSupplies(barrel: Barrel, stocked: NamespacedKey, awaitingStock: Boolean): Boolean =
    !barrel.snapshotInventory.isEmpty || (awaitingStock && !barrel.persistentDataContainer.has(stocked))

/** Permanent survival is independent of the finite arcade match roster, and owns its entire inventory boundary. */
class ApocalypseRuntime internal constructor(
    private val plugin: JavaPlugin,
    private val config: () -> ArcEventsConfig,
    private val locale: ArcEventsLocale,
    private val firearms: TttFirearms,
    private val work: EventWork,
    private val redis: RedisOperations,
    private val transfer: BackendTransfer,
    private val occupied: (UUID) -> Boolean,
    private val queued: (UUID) -> CompletableFuture<QueueState?>,
    private val returnToOrigin: (Player, String) -> Boolean,
    private val sourceLayout: CompletableFuture<ApocalypseLayout>? = null,
    private val packetDisplays: PaperPacketDisplays? = null,
    private val chunkTickets: PaperChunkTicketRegistry,
    private val internalTeleport: (UUID, Location) -> Boolean = { _, _ -> false },
    guideDialogs: PaperDialogRuntime? = null,
    private val openAdmin: (Player) -> Unit = {},
    private val resolveCampaign: (Player, ApocalypseDestination) -> UUID? = { player, destination ->
        if (destination.ownerName == null) player.uniqueId else null
    },
    private val admitCampaign: (Player, UUID) -> Boolean = { player, owner -> player.uniqueId == owner },
    private val onCampaignAdmitted: (Player, UUID) -> Unit = { _, _ -> },
    private val campaignsReady: () -> Boolean = { false },
    private val openCampaign: (Player) -> Unit = {},
    private val onInventoryReleased: (Player) -> Unit = {},
    private val parent: ApocalypseRuntime? = null,
    private val campaignOwner: UUID? = null,
) : Listener, AutoCloseable {
    private val options: ApocalypseSettings = parent?.options?.copy(world = campaignWorldName(requireNotNull(campaignOwner)))
        ?: ApocalypseSettings.load(plugin.dataFolder.resolve("apocalypse.yml"))
    private val host = config().nodeMode == NodeMode.HOST
    private val network: ApocalypseNetwork = parent?.network ?: ApocalypseNetwork(redis, config, transfer, work)
    private val tasks = LifecycleTaskScope()
    // One host journal and one native inventory owner per player, even during a cross-campaign admission.
    private var players: MutableMap<UUID, ApocalypsePlayerRecord?> = parent?.players ?: linkedMapOf()
    private var playerRevision = 0L
    private val busy: MutableSet<UUID> = parent?.busy ?: linkedSetOf()
    private val moving: MutableSet<UUID> = parent?.moving ?: linkedSetOf()
    private val playerOperations: MutableSet<UUID> = parent?.playerOperations ?: linkedSetOf()
    private val recoveryOperations: MutableSet<UUID> = parent?.recoveryOperations ?: linkedSetOf()
    private class ReturnOperation(var nonce: String? = null, var cancelled: Boolean = false)
    private val returnOperations: MutableMap<UUID, ReturnOperation> = parent?.returnOperations ?: mutableMapOf()
    private val returnWindows = mutableMapOf<UUID, Any>()
    private var returnReceipts: MutableSet<UUID> = parent?.returnReceipts ?: linkedSetOf()
    private val playerSaves: MutableMap<UUID, CompletableFuture<Unit>> = parent?.playerSaves ?: mutableMapOf()
    private val joining: MutableSet<UUID> = parent?.joining ?: mutableSetOf()
    private val admissions: MutableMap<UUID, ApocalypseRuntime> = parent?.admissions ?: mutableMapOf()
    private val cancelledAdmissions: MutableSet<UUID> = parent?.cancelledAdmissions ?: mutableSetOf()
    private class PendingEntry(var ticket: String? = null, var cancelled: Boolean = false)
    private val pendingEntries = mutableMapOf<UUID, PendingEntry>()
    private val travelCommands: MutableMap<UUID, String> = parent?.travelCommands ?: mutableMapOf()
    private val campaigns = linkedMapOf<UUID, ApocalypseRuntime>()
    private val loaded = CompletableFuture<Unit>()
    private var idleTicks = 0
    private val active = linkedSetOf<UUID>()
    private val guestReconnect = mutableSetOf<UUID>()
    private val unacknowledgedJoins = mutableSetOf<UUID>()
    private val compasses = mutableMapOf<UUID, ApocalypseCompass>()
    private val guideRequests = mutableSetOf<UUID>()
    private val pendingGuideOpen = mutableSetOf<UUID>()
    private val guideSnapshots = mutableMapOf<UUID, ApocalypseGuideSnapshot>()
    private val trackedGuides = mutableMapOf<UUID, GuideTarget>()
    private val automaticGuides = mutableSetOf<UUID>()
    private val supplySeen = NamespacedKey(plugin, campaignOwner?.let { "apocalypse_supply_seen_$it" } ?: "apocalypse_supply_seen_v1")
    private val dialogRuntime: PaperDialogRuntime = parent?.dialogRuntime ?: guideDialogs ?: PaperDialogRuntime(plugin)
    private val guide: ApocalypseGuide = ApocalypseGuide(plugin, locale, ::openGuide, ::trackGuide, ::leave,
        onObjectives = ::openObjectives,
        dialogsEnabled = { config().ui.dialogsEnabled },
        canFly = { it.hasPermission("arcevents.admin") }, toggleFly = ::toggleAdminFlight,
        dialogs = dialogRuntime, ownsDialogs = parent == null && guideDialogs == null, onAdmin = openAdmin,
        canManageCampaign = { it.uniqueId == campaignOwner && it.uniqueId in active }, onCampaign = openCampaign)
    private val actors = linkedMapOf<String, UUID>()
    private val pendingChunks = ArrayDeque<Chunk>()
    private data class SourceTileJob(val chunk: Chunk, val entries: Iterator<ru.ruscrafting.events.domain.apocalypse.source.ApocalypseSourceBlockEntity>)
    private val pendingSourceTiles = ArrayDeque<SourceTileJob>()
    private val sourceTilesDone = NamespacedKey(plugin, "apocalypse_original_tiles_v1")
    private var sourceTileFailures = 0
    private val chunkMarkers = mutableMapOf<Long, List<ApocalypseMarker>>()
    private val stocking = mutableSetOf<String>()
    private val random = Random(options.seed)
    private val bunkerRules = ApocalypseBunkerRules()
    private var committedSwitches = emptySet<String>()
    private var committedObjectives = ApocalypseObjectivesState()
    private var committedSpawns = emptySet<String>()
    private val stocked = NamespacedKey(plugin, "apocalypse_stocked")
    private val originalStocked = NamespacedKey(plugin, "apocalypse_original_loot_v1")
    private val workbenchRecipes: ApocalypseWorkbenchRecipes = parent?.workbenchRecipes ?: ApocalypseWorkbenchRecipes.load()
    private val workbenchCrafting: ApocalypseWorkbenchCrafting = parent?.workbenchCrafting
        ?: ApocalypseWorkbenchCrafting(plugin, locale, firearms, workbenchRecipes)
    private val workbenches = ApocalypseWorkbenchStations(plugin, { world }) {
        ready && it.uniqueId in active && !isBusy(it.uniqueId)
    }
    private val workbenchMenu: ApocalypseWorkbenchMenu = parent?.workbenchMenu ?: ApocalypseWorkbenchMenu(plugin, locale, workbenchRecipes, workbenchCrafting) {
        config().ui.dialogsEnabled
    }
    private val atmosphere = ApocalypseAtmosphere(plugin)
    private var objectives: ApocalypseObjectives? = null
    private val sourceShapes = ApocalypseSourceShapeRepairs(plugin, work) { chunk -> !atmosphere.isPending(chunk) }
    private val workbenchDisplays = packetDisplays?.let { displays ->
        ApocalypseWorkbenchDisplays(displays, workbenches, work) { ready && it.uniqueId in active }
    }
    private val sourceMining = ApocalypseSourceMining(plugin, work, chunkTickets, { world },
        active = { ready && it.uniqueId in active && !isBusy(it.uniqueId) && !checkpointPending },
        dropFactory = { player, itemId, count -> workbenchCrafting.sourceItem(ApocalypseSourceItemIdentity(itemId), count, player) },
        claimed = { it in state.looted }, claim = ::claimOre, requiredTool = { player, source ->
            message(player, if (source == "the_deeper_void:columbite") "mining.diamond-tool" else "mining.required-tool")
        })
    private val lootItems = ApocalypseLootItems(plugin, locale, firearms, workbenchRecipes)
    private val actorId = NamespacedKey(plugin, "apocalypse_actor")
    private val actorVariant = NamespacedKey(plugin, "apocalypse_variant")
    private val actorSource = NamespacedKey(plugin, "apocalypse_source")
    private val actorProfile = NamespacedKey(plugin, "apocalypse_profile")
    private val infectionSpeed = NamespacedKey(plugin, "apocalypse_infection_speed")
    private val medicine = NamespacedKey(plugin, "apocalypse_medicine")
    private val nativeSession = NamespacedKey(plugin, "apocalypse_session")
    private val adminVisit = NamespacedKey(plugin, "apocalypse_admin_visit")
    private val playerStates = PaperPlayerStateService()
    private val layout: ApocalypseLayout by lazy { checkNotNull(sourceLayout?.getNow(null)) }
    private var openingWorld = host
    private var worldPreparation: CompletableFuture<PreparedApocalypseWorld>? = null
    private var rules = ApocalypseSurvivalRules(ApocalypseSurvivalSettings(
        hordeEveryDays = options.hordeDays.toInt(), hordePulseTicks = options.hordePulse,
        hordePulseSize = 6, hordeAliveCap = minOf(125, options.maximumEnemies), hordeDurationTicks = options.hordeDuration,
        infectionChance = options.infectionChance,
        infectionStageTicks = options.infectionStage, vaccineImmunityTicks = options.immunity))
    private var state = ApocalypseCheckpoint(seed = options.seed)
    private var storage: ApocalypseStorage? = parent?.storage
    private var journal: DurableRecordJournal<ApocalypseCheckpoint>? = null
    private var world: World? = null
    private var opened = false
    private var closed = false
    private var step = 0L
    private var checkpointPending = false
    private var checkpointQueued = false
    private var idleCheckpoint: ApocalypseCheckpoint? = null
    private var worldOpenFailed = false
    private var inspectingWorldReset = false
    private var resetTarget: String? = null
    private val checkpointWrites = ApocalypseCheckpointWrites(work, { retry -> tasks.runLater(100) { retry() } }) { failure ->
        if (failure != null) log("world-checkpoint", failure) else plugin.logger.info("ArcEvents apocalypse world checkpoint recovered")
    }
    private var saving = CompletableFuture.completedFuture(Unit)
    var closeCompletion: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
        private set
    val ready: Boolean get() = opened && !worldOpenFailed && !checkpointWrites.failed && resetTarget == null && (!host || world != null)
    fun isPlaying(id: UUID): Boolean = id in active || campaigns.values.any { id in it.active }
    fun isBusy(id: UUID): Boolean = id in busy
    /** Only the host calls this, after selecting companion UUIDs from the current ACL. */
    internal fun campaignProgress(owners: Set<UUID>): CompletableFuture<Map<UUID, CampaignProgress>> {
        val result = mutableMapOf<UUID, CampaignProgress>()
        val unloaded = owners.filter { owner ->
            val session = campaigns[owner]?.takeIf { it.world != null } ?: return@filter true
            session.committedObjectives.campaignProgress()?.let { result[owner] = it }
            false
        }
        if (unloaded.isEmpty()) return CompletableFuture.completedFuture(result)
        val store = requireNotNull(storage)
        return work.compute {
            for (owner in unloaded) {
                try {
                    store.loadProgress(campaignWorldName(owner), options.seed)?.let { result[owner] = it }
                } catch (failure: Exception) {
                    plugin.logger.log(Level.WARNING, "Could not read Apocalypse campaign progress owner=$owner", failure)
                }
            }
            result
        }
    }

    fun campaignOwnerOf(id: UUID): UUID? = currentCampaignRuntime(id).takeIf { id in it.active }?.campaignOwner
    fun currentCampaignRuntime(id: UUID): ApocalypseRuntime =
        campaigns.values.firstOrNull { id in it.active } ?: admissions[id] ?: this

    private fun atCapacity(): Boolean = active.size + campaigns.values.sumOf { it.active.size } +
        admissions.keys.count { !isPlaying(it) } >= options.maximumPlayers

    /** A disconnected guest may explicitly rejoin the same visit until its last survivor leaves. */
    internal fun interruptedCampaign(id: UUID): UUID? {
        val owner = players[id]?.campaignOwner?.let(UUID::fromString) ?: return null
        return owner.takeIf { campaigns[it]?.guestReconnect?.contains(id) == true }
    }

    private fun leaveRoster(id: UUID, interrupted: Boolean = false) {
        if (!active.remove(id)) return
        if (active.isEmpty()) {
            guestReconnect.clear()
            if (journal != null) checkpoint()
        } else if (interrupted && campaignOwner != null && id != campaignOwner) guestReconnect += id
    }

    private fun realm(owner: UUID?): ApocalypseRuntime? {
        if (owner == null) return this
        campaigns[owner]?.let { return it }
        if (campaigns.size >= MAX_LOADED_CAMPAIGNS) {
            val retired = campaigns.entries.firstOrNull { it.value.unloadIfIdle(immediate = true) } ?: return null
            campaigns.remove(retired.key)
        }
        val child = ApocalypseRuntime(plugin, config, locale, firearms, work, redis, transfer, occupied, queued,
            returnToOrigin, sourceLayout, packetDisplays, chunkTickets, internalTeleport, dialogRuntime, openAdmin,
            resolveCampaign, admitCampaign, onCampaignAdmitted, campaignsReady, openCampaign, onInventoryReleased, this, owner)
        child.opened = true
        campaigns[owner] = child
        plugin.server.pluginManager.registerEvents(child, plugin)
        return child
    }

    private fun unloadIfIdle(immediate: Boolean): Boolean {
        if (openingWorld || active.isNotEmpty() || this in admissions.values || world?.players?.isNotEmpty() == true) {
            idleTicks = 0
            return false
        }
        if (!immediate && ++idleTicks < IDLE_UNLOAD_TICKS) return false
        // A pending final save delays unloading, but does not restart the empty world's grace period.
        if (checkpointPending || stocking.isNotEmpty()) return false
        val retiring = world
        if (retiring != null) {
            if (journal != null && idleCheckpoint !== state) {
                val snapshot = state
                checkpoint { idleCheckpoint = snapshot }
                return false
            }
            val unloaded = runCatching { plugin.server.unloadWorld(retiring, true) }
                .onFailure { log("campaign-unload world=${retiring.name}", it) }.getOrDefault(false)
            if (!unloaded) {
                if (idleTicks >= IDLE_UNLOAD_TICKS) plugin.logger.warning("ArcEvents could not unload empty Apocalypse world=${retiring.name}")
                idleTicks = 0
                return false
            }
            world = null
            journal = null // The final checkpoint was acknowledged before the native save/unload.
        }
        close()
        return true
    }
    fun allowsRecoveryCommand(player: Player, command: String): Boolean {
        if (!isBusy(player.uniqueId)) return false
        val parts = command.removePrefix("/").trim().lowercase().split(Regex("\\s+"))
        if (!isArcEventsCommandLabel(parts.firstOrNull())) return false
        if (player.uniqueId in pendingEntries || player.uniqueId in admissions || player.uniqueId in joining)
            return parts.drop(1) in listOf(listOf("leave"), listOf("apocalypse", "leave"))
        if (player.uniqueId in joining || player.uniqueId in playerOperations || player.uniqueId in recoveryOperations) return false
        return parts.drop(1) == listOf("leave") || parts.drop(1) in listOf(listOf("apocalypse", "leave"), listOf("apocalypse", "recover"))
    }

    fun start() = start(if (host) PreparedApocalypsePlayers(plugin.dataFolder.toPath()) else null)

    /** Identify native inventory owners before the arcade listeners start admitting players. */
    internal fun start(prepared: PreparedApocalypsePlayers?) {
        check(parent == null && !closed && !opened)
        if (host) {
            requireNotNull(sourceLayout) { "Apocalypse host requires original generation content" }
            require(!options.world.startsWith(CAMPAIGN_WORLD_PREFIX)) { "Common world uses the personal campaign namespace" }
            storage = requireNotNull(prepared).storage
            players = prepared.records
            returnReceipts = prepared.receipts
        }
        opened = true
        plugin.server.pluginManager.registerEvents(this, plugin)
        tasks.runTimer(1, 1) {
            tick()
            // New arrivals can be admitted synchronously by a completed world's ready callback.
            var canOpen = true
            for ((owner, child) in campaigns.toMap()) {
                val opening = child.openingWorld
                child.tick(canOpen)
                if (opening && !child.openingWorld) canOpen = false
                if (child.unloadIfIdle(immediate = false)) campaigns.remove(owner, child)
            }
        }
        tasks.runTimer(1, 100) {
            if (host) {
                network.advertise(ready, campaignsReady()).exceptionally { failure -> log("heartbeat", failure); null }
                // A successful proxy transfer normally leaves the host before the origin acknowledges it.
                returnReceipts.take(16).forEach { id ->
                    returnReceipts.remove(id)
                    returnReceipts.add(id)
                    if (plugin.server.getPlayer(id) == null) players[id]?.let { reconcileReturn(id, it, null) }
                }
            } else unacknowledgedJoins.toList().mapNotNull(plugin.server::getPlayer).forEach(::acknowledgeReturn)
        }
        plugin.server.onlinePlayers.forEach(::handleJoin)
    }

    private fun prepareWorld(root: Path, worlds: ArenaWorldPaths): PreparedApocalypseWorld {
        val source = layout
        require(source is ApocalypseOriginalLayout && source.seed == options.seed) { "Apocalypse source layout identity changed" }
        val gson = Gson()
        val checkpointJournal = DurableRecordJournal(root, checkpointDirectory(options.world), CHECKPOINT_MAX_BYTES,
            { s: ApocalypseCheckpoint -> gson.toJson(s).toByteArray(Charsets.UTF_8) },
            { b -> gson.fromJson(b.toString(Charsets.UTF_8), ApocalypseCheckpoint::class.java) },
            { s ->
                require(s.format == 1 && s.seed == options.seed)
                s.survival.validated()
                s.objectives?.validated()
                require(s.infections.size <= 100000 && s.switches.size <= 100000 && s.spawners.size <= 100000)
                s.infections.forEach { (id, infection) -> UUID.fromString(id); infection.validated() }
                s.hordes.forEach { (id, horde) -> UUID.fromString(id); horde.validated() }
                s.spawners.values.forEach { it.validated() }
            })
        val checkpoint = checkpointJournal.loadOrNull("world") ?: ApocalypseCheckpoint(seed = options.seed)
        val folder = worlds.source(options.world)
        val marker = folder.resolve(ARENA_TEMPLATE_MARKER)
        val identity = "${ApocalypseOriginalGenerator.TEMPLATE}:${options.seed}"
        if (Files.exists(folder, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(folder) && Files.isRegularFile(marker) && !Files.isSymbolicLink(marker)) {
                "Apocalypse world exists without its generator ownership marker: ${options.world}"
            }
            require(Files.size(marker) in 1..128L && Files.readString(marker).trim() == identity) { "Apocalypse world seed/generator identity changed" }
            worlds.preserveOwnership(folder, identity)
        } else {
            ArenaStagingFiles(folder.parent).createGeneratedWorld(options.world, identity)
        }
        return PreparedApocalypseWorld(checkpointJournal, checkpoint, ApocalypseObjectiveSites(source), worlds.folder(options.world))
    }

    private fun openWorld(prepared: PreparedApocalypseWorld) {
        val target = plugin.server.getWorld(options.world) ?: requireNotNull(WorldCreator(options.world).seed(options.seed)
            .generator(ApocalypseOriginalGenerator(options.seed, requireNotNull(sourceLayout))).generateStructures(false)
            .apply { if (campaignOwner != null) keepSpawnLoaded(net.kyori.adventure.util.TriState.FALSE) }.createWorld())
        require(target.name == options.world && target.worldFolder.toPath().toAbsolutePath().normalize() == prepared.folder) {
            "Loaded Apocalypse world does not match its verified directory"
        }
        require(target.generator is ApocalypseOriginalGenerator && target.seed == options.seed) { "Loaded Apocalypse world has a different generator or seed" }
        world = target
        target.difficulty = Difficulty.HARD
        target.setGameRule(GameRule.DO_MOB_SPAWNING, false)
        target.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false)
        target.setGameRule(GameRule.DO_INSOMNIA, false)
        if (campaignOwner != null) target.setGameRule(GameRule.KEEP_INVENTORY, true)
        // Hordes spawn 75 blocks away; tiny lobby distances must not disable the survival world.
        target.viewDistance = maxOf(target.viewDistance, 8)
        target.simulationDistance = maxOf(target.simulationDistance, 6)
        target.setSpawnLocation(Location(target, layout.spawn.x + .5, layout.spawn.y.toDouble(), layout.spawn.z + .5, 180f, 0f))
        target.loadedChunks.forEach(pendingChunks::addLast)
        workbenches.register()
        workbenchDisplays?.register(plugin)
        sourceMining.register()
        if (parent == null) workbenches.registerTungstenBlasting(
            workbenchCrafting.sourceItem(ApocalypseSourceItemIdentity("the_deeper_void:raw_tungsten")),
            workbenchCrafting.sourceItem(ApocalypseSourceItemIdentity("the_deeper_void:tungsten_ingot"))) { candidate ->
                candidate == world || campaigns.values.any { it.world == candidate && it.ready }
            }
        state = prepared.checkpoint
        committedObjectives = state.objectives ?: ApocalypseObjectivesState()
        objectives = ApocalypseObjectives(target, prepared.objectiveSites, locale, work,
            atmosphere::waterfrontReady, ::ownsActiveExpedition, { committedObjectives },
            rules, { state.survival.worldTick }, ::saveObjectives, ::log)
        committedSwitches = state.switches
        committedSpawns = desiredSpawns(state).keys
        journal = prepared.journal
        target.time = state.survival.worldTick % 24000
        plugin.logger.info("ArcEvents Apocalypse ready world=${target.name} generator=${ApocalypseOriginalGenerator.TEMPLATE}")
    }

    /** Returns true when the command belongs to this persistent mode. */
    fun command(player: Player, arguments: List<String>): Boolean {
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.command(player, arguments) }
        val action = arguments.firstOrNull()?.lowercase()
        if (action == "leave" || action == "apocalypse" && arguments.getOrNull(1).equals("leave", true)) {
            val id = player.uniqueId
            if (id in joining || id in admissions && !isPlaying(id)) {
                cancelledAdmissions += id
                // An ordinary login may also be leaving an unrelated arcade queue.
                if (!isBusy(id) && action == "leave") return false
                message(player, "entry-cancelled")
                return true
            }
            if (cancelEntry(id)) { message(player, "entry-cancelled"); return true }
        }
        if (action != "apocalypse" && !isPlaying(player.uniqueId) && !isBusy(player.uniqueId)) return false
        if (player.uniqueId in joining) { message(player, "pending"); return true }
        if (isBusy(player.uniqueId)) {
            val recovery = action == "leave" || action == "apocalypse" && arguments.getOrNull(1)?.lowercase() in setOf("leave", "recover")
            if (recovery && player.uniqueId !in playerOperations && player.uniqueId !in recoveryOperations) retryRecovery(player)
            else message(player, "pending")
            return true
        }
        if (action == "apocalypse" && host && world == null && !arguments.getOrNull(1).equals("qa", true)) {
            message(player, "unavailable")
            return true
        }
        if (action == "leave") { leave(player); return true }
        if (action == "status") { status(player); return true }
        if (action in setOf(null, "menu", "help") && tryOpenMenu(player)) return true
        if (action == "apocalypse") {
            when (arguments.getOrNull(1)?.lowercase()) {
                "fly" -> toggleAdminFlight(player)
                "bench" -> workbenchMenu.command(player, arguments.drop(2))
                "guide", "help" -> openGuide(player)
                "objectives" -> openObjectives(player)
                "book" -> giveGuide(player, hold = true)
                "track" -> {
                    val target = arguments.getOrNull(2)?.uppercase()?.let { runCatching { GuideTarget.valueOf(it) }.getOrNull() }
                    if (target == null) openGuide(player) else trackGuide(player, target)
                }
                "qa" -> if (player.hasPermission("arcevents.qa")) player.sendMessage(qaStatus()) else message(player, "denied")
                "markers" -> if (host && player.hasPermission("arcevents.qa")) {
                    val kind = arguments.getOrNull(2)?.uppercase()
                    val x = player.location.blockX; val z = player.location.blockZ
                    work.compute {
                        layout.sitesNear(x, z).asSequence().flatMap { layout.markers(it).asSequence() }
                            .filter { marker -> when (kind) {
                                "WEAPONS" -> marker.lootTable?.let { (layout as? ApocalypseOriginalLayout)?.lootCatalog?.hasFirearm(it) } == true
                                "AMMO" -> marker.lootTable?.substringAfterLast('/') in setOf("ammo_chest", "ammo_tacz", "ammo_tacz_2", "tacz_ammochest")
                                "CRATES" -> marker.sourceBlock in setOf("jeffs_cursed_walking_structures:gun_part_chest", "jeffs_cursed_walking_structures:create_part_chest")
                                else -> kind == null || marker.kind.name == kind
                            } }.take(12).toList()
                    }.thenCompose { entries -> work.onMain {
                        if (player.isOnline) entries.forEach {
                            player.sendMessage("ARCEVENTS_APOCALYPSE_MARKER kind=${it.kind} x=${it.x} y=${it.y} z=${it.z} loot_table=${it.lootTable ?: "-"} source_block=${it.sourceBlock ?: "-"}")
                        }
                    } }.exceptionally { log("source-marker-read", it); null }
                } else message(player, "denied")
                "time" -> {
                    val ticks = arguments.getOrNull(2)?.toLongOrNull()
                    if (!host || !player.hasPermission("arcevents.debug") || !config().debugEnabled || ticks == null || ticks !in state.survival.worldTick..240000000L)
                        message(player, "denied")
                    else { state = state.copy(survival = state.survival.copy(worldTick = ticks)); checkpoint(); player.sendMessage(qaStatus()) }
                }
                "status", "info" -> status(player)
                "leave" -> leave(player)
                "locate" -> {
                    if (!player.hasPermission("arcevents.admin") || !host) message(player, "denied")
                    else {
                        val kind = arguments.getOrNull(2)?.uppercase()
                        val site = layout.sitesNear(player.location.blockX, player.location.blockZ)
                            .firstOrNull { kind == null || it.kind.name == kind }
                        message(player, "location", "location" to (site?.let { "${it.kind} ${it.anchor.x} ${it.anchor.y} ${it.anchor.z}" } ?: "—"))
                    }
                }
                "day" -> {
                    val day = arguments.getOrNull(2)?.toLongOrNull()
                    if (!host || !player.hasPermission("arcevents.admin") || day == null || day !in 1..10000) message(player, "denied")
                    else {
                        state = state.copy(survival = state.survival.copy(worldTick = maxOf(state.survival.worldTick, day * 24000)))
                        checkpoint(); status(player)
                    }
                }
                else -> if (isPlaying(player.uniqueId)) openGuide(player) else enter(player)
            }
            return true
        }
        if (player.hasPermission("arcevents.admin")) return false
        message(player, "leave-first")
        return true
    }

    private fun toggleAdminFlight(player: Player) {
        if (!host || !isPlaying(player.uniqueId) || isBusy(player.uniqueId) || player.world != world ||
            !player.hasPermission("arcevents.admin")) {
            message(player, "fly.denied")
            return
        }
        val enabled = !player.allowFlight
        player.allowFlight = enabled
        player.isFlying = enabled
        player.fallDistance = 0f
        message(player, if (enabled) "fly.enabled" else "fly.disabled")
    }

    private fun openWorkbench(player: Player, block: org.bukkit.block.Block, station: ApocalypseWorkbenchStation) {
        val point = ApocalypsePoint(block.x, block.y, block.z)
        val origin = players[player.uniqueId]?.origin ?: return
        workbenchMenu.open(player, station,
            canUse = { players[player.uniqueId]?.origin == origin && workbenches.isUsable(player, point, station) },
            onCraft = { actor, recipe -> craft(actor, point, station, recipe, origin) },
            onVanillaCraft = if (station != ApocalypseWorkbenchStation.CRAFTING) null else { actor ->
                if (players[actor.uniqueId]?.origin == origin && workbenches.isUsable(actor, point, station))
                    actor.openWorkbench(block.location, false)
            })
    }

    /** A new native session fences the accepted post-craft snapshot without another durable format. */
    private fun craft(player: Player, point: ApocalypsePoint, station: ApocalypseWorkbenchStation, recipeId: String,
        origin: ru.arc.paper.playerstate.PaperPlayerStateEnvelope) {
        val id = player.uniqueId
        val record = players[id]
        val recipe = workbenchRecipes.find(recipeId)
        if (record?.phase != ApocalypsePlayerPhase.ACTIVE || record.origin != origin ||
            !ownsNativeInventory(player, record) || !workbenches.isUsable(player, point, station) ||
            recipe == null || !workbenchRecipes.availableAt(recipeId, station) || !player.itemOnCursor.isEmpty) {
            workbenchMenu.complete(player, recipeId, WorkbenchFeedback.UNAVAILABLE)
            return
        }
        val plan = try { workbenchCrafting.plan(recipe, player.inventory.storageContents, player) }
        catch (failure: Throwable) {
            log("workbench-plan player=$id recipe=$recipeId", failure)
            workbenchMenu.complete(player, recipeId, WorkbenchFeedback.UNAVAILABLE)
            return
        }
        if (plan !is ApocalypseWorkbenchCraftResult.Ready) {
            workbenchMenu.complete(player, recipeId,
                if (plan is ApocalypseWorkbenchCraftResult.Full) WorkbenchFeedback.FULL else WorkbenchFeedback.MISSING)
            return
        }
        val session = record.nativeSession
        val after: ru.arc.paper.playerstate.PaperPlayerStateSnapshot
        val accepted: ApocalypsePlayerRecord
        try {
            after = playerStates.capture(player, System.currentTimeMillis()).copy(storage = plan.afterStorage)
            accepted = record.copy(expedition = PaperPlayerStateCodec().encode(after), nativeSession = UUID.randomUUID().toString())
        } catch (failure: Throwable) {
            log("workbench-capture player=$id recipe=$recipeId", failure)
            workbenchMenu.complete(player, recipeId, WorkbenchFeedback.UNAVAILABLE)
            return
        }
        if (!busy.add(id)) return
        playerOperations += id
        savePlayer(accepted).thenCompose { work.onMain {
            // A quick reconnect has a different native Player. Its join reconciles the committed journal.
            if (!opened || !player.isOnline || plugin.server.getPlayer(id) !== player) return@onMain
            check(players[id] == accepted && player.world == world &&
                player.persistentDataContainer.get(nativeSession, PersistentDataType.STRING) == session)
            playerStates.restoreInventoryAndVerify(player, after)
            player.persistentDataContainer.set(nativeSession, PersistentDataType.STRING, requireNotNull(accepted.nativeSession))
            player.saveData()
            busy -= id
            workbenchMenu.complete(player, recipeId, WorkbenchFeedback.CRAFTED)
        } }.whenComplete { _, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            playerOperations -= id
            if (failure == null && id in travelCommands) leave(player)
            if (failure != null) {
                log("workbench-craft player=$id recipe=$recipeId", failure)
                if (plugin.server.getPlayer(id) === player && player.isOnline) message(player, "restore-pending")
            }
        } }
    }

    private fun claimOre(id: String): CompletableFuture<Boolean> {
        if (!ready || checkpointPending || id in state.looted) return CompletableFuture.completedFuture(false)
        state = state.copy(looted = state.looted + id)
        checkpoint()
        return saving.thenApply { true }
    }

    fun qaStatus(): String {
        val spawn = world?.let { layout.spawn }
        val generation = if (spawn == null) "-" else ApocalypseOriginalGenerator.TEMPLATE
        val obj = committedObjectives
        val diverted = state.hordes.entries.sumOf { (owner, h) -> h.horde?.active.orEmpty().count { obj.diverted("$owner/${it.id}") } }
        return "ARCEVENTS_APOCALYPSE ready=$ready world=${world?.key ?: "-"} day=${rules.dayAt(state.survival.worldTick)} tick=${state.survival.worldTick} players=${active.size} busy=${busy.size} enemies=${actors.size} hordes=${state.hordes.values.count { it.horde != null }} switches=${state.switches.size} spawners=${state.spawners.size} bunker_enemies=${actors.keys.count { ":bunker:" in it }} generation=$generation spawn_x=${spawn?.x ?: "-"} spawn_y=${spawn?.y ?: "-"} spawn_z=${spawn?.z ?: "-"} tile_failures=$sourceTileFailures" +
            " objRelay=${obj.relay} objDiesel=${obj.diesel} objPower=${obj.portPowered} objClues=${obj.radioClues} objSirenDay=${obj.sirenDay} objDiverted=$diverted"
    }

    /** Admin diagnostic. Source records remain under the HOST's normal recovery lifecycle. */
    fun planWorldReset(target: String, reply: (String) -> Unit) = inspectWorldReset(target, null, reply)

    /** Stage a new generation for the normal server restart, retaining the old generation and player records. */
    fun queueWorldReset(target: String, authorized: () -> Boolean, reply: (String) -> Unit) =
        inspectWorldReset(target, authorized, reply)

    private fun inspectWorldReset(target: String, authorized: (() -> Boolean)?, reply: (String) -> Unit) {
        if (!host) return reply(ApocalypseWorldResetPlan.blocked("not_host"))
        if (campaignOwner != null || target.startsWith(CAMPAIGN_WORLD_PREFIX))
            return reply(ApocalypseWorldResetPlan.blocked("reserved_campaign_world"))
        resetTarget?.let { return reply(ApocalypseWorldResetPlan.blocked("reset_already_queued", options.world, it)) }
        val source = world?.takeIf { ready } ?: return reply(ApocalypseWorldResetPlan.blocked("host_unavailable"))
        if (inspectingWorldReset) return reply(ApocalypseWorldResetPlan.blocked("scan_running"))
        ApocalypseWorldResetPlan.targetProblem(source.name, target)?.let { return reply(ApocalypseWorldResetPlan.blocked(it)) }
        val snapshot = players.toMap()
        val revision = playerRevision
        val sourceName = source.name
        val sourceId = source.uid
        val store = requireNotNull(storage)
        val worlds = ArenaWorldPaths.from(plugin.server)
        val root = plugin.dataFolder.toPath()
        inspectingWorldReset = true
        val inspection = work.compute {
            ApocalypseWorldResetPlan(sourceName, sourceId, options.seed, target, store.inspectionRecords(snapshot))
        }
            .thenCompose { plan -> plan.inspect(worlds, root, work).thenApply { plan } }
        inspection.whenComplete { plan, failure -> work.onMain {
            inspectingWorldReset = false
            if (!opened) return@onMain
            if (failure != null) {
                log("reset-plan", failure)
                reply(ApocalypseWorldResetPlan.blocked("inspection_failed"))
            } else {
                val pendingSaves = playerSaves.filterValues { !it.isDone || it.isCompletedExceptionally }.keys
                val busyPlayers = busy + joining + playerOperations + recoveryOperations + returnOperations.keys + pendingSaves
                val targetUsed = plugin.server.getWorld(target) != null || config().arenas.any { it.world.equals(target, true) }
                val readout = plan.readout(source.players.size, active.size, busyPlayers.size, checkpointPending, targetUsed,
                    changed = !ready || world !== source || playerRevision != revision || players != snapshot)
                if (!readout.ready || authorized == null) reply(readout.message)
                else if (authorized()) stageWorldReset(target, plan, worlds, root, reply)
            }
        } }
    }

    private fun stageWorldReset(target: String, plan: ApocalypseWorldResetPlan, worlds: ArenaWorldPaths, root: Path, reply: (String) -> Unit) {
        // The final main-thread check and admission fence are contiguous. No new expedition may capture an origin
        // against the retiring generation while the worker persists the setting or the host awaits its restart.
        resetTarget = target
        work.compute {
            val blockers = plan.inspectPaths(worlds, root)
            if (blockers.isNotEmpty()) blockers.joinToString(",")
            else ApocalypseSettings.stageWorldReset(root, options, target) { log("reset-config-commit", it) }
        }.whenComplete { blocker, failure -> work.onMain {
            if (!opened) return@onMain
            if (failure != null) log("reset-config", failure)
            val problem = if (failure != null) "write_failed" else blocker
            if (problem != null) {
                if (problem != "commit_unknown") resetTarget = null
                reply(ApocalypseWorldResetPlan.blocked(problem, options.world, target))
            } else {
                val message = "ARCEVENTS_APOCALYPSE_RESET_QUEUED current=${options.world} target=$target"
                plugin.logger.info(message)
                reply(message)
            }
        } }
    }

    fun status(player: Player) {
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.status(player) }
        player.sendMessage(locale.render("apocalypse.status", player, mapOf(
            "day" to locale.text(rules.dayAt(state.survival.worldTick)),
            "phase" to locale.render("apocalypse.phase.${rules.phaseAt(state.survival.worldTick).name.lowercase()}", player),
            "players" to locale.text(active.size), "enemies" to locale.text(actors.size),
            "infection" to locale.render("apocalypse.infection.${(state.infections[player.uniqueId.toString()]?.stage ?: ApocalypseInfectionStage.HEALTHY).name.lowercase()}", player))))
    }

    /** Reuse the expedition's guide item without replacing equipment or creating duplicates. */
    fun giveGuide(player: Player, hold: Boolean = false): Boolean {
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.giveGuide(player, hold) }
        if (!isPlaying(player.uniqueId) || isBusy(player.uniqueId) || player.world != world) return false
        val inventory = player.inventory
        val existing = inventory.storageContents.indexOfFirst(guide::isItem)
        val slot = if (existing >= 0) existing else inventory.firstEmpty()
        if (slot < 0) { message(player, "guide.item-full"); return false }
        if (existing < 0) inventory.setItem(slot, guide.item(player))
        if (hold) {
            if (slot in 0..8) inventory.heldItemSlot = slot
            else {
                val previous = inventory.itemInMainHand
                inventory.setItemInMainHand(inventory.getItem(slot))
                inventory.setItem(slot, previous)
            }
        }
        return true
    }

    internal fun tryOpenMenu(player: Player): Boolean {
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.tryOpenMenu(player) }
        if (!isPlaying(player.uniqueId) || isBusy(player.uniqueId)) return false
        openGuide(player)
        return true
    }

    internal fun grantAdminSupply(player: Player, supply: String): Boolean {
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.grantAdminSupply(player, supply) }
        if (!host || !player.canManageEventMenus() || player.isDead || !ownsActiveExpedition(player)) return false
        val item = when (supply) {
            "pistol" -> firearms.worldFirearmItem(FirearmId.FIVE_SEVEN, player, loaded = 0)
            "ammo" -> firearms.worldAmmunition(player, 24)
            "medical" -> vaccine()
            else -> return false
        }
        val inventory = player.inventory
        val storage = inventory.storageContents
        val planned = Bukkit.createInventory(null, storage.size)
        planned.contents = storage.map { it?.clone() }.toTypedArray()
        if (planned.addItem(item).isNotEmpty()) return false
        inventory.applyChangedSlots(storage, planned.contents)
        plugin.logger.info("ArcEvents apocalypse admin-supply player=${player.uniqueId} world=${player.world.name} supply=$supply")
        return true
    }

    private fun ownsActiveExpedition(player: Player): Boolean = ready && player.world === world && player.uniqueId in active &&
        !isBusy(player.uniqueId) && currentPlayer(player) && players[player.uniqueId]?.let { ownsNativeInventory(player, it) } == true

    private fun openObjectives(player: Player) {
        if (ownsActiveExpedition(player)) objectives?.journal(player, guide) else message(player, "objectives.enter-first")
    }

    private fun saveObjectives(next: ApocalypseObjectivesState, after: () -> Unit): Boolean {
        if (!ready || checkpointPending) return false
        state = state.copy(objectives = next.validated().withMilestoneSince(committedObjectives))
        checkpoint(after)
        return true
    }

    private fun openGuide(player: Player) {
        val id = player.uniqueId
        val cached = guideSnapshots[id]
        if (id in guideRequests && cached != null) {
            guide.beginFlow(player)
            guide.show(player, cached)
            return
        }
        pendingGuideOpen += id
        prepareGuide(player) {}
    }

    private fun trackGuide(player: Player, target: GuideTarget): Unit = prepareGuide(player) { snapshot ->
        val from = ApocalypsePoint(player.location.blockX, player.location.blockY, player.location.blockZ)
        if (snapshot.route(target, from) == null) message(player, "guide.route-unavailable")
        else {
            automaticGuides -= player.uniqueId
            trackedGuides[player.uniqueId] = target
            val tracking = snapshot.copy(tracked = target)
            guideSnapshots[player.uniqueId] = tracking
            guide.announceRoute(player, tracking)
        }
    }

    private fun seenSupplies(player: Player): Set<String> =
        player.persistentDataContainer.get(supplySeen, PersistentDataType.STRING)
            ?.takeIf { it.startsWith("${world?.uid}|") }?.substringAfter('|')?.split(',')?.toSet().orEmpty()

    private fun supplyPosition(marker: ApocalypseMarker) = "${marker.x}:${marker.y}:${marker.z}"

    private fun availableStarterSupplies(): Set<ApocalypseMarker> {
        val expedition = world ?: return emptySet()
        val original = layout as? ApocalypseOriginalLayout ?: return emptySet()
        return original.starterSupplyMarkers.filterTo(mutableSetOf()) { marker ->
            val awaitingStock = markerId(marker) in stocking || lootClaimId(marker) !in state.looted
            if (!expedition.isChunkLoaded(marker.x shr 4, marker.z shr 4)) return@filterTo awaitingStock
            val barrel = expedition.getBlockAt(marker.x, marker.y, marker.z).state as? Barrel ?: return@filterTo false
            starterBarrelHasSupplies(barrel, originalStocked, awaitingStock)
        }
    }

    private fun starterSupplyRoutes(player: Player, available: Set<ApocalypseMarker>): List<GuideRoute> {
        val original = layout as? ApocalypseOriginalLayout ?: return emptyList()
        val seen = seenSupplies(player)
        return original.starterSupplyMarkers.map { marker ->
            GuideRoute(ApocalypsePoint(marker.x, marker.y, marker.z), supplyPosition(marker) in seen, marker in available)
        }
    }

    private fun updateNavigation(player: Player, supplies: List<GuideRoute>) {
        val id = player.uniqueId
        guideSnapshots[id]?.let { cached ->
            val inside = isInStarter(player)
            val currentSupplies = if (layout is ApocalypseOriginalLayout) supplies else cached.supplies
            val current = if (inside == cached.inStarter && currentSupplies == cached.supplies) cached
                else cached.copy(inStarter = inside, supplies = currentSupplies).also { guideSnapshots[id] = it }
            if (id in trackedGuides && id !in automaticGuides || trackedGuides[id] == current.automaticTarget()) return
        }
        prepareGuide(player) { snapshot ->
            val target = snapshot.automaticTarget() ?: return@prepareGuide
            if (id in trackedGuides && id !in automaticGuides || trackedGuides[id] == target) return@prepareGuide
            automaticGuides += id
            trackedGuides[id] = target
            val tracking = snapshot.copy(tracked = target)
            guideSnapshots[id] = tracking
            guide.announceRoute(player, tracking)
        }
    }

    /** Source planning may assemble many pieces; only the final small presentation reads native player state. */
    private fun prepareGuide(player: Player, show: (ApocalypseGuideSnapshot) -> Unit) {
        if (!isPlaying(player.uniqueId) || isBusy(player.uniqueId) || player.world != world) {
            message(player, "unavailable"); return
        }
        if (!guideRequests.add(player.uniqueId)) return
        val id = player.uniqueId
        val position = player.location
        val x = position.blockX; val z = position.blockZ
        val from = ApocalypsePoint(x, position.blockY, z)
        val looted = state.looted.toSet()
        work.compute {
            val original = layout as? ApocalypseOriginalLayout
            val supplies = if (original != null) emptyList() else layout.markers(layout.starter)
                .filter { it.kind.name in setOf("LOOT", "MEDICAL") }
                .map { GuideRoute(ApocalypsePoint(it.x, it.y, it.z), claimed = true) }
            val sites = layout.sitesNear(x, z)
            val city = sites.firstOrNull { it.kind == ApocalypseSiteKind.CITY }?.anchor?.let(::GuideRoute)
            val weaponCandidates = sites.asSequence()
                .filter { it.kind in setOf(ApocalypseSiteKind.LAB, ApocalypseSiteKind.REACTOR, ApocalypseSiteKind.OIL_RIG) }
                .take(12).flatMap(layout::markers)
            val weapons = nearestApocalypseWeaponCache(weaponCandidates, from, { lootClaimId(it) in looted }) { marker ->
                original?.loot(marker, java.util.Random(options.seed xor markerId(marker).hashCode().toLong()))
            }?.let { GuideRoute(ApocalypsePoint(it.x, it.y, it.z)) }
            val structure = sites.asSequence().filter { it.kind != ApocalypseSiteKind.STARTER_BUNKER }.take(12)
                .firstNotNullOfOrNull { site -> layout.markers(site).firstOrNull {
                    it.kind.name in setOf("LOOT", "MEDICAL", "ARMORY", "CORE")
                }?.let { GuideRoute(ApocalypsePoint(it.x, it.y, it.z)) } }
            ApocalypseGuideRoutes(supplies, original?.starterExit?.let(::GuideRoute) ?: GuideRoute(layout.starter.anchor),
                city, weapons, structure, original?.starterCraftingTable?.let(::GuideRoute))
        }.whenComplete { routes, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            guideRequests -= id
            val openJournal = pendingGuideOpen.remove(id)
            if (failure != null) { log("guide-plan", failure); if (player.isOnline) message(player, "unavailable"); return@onMain }
            if (!opened || !player.isOnline || !isPlaying(id) || isBusy(id) || player.world != world) return@onMain
            val day = rules.dayAt(state.survival.worldTick)
            val horde = state.hordes[id.toString()]
            val nextHorde = horde?.horde?.day ?: horde?.nextHordeDay?.takeIf { it > 0 }
                ?: (((day / options.hordeDays) + 1) * options.hordeDays)
            val snapshot = ApocalypseGuideSnapshot(day, nextHorde,
                state.infections[id.toString()]?.stage ?: ApocalypseInfectionStage.HEALTHY,
                player.inventory.storageContents.any { item -> item != null && !item.isEmpty &&
                    item.itemMeta.persistentDataContainer.get(NamespacedKey(plugin, "world_firearm"), PersistentDataType.STRING)
                        ?.let { runCatching { FirearmId.valueOf(it) }.isSuccess } == true },
                player.inventory.storageContents.sumOf { item -> if (item != null &&
                    (firearms.isWorldAmmunition(item) || item.isSimilar(ItemStack.of(Material.IRON_NUGGET)))) item.amount else 0 },
                isInStarter(player),
                if (layout is ApocalypseOriginalLayout) starterSupplyRoutes(player, availableStarterSupplies()) else routes.supplies,
                routes.exit, routes.city, routes.weapons, trackedGuides[id],
                workbench = routes.workbench, structure = routes.structure)
            guideSnapshots[id] = snapshot
            show(snapshot)
            if (openJournal) {
                guide.beginFlow(player)
                guide.show(player, guideSnapshots[id] ?: snapshot)
            }
        } }
    }

    fun enter(player: Player, originServer: String = config().serverId, queueChecked: Boolean = false) =
        enterDestination(player, null, originServer, queueChecked)

    internal fun enterDestination(player: Player, destination: ApocalypseDestination?, originServer: String = config().serverId,
        queueChecked: Boolean = false) {
        if (parent != null) return parent.enterDestination(player, destination, originServer, queueChecked)
        if (player.uniqueId in joining || isBusy(player.uniqueId) || player.uniqueId in pendingEntries) { message(player, "pending"); return }
        if (isPlaying(player.uniqueId)) { currentCampaignRuntime(player.uniqueId).openGuide(player); return }
        if (!ready) { message(player, "unavailable"); rejectArrival(player, originServer); return }
        if (!queueChecked) {
            if (!busy.add(player.uniqueId)) { message(player, "pending"); return }
            val attempt = PendingEntry()
            pendingEntries[player.uniqueId] = attempt
            playerOperations += player.uniqueId
            queued(player.uniqueId).whenComplete { queueState, failure -> work.onMain {
                if (!currentPlayer(player) || !pendingEntries.remove(player.uniqueId, attempt)) return@onMain
                playerOperations -= player.uniqueId
                busy -= player.uniqueId
                if (failure != null) log("queue-check", failure)
                val reason = when {
                    failure != null -> "queue-read-failed"
                    queueState == QueueState.QUEUED -> "queued"
                    queueState != null -> "route-pending"
                    else -> null
                }
                if (reason == null) enterDestination(player, destination, originServer, queueChecked = true)
                else {
                    message(player, reason)
                    if (reason == "route-pending") player.sendMessage(
                        locale.render("menu.event.check-route-name", player).clickEvent(ClickEvent.runCommand("/arcevents leave"))
                    )
                    rejectArrival(player, originServer)
                }
            } }
            return
        }
        val denied = when {
            player.isDead -> "respawn-first"
            occupied(player.uniqueId) -> "occupied"
            host && atCapacity() -> "full"
            host && destination != null && !campaignsReady() -> "campaign-control.unavailable"
            else -> null
        }
        if (denied != null) { message(player, denied); rejectArrival(player, originServer); return }
        if (!host) {
            val id = player.uniqueId
            val attempt = PendingEntry()
            pendingEntries[id] = attempt
            busy += id
            network.enter(player, destination) { currentPlayer(player) && pendingEntries[id] === attempt }.whenComplete { ticket, failure -> work.onMain {
                if (ticket != null) {
                    attempt.ticket = ticket
                    if (attempt.cancelled) retireEntry(id, ticket)
                    // A relay quit is also a normal proxy handoff. Give the receiver the full
                    // ticket lifetime, then retire only this nonce even if the player is offline.
                    else tasks.runLater(ApocalypseNetwork.TICKET_LIFETIME_MS / 50 + 1) {
                        pendingEntries.remove(id, attempt)
                        if (!attempt.cancelled) retireEntry(id, ticket)
                    }
                }
                if (failure != null) log("transfer player=$id", failure)
                if (!currentPlayer(player) || pendingEntries[id] !== attempt) return@onMain
                busy -= id
                if (failure != null || ticket == null) { pendingEntries.remove(id); message(player, "unavailable") }
                else { message(player, "pending"); retryEntry(player, ticket) }
            } }
            return
        }
        val owner = destination?.let { resolveCampaign(player, it) }
        if (destination != null && (owner == null || !admitCampaign(player, owner))) {
            message(player, "campaign-control.denied")
            rejectArrival(player, originServer)
            return
        }
        val previous = players[player.uniqueId]
        if (previous?.returnPending == true && originServer == config().serverId) {
            players[player.uniqueId]?.let { attemptReturn(player, it) }
            message(player, "pending")
            return
        }
        if (previous != null && previous.phase != ApocalypsePlayerPhase.PARKED) {
            busy += player.uniqueId
            recoverOrigin(player, previous)
            return
        }
        val selected = realm(owner)
        if (selected == null) {
            message(player, "campaign-control.full")
            rejectArrival(player, originServer)
            return
        }
        busy += player.uniqueId
        playerOperations += player.uniqueId
        admissions[player.uniqueId] = selected
        selected.enterLocal(player, originServer, previous)
    }

    private fun enterLocal(player: Player, originServer: String, previous: ApocalypsePlayerRecord?) {
        val id = player.uniqueId
        fun allowed() = id !in cancelledAdmissions && id !in travelCommands &&
            (campaignOwner == null || campaignsReady() && admitCampaign(player, campaignOwner))
        val selectedExpedition = if (previous?.campaignOwner == campaignOwner?.toString())
            CompletableFuture.completedFuture(previous?.expedition)
        else work.compute {
            val store = requireNotNull(storage)
            previous?.expedition?.let { store.saveExpedition(id, previous.campaignOwner?.let(UUID::fromString), it) }
            store.loadExpedition(id, campaignOwner)
        }
        val available = if (ready) CompletableFuture.completedFuture(Unit) else loaded
        var savingOrigin = false
        available.thenCombine(selectedExpedition) { _, saved -> saved }.thenCompose { saved -> work.onMain {
            check(ready && currentPlayer(player) && !player.isDead && !occupied(id) && allowed())
            val expedition = normalizeExpedition(saved)
            val position = expedition?.let { PaperPlayerStateCodec().decode(it).location }
            val targetX = position?.x?.let { floor(it).toInt() } ?: layout.spawn.x
            val targetZ = position?.z?.let { floor(it).toInt() } ?: layout.spawn.z
            requireNotNull(world).getChunkAtAsync(targetX shr 4, targetZ shr 4, true).thenApply { expedition }
        }.thenCompose { it } }.thenCompose { expedition ->
            work.onMain {
                check(ready && currentPlayer(player) && !player.isDead && !occupied(id) && allowed() && players[id] == previous)
                val target = requireNotNull(world)
                val record = ApocalypsePlayerRecord(player.uniqueId.toString(), originServer, ApocalypsePlayerPhase.ACTIVE,
                    playerStates.captureEnvelope(player, System.currentTimeMillis()), expedition,
                    nativeSession = UUID.randomUUID().toString(), campaignOwner = campaignOwner?.toString())
                savingOrigin = true
                savePlayer(record).thenCompose { work.onMain {
                    check(ready && currentPlayer(player) && !player.isDead && !occupied(id) && allowed())
                    moving += player.uniqueId
                    try {
                        if (record.expedition != null) playerStates.restoreAndVerify(player, record.expedition, target) { p, at -> p.teleport(at) }
                        else {
                            check(player.teleport(location(layout.spawn)))
                            // CW's active Starter Kit: fire axe (42 wear), bread9, vaccine6, boots, mask, binoculars.
                            val axe = ItemStack.of(Material.IRON_AXE).also { item -> item.editMeta(org.bukkit.inventory.meta.Damageable::class.java) { it.damage = 42 } }
                            PaperPlayerLoadout.replace(player, mapOf(
                                0 to axe,
                                1 to ItemStack.of(Material.BREAD, 9),
                                2 to vaccine().asQuantity(6),
                                3 to ItemStack.of(Material.SPYGLASS),
                            ))
                            if (!player.itemOnCursor.isEmpty) player.setItemOnCursor(null)
                            player.gameMode = GameMode.SURVIVAL; player.allowFlight = false
                            player.health = player.getAttribute(Attribute.MAX_HEALTH)!!.value
                            player.foodLevel = 20; player.saturation = 5f
                            player.level = 0; player.exp = 0f; player.totalExperience = 0
                            player.activePotionEffects.forEach { player.removePotionEffect(it.type) }
                            player.inventory.boots = ItemStack.of(Material.IRON_BOOTS)
                            player.inventory.helmet = ItemStack.of(Material.LEATHER_HELMET)
                        }
                        // Only a completely applied loadout receives a native admission marker.
                        player.persistentDataContainer.remove(adminVisit)
                        player.persistentDataContainer.set(nativeSession, PersistentDataType.STRING, requireNotNull(record.nativeSession))
                        constrainExpeditionFlight(player)
                        player.saveData()
                        players[player.uniqueId] = record
                        active += player.uniqueId
                        busy -= player.uniqueId
                        (parent ?: this).campaigns.values.forEach { it.guestReconnect.remove(id) }
                        campaignOwner?.let { onCampaignAdmitted(player, it) }
                        announceArrival(player)
                    } finally { moving -= player.uniqueId }
                } }
            }.thenCompose { it }
        }.whenComplete { _, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            playerOperations -= id
            admissions.remove(id, this)
            val cancelled = cancelledAdmissions.remove(id) || id in travelCommands
            if (failure == null && id in travelCommands) leave(player)
            if (failure != null) {
                if (!cancelled && allowed()) log("entry player=$id world=${options.world} originWrite=$savingOrigin", failure)
                if (!savingOrigin) {
                    busy -= player.uniqueId
                    if (!cancelled) message(player, if (allowed()) "unavailable" else "campaign-control.denied")
                    if (!performTravel(player)) rejectArrival(player, originServer)
                } else if (player.uniqueId in busy) {
                    if (!cancelled) message(player, "restore-pending")
                    retryRecovery(player, originServer)
                }
            }
        } }
    }

    private fun retireEntry(id: UUID, ticket: String) {
        network.cancelEntry(id, ticket).whenComplete { removed, failure ->
            if (failure != null) log("entry-cleanup player=$id", failure)
            else if (removed) plugin.logger.info("ArcEvents Apocalypse retired unused arrival player=$id")
        }
    }

    private fun cancelEntry(id: UUID): Boolean {
        val attempt = pendingEntries.remove(id) ?: return false
        attempt.cancelled = true
        playerOperations -= id
        busy -= id
        attempt.ticket?.let { retireEntry(id, it) }
        return true
    }

    private fun performTravel(player: Player): Boolean {
        val command = travelCommands.remove(player.uniqueId) ?: return false
        val dispatched = runCatching { player.performCommand(command) }.getOrElse { failure ->
            plugin.logger.log(Level.WARNING, "ArcEvents travel after expedition player=${player.uniqueId}", failure)
            false
        }
        if (!dispatched) message(player, "admin-teleport-failed")
        return true
    }

    private fun retryEntry(player: Player, ticket: String) {
        fun current() = currentPlayer(player) && pendingEntries[player.uniqueId]?.ticket == ticket
        tasks.runLater(100) {
            if (current()) network.retryEntry(player, ticket, ::current)
                .whenComplete { pending, failure -> work.onMain {
                    if (!current()) return@onMain
                    if (pending == false) pendingEntries.remove(player.uniqueId)
                    if (failure != null) { log("transfer-retry player=${player.uniqueId}", failure); message(player, "unavailable") }
                    else if (pending == true) retryEntry(player, ticket)
                } }
        }
    }

    fun leave(player: Player) = leave(player, null)

    private fun leave(player: Player, requestedTeleport: (() -> Boolean)?) {
        if (cancelEntry(player.uniqueId)) return
        if (parent == null) currentCampaignRuntime(player.uniqueId).takeIf { it !== this }?.let { return it.leave(player, requestedTeleport) }
        val record = players[player.uniqueId] ?: return
        if (record.phase == ApocalypsePlayerPhase.PARKED) {
            if (record.returnPending) attemptReturn(player, record)
            return
        }
        if (!isPlaying(player.uniqueId) || record.phase != ApocalypsePlayerPhase.ACTIVE || record.origin == null) return
        if (player.isDead || isBusy(player.uniqueId)) { message(player, "pending"); return }
        val exiting = try { returning(player, record) }
        catch (failure: Throwable) { log("leave-capture player=${player.uniqueId}", failure); message(player, "unavailable"); return }
        if (!busy.add(player.uniqueId)) return
        workbenchMenu.forget(player)
        playerOperations += player.uniqueId
        savePlayer(exiting).thenCompose { work.onMain { recoverOrigin(player, exiting, requestedTeleport) } }.whenComplete { _, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            playerOperations -= player.uniqueId
            if (failure != null) { log("leave player=${player.uniqueId}", failure); message(player, "restore-pending") }
        } }
    }

    private fun readAfterSaves(id: UUID, pending: CompletableFuture<Unit>?): CompletableFuture<ApocalypsePlayerRecord?> {
        val known = id in players
        return (pending ?: CompletableFuture.completedFuture(Unit)).handle { _, _ -> Unit }
            .thenCompose { work.compute {
                val record = requireNotNull(storage).load(id)
                // A missing archive is not a first visit. Never replace a known inventory with an empty one.
                require(!known || record != null) { "Missing apocalypse player journal" }
                record
            } }
    }

    private fun retryRecovery(player: Player, rejectedOrigin: String? = null) {
        if (!host) { message(player, "restore-pending"); return }
        if (!recoveryOperations.add(player.uniqueId)) return
        admissions.remove(player.uniqueId)
        val pending = playerSaves[player.uniqueId]
        readAfterSaves(player.uniqueId, pending).whenComplete { record, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            recoveryOperations -= player.uniqueId
            if (failure != null) { log("recovery-read player=${player.uniqueId}", failure); message(player, "restore-pending") }
            else {
                if (record == null) players.remove(player.uniqueId) else players[player.uniqueId] = record
                if (pending?.isDone == true) playerSaves.remove(player.uniqueId, pending)
                when (joinRecovery(player, record)) {
                    ApocalypseJoinRecovery.NONE -> {
                        busy -= player.uniqueId
                        if (performTravel(player)) return@onMain
                        if (record?.returnPending == true) attemptReturn(player, record)
                        else if (rejectedOrigin != null) rejectArrival(player, rejectedOrigin)
                    }
                    ApocalypseJoinRecovery.QUARANTINE -> message(player, "restore-pending")
                    ApocalypseJoinRecovery.ORIGIN -> recoverOrigin(player, requireNotNull(record))
                    ApocalypseJoinRecovery.SAVE_EXPEDITION -> saveAndRecover(player, requireNotNull(record))
                }
            }
        } }
    }

    private fun returning(player: Player, record: ApocalypsePlayerRecord) =
        record.copy(phase = ApocalypsePlayerPhase.RETURNING, expedition = captureExpedition(player))

    private fun saveAndRecover(player: Player, record: ApocalypsePlayerRecord, afterJoin: (() -> Unit)? = null) {
        if (player.isDead) return // onRespawn retries once native capture is safe.
        val exiting = try { returning(player, record) }
        catch (failure: Throwable) { log("recovery-capture player=${player.uniqueId}", failure); message(player, "restore-pending"); return }
        playerOperations += player.uniqueId
        savePlayer(exiting).whenComplete { _, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            playerOperations -= player.uniqueId
            if (failure != null) { log("recovery-save player=${player.uniqueId}", failure); message(player, "restore-pending") }
            else recoverOrigin(player, exiting, afterJoin = afterJoin)
        } }
    }

    private fun recoveryOrigin(envelope: PaperPlayerStateEnvelope): PaperPlayerStateSnapshot {
        val snapshot = PaperPlayerStateCodec().decode(envelope)
        val settings = config()
        if (!host || settings.playerStateMode != PlayerStateMode.DISPOSABLE) return snapshot

        // Old host receipts can point inside a released match. Only adjust the verified restore target,
        // leaving the durable origin intact for any replay after a failed native save.
        fun inArena(world: String, x: Double, y: Double, z: Double) =
            settings.arenas.any { it.enabled && it.bounds?.contains(world, x, y, z) == true } ||
                settings.retiredZombiesWorld == world
        val at = snapshot.location
        val worldName = plugin.server.getWorld(at.worldId)?.name ?: at.worldName
        if (!inArena(worldName, at.x, at.y, at.z)) return snapshot

        val lobby = requireNotNull(settings.lobbyWorld?.let { plugin.server.getWorld(it) }) { "Lobby world is not loaded" }
        val spawn = lobby.spawnLocation
        check(lobby.name != (parent ?: this).options.world && !lobby.name.startsWith(CAMPAIGN_WORLD_PREFIX) &&
            !inArena(lobby.name, spawn.x, spawn.y, spawn.z)) { "Lobby spawn is inside an event" }
        return snapshot.copy(location = PaperLocationSnapshot(lobby.uid, lobby.name,
            spawn.x, spawn.y, spawn.z, spawn.yaw, spawn.pitch), fallDistance = 0f)
    }

    private fun recoverOrigin(player: Player, record: ApocalypsePlayerRecord, requestedTeleport: (() -> Boolean)? = null,
        afterJoin: (() -> Unit)? = null) {
        if (!currentPlayer(player)) return
        if (!recoveryOperations.add(player.uniqueId)) return
        if (!player.isOnline || player.isDead) {
            recoveryOperations -= player.uniqueId
            return
        }
        moving += player.uniqueId
        try {
            player.getAttribute(Attribute.MOVEMENT_SPEED)?.removeModifier(infectionSpeed)
            playerStates.restoreAndVerify(player, recoveryOrigin(requireNotNull(record.origin)))
            player.persistentDataContainer.remove(nativeSession)
            // Joining from a staff visit captures the normal inventory at its location in this world.
            if (player.world.name == (parent ?: this).options.world && player.hasPermission("arcevents.admin"))
                player.persistentDataContainer.set(adminVisit, PersistentDataType.STRING, player.world.uid.toString())
            player.saveData()
            leaveRoster(player.uniqueId)
            guideSnapshots.remove(player.uniqueId)
            pendingGuideOpen.remove(player.uniqueId)
            trackedGuides.remove(player.uniqueId)
            automaticGuides.remove(player.uniqueId)
            compasses.remove(player.uniqueId)?.close()
            // Retain the root envelope after return: native saveData has no disk acknowledgement.
            // A stale native expedition marker on a later login can replay this exact origin.
            val parked = record.copy(phase = ApocalypsePlayerPhase.PARKED, returnTicket = null,
                returnPending = player.uniqueId !in travelCommands && afterJoin == null && requestedTeleport == null &&
                    config().network.returnToOrigin && record.originServer != config().serverId)
            fun acknowledge(saved: ApocalypsePlayerRecord) {
                savePlayer(saved).thenCompose { work.onMain {
                    if (!currentPlayer(player)) return@onMain
                    // Travel may arrive while the normal return receipt is still on the worker.
                    if (saved.returnPending && player.uniqueId in travelCommands) {
                        acknowledge(saved.copy(returnPending = false))
                        return@onMain
                    }
                    busy -= player.uniqueId
                    recoveryOperations -= player.uniqueId
                    message(player, "returned")
                    if (performTravel(player)) return@onMain
                    if (afterJoin != null) afterJoin()
                    else if (requestedTeleport == null) attemptReturn(player, saved)
                    else {
                        val moved = runCatching(requestedTeleport).getOrElse { failure ->
                            plugin.logger.log(Level.WARNING, "ArcEvents teleport after expedition player=${player.uniqueId}", failure)
                            false
                        }
                        if (!moved) message(player, "admin-teleport-failed")
                    }
                } }.whenComplete { _, failure -> if (failure != null) work.onMain {
                    if (!currentPlayer(player)) return@onMain
                    recoveryOperations -= player.uniqueId
                    log("return-ack player=${player.uniqueId}", failure); message(player, "restore-pending")
                } }
            }
            acknowledge(parked)
        } catch (failure: Throwable) {
            recoveryOperations -= player.uniqueId
            log("restore player=${player.uniqueId}", failure); message(player, "restore-pending")
        } finally { moving -= player.uniqueId }
    }

    private fun reconcileJoin(player: Player) {
        if (!currentPlayer(player)) return
        if (player.isDead && player.uniqueId in busy) {
            joining -= player.uniqueId
            return
        }
        network.arrival(player.uniqueId) { currentPlayer(player) }.whenComplete { arrival, failure -> work.onMain {
            if (!currentPlayer(player)) return@onMain
            if (failure != null) log("arrival player=${player.uniqueId}", failure)
            if (!player.isOnline) return@onMain
            // A disconnect can race an accepted craft's worker write. Wait for that generation,
            // then read the journal: a failed/unknown write must not resume stale in-memory items.
            val pending = playerSaves[player.uniqueId]
            readAfterSaves(player.uniqueId, pending)
                .whenComplete { record, readFailure -> work.onMain join@ {
                    if (!opened || !player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player) return@join
                    if (readFailure != null) {
                        joining -= player.uniqueId
                        busy += player.uniqueId
                        log("arrival-journal player=${player.uniqueId}", readFailure)
                        message(player, "restore-pending")
                        return@join
                    }
                    if (record == null) players.remove(player.uniqueId) else players[player.uniqueId] = record
                    if (pending?.isDone == true) playerSaves.remove(player.uniqueId, pending)
                    joining -= player.uniqueId
                    val requested = arrival.takeIf { !cancelledAdmissions.remove(player.uniqueId) && failure == null }
                    // Finish any interrupted inventory swap before admitting a new activity. An
                    // old expedition, even with a matching native marker, is never an entry request.
                    val released = {
                        if (requested != null) enterDestination(player, requested.destination, requested.origin)
                        else onInventoryReleased(player)
                    }
                    when (joinRecovery(player, record)) {
                        ApocalypseJoinRecovery.SAVE_EXPEDITION -> {
                            busy += player.uniqueId
                            saveAndRecover(player, requireNotNull(record), released)
                        }
                        ApocalypseJoinRecovery.ORIGIN -> {
                            busy += player.uniqueId
                            recoverOrigin(player, requireNotNull(record), afterJoin = released)
                        }
                        ApocalypseJoinRecovery.QUARANTINE -> { busy += player.uniqueId; message(player, "restore-pending") }
                        ApocalypseJoinRecovery.NONE -> {
                            val blocked = busy.remove(player.uniqueId)
                            if (record?.returnPending == true) {
                                cancelReturn(player, record) { if (requested != null || blocked) released() }
                            } else if (!performTravel(player) && (requested != null || blocked)) released()
                        }
                    }
                } }
        } }
    }

    private fun ownsNativeInventory(player: Player, record: ApocalypsePlayerRecord): Boolean =
        record.nativeSession != null && player.persistentDataContainer.get(nativeSession, PersistentDataType.STRING) == record.nativeSession

    private fun pendingApocalypseInventory(player: Player): Boolean =
        players[player.uniqueId]?.phase?.let { it != ApocalypsePlayerPhase.PARKED } == true ||
            playerSaves[player.uniqueId]?.let { !it.isDone || it.isCompletedExceptionally } == true ||
            player.persistentDataContainer.has(nativeSession) || unmarkedExpeditionWorld(player)

    private fun unmarkedExpeditionWorld(player: Player): Boolean {
        if (!host) return false
        if (player.world.name.startsWith(CAMPAIGN_WORLD_PREFIX)) return true
        if (player.world.name != (parent ?: this).options.world) return false
        val data = player.persistentDataContainer
        return !data.has(adminVisit, PersistentDataType.STRING) || data.get(adminVisit, PersistentDataType.STRING) != player.world.uid.toString() ||
            !player.hasPermission("arcevents.admin") || data.has(nativeSession)
    }

    private fun canVisit(player: Player, destination: Location? = null): Boolean = campaignOwner == null && resetTarget == null &&
        destination?.world?.name?.startsWith(CAMPAIGN_WORLD_PREFIX) != true && player.hasPermission("arcevents.admin") &&
        !isPlaying(player.uniqueId) && !isBusy(player.uniqueId) && player.uniqueId !in joining &&
        players[player.uniqueId]?.returnPending != true && !pendingApocalypseInventory(player) &&
        // An arcade recovery still owns its escrow when it teleports back to the staff visit it captured.
        (!occupied(player.uniqueId) || destination != null && internalTeleport(player.uniqueId, destination))

    private fun currentPlayer(player: Player): Boolean = opened && plugin.server.getPlayer(player.uniqueId) === player && player.isOnline

    private fun joinRecovery(player: Player, record: ApocalypsePlayerRecord?) = apocalypseJoinRecovery(
        record?.phase, record?.origin != null, record?.nativeSession,
        player.persistentDataContainer.get(nativeSession, PersistentDataType.STRING), unmarkedExpeditionWorld(player))

    private fun captureExpedition(player: Player): PaperPlayerStateEnvelope {
        val snapshot = playerStates.capture(player, System.currentTimeMillis())
        val root = parent ?: this
        val record = players[player.uniqueId]
        val owner = record?.campaignOwner?.let(UUID::fromString)
        val name = owner?.let(::campaignWorldName) ?: root.options.world
        val codec = PaperPlayerStateCodec()
        if (snapshot.location.worldName == name) return codec.encode(snapshot)
        // Paper can place a reconnect in the default world while its campaign is unloaded. Keep the
        // native inventory and the last position from this campaign across a recovery or denied guest resume.
        val saved = record?.expedition?.let { codec.decode(it).location }?.takeIf { it.worldName == name }
        val target = if (owner == null) root.world else root.campaigns[owner]?.world
        val corrected = saved ?: target?.let { PaperLocationSnapshot(it.uid, it.name, layout.spawn.x + .5,
            layout.spawn.y.toDouble(), layout.spawn.z + .5, 180f, 0f) }
        return codec.encode(if (corrected == null) snapshot else snapshot.copy(location = corrected, fallDistance = 0f))
    }

    private fun isInStarter(player: Player): Boolean {
        val position = player.location
        val point = ApocalypsePoint(position.blockX, position.blockY, position.blockZ)
        val original = layout as? ApocalypseOriginalLayout
        val pieces = original?.structure(original.starter)?.pieces
        return if (pieces.isNullOrEmpty()) point == layout.spawn else
            point.y < pieces.first().bounds.minY && pieces.any { it.bounds.contains(point.x, point.y, point.z) }
    }

    private fun announceArrival(player: Player) {
        giveGuide(player)
        val supplies = starterSupplyRoutes(player, availableStarterSupplies())
        guide.entryNotice(player, isInStarter(player) && supplies.any(GuideRoute::unopenedSupply))
        if (isInStarter(player)) objectives?.arrival(player)
        updateNavigation(player, supplies)
    }

    private fun constrainExpeditionFlight(player: Player) {
        if (!player.hasPermission("arcevents.admin") && player.gameMode == GameMode.SURVIVAL) {
            player.isFlying = false
            player.allowFlight = false
        }
    }

    private fun rejectArrival(player: Player, origin: String) {
        if (!host || origin == config().serverId || players[player.uniqueId]?.phase?.let { it != ApocalypsePlayerPhase.PARKED } == true) return
        val record = (players[player.uniqueId] ?: ApocalypsePlayerRecord(player.uniqueId.toString(), origin,
            ApocalypsePlayerPhase.PARKED, null, null)).copy(originServer = origin, returnPending = config().network.returnToOrigin, returnTicket = null)
        savePlayer(record).thenCompose { work.onMain { attemptReturn(player, record) } }.exceptionally {
            log("arrival-return", it); null
        }
    }

    /** A leave request belongs to this connection. Retry once, then release a stranded player. */
    private fun attemptReturn(player: Player, record: ApocalypsePlayerRecord) {
        if (parent != null) return parent.attemptReturn(player, record)
        val id = player.uniqueId
        if (!record.returnPending || !currentPlayer(player) || players[id] != record) return
        val window = Any()
        if (returnWindows.putIfAbsent(id, window) != null) return
        reconcileReturn(id, record, player)
        tasks.runLater(100) {
            if (returnWindows[id] === window && currentPlayer(player)) players[id]?.let { reconcileReturn(id, it, player) }
        }
        tasks.runLater(200) {
            if (returnWindows.remove(id, window) && currentPlayer(player)) {
                players[id]?.takeIf { it.returnPending }?.let {
                    plugin.logger.warning("ArcEvents Apocalypse return timed out player=$id origin=${it.originServer}")
                    cancelReturn(player, it)
                }
            }
        }
    }

    private fun retireReturn(id: UUID, origin: String, nonce: String) {
        network.cancelReturn(id, origin, nonce).whenComplete { _, failure ->
            if (failure != null) log("return-cleanup player=$id", failure)
        }
    }

    /** Fence any outstanding Redis handoff before a new travel command can take effect. */
    private fun cancelReturn(player: Player, record: ApocalypsePlayerRecord, after: () -> Unit = {}) {
        val id = player.uniqueId
        returnWindows.remove(id)
        val operation = returnOperations.remove(id)?.also { it.cancelled = true }
        val nonce = operation?.nonce ?: record.returnTicket
        busy += id
        recoveryOperations += id
        savePlayer(record.copy(returnPending = false, returnTicket = null)).whenComplete { _, failure -> work.onMain {
            if (nonce != null) retireReturn(id, record.originServer, nonce)
            if (failure != null) log("cancel-return player=$id", failure)
            if (!currentPlayer(player)) return@onMain
            recoveryOperations -= id
            if (failure != null) { message(player, "restore-pending"); return@onMain }
            busy -= id
            if (!performTravel(player)) after()
        } }
    }

    private fun reconcileReturn(id: UUID, record: ApocalypsePlayerRecord, player: Player?) {
        fun idle(): Boolean = (if (player == null) plugin.server.getPlayer(id) == null else currentPlayer(player)) &&
            id !in joining && id !in busy && !isPlaying(id) && !occupied(id)
        if (!record.returnPending || players[id] != record || !idle() || player == null && record.returnTicket == null) return
        val attempt = ReturnOperation(record.returnTicket)
        if (returnOperations.putIfAbsent(id, attempt) != null) return
        val armed = if (record.returnTicket != null || !config().network.returnToOrigin) CompletableFuture.completedFuture(record)
        else network.prepareReturn(id, record.originServer).thenCompose { nonce -> work.onMain {
            if (returnOperations[id] !== attempt || players[id] != record || !idle()) {
                retireReturn(id, record.originServer, nonce)
                throw java.util.concurrent.CancellationException("Return superseded")
            }
            attempt.nonce = nonce
            val next = record.copy(returnTicket = nonce)
            savePlayer(next).thenApply { next }
        }.thenCompose { it } }
        armed.thenCompose { next ->
            val receipt = next.returnTicket
            val pending = if (receipt == null || !config().network.returnToOrigin) CompletableFuture.completedFuture(false)
                else network.returnPending(id, next.originServer, receipt)
            pending.thenCompose { awaiting -> work.onMain {
                if (returnOperations[id] !== attempt || players[id] != next || !idle()) {
                    // A concurrent receipt check may have re-armed a missing Redis value.
                    if (attempt.cancelled && receipt != null) retireReturn(id, next.originServer, receipt)
                    return@onMain CompletableFuture.completedFuture(Unit)
                }
                if (awaiting) {
                    if (player != null) returnToOrigin(player, next.originServer)
                    CompletableFuture.completedFuture(Unit)
                } else savePlayer(next.copy(returnPending = false, returnTicket = null)).thenCompose {
                    returnWindows.remove(id)
                    if (receipt == null) CompletableFuture.completedFuture(Unit)
                    else network.clearAcknowledgedReturn(id, next.originServer, receipt).thenApply { Unit }
                }
            }.thenCompose { it } }
        }.whenComplete { _, failure -> work.onMain {
            if (returnOperations.remove(id, attempt) && failure != null) log("return-route player=$id", failure)
        } }
    }

    private fun acknowledgeReturn(player: Player) {
        val id = player.uniqueId
        val attempt = ReturnOperation()
        if (returnOperations.putIfAbsent(id, attempt) != null) return
        network.acknowledgeReturn(id) { currentPlayer(player) }.whenComplete { _, failure -> work.onMain {
            if (!returnOperations.remove(id, attempt) || !currentPlayer(player)) return@onMain
            if (failure == null) unacknowledgedJoins -= id
            else if (unacknowledgedJoins.add(id)) log("return-arrival player=$id", failure)
        } }
    }

    private fun savePlayer(record: ApocalypsePlayerRecord): CompletableFuture<Unit> {
        val id = UUID.fromString(record.playerId)
        val saved = (playerSaves[id] ?: CompletableFuture.completedFuture(Unit)).handle { _, _ -> Unit }
            .thenCompose { work.compute { requireNotNull(storage).save(record); Unit } }
            .thenCompose { work.onMain {
                (parent ?: this).playerRevision++
                players[id] = record.takeIf { it.requiredOffline() || plugin.server.getPlayer(id) != null }
                if (record.returnTicket == null) returnReceipts.remove(id) else returnReceipts.add(id)
                Unit
            } }
        playerSaves[id] = saved
        // Failed writes must continue to fence the native inventory until a journal reread.
        saved.thenRun { work.onMain { playerSaves.remove(id, saved) } }
        return saved
    }

    private fun checkpoint(after: () -> Unit = {}) {
        if (!opened) return
        if (checkpointPending) { checkpointQueued = true; return }
        checkpointPending = true
        val snapshot = state.copy(infections = state.infections.toMap(), switches = state.switches.toSet(),
            spawners = state.spawners.toMap(), hordes = state.hordes.toMap(), looted = state.looted.toSet())
        saving = checkpointWrites.commit { requireNotNull(journal).commit("world", snapshot); Unit }
        saving.whenComplete { _, failure -> work.onMain {
            checkpointPending = false
            if (opened && failure == null) {
                committedSwitches = snapshot.switches
                committedObjectives = snapshot.objectives ?: ApocalypseObjectivesState()
                committedSpawns = desiredSpawns(snapshot).keys
                try { after() }
                finally { if (checkpointQueued) { checkpointQueued = false; checkpoint() } }
            }
        } }
    }

    private fun tick(canOpen: Boolean = true) {
        if (openingWorld && sourceLayout?.isDone == true) {
            val preparation = worldPreparation ?: run {
                val root = plugin.dataFolder.toPath()
                val worlds = ArenaWorldPaths.from(plugin.server)
                work.compute { prepareWorld(root, worlds) }.also { worldPreparation = it }
            }
            if (!preparation.isDone || !canOpen) return
            openingWorld = false
            worldPreparation = null
            runCatching { openWorld(preparation.join()) }
                .onSuccess { loaded.complete(Unit) }
                .onFailure { worldOpenFailed = true; loaded.completeExceptionally(it); log("world-start world=${options.world}", it) }
        }
        if (!ready || !host) return
        step++
        active.forEach { id ->
            val player = plugin.server.getPlayer(id)
            if (player == null || id in busy || player.isDead || player.world != world) {
                compasses.remove(id)?.close()
            } else {
                compasses.getOrPut(id) { ApocalypseCompass(player) }.refresh(guideSnapshots[id])
            }
        }
        repeat(minOf(2, pendingChunks.size)) { prepareChunk(pendingChunks.removeFirst()) }
        repeat(8) {
            val job = pendingSourceTiles.firstOrNull() ?: return@repeat
            if (!job.chunk.isLoaded) { pendingSourceTiles.removeFirst(); return@repeat }
            if (job.entries.hasNext()) runCatching { applyApocalypseSourceTile(job.chunk.world, job.entries.next()) }.onFailure {
                sourceTileFailures++; log("source-tile", it)
            }
            else {
                job.chunk.persistentDataContainer.set(sourceTilesDone, PersistentDataType.BYTE, 1)
                pendingSourceTiles.removeFirst()
            }
        }
        atmosphere.tickRepairs()
        sourceShapes.tick()
        if (step % 25L == 0L) tickStructures(active.mapNotNull(plugin.server::getPlayer).filter { it.world == world && !it.isDead })
        if (step % 20L != 0L) return
        val viewers = active.mapNotNull(plugin.server::getPlayer).filter { it.world == world && !it.isDead }
        val survivors = viewers.filter { it.uniqueId !in busy }
        objectives?.tick(survivors)
        workbenchDisplays?.refresh(viewers)
        actors.entries.removeIf { (_, id) -> plugin.server.getEntity(id)?.isValid != true }
        if (survivors.isEmpty()) return
        state = state.copy(survival = state.survival.copy(worldTick = state.survival.worldTick + 20))
        world!!.time = state.survival.worldTick % 24000
        val availableSupplies = availableStarterSupplies()
        var hordeChanged = false
        var soundSiren = false
        survivors.forEach { player ->
            val supplies = starterSupplyRoutes(player, availableSupplies)
            updateNavigation(player, supplies)
            atmosphere.show(player, layout, step, supplies.filter(GuideRoute::unopenedSupply).map(GuideRoute::point))
            val key = player.uniqueId.toString()
            val nearby = survivors.count { other -> other != player && state.hordes[other.uniqueId.toString()]?.horde != null &&
                other.location.distanceSquared(player.location) <= 625 }
            val transition = rules.advance(state.hordes[key] ?: ApocalypseSurvivalState(), state.survival.worldTick,
                actors.keys.count { it.startsWith("$key/") }, random, nearbyHordePlayers = nearby)
            state = state.copy(hordes = state.hordes + (key to transition.state))
            if (transition.hordeStarted) {
                message(player, "horde")
                if (committedObjectives.sirenDay == transition.state.horde?.day) message(player, "objectives.siren-sounding")
            }
            if (committedObjectives.sirenDay == transition.state.horde?.day && (transition.hordeStarted || transition.spawns.isNotEmpty()))
                soundSiren = true
            hordeChanged = hordeChanged || transition.spawns.isNotEmpty() || transition.hordeStarted || transition.hordeFinished
        }
        if (soundSiren) objectives?.soundSiren()
        if (hordeChanged) checkpoint()
        val warehouseDefender = if (committedObjectives.sirenDay > 0) objectives?.sirenDefender(survivors) else null
        if (!checkpointPending) desiredSpawns(state).asSequence().filter { (token, _) -> token in committedSpawns && token !in actors }
            .mapNotNull { (token, spawn) ->
                if (committedObjectives.diverted(token)) warehouseDefender?.let { Triple(spawn.copy(id = token), it, null) }
                else if (token.contains('/')) survivors.firstOrNull { token.startsWith("${it.uniqueId}/") }
                    ?.let { Triple(spawn.copy(id = token), it, null) }
                else {
                    val marker = chunkMarkers.values.asSequence().flatten()
                        .firstOrNull { token.startsWith("${markerId(it)}:bunker:") } ?: return@mapNotNull null
                    survivors.firstOrNull { abs(it.location.x - marker.x) <= 35 && abs(it.location.y - marker.y) <= 35 && abs(it.location.z - marker.z) <= 35 }
                        ?.let { Triple(spawn.copy(id = token), it, marker) }
                }
            }.take(4).forEach { (spawn, player, marker) -> spawnEnemy(spawn, player, marker) }
        spawnNatural(survivors)
        survivors.forEach { player ->
            val key = player.uniqueId.toString()
            val infection = rules.advanceInfection(state.infections[key] ?: ApocalypseInfectionState(), state.survival.worldTick)
            state = state.copy(infections = state.infections + (key to infection))
            infectionEffects(player, infection)
        }
        tickActors(survivors)
        if (step % 600L == 0L) checkpoint()
    }

    private fun spawnNatural(survivors: List<Player>) {
        val time = state.survival.worldTick % 24000
        val eligible = rules.naturalSpawnRules(state.survival.worldTick).filter { time in it.minimumTime until it.maximumTime }
        if (eligible.isEmpty()) return
        val live = actors.mapNotNull { (token, id) ->
            val mob = plugin.server.getEntity(id) as? Zombie ?: return@mapNotNull null
            val source = mob.persistentDataContainer.get(actorSource, PersistentDataType.STRING) ?: return@mapNotNull null
            ApocalypseSpawnActor(token, source, mob)
        }.toMutableList()
        val population = ApocalypseAmbientPopulation(survivors, live, random)
        val probes = ApocalypseSpawnProbeBudget(eligible.maxOf { it.attempts }, survivors.size * eligible.size)
        for (rule in eligible.shuffled(random)) {
            if (probes.remaining == 0) break
            population.spawn(rule, options.maximumEnemies, { player, cost ->
                safeSpawn(player, null, rule, cost, probes)
            }) { source, player, at ->
                val spawn = ApocalypseZombieSpawn("ambient:${UUID.randomUUID()}", ApocalypseSurvivalReference.variant(source),
                    boss = source == "mutantmonsters:mutant_zombie", sourceEntityId = source)
                spawnEnemy(spawn, player, null, at)?.let { ApocalypseSpawnActor(spawn.id, source, it) }
            }
        }
    }

    private fun desiredSpawns(snapshot: ApocalypseCheckpoint): Map<String, ApocalypseZombieSpawn> = buildMap {
        snapshot.hordes.forEach { (player, survival) -> survival.horde?.active.orEmpty().forEach { put("$player/${it.id}", it) } }
        snapshot.spawners.values.forEach { spawner -> spawner.active.forEach { put(it.id, it) } }
    }

    private fun spawnEnemy(requested: ApocalypseZombieSpawn, target: Player, marker: ApocalypseMarker?, preparedAt: Location? = null): Zombie? {
        val profile = marker?.kind?.name?.removeSuffix("_SPAWNER")?.lowercase()?.let { id ->
            ApocalypseSurvivalReference.structureZombies.values.firstOrNull { it.id == id }
        }
        val spawn = profile?.spawn(requested.id) ?: requested
        if (actors.size >= options.maximumEnemies || spawn.id in actors) return null
        val at = if (committedObjectives.diverted(spawn.id)) objectives?.sirenSpawn(spawn.id) ?: return null
            else preparedAt ?: safeSpawn(target, marker) ?: return null
        val stats = rules.stats(spawn, rules.dayAt(state.survival.worldTick))
        val mob = world!!.spawn(at, Zombie::class.java) {
            it.persistentDataContainer.set(actorId, PersistentDataType.STRING, spawn.id)
            it.persistentDataContainer.set(actorVariant, PersistentDataType.STRING, spawn.variant.name)
            it.persistentDataContainer.set(actorSource, PersistentDataType.STRING, spawn.sourceEntityId)
            it.persistentDataContainer.set(actorProfile, PersistentDataType.STRING, spawn.profile)
            if (spawn.id.startsWith("ambient:")) it.isPersistent = false
            it.setAdult(); it.setShouldBurnInDay(false); it.setCanBreakDoors(true)
            it.setRemoveWhenFarAway(false); it.canPickupItems = false
            it.getAttribute(Attribute.MAX_HEALTH)?.baseValue = stats.health
            it.health = stats.initialHealth
            it.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = stats.damage
            it.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = stats.speed
            it.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = stats.followRange
            it.getAttribute(Attribute.ARMOR)?.baseValue = stats.armor
            it.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = stats.knockbackResistance
            if (spawn.variant.name == "CRAWLER") { it.setBaby(); it.getAttribute(Attribute.SCALE)?.baseValue = .7 }
            if (spawn.variant.name in setOf("BRUTE", "MUTANT") || spawn.boss) it.getAttribute(Attribute.SCALE)?.baseValue = if (spawn.boss) 2.0 else 1.4
            if (profile != null) equipApocalypseStructureZombie(it, profile)
            it.target = target
        }
        installGoal(mob, spawn, stats)
        actors[spawn.id] = mob.uniqueId
        return mob
    }

    private fun safeSpawn(
        player: Player, marker: ApocalypseMarker?, natural: ApocalypseNaturalSpawnRule? = null,
        cost: ((Location) -> Int?)? = null, probes: ApocalypseSpawnProbeBudget? = null,
    ): Location? {
        val target = world ?: return null
        val origin = player.location
        var best: Location? = null
        var bestCost = Int.MAX_VALUE
        var samples = 0
        val attempts = natural?.attempts ?: 32
        repeat(minOf(attempts, probes?.perSearch ?: attempts)) { attempt ->
            if (probes != null && !probes.take()) return best
            val angle = random.nextDouble(0.0, PI * 2)
            val radius = if (marker != null) random.nextInt(2, 7) else if (natural != null)
                random.nextInt(natural.minimumDistance, natural.maximumDistance + 1) else 75
            val x = (marker?.x ?: origin.blockX) + (cos(angle) * radius).roundToInt()
            val z = (marker?.z ?: origin.blockZ) + (sin(angle) * radius).roundToInt()
            if (!target.isChunkLoaded(x shr 4, z shr 4)) return@repeat
            if (natural != null && target.getChunkAt(x shr 4, z shr 4).loadLevel != Chunk.LoadLevel.ENTITY_TICKING) return@repeat
            val top = if (marker == null) target.getHighestBlockYAt(x, z) else marker.y
            val y = marker?.y ?: natural?.probeHeight(attempt, origin.blockY, top, random) ?: (top + 1)
            for (dy in SPAWN_HEIGHT_OFFSETS) {
                if (y + dy !in target.minHeight + 1 until target.maxHeight - 1) continue
                val feet = target.getBlockAt(x, y + dy, z)
                if (!canSpawnApocalypseZombieAt(feet)) continue
                if (natural != null && (abs(y + dy - origin.blockY) > natural.maximumVerticalDistance ||
                    !natural.matches(state.survival.worldTick % 24000, feet.lightFromBlocks.toInt(),
                        top < y + dy, top >= y + dy))) continue
                val at = Location(target, x + .5, (y + dy).toDouble(), z + .5)
                if (cost == null) return at
                val score = cost(at) ?: continue
                if (score < bestCost) { best = at; bestCost = score }
                if (score == 0 || ++samples == 4) return best
                break
            }
        }
        return best
    }

    private fun tickActors(survivors: List<Player>) {
        val warehouseDefender = if (committedObjectives.sirenDay > 0) objectives?.sirenDefender(survivors) else null
        actors.toList().forEach { (token, id) ->
            val mob = plugin.server.getEntity(id) as? Zombie ?: return@forEach
            if (mob.world !== world) return@forEach
            val target = if (committedObjectives.diverted(token)) warehouseDefender ?: run {
                actors.remove(token)
                mob.remove()
                return@forEach
            } else objectives?.engineDefender(mob.location, survivors)
                ?: survivors.minByOrNull { it.location.distanceSquared(mob.location) } ?: return@forEach
            if (target.location.distanceSquared(mob.location) > APOCALYPSE_ACTOR_RANGE * APOCALYPSE_ACTOR_RANGE) {
                if (token.startsWith("ambient:")) { actors.remove(token); mob.remove() }
                return@forEach
            }
            mob.target = target
        }
    }

    private fun infectionEffects(player: Player, state: ApocalypseInfectionState) {
        if (state.expired) { player.health = 0.0; return }
        player.exhaustion += (rules.infectionExhaustionPerTick(state) * 20).toFloat()
        player.getAttribute(Attribute.MOVEMENT_SPEED)?.let { speed ->
            speed.removeModifier(infectionSpeed)
            val amount = rules.infectionMovementMultiplier(state) - 1.0
            if (amount != 0.0) speed.addTransientModifier(AttributeModifier(infectionSpeed, amount, AttributeModifier.Operation.ADD_SCALAR))
        }
    }

    private fun prepareChunk(chunk: Chunk) {
        if (!chunk.isLoaded || chunk.world != world) return
        val layout = layout
        if (layout is ApocalypseOriginalLayout) {
            atmosphere.prepare(chunk, layout)
            sourceShapes.prepare(chunk, layout)
            sourceMining.prepare(chunk, layout)
        }
        val markers = layout.markersInChunk(chunk.x, chunk.z)
        chunkMarkers[chunk.chunkKey] = markers
        if (layout is ApocalypseOriginalLayout && !chunk.persistentDataContainer.has(sourceTilesDone)) {
            val entries = layout.blockEntitiesInChunk(chunk.x, chunk.z)
            if (entries.isEmpty()) chunk.persistentDataContainer.set(sourceTilesDone, PersistentDataType.BYTE, 1)
            else if (pendingSourceTiles.none { it.chunk.chunkKey == chunk.chunkKey }) pendingSourceTiles.addLast(SourceTileJob(chunk, entries.iterator()))
        }
        markers.forEach { marker ->
            val block = chunk.world.getBlockAt(marker.x, marker.y, marker.z)
            if (marker.kind.name in setOf("FORCEFIELD", "SECURITY") && fieldDisabled(marker) ||
                marker.kind == ApocalypseMarkerKind.POWER && markerId(marker) in committedSwitches)
                block.setType(Material.AIR, false)
            if (marker.kind.name.endsWith("_SPAWNER") && state.spawners[markerId(marker)]?.removed == true)
                block.setType(Material.AIR, false)
        }
        chunk.entities.filterIsInstance<Zombie>().forEach { zombie ->
            val token = zombie.persistentDataContainer.get(actorId, PersistentDataType.STRING) ?: return@forEach
            val registered = actors[token] == zombie.uniqueId
            val ambient = token.startsWith("ambient:")
            if (ambient && !retainLoadedAmbient(zombie, registered)) return@forEach
            if (registered) return@forEach
            if (token in actors || !ambient && (actors.size >= options.maximumEnemies || token !in desiredSpawns(state))) {
                zombie.remove(); return@forEach
            }
            val variant = zombie.persistentDataContainer.get(actorVariant, PersistentDataType.STRING)
                ?.let { runCatching { ApocalypseZombieVariant.valueOf(it) }.getOrNull() } ?: return@forEach
            val source = zombie.persistentDataContainer.get(actorSource, PersistentDataType.STRING) ?: return@forEach
            val spawn = ApocalypseZombieSpawn(token, variant, sourceEntityId = source,
                boss = source == "mutantmonsters:mutant_zombie",
                profile = zombie.persistentDataContainer.get(actorProfile, PersistentDataType.STRING) ?: "default")
            installGoal(zombie, spawn, rules.stats(spawn, rules.dayAt(state.survival.worldTick)))
            actors[token] = zombie.uniqueId
        }
    }

    private fun installGoal(mob: Zombie, spawn: ApocalypseZombieSpawn, stats: ApocalypseZombieStats) =
        installApocalypseMobGoal(plugin, mob, spawn, stats) { block ->
            block.world == world && block.type != Material.BEDROCK && objectives?.protects(block) != true &&
                markerAt(block)?.kind?.name !in setOf("POWER", "SECURITY", "FORCEFIELD")
        }

    private fun markerAt(block: org.bukkit.block.Block): ApocalypseMarker? {
        if (block.world != world) return null
        // Chunk packets can arrive before the bounded decoration queue reaches this chunk.
        // Generation already caches these pure markers; interactions must not bypass finite loot meanwhile.
        val chunk = block.chunk
        val layout = layout
        val markers = chunkMarkers.getOrPut(chunk.chunkKey) { layout.markersInChunk(chunk.x, chunk.z) }
        return markers.firstOrNull { it.x == block.x && it.y == block.y && it.z == block.z &&
            (layout !is ApocalypseOriginalLayout || atmosphere.allowsMarker(chunk, layout, it)) }
    }
    private fun markerId(marker: ApocalypseMarker) = "${marker.siteId}:${marker.x}:${marker.y}:${marker.z}"
    private fun siteMarkers(marker: ApocalypseMarker): List<ApocalypseMarker> = layout.sitesNear(marker.x, marker.z)
        .firstOrNull { it.id == marker.siteId }?.let(layout::markers).orEmpty()
    private fun fieldDisabled(marker: ApocalypseMarker) = siteMarkers(marker).any {
        it.kind == ApocalypseMarkerKind.POWER && markerId(it) in committedSwitches &&
            (it.x - marker.x).toDouble().pow(2) + (it.y - marker.y).toDouble().pow(2) + (it.z - marker.z).toDouble().pow(2) <= 31.0.pow(2)
    }

    private fun tickStructures(survivors: List<Player>) {
        chunkMarkers.values.asSequence().flatten().filter { it.kind.name.endsWith("_SPAWNER") }.forEach { marker ->
            val nearby = survivors.filter { abs(it.location.x - marker.x) <= 35 && abs(it.location.y - marker.y) <= 35 && abs(it.location.z - marker.z) <= 35 }
            val target = nearby.firstOrNull() ?: return@forEach
            if (!world!!.isChunkLoaded(marker.x shr 4, marker.z shr 4)) return@forEach
            if (world!!.getBlockAt(marker.x, marker.y, marker.z).type != Material.COPPER_GRATE) return@forEach
            val id = markerId(marker)
            val spawner = state.spawners[id] ?: ApocalypseBunkerSpawnerState(id)
            if (spawner.removed || checkpointPending || actors.size > options.maximumEnemies - 2) return@forEach
            val transition = bunkerRules.randomTick(spawner, nearby.size)
            state = state.copy(spawners = state.spawners + (id to transition.state))
            if (transition.spawns.isNotEmpty()) checkpoint {
                transition.spawns.forEach { spawnEnemy(it, target, marker) }
                if (transition.state.removed) world!!.getBlockAt(marker.x, marker.y, marker.z).setType(Material.AIR, false)
            }
        }
    }

    private fun lootClaimId(marker: ApocalypseMarker): String = markerId(marker) +
        if (layout is ApocalypseOriginalLayout) ":source-loot-v1" else ""

    private fun stock(marker: ApocalypseMarker, player: Player): Boolean {
        val block = world!!.getBlockAt(marker.x, marker.y, marker.z)
        val layout = layout
        if (layout is ApocalypseOriginalLayout && !atmosphere.allowsMarker(block.chunk, layout, marker)) return false
        val container = block.state as? Container ?: return true
        val sourceLayout = layout as? ApocalypseOriginalLayout
        val stockKey = if (sourceLayout == null) stocked else originalStocked
        val double = container.inventory as? DoubleChestInventory
        val halves = double?.let { listOfNotNull(it.leftSide.holder as? Chest, it.rightSide.holder as? Chest) }.orEmpty()
        val markers = (listOf(marker) + halves.mapNotNull { markerAt(it.block) }).distinctBy(::markerId)
        if (markers.any { markerId(it) in stocking }) { message(player, "pending"); return false }
        val needed = markers.filter {
            val placed = world!!.getBlockAt(it.x, it.y, it.z).state as? Container
            placed != null && !placed.persistentDataContainer.has(stockKey) && lootClaimId(it) !in state.looted
        }
        if (needed.isEmpty()) return true
        if (sourceLayout != null && needed.any { it.sourceBlock in setOf(
                "jeffs_cursed_walking_structures:gun_part_chest", "jeffs_cursed_walking_structures:create_part_chest") } &&
            !ApocalypseLootItems.isCrowbar(player.inventory.itemInMainHand, plugin)) {
            message(player, "guide.crowbar-needed"); return false
        }
        if (checkpointPending) { message(player, "pending"); return false }
        val locks = markers.map(::markerId).toSet()
        stocking += locks
        // All source planning/rolls finish before the finite entitlement is consumed.
        work.compute {
            needed.map { source ->
                val random = java.util.Random(options.seed xor markerId(source).hashCode().toLong())
                val drops = sourceLayout?.loot(source, random)
                val mapTarget = if (drops.orEmpty().any { it is ApocalypseSourceLootDrop.Item && it.item.explorationMap != null })
                    layout.sitesNear(source.x, source.z).firstOrNull { it.source?.endsWith(":teleporter") == true }?.anchor else null
                Triple(source, drops, mapTarget)
            }
        }.whenComplete { plans, failure -> work.onMain {
            if (failure != null) {
                stocking -= locks; log("source-loot-plan", failure)
                if (player.isOnline) message(player, "unavailable")
                return@onMain
            }
            if (!opened || checkpointPending) { stocking -= locks; return@onMain }
            try {
                val prepared = plans.map { (source, drops, target) ->
                    val current = world!!.getBlockAt(source.x, source.y, source.z).state as? Container
                        ?: error("Original loot container disappeared before admission")
                    val random = java.util.Random(options.seed xor markerId(source).hashCode().toLong())
                    val baseContents = if (drops == null) legacySupplies(source, player, random) else drops.flatMap { drop ->
                        when (drop) {
                            is ApocalypseSourceLootDrop.Item -> lootItems.create(drop.item, player, random, target?.let(::location))
                            is ApocalypseSourceLootDrop.VanillaTable -> {
                                val key = requireNotNull(NamespacedKey.fromString(drop.tableId))
                                require(key.namespace == "minecraft")
                                requireNotNull(Bukkit.getLootTable(key)) { "Missing native source loot table $key" }
                                    .populateLoot(random, LootContext.Builder(current.location).lootedEntity(player).killer(player).build()).toList()
                            }
                        }
                    }
                    val contents = if (sourceLayout?.hasScavengerSupplies(source) == true) baseContents + listOf(
                        firearms.worldFirearmItem(FirearmId.FIVE_SEVEN, player, loaded = 0),
                        firearms.worldAmmunition(player, 24),
                    ) else baseContents
                    val capacity = Bukkit.createInventory(null, current.snapshotInventory.size)
                    capacity.contents = current.snapshotInventory.contents.map { it?.clone() }.toTypedArray()
                    if (!placeStock(capacity, contents)) {
                        stocking -= locks
                        if (player.isOnline) {
                            message(player, "guide.container-full")
                            player.openInventory(container.inventory)
                        }
                        return@onMain
                    }
                    source to contents
                }
                state = state.copy(looted = state.looted + needed.map(::lootClaimId))
                checkpoint {
                    var success = true
                    try {
                        prepared.forEach { (source, contents) ->
                            val current = world!!.getBlockAt(source.x, source.y, source.z).state as? Container ?: return@forEach
                            if (current.persistentDataContainer.has(stockKey)) return@forEach
                            // Preserve existing player items and older provisional supplies during the one-time source migration.
                            check(placeStock(current.snapshotInventory, contents)) { "Reserved source-loot capacity changed" }
                            current.persistentDataContainer.set(stockKey, PersistentDataType.BYTE, 1.toByte())
                            check(current.update(true, false))
                        }
                    } catch (problem: Throwable) {
                        success = false
                        log("source-loot-apply", problem)
                        if (player.isOnline) message(player, "unavailable")
                    } finally { stocking -= locks }
                    if (success && player.isOnline && isPlaying(player.uniqueId) && player.world == world && player.location.distanceSquared(block.location) <= 36)
                        player.openInventory((block.state as Container).inventory)
                }

            } catch (problem: Throwable) {
                stocking -= locks; log("source-loot-materialize", problem)
                if (player.isOnline) message(player, "unavailable")
            }
        } }
        return false
    }

    private fun placeStock(inventory: Inventory, contents: List<ItemStack>): Boolean {
        contents.forEachIndexed { index, source ->
            val item = source.clone()
            val slot = (index * 7 + 3) % inventory.size
            if (inventory.getItem(slot) == null) inventory.setItem(slot, item)
            else if (inventory.addItem(item).isNotEmpty()) return false
        }
        return true
    }

    private fun legacySupplies(source: ApocalypseMarker, player: Player, loot: java.util.Random): List<ItemStack> = buildList {
        if (source.kind.name == "MEDICAL") addAll(listOf(vaccine(), ItemStack.of(Material.BREAD, 4), ItemStack.of(Material.HONEY_BOTTLE)))
        else {
            add(firearms.worldAmmunition(player, options.ammoMinimum + loot.nextInt(options.ammoMaximum - options.ammoMinimum + 1)))
            add(ItemStack.of(Material.COOKED_BEEF, 2 + loot.nextInt(4)))
            add(ItemStack.of(Material.IRON_INGOT, 1 + loot.nextInt(3)))
            if (source.kind.name in setOf("ARMORY", "CORE") || loot.nextInt(4) == 0) {
                val catalog = listOf(FirearmId.FIVE_SEVEN, FirearmId.G36, FirearmId.M1_GARAND, FirearmId.VEPR_12)
                add(firearms.worldFirearmItem(catalog[loot.nextInt(catalog.size)], player))
            }
            if (loot.nextInt(5) == 0) add(vaccine())
        }
    }

    private fun normalizeExpedition(envelope: PaperPlayerStateEnvelope?): PaperPlayerStateEnvelope? {
        if (envelope == null) return null
        val codec = PaperPlayerStateCodec()
        val snapshot = codec.decode(envelope)
        val target = requireNotNull(world)
        if (snapshot.location.worldName == target.name && snapshot.location.worldId == target.uid) return envelope
        return codec.encode(snapshot.copy(location = PaperLocationSnapshot(target.uid, target.name,
            layout.spawn.x + .5, layout.spawn.y.toDouble(), layout.spawn.z + .5, 180f, 0f), fallDistance = 0f))
    }

    private fun vaccine() = ItemStack.of(Material.HONEY_BOTTLE).also { item -> item.editMeta {
        it.displayName(locale.render("apocalypse.vaccine"))
        it.persistentDataContainer.set(medicine, PersistentDataType.BYTE, 1.toByte())
    } }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onJoin(event: PlayerJoinEvent) { if (parent == null) handleJoin(event.player) }

    private fun handleJoin(player: Player) {
        if (host) {
            joining += player.uniqueId
            if (pendingApocalypseInventory(player)) busy += player.uniqueId
            tasks.runLater(2) { if (currentPlayer(player)) reconcileJoin(player) }
        } else if (player.persistentDataContainer.has(nativeSession)) {
            // A relay has no authoritative journal with which to release an expedition inventory.
            busy += player.uniqueId
            message(player, "restore-pending")
        } else {
            tasks.runLater(1) { if (currentPlayer(player)) acknowledgeReturn(player) }
        }
    }
    private fun interruptedVisit(player: Player): ApocalypsePlayerRecord? {
        val id = player.uniqueId
        return players[id]?.takeIf { id in active && id !in busy &&
            it.phase == ApocalypsePlayerPhase.ACTIVE && ownsNativeInventory(player, it) }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onQuit(event: PlayerQuitEvent) {
        if (parent != null) return
        val player = event.player
        val id = player.uniqueId
        val session = currentCampaignRuntime(id)
        // Keep native playerdata untouched until the expedition snapshot is durable. If the
        // connection is already gone, the matching native generation can be saved on login.
        val endingVisit = session.interruptedVisit(player)
        if (endingVisit != null && player.isOnline && !player.isDead) {
            runCatching { savePlayer(session.returning(player, endingVisit)) }
                .onSuccess { it.whenComplete { _, failure -> if (failure != null) log("quit player=$id", failure) } }
                .onFailure { log("quit player=$id", it) }
        }
        returnOperations.remove(id)
        returnWindows.remove(id)
        cancelledAdmissions.remove(id)
        pendingEntries.remove(id)
        travelCommands.remove(id)
        unacknowledgedJoins.remove(id)
        playerOperations -= id
        recoveryOperations -= id
        admissions.remove(id)
        joining -= id
        workbenchMenu.forget(player)
        busy -= id
        session.leaveRoster(id, interrupted = endingVisit != null)
        session.guideSnapshots.remove(id)
        session.guideRequests.remove(id)
        session.pendingGuideOpen.remove(id)
        session.trackedGuides.remove(id)
        session.automaticGuides.remove(id)
        session.compasses.remove(id)?.close()
        if (players[id]?.requiredOffline() == false) players[id] = null
    }
    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunk(event: ChunkLoadEvent) {
        if (event.world != world) return
        val layout = layout
        if (event.isNewChunk && layout is ApocalypseOriginalLayout) atmosphere.generated(event.chunk, layout)
        if (layout is ApocalypseOriginalLayout) sourceMining.prepare(event.chunk, layout)
        pendingChunks.addLast(event.chunk)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnload(event: ChunkUnloadEvent) { if (event.world == world) chunkMarkers.remove(event.chunk.chunkKey) }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTeleport(event: PlayerTeleportEvent) {
        if (parent != null) return
        val player = event.player
        if (player.uniqueId in moving) return
        val session = currentCampaignRuntime(player.uniqueId)
        if (isBusy(player.uniqueId) && pendingApocalypseInventory(player)) {
            event.isCancelled = true
        } else if (event.to.world.name.startsWith(CAMPAIGN_WORLD_PREFIX) &&
            (player.uniqueId !in session.active || session.world != event.to.world)) {
            event.isCancelled = true
        } else if (isPlaying(player.uniqueId) && event.to.world != session.world) {
            event.isCancelled = true
            if (!player.hasPermission("arcevents.admin") && event.cause != PlayerTeleportEvent.TeleportCause.COMMAND &&
                event.cause != PlayerTeleportEvent.TeleportCause.PLUGIN) { message(player, "leave-first"); return }
            val destination = event.to.clone()
            val cause = event.cause
            session.leave(player) { player.teleport(destination, cause) }
        } else if (host && event.to.world.name == options.world && !isPlaying(player.uniqueId) && !canVisit(player, event.to)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onAdminVisitTeleport(event: PlayerTeleportEvent) {
        if (parent != null) return
        val destination = event.to.world
        if (host && destination.name == options.world && event.from.world != destination &&
            event.player.uniqueId !in moving && canVisit(event.player, event.to)) {
            event.player.persistentDataContainer.set(adminVisit, PersistentDataType.STRING, destination.uid.toString())
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onEntityPortal(event: EntityPortalEvent) {
        if (parent != null || !host) return
        val from = event.from.world
        val to = event.to?.world ?: return
        if (from != to && (from.name.startsWith(CAMPAIGN_WORLD_PREFIX) || to.name.startsWith(CAMPAIGN_WORLD_PREFIX)))
            event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChanged(event: PlayerChangedWorldEvent) {
        if (parent != null) return
        if (host && event.from.name == options.world) event.player.persistentDataContainer.remove(adminVisit)
    }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onTravel(event: PlayerCommandPreprocessEvent) {
        if (parent != null) return
        val command = eventTravelCommand(event.message) ?: return
        val player = event.player
        val id = player.uniqueId
        if (cancelEntry(id)) return
        if (id in joining) cancelledAdmissions += id
        val parked = players[id]
        if (host && id !in busy && id !in joining && parked?.returnPending == true) {
            event.isCancelled = true
            travelCommands[id] = command
            cancelReturn(player, parked)
            return
        }
        if (!isPlaying(id) && !(host && id in busy && (id in admissions || id in recoveryOperations || pendingApocalypseInventory(player)))) return
        event.isCancelled = true
        travelCommands[id] = command
        if (id !in busy) leave(player)
        else if (id !in joining && id !in playerOperations && id !in recoveryOperations) currentCampaignRuntime(id).retryRecovery(player)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        if (parent != null) return
        if (!isPlaying(event.player.uniqueId) && !isBusy(event.player.uniqueId)) return
        if (!isBusy(event.player.uniqueId) && event.player.hasPermission("arcevents.admin")) return
        val label = event.message.removePrefix("/").substringBefore(' ')
        if (isArcEventsCommandLabel(label)) return
        val root = label.substringAfter(':').lowercase()
        if (root !in setOf("ae", "msg", "tell", "r", "reply", "help", "rules", "report")) {
            event.isCancelled = true; message(event.player, "leave-first")
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.player.uniqueId !in active || event.player.world != world || event.hand != EquipmentSlot.HAND) return
        if (isBusy(event.player.uniqueId)) { event.isCancelled = true; return }
        if (!event.action.isRightClick) return
        // Paper may pre-cancel air interactions for a book with no vanilla use action.
        if (guide.isItem(event.item)) {
            event.isCancelled = true
            openGuide(event.player)
            return
        }
        if (event.isCancelled) return
        val block = event.clickedBlock ?: return
        if (objectives?.interact(event.player, block) == true) {
            event.isCancelled = true
            return
        }
        workbenches.stationAt(block)?.let { station ->
            if (station == ApocalypseWorkbenchStation.CRAFTING && event.player.isSneaking &&
                event.player.inventory.itemInMainHand.isEmpty) return
            event.isCancelled = true
            if (workbenches.isUsable(event.player, ApocalypsePoint(block.x, block.y, block.z), station))
                openWorkbench(event.player, block, station)
            return
        }
        val marker = containerMarker(block) ?: return
        when (marker.kind.name) {
            "LOOT", "MEDICAL", "ARMORY", "CORE" -> if (!stock(marker, event.player)) event.isCancelled = true
            "POWER" -> {
                event.isCancelled = true
                if (markerId(marker) in state.switches || checkpointPending) return
                state = state.copy(switches = state.switches + markerId(marker))
                checkpoint {
                    siteMarkers(marker).filter { it.kind.name in setOf("FORCEFIELD", "SECURITY") &&
                        (it.x-marker.x).toDouble().pow(2)+(it.y-marker.y).toDouble().pow(2)+(it.z-marker.z).toDouble().pow(2)<=961 }.forEach {
                        if (world!!.isChunkLoaded(it.x shr 4, it.z shr 4)) world!!.getBlockAt(it.x,it.y,it.z).setType(Material.AIR,false)
                    }
                    block.setType(Material.AIR, false)
                    world!!.playSound(block.location, Sound.BLOCK_BEACON_DEACTIVATE, 2f, .5f)
                    message(event.player, "field-off")
                }
            }
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) {
        if (event.block.world != world) return
        if (canVisit(event.player)) return
        if (objectives?.protects(event.block) == true) { event.isCancelled = true; return }
        if (event.player.uniqueId !in active || isBusy(event.player.uniqueId)) { event.isCancelled = true; return }
        val layout = layout
        if (layout is ApocalypseOriginalLayout) sourceMining.prepare(event.block.chunk, layout, priority = true)
        val marker = containerMarker(event.block) ?: return
        if (marker.kind.name in setOf("POWER", "SECURITY", "FORCEFIELD")) event.isCancelled = true
        else if (marker.kind.name in setOf("LOOT", "MEDICAL", "ARMORY", "CORE") && !stock(marker, event.player)) event.isCancelled = true
        else if (marker.kind.name.endsWith("_SPAWNER")) {
            val id = markerId(marker)
            val previous = state.spawners[id] ?: ApocalypseBunkerSpawnerState(id)
            state = state.copy(spawners = state.spawners + (id to previous.copy(pulses = 6, timer = -12)))
            checkpoint()
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onObjectiveExplosion(event: EntityExplodeEvent) {
        if (event.entity.world === world) objectives?.let { event.blockList().removeIf(it::protects) }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onObjectiveExplosion(event: BlockExplodeEvent) {
        if (event.block.world === world) objectives?.let { event.blockList().removeIf(it::protects) }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onObjectivePiston(event: BlockPistonExtendEvent) {
        if (event.block.world === world && objectives?.let { event.blocks.any(it::protects) } == true) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onObjectivePiston(event: BlockPistonRetractEvent) {
        if (event.block.world === world && objectives?.let { event.blocks.any(it::protects) } == true) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventory(event: InventoryClickEvent) {
        if (isBusy(event.whoClicked.uniqueId) || lockedSupply(event.view.topInventory)) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventoryMove(event: InventoryMoveItemEvent) {
        if (lockedSupply(event.source) || lockedSupply(event.destination)) event.isCancelled = true
    }
    // Paper reports a double chest's midpoint, which can fall in a non-source player-placed half.
    private fun inventoryLocations(inventory: Inventory): List<Location> = if (inventory is DoubleChestInventory)
        listOfNotNull(inventory.leftSide.location, inventory.rightSide.location) else listOfNotNull(inventory.location)
    private fun containerMarker(block: org.bukkit.block.Block): ApocalypseMarker? = markerAt(block)
        ?: (block.state as? Container)?.inventory?.let(::inventoryLocations)?.asSequence()
            ?.filter { it.world == world }?.mapNotNull { markerAt(it.block) }?.firstOrNull()
    private fun lockedSupply(inventory: Inventory): Boolean = inventoryLocations(inventory).any { at ->
        at.world == world && markerAt(at.block)?.let(::markerId) in stocking
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        if (isBusy(event.player.uniqueId) || isPlaying(event.player.uniqueId) && event.inventory.type == InventoryType.ENDER_CHEST)
            event.isCancelled = true
        if (lockedSupply(event.inventory)) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSupplyOpened(event: InventoryOpenEvent) {
        val player = event.player as? Player ?: return
        if (!isPlaying(player.uniqueId) || isBusy(player.uniqueId) || player.world != world) return
        val original = layout as? ApocalypseOriginalLayout ?: return
        val opened = inventoryLocations(event.inventory)
        val visited = original.starterSupplyMarkers.filter { marker -> opened.any {
            it.world == world && it.blockX == marker.x && it.blockY == marker.y && it.blockZ == marker.z
        } }.map(::supplyPosition)
        if (visited.isEmpty()) return
        val old = seenSupplies(player)
        if (visited.all { it in old }) return
        val seen = (old + visited).sorted().joinToString(",")
        player.persistentDataContainer.set(supplySeen, PersistentDataType.STRING, "${world!!.uid}|$seen")
        player.saveData()
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        if (event.player.uniqueId !in active || event.player.world != world || isBusy(event.player.uniqueId) || step % 10L != 0L) return
        val point = event.to
        val fields = (-1..1).flatMap { dx -> (-1..1).flatMap { dz ->
            val key = (point.chunk.x + dx).toLong() and 0xffffffffL or ((point.chunk.z + dz).toLong() shl 32)
            chunkMarkers[key].orEmpty()
        } }
        if (fields.any { it.kind.name == "FORCEFIELD" && !fieldDisabled(it) &&
            event.player.boundingBox.clone().expand(.1).overlaps(org.bukkit.util.BoundingBox(
                it.x.toDouble(), it.y.toDouble(), it.z.toDouble(), it.x + 1.0, it.y + 1.0, it.z + 1.0)) }) {
            event.player.damage(2.0)
            event.player.playSound(point, Sound.ENTITY_LIGHTNING_BOLT_IMPACT, 1f, 1.5f)
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) {
        if (isBusy(event.whoClicked.uniqueId) || lockedSupply(event.view.topInventory)) event.isCancelled = true
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) { if (isBusy(event.player.uniqueId)) event.isCancelled = true }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) { if (isBusy(event.entity.uniqueId)) event.isCancelled = true }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDamage(event: EntityDamageByEntityEvent) {
        val player = event.entity as? Player ?: return
        if (isBusy(player.uniqueId)) { event.isCancelled = true; return }
        if (player.uniqueId !in active || player.world != world || event.damager !is Zombie) return
        val key = player.uniqueId.toString()
        state = state.copy(infections = state.infections + (key to rules.expose(state.infections[key] ?: ApocalypseInfectionState(), state.survival.worldTick, random)))
    }
    /** Defeat owned actors before native death callbacks can mint network job/quest rewards. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onActorDamage(event: EntityDamageEvent) {
        val actor = event.entity as? LivingEntity ?: return
        val token = actor.persistentDataContainer.get(actorId, PersistentDataType.STRING) ?: return
        if (actor.world != world || event.finalDamage < actor.health) return
        event.isCancelled = true
        actors.remove(token)
        defeated(token)
        actor.remove()
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onConsume(event: PlayerItemConsumeEvent) {
        if (event.player.uniqueId !in active || event.player.world != world) return
        val vaccine = event.item.itemMeta.persistentDataContainer.has(medicine)
        if (!vaccine && event.item.type !in setOf(Material.GOLDEN_APPLE, Material.ENCHANTED_GOLDEN_APPLE)) return
        if (isBusy(event.player.uniqueId)) { event.isCancelled = true; return }
        val id = event.player.uniqueId.toString()
        val old = state.infections[id] ?: ApocalypseInfectionState()
        state = state.copy(infections = state.infections + (id to if (vaccine) rules.immunize(old, state.survival.worldTick) else rules.cure(old, state.survival.worldTick)))
        message(event.player, "cured"); checkpoint()
    }
    @EventHandler(priority = EventPriority.MONITOR)
    fun onDeath(event: EntityDeathEvent) {
        if (event.entity.world != world) return
        val token = event.entity.persistentDataContainer.get(actorId, PersistentDataType.STRING) ?: return
        actors.remove(token)
        defeated(token)
        // Match actors never use this owner; native expedition drops remain in their isolated world.
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        if (event.entity.uniqueId !in active || event.entity.world !== world) return
        if (campaignOwner != null) {
            event.keepInventory = true
            event.keepLevel = true
            event.drops.clear()
            event.droppedExp = 0
            event.setShouldDropExperience(false)
        }
        state = state.copy(infections = state.infections - event.entity.uniqueId.toString())
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onRespawn(event: PlayerRespawnEvent) {
        if (parent != null || !host) return
        val id = event.player.uniqueId
        val session = currentCampaignRuntime(id)
        if (id in session.active) {
            event.respawnLocation = session.location(session.layout.spawn)
        } else if (event.respawnLocation.world.name.startsWith(CAMPAIGN_WORLD_PREFIX)) {
            val lobby = plugin.server.worlds.first { it.environment == World.Environment.NORMAL &&
                it.name != options.world && !it.name.startsWith(CAMPAIGN_WORLD_PREFIX) }
            event.respawnLocation = lobby.spawnLocation
        }
        if (id !in session.active && id in busy && id !in joining && id !in playerOperations && id !in recoveryOperations &&
            pendingApocalypseInventory(event.player)) handleJoin(event.player)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onSpawnChange(event: PlayerSetSpawnEvent) {
        if (parent == null && host && event.location?.world?.name?.startsWith(CAMPAIGN_WORLD_PREFIX) == true)
            event.isCancelled = true
    }

    private fun defeated(token: String) {
        val owner = token.substringBefore('/')
        state = state.copy(hordes = state.hordes.mapValues { (id, horde) ->
            if (id == owner) rules.enemyDefeated(horde, token.substringAfter('/')) else horde
        }, spawners = state.spawners.mapValues { (_, spawner) -> bunkerRules.enemyDefeated(spawner, token) })
    }

    private fun location(point: ApocalypsePoint) = Location(world, point.x + .5, point.y.toDouble(), point.z + .5, 180f, 0f)
    private fun message(player: Player, key: String, vararg values: Pair<String, Any>) {
        if (player.isOnline) player.sendMessage(locale.render("apocalypse.$key", player, values.associate { it.first to locale.text(it.second) }))
    }
    private fun log(operation: String, failure: Throwable) = plugin.logger.log(Level.SEVERE, "ArcEvents apocalypse $operation failed; preserving recovery state", failure)

    override fun close() {
        if (closed) return
        closed = true
        opened = false
        if (host && parent == null) network.advertise(false)
        val drains = campaigns.values.map { it.close(); it.closeCompletion }.toMutableList()
        campaigns.clear()
        guestReconnect.clear()
        loaded.completeExceptionally(java.util.concurrent.CancellationException("Apocalypse world closed"))
        tasks.close()
        workbenchDisplays?.close()
        sourceMining.close()
        if (parent == null) workbenchMenu.close()
        workbenches.close()
        atmosphere.close()
        sourceShapes.close()
        guide.close()
        guideRequests.clear(); pendingGuideOpen.clear(); guideSnapshots.clear(); trackedGuides.clear()
        compasses.values.forEach(ApocalypseCompass::close)
        compasses.clear()
        actors.values.mapNotNull(plugin.server::getEntity).forEach(Entity::remove); actors.clear()
        val snapshot = state
        val pendingWrite = checkpointWrites.stop()
        val openedJournal = journal
        val lastSessions = active.mapNotNull { id ->
            val player = plugin.server.getPlayer(id) ?: return@mapNotNull null
            val record = interruptedVisit(player) ?: return@mapNotNull null
            if (!player.isOnline || player.isDead) return@mapNotNull null
            runCatching { returning(player, record) }.onFailure { log("stop player=$id", it) }.getOrNull()
        }
        // Admit this IO action before the runtime seals its executor. Wait for the older write only on that worker.
        if (openedJournal != null) drains += work.compute {
            pendingWrite.handle { _, _ -> Unit }.join()
            openedJournal.commit("world", snapshot)
            lastSessions.forEach { requireNotNull(storage).save(it) }
            Unit
        }
        closeCompletion = CompletableFuture.allOf(*drains.toTypedArray()).thenApply { Unit }
        HandlerList.unregisterAll(this)
        // Loaded native generator worlds require the existing coordinated restart barrier for code replacement.
    }

    private companion object {
        const val MAX_LOADED_CAMPAIGNS = 4
        const val IDLE_UNLOAD_TICKS = 600
        const val CAMPAIGN_WORLD_PREFIX = "arcevents_campaign_"
        fun campaignWorldName(owner: UUID) = CAMPAIGN_WORLD_PREFIX + owner.toString().replace("-", "")
    }
}
