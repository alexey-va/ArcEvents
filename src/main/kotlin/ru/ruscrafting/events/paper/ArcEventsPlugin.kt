package ru.ruscrafting.events.paper

import com.google.gson.Gson
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.generator.ChunkGenerator
import net.luckperms.api.LuckPerms
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.paper.api.ArcRedisService
import ru.arc.paper.api.ArcNameplateClaim
import org.bukkit.plugin.ServicePriority
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import ru.arc.paper.redis.PaperRedisClient
import ru.arc.paper.network.BungeeBackendTransfer
import ru.arc.paper.nameplate.NativePaperNameplateVisibilityPolicy
import ru.arc.paper.nameplate.PacketPaperNameplateDisplayFactory
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.nameplate.PaperNameplateOptions
import ru.arc.paper.nameplate.PaperNameplateVisibilityPolicy
import ru.arc.paper.nameplate.PaperPlayerNameplates
import ru.arc.paper.nameplate.ViewAlignedPaperNameplateVisibilityPolicy
import ru.arc.paper.runtime.PaperPluginRuntime
import ru.arc.paper.runtime.PaperPluginHotload
import ru.arc.paper.api.ArcSidebarPriorities
import ru.arc.paper.api.ArcSidebarService
import ru.arc.observability.RuntimeHealthContribution
import ru.arc.observability.RuntimeHealthState
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.ArcEventsReloadPolicy
import ru.ruscrafting.events.config.PlayerStateMode
import ru.ruscrafting.events.config.ArcEventsRedisBootstrap
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.apocalypse.ApocalypseLayout
import ru.ruscrafting.events.network.RedisEventNetworkRepository
import ru.ruscrafting.events.paper.apocalypse.ApocalypseCampaignAccess
import ru.ruscrafting.events.paper.apocalypse.ApocalypseCampaignControl
import ru.ruscrafting.events.paper.apocalypse.ApocalypseRuntime
import ru.ruscrafting.events.paper.apocalypse.PreparedApocalypsePlayers
import java.nio.file.Files
import java.util.logging.Level

open class ArcEventsPlugin : JavaPlugin() {
    @Volatile
    private lateinit var settings: ArcEventsConfig
    private lateinit var locale: ArcEventsLocale
    private lateinit var menuLayouts: ArcEventsMenuLayouts
    private lateinit var menu: ArcEventsMenu
    private var network: EventNetworkCoordinator? = null
    private var service: ArcEventsService? = null
    private var transfer: BungeeBackendTransfer? = null
    private var pluginRuntime: PaperPluginRuntime? = null
    private var weaponPointStore: ArenaWeaponPointStore? = null
    private var nameplates: TttNameplateRuntime? = null
    private var chatIsolation: AutoCloseable? = null
    private var scopes: TttScopes? = null
    private var hitMarkers: FirearmHitMarkers? = null
    private var arenaProvisioner: ArenaWorldProvisioner? = null
    private lateinit var io: BoundedAsyncExecutor
    private lateinit var workScope: LifecycleTaskScope
    private lateinit var nativeWork: BudgetedTaskQueue
    private lateinit var work: EventWork
    private lateinit var chunkTickets: ru.arc.paper.chunk.PaperChunkTicketRegistry
    private lateinit var packetDisplays: PaperPacketDisplays
    private var displayCleanup = CompletableFuture.completedFuture<Void>(null)
    private val redisLeases = ConcurrentHashMap.newKeySet<PaperRedisClient>()
    private var lifecycleOpen = false
    private var pendingClose = CompletableFuture.completedFuture(Unit)
    private var preparing = false
    private var reloading = false
    private var escrow: PlayerStateEscrow? = null
    private var apocalypse: ru.ruscrafting.events.paper.apocalypse.ApocalypseRuntime? = null
    private var originalContent: ru.ruscrafting.events.paper.apocalypse.ApocalypseContent? = null

    private fun originalContent() = originalContent ?: ru.ruscrafting.events.paper.apocalypse.ApocalypseContent(dataFolder.toPath())
        .also { originalContent = it }

    /** The deployed ARC Shift+F bridge calls this method before resolving the personal shortcut. */
    fun tryOpenFirearmSettings(player: Player): Boolean {
        if (isInventoryLocked(player)) return true
        val activeService = service ?: return false
        if (apocalypse?.tryOpenMenu(player) == true) return true
        if (activeService.isParticipant(player.uniqueId)) {
            menu.openRoot(player)
            return true
        }
        return menu.openFirearmSettings(player, quiet = true)
    }

    private fun isInventoryLocked(player: Player): Boolean {
        val id = player.uniqueId
        return preparing || apocalypse?.isBusy(id) == true || escrow?.isLocked(id) == true ||
            (escrow?.pendingPlayers()?.contains(id) == true && service?.isParticipant(id) != true)
    }


    /**
     * My_Worlds persists the owning plugin name for custom generators. Keep
     * arena border generation deterministic even when it asks Bukkit to load
     * an ArcEvents world during a later server start.
     */
    override fun getDefaultWorldGenerator(worldName: String, id: String?): ChunkGenerator? =
        ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths.from(server), worldName) { seed ->
            ru.ruscrafting.events.paper.apocalypse.ApocalypseOriginalGenerator(seed, originalContent().layout(seed))
        }

    private val hotload = PaperPluginHotload(this) {
        // During onDisable Bukkit has already marked the plugin disabled. Ordinary
        // server shutdown may retain worlds; administrative code replacement may not.
        val worlds = if (isEnabled) arenaGeneratorReplacementBarrier(server.worlds) else CompletableFuture.completedFuture(Unit)
        stopRuntime()
        linkedMapOf("cleanup" to pendingClose, "worlds" to worlds)
    }

    override fun onEnable() {
        check(!lifecycleOpen) { "Plugin lifecycle is already open" }
        try {
            hotload.beginGeneration()
            hotload.register()
            check(pendingClose.isDone) { "Previous native cleanup is still pending" }
            pendingClose.getNow(Unit)
            lifecycleOpen = true
            startGeneration()
        } catch (failure: Throwable) {
            logger.log(Level.SEVERE, "ArcEvents startup failed closed", failure)
            server.pluginManager.disablePlugin(this)
        }
    }

    protected open fun startGeneration() {
        reloading = false
        preparing = true
        PaperArcRuntime.installScheduling(this)
        val lifecycle = PaperPluginRuntime(this, "arc-events").also {
            pluginRuntime = it
            it.start("version" to pluginMeta.version)
        }
        val nameplateClaim = ArcNameplateClaim { playerId ->
            preparing || service?.isParticipant(playerId) == true || escrow?.isLocked(playerId) == true ||
                escrow?.pendingPlayers()?.contains(playerId) == true
        }
        server.servicesManager.register(ArcNameplateClaim::class.java, nameplateClaim, this, ServicePriority.Normal)
        lifecycle.own(AutoCloseable { server.servicesManager.unregister(ArcNameplateClaim::class.java, nameplateClaim) })
        io = BoundedAsyncExecutor("arc-events-storage")
        workScope = LifecycleTaskScope(Tasks.scheduler)
        nativeWork = BudgetedTaskQueue(workScope)
        val cleanup = requireNotNull(server.servicesManager.load(ru.arc.paper.api.ArcNativeCleanupService::class.java)) { "ARC shared native cleanup service is unavailable" }
        work = RuntimeEventWork(io, workScope, nativeWork, cleanup, name)
        packetDisplays = PaperPacketDisplays(this, "event-visuals", nativeWork)
        displayCleanup = CompletableFuture.completedFuture(null)
        val activeDisplays = packetDisplays
        lifecycle.own(AutoCloseable { displayCleanup = activeDisplays.closeAsync() })
        chunkTickets = ru.arc.paper.chunk.PaperChunkTicketRegistry(this)
        val activeWork = work
        val root = dataFolder.toPath()
        val redisService = requireNotNull(server.servicesManager.load(ArcRedisService::class.java)) { "ARC shared Redis service is unavailable" }
        val owner = name
        server.pluginManager.registerEvents(EventStateProtection(
            locked = ::isInventoryLocked,
            allowedCommand = { player, command -> apocalypse?.allowsRecoveryCommand(player, command) == true },
        ), this)
        saveDefaultConfig()
        listOf("lang/ru.yml", "lang/en.yml", "modules/redis.yml", "apocalypse.yml").forEach(::saveResourceIfMissing)
        settings = ArcEventsConfig.load(root)
        if (settings.nodeMode == NodeMode.HOST && settings.playerStateMode == PlayerStateMode.DISPOSABLE) {
            settings.lobbyWorld?.let { server.pluginManager.registerEvents(HostLobbyProtection(it), this) }
        }
        menuLayouts = ArcEventsMenuLayouts(root)
        ArcEventsLocale.mergeMissingFiles(root)
        ArcEventsLocale.validateFiles(root)
        locale = ArcEventsLocale(root) { settings }
        val redisConfig = ArcEventsRedisBootstrap.load(root, settings)
        val manager = PaperRedisClient.open(redisService, owner, redisConfig.connection(), settings.serverId).also {
            redisLeases += it
            it.retainDuringShutdown()
            it.init()
        }
        require(manager.healthCheck().get(5, java.util.concurrent.TimeUnit.SECONDS)) { "Redis connection is unavailable" }
        val host = settings.nodeMode == NodeMode.HOST
        val recovery = RecoveryBatchStore(root, mode = if (host) settings.playerStateMode else PlayerStateMode.DISPOSABLE).also {
            if (host || settings.builderZombiesWorld != null) it.prepare()
        }
        val points = ArenaWeaponPointStore(root) { failure ->
            logger.log(Level.WARNING, "ArcEvents mandatory weapon points are unavailable; using random map points", failure)
        }.also { weaponPointStore = lifecycle.own(it) }
        if (settings.arenas.any { it.template == TttCitadelBlueprint.TEMPLATE }) TttCitadelLoot.validate()
        arenaProvisioner = ArenaWorldProvisioner(this, chunkTickets)
        val repository = RedisEventNetworkRepository(manager, Gson())
        val sourceLayout = if (settings.nodeMode == NodeMode.HOST)
            originalContent().layout(ru.ruscrafting.events.paper.apocalypse.ApocalypseSettings.load(dataFolder.resolve("apocalypse.yml")).seed)
        else null
        val players: CompletableFuture<PreparedApocalypsePlayers?> =
            if (host) activeWork.compute { PreparedApocalypsePlayers(root) } else CompletableFuture.completedFuture(null)
        val preset = repository.loadFirearmSoundPreset()
        CompletableFuture.allOf(players, preset).whenComplete { _, failure ->
            activeWork.onMain {
                if (pluginRuntime !== lifecycle) return@onMain
                if (failure != null) {
                    logger.log(Level.SEVERE, "ArcEvents startup preparation failed closed", failure)
                    server.pluginManager.disablePlugin(this)
                } else activate(lifecycle, manager, repository, preset.getNow(null), recovery, points, activeWork,
                    sourceLayout, players.getNow(null))
            }
        }
    }

    private fun activate(
        lifecycle: PaperPluginRuntime,
        manager: PaperRedisClient,
        repository: RedisEventNetworkRepository,
        firearmSoundPreset: FirearmSoundPreset?,
        recovery: RecoveryBatchStore,
        points: ArenaWeaponPointStore,
        activeWork: EventWork,
        sourceLayout: CompletableFuture<ApocalypseLayout>?,
        preparedPlayers: PreparedApocalypsePlayers?,
    ) {
        try {
            val debug = ArcEventsDebug({ settings.debugEnabled }, logger::info)
            val escrow = PlayerStateEscrow(recovery,
                enabled = settings.nodeMode == NodeMode.HOST || settings.builderZombiesWorld != null,
                work = activeWork).also { this.escrow = it }
            val items = TttItems(this, locale) { settings }
            val firearms = TttFirearms(this, locale) { settings }
            lateinit var activeService: ArcEventsService
            val scopeRuntime = TttScopes.open(packetDisplays, { settings.weapons.scopeLaserEnabled }) { player, target -> activeService.isScopeAuthorized(player, target) }
                .also { scopes = it }
            val lootScene = TttLootScene(this, firearms, packetDisplays, activeWork, chunkTickets) { settings }
            val storedWeaponPoints = points
            val arenaInspector = ArenaRuntimeInspector(this)
            val provisioner = requireNotNull(arenaProvisioner)
            val preparedWorlds = mutableMapOf<String, org.bukkit.World>()
            val arenaPool = ArenaPool(settings = { settings }) { arena, maximumPlayers ->
                preparedWorlds[arena.id]?.let { server.getWorld(arena.world) === it } == true &&
                    arenaInspector.ready(arena, maximumPlayers) && mandatoryWeaponPointsReady(server, storedWeaponPoints, arena)
            }
            val weaponPointEditor = ArenaWeaponPointEditor({ settings }, arenaPool, storedWeaponPoints, activeWork,
                provisioner::refreshReadinessAsync)
            val lootSpawner = TttLootSpawner(this, lootScene, firearms, weaponPointEditor, debug, activeWork, chunkTickets)
            val smokeGrenades = TttSmokeGrenades(
                plugin = this,
                settings = { settings },
                currentMatchId = {
                    activeService.currentMatch()?.takeIf { it.phase == MatchPhase.ACTIVE }?.matchId
                },
                targets = { activeService.currentMatch()?.participants?.keys.orEmpty().mapNotNull(server::getPlayer)
                    .filter { activeService.isAlive(it.uniqueId) } },
                work = activeWork,
            )
            val backendTransfer = BungeeBackendTransfer(this) { failure ->
                logger.log(Level.WARNING, "ArcEvents backend transfer send failed", failure)
            }.also { transfer = it; lifecycle.own(it) }
            val coordinator = EventNetworkCoordinator(
                plugin = this,
                settings = { settings },
                locale = locale,
                repository = repository,
                redis = manager,
                transfer = backendTransfer,
                debug = debug,
                matchState = { if (settings.nodeMode == NodeMode.HOST) activeService.matchState() else null to null },
                arenaReady = { activeService.arenaReady() },
                readyArenaIds = arenaPool::readyIds,
                onReservation = { activeService.onReservation(it) },
                onArrival = { error("Production arrival requires its durable future") },
                onArrivalAsync = { activeService.onArrivalAsync(it) },
                recoveryPending = { activeService.escrowPending(it) || apocalypse?.isPlaying(it) == true || apocalypse?.isBusy(it) == true },
                activeMatchParticipant = { activeService.ownsActiveRoute(it) },
                parkedPractice = { activeService.parkedPractice(it) },
                currentReservation = { activeService.currentReservation() },
                reconcileReservation = { batch, routes -> activeService.reconcileReservation(batch, routes) },
                localPracticeActive = { activeService.isBuilderZombiesParticipant(it) },
                tttRefill = { activeService.tttRefill() },
                initialFirearmSoundPreset = firearmSoundPreset,
            )
            network = coordinator
            lifecycle.own(coordinator)
            val markerRuntime = FirearmHitMarkers(lifecycle.tasks, logger).also { hitMarkers = it }
            val protectedArena: (org.bukkit.Location) -> Boolean = { activeService.withinProtectedArena(it) }
            val rockets = WorldRockets(rocketTerrain(this, settings.serverId, protectedArena), protectedArena)
            server.pluginManager.registerEvents(rockets, this)
            val shotRuntime = FirearmShots(packetDisplays, { settings.ui.particles }, { settings.ui.sounds },
                scopedModel = scopeRuntime::hasViewmodel, scopeZoom = scopeRuntime::projectedZoom,
                soundPreset = coordinator::firearmSoundPreset,
                animateShot = { player, weapon ->
                    activeService.recordZombiesShot(player.uniqueId)
                    scopeRuntime.animateShot(player, weapon)
                },
                showHitMarker = markerRuntime::show,
                practiceViewers = { player -> activeService.zombiesAdventure(player)?.practiceViewers },
                coverRange = { player, origin, direction, distance ->
                    activeService.zombiesAdventure(player)?.coverRange(origin, direction, distance) ?: distance
                },
                worldRocket = rockets::detonate,
                inEvent = { player -> activeService.isParticipant(player.uniqueId) || apocalypse?.isPlaying(player.uniqueId) == true })
            val nameplateRuntime = lifecycle.own(TttNameplateRuntime(
                locale = locale,
                statistics = coordinator::stats,
                onlinePlayer = server::getPlayer,
                currentMatch = { service?.currentMatch() },
                rendererFactory = ::openNameplateRenderer,
            )).also { nameplates = it }
            nameplateRuntime.reconfigure(settings.ui.nameplates)
            val sidebars = requireNotNull(server.servicesManager.load(ArcSidebarService::class.java)) {
                "ARC shared sidebar service is unavailable"
            }
            val sidebar = sidebars.register(this, "ttt", ArcSidebarPriorities.EVENT).also(lifecycle::own)
            val hud = TttHud(this, { settings }, locale, nameplateRuntime, sidebar)
            activeService = ArcEventsService(
                plugin = this,
                settings = { settings },
                locale = locale,
                escrow = escrow,
                items = items,
                firearms = firearms,
                hud = hud,
                lootScene = lootScene,
                smokeGrenades = smokeGrenades,
                network = coordinator,
                debug = debug,
                redisConnected = manager::isConnected,
                arenaPool = arenaPool,
                weaponPoints = weaponPointEditor,
                lootSpawner = lootSpawner,
                packetDisplays = packetDisplays,
                work = activeWork,
                scopes = scopeRuntime,
                scopePreviewItemId = scopePreviewItemIdentity(this),
                shots = shotRuntime, chunkTickets = chunkTickets,
            )
            if (settings.builderZombiesWorld != null) {
                val guide = sidebars.register(this, "builder-zombies", ArcSidebarPriorities.ACTIVITY).also(lifecycle::own)
                activeService.builderGuide = BuilderZombiesSidebar(guide, locale)
            }
            service = activeService
            lifecycle.own(activeService)
            chatIsolation = openConfiguredChatIsolation(settings, activeService)
            lifecycle.registerHealth("runtime") {
                val redisReady = manager.isConnected()
                val dependencies = buildMap {
                    put("redis", redisReady)
                    if (settings.nodeMode == NodeMode.HOST) put("apocalypse_world", apocalypse?.ready == true)
                }
                RuntimeHealthContribution(
                    state = if (dependencies.values.all { it }) RuntimeHealthState.UP else RuntimeHealthState.DEGRADED,
                    recoveryBacklog = escrow.recoveryBacklog(),
                    activeLeases = coordinator.activeLeaseCount(),
                    schemas = mapOf("player_recovery" to RecoveryBatch.FORMAT_VERSION),
                    dependencies = dependencies,
                )
            }
            val eventsDialogs = lifecycle.own(PaperDialogRuntime(this))
            lateinit var apocalypseRuntime: ApocalypseRuntime
            val campaignAccess = if (settings.nodeMode == NodeMode.HOST) ApocalypseCampaignAccess(dataFolder.toPath(), activeWork) else null
            val campaigns = lifecycle.own(ApocalypseCampaignControl(this, locale, campaignAccess, activeWork, { apocalypseRuntime },
                { menu.openApocalypseCampaign(it) }, { menu.openApocalypseFriends(it) }, repository, settings))
            apocalypseRuntime = ApocalypseRuntime(this, { settings }, locale,
                firearms, activeWork, manager, backendTransfer,
                occupied = { id -> activeService.isParticipant(id) || escrow.isLocked(id) || id in escrow.pendingPlayers() },
                queued = coordinator::queueStateForExpedition,
                internalTeleport = activeService::isInternalTeleport,
                returnToOrigin = coordinator::returnPlayer, sourceLayout = sourceLayout,
                packetDisplays = packetDisplays, chunkTickets = chunkTickets, guideDialogs = eventsDialogs,
                openAdmin = { menu.openApocalypseAdmin(it) }, resolveCampaign = campaigns::resolve, admitCampaign = campaigns::mayEnter,
                onCampaignAdmitted = campaigns::admitted, campaignsReady = campaigns::isReady,
                openCampaign = { menu.openApocalypseCampaign(it) }, onInventoryReleased = activeService::handleJoin).also { apocalypse = it; lifecycle.own(it) }
            activeService.independentInventoryOwner = { id -> apocalypseRuntime.isPlaying(id) || apocalypseRuntime.isBusy(id) }
            menu = ArcEventsMenu(this, activeService, items, locale, { settings }, menuLayouts,
                apocEntry = { player -> apocalypseRuntime.enter(player) }, dialogs = eventsDialogs,
                escapeCloses = { player -> server.servicesManager.load(LuckPerms::class.java)?.userManager?.getUser(player.uniqueId)?.cachedData?.metaData?.getMetaValue("arc-menu-escape")?.equals("close", true) == true })
            lifecycle.own(menu)
            val command = ArcEventsCommand(this, activeService, menu, weaponPointEditor, locale, { settings }, ::reloadPlugin, apocalypseRuntime, campaigns)
            menu.bindAdminDialog(command, apocalypseRuntime)
            menu.bindCampaignMenu(campaigns)
            requireNotNull(getCommand("arcevents")).apply {
                setExecutor(command)
                tabCompleter = command
            }
            val worldGunIdentity = scopePreviewItemIdentity(this)
            val worldFirearms = WorldFirearms(this, firearms, locale, scopeRuntime, worldGunIdentity,
                allowed = { player -> !preparing && !apocalypseRuntime.isBusy(player.uniqueId) && !escrow.isLocked(player.uniqueId) && player.uniqueId !in escrow.pendingPlayers() &&
                    !activeService.isParticipant(player.uniqueId) && !activeService.withinProtectedArena(player.location) },
                canTarget = { _, entity -> !activeService.withinProtectedArena(entity.location) &&
                    !activeService.ownsBuilderZombiesMob(entity) && activeService.practiceActorId(entity) == null &&
                    (entity !is org.bukkit.entity.Player || !apocalypseRuntime.isBusy(entity.uniqueId) && !activeService.isParticipant(entity.uniqueId) &&
                        !escrow.isLocked(entity.uniqueId) && entity.uniqueId !in escrow.pendingPlayers()) },
                shots = shotRuntime,
                displays = packetDisplays, ui = { settings.ui }, protectedArena = activeService::withinProtectedArena,
                reloadSounds = { settings.ui.sounds },
                inExpedition = { apocalypseRuntime.isPlaying(it.uniqueId) },
            )
            lifecycle.own(worldFirearms)
            activeService.worldScopeTarget = worldFirearms::scopeTarget
            menu.bindFirearmSettings(firearms, worldFirearms)
            val firearmItems = lifecycle.own(FirearmItems(
                isFirearm = { item -> firearms.state(item) != null || scopePreviewFirearm(worldGunIdentity(item)) != null },
                allowed = { player -> !preparing && !apocalypseRuntime.isBusy(player.uniqueId) && !escrow.isLocked(player.uniqueId) &&
                    (player.uniqueId !in escrow.pendingPlayers() || activeService.isParticipant(player.uniqueId)) },
            ))
            server.pluginManager.registerEvents(firearmItems, this)
            val ammoRecipe = lifecycle.own(FirearmAmmoRecipe(this, firearms))
            server.pluginManager.registerEvents(ammoRecipe, this)
            server.onlinePlayers.forEach(firearmItems::refreshLater)
            val actionHud = lifecycle.own(EventActionHud(packetDisplays, eventActionQuestSuppression(this)) { player, previous ->
                if (preparing || escrow.isLocked(player.uniqueId)) return@EventActionHud null
                val hint = activeService.fishingAdventure(player)?.actionHint()
                    ?: activeService.zombiesAdventure(player)?.rescueHint(player)
                if (hint != null) return@EventActionHud EventActionHudFrame(hint, scopeRuntime.projectedZoom(player.uniqueId) ?: 1f)
                val ammo = activeService.ammoHudState(player) ?: worldFirearms.ammoHudState(player)
                ammo?.hudFrame(previous, player.locale(), locale.generation) { key, values -> locale.render(key, player, values) }
            })
            lifecycle.tasks.runTimer(1, 1) { actionHud.tick(server.onlinePlayers) }
            server.pluginManager.registerEvents(
                ArcEventsListener(activeService, menu, items, worldFirearms, actionHud::clear, ::tryOpenFirearmSettings),
                this,
            )
            server.pluginManager.registerEvents(activeService.arenaLogin, this)
            apocalypseRuntime.start(preparedPlayers)
            coordinator.start()
            activeService.start()
            preparing = false
            if (settings.nodeMode == ru.ruscrafting.events.config.NodeMode.HOST) {
                lifecycle.own(ProxyEventChatBridge(this, activeService::handlesMatchChat))
            }
            lifecycle.ready(
                "server" to settings.serverId,
                "mode" to settings.nodeMode,
                "player_state" to settings.playerStateMode,
                "arena_ready" to activeService.arenaReady(),
                "redis" to manager.isConnected(),
            )
            lifecycle.reportHealthEvery(HEALTH_REPORT_TICKS)
            provisioner.ensureLoadedAsync(settings, activeWork, mandatoryPoints = points::points) { arena, world ->
                preparedWorlds[arena.id] = world
                if (arena.id in arenaPool.readyIds()) logger.info("ArcEvents arena ready id=${arena.id} world=${world.name}")
            }.whenComplete { _, failure -> activeWork.onMain {
                if (pluginRuntime !== lifecycle) return@onMain
                if (failure != null) logger.log(Level.SEVERE, "ArcEvents arena preparation failed; unverified arenas remain closed", failure)
                else logger.info(
                    "ArcEvents enabled node=${settings.serverId} mode=${settings.nodeMode} host=${settings.hostServer} " +
                        "playerState=${settings.playerStateMode} " +
                        "legacyRecovery=${if (settings.playerStateMode == PlayerStateMode.DISPOSABLE) "ignored" else "active"} " +
                        "arenaReady=${activeService.arenaReady()} redisConnected=${manager.isConnected()}",
                )
            } }
        } catch (failure: Throwable) {
            runCatching { lifecycle.health.markDown(); lifecycle.emitHealth() }
            logger.log(Level.SEVERE, "ArcEvents failed closed during startup", failure)
            server.pluginManager.disablePlugin(this)
        }
    }

    override fun onDisable() {
        hotload.prepare()
        hotload.close()
    }

    private fun stopRuntime() {
        if (!lifecycleOpen) return
        lifecycleOpen = false
        pendingClose = runCatching { closeGeneration() }.getOrElse { CompletableFuture.failedFuture(it) }
        // Already queued host-native cleanup is captured and may still need a later Paper tick.
        pendingClose.whenComplete { _, failure ->
            if (failure != null) logger.log(Level.SEVERE, "ArcEvents cleanup failed", failure)
        }
    }

    protected open fun closeGeneration(): CompletableFuture<Unit> {
        preparing = true
        var nativeFailure: Throwable? = null
        fun detach(action: () -> Unit) {
            try { action() } catch (problem: Throwable) {
                if (nativeFailure == null) nativeFailure = problem else nativeFailure.addSuppressed(problem)
            }
        }
        detach { if (::work.isInitialized) work.beginShutdown() }
        detach { escrow?.close() }
        detach { chatIsolation?.close() }
        chatIsolation = null
        val retiring = pluginRuntime
        pluginRuntime = null
        detach { retiring?.close() }
        val sourceDrain = originalContent?.closeAsync() ?: CompletableFuture.completedFuture(Unit)
        originalContent = null
        val apocalypseDrain = apocalypse?.closeCompletion ?: CompletableFuture.completedFuture(Unit)
        apocalypse = null
        var scopeDrain = CompletableFuture.completedFuture(Unit)
        detach { scopeDrain = scopes?.closeAsync() ?: scopeDrain }
        scopes = null
        var markerDrain = CompletableFuture.completedFuture(Unit)
        detach { markerDrain = hitMarkers?.closeAsync() ?: markerDrain }
        hitMarkers = null
        val retiredArenas = arenaProvisioner
        arenaProvisioner = null
        detach { retiredArenas?.close() }
        val nativeDrain = if (::work.isInitialized) work.cleanupDrain() else CompletableFuture.completedFuture(Unit)
        detach { if (::nativeWork.isInitialized) nativeWork.close() }
        detach { if (::workScope.isInitialized) workScope.close() }
        weaponPointStore = null
        nameplates = null
        service = null
        escrow = null
        val drain = if (::io.isInitialized) io.closeAsync {
            var failure: Throwable? = null
            redisLeases.forEach { client ->
                try { client.close() } catch (problem: Throwable) {
                    if (failure == null) failure = problem else failure.addSuppressed(problem)
                } finally { redisLeases.remove(client) }
            }
            failure?.let { throw it }
        } else CompletableFuture.completedFuture(Unit)
        // Durable writes finish before disable returns. Source preparation retires through the hotload barrier below.
        detach { drain.join() }
        detach { hotload.retireGameplayRegistrations() }
        Tasks.reset()
        val displayDrain = packetDisplayRetirement(displayCleanup, serverStopping = !isEnabled && server.isStopping)
        return CompletableFuture.allOf(nativeDrain, displayDrain, scopeDrain, markerDrain, apocalypseDrain, sourceDrain,
            retiredArenas?.closeCompletion ?: CompletableFuture.completedFuture(Unit)).handle { _, failure ->
            nativeFailure?.let { problem -> failure?.let(problem::addSuppressed); throw problem }
            failure?.let { throw it }
            Unit
        }
    }

    private fun reloadPlugin(): CompletableFuture<Result<Unit>> {
        if (reloading) return CompletableFuture.completedFuture(Result.failure(IllegalStateException("ArcEvents reload is already pending")))
        val activeService = service ?: return CompletableFuture.completedFuture(Result.failure(IllegalStateException("ArcEvents service is unavailable")))
        val activeWork = work
        val lifecycle = pluginRuntime
        val current = settings
        val dataRoot = dataFolder.toPath()
        val currentLocale = locale
        val currentLayouts = menuLayouts
        reloading = true
        return activeWork.compute {
            ArcEventsConfig.mergeMissing(dataRoot)
            ArcEventsLocale.mergeMissingFiles(dataRoot)
            val candidate = ArcEventsConfig.inspect(dataRoot)
            val layouts = currentLayouts.prepare(dataRoot)
            ArcEventsLocale.validateFiles(dataRoot)
            Triple(candidate, layouts, currentLocale.prepare())
        }.thenCompose { (candidate, candidateLayouts, candidateLocale) -> activeWork.onMain {
            check(pluginRuntime === lifecycle && settings === current)
            val store = weaponPointStore
            check(store?.isEditing() != true) { "Mandatory weapon point changes are still being persisted" }
            val revision = store?.revision
            val inspector = ArenaRuntimeInspector(this)
            val validation = ArrayDeque<() -> Unit>()
            candidate.arenas.filter { it.enabled }.forEach { arena ->
                validation += {
                    require(server.getWorld(arena.world) != null) { "arena ${arena.id} world is not loaded; world/template changes require a plugin restart" }
                    require(inspector.ready(arena, candidate.ttt.maximumPlayers)) { "arena ${arena.id} is not runtime-ready with the candidate spawn settings" }
                }
                store?.points(arena)?.forEach { point -> validation += {
                    val world = requireNotNull(server.getWorld(arena.world))
                    require(TttLootPlacement.exact(org.bukkit.Location(world, point.x, point.y, point.z)) != null) {
                        "arena ${arena.id} mandatory weapon points are not runtime-ready"
                    }
                } }
            }
            activeWork.capture({ pluginRuntime === lifecycle && settings === current }) {
                validation.removeFirstOrNull()?.invoke()
                validation.isEmpty()
            }.thenCompose { activeWork.onMain {
                check(store?.revision == revision && store?.isEditing() != true) { "Mandatory weapon point state changed during reload" }
        val liveSnapshot = activeService.snapshot()
        val activeMatchId = liveSnapshot.matchId
        ArcEventsReloadPolicy.validate(
            current = current,
            candidate = candidate,
            matchOrReservationActive = activeMatchId != null,
            activeArenaId = activeService.activeArenaId(),
        )
        store?.let {
            candidate.arenas.forEach { arena ->
                require(it.points(arena).size <= arena.weaponCount) {
                    "arena ${arena.id} has more mandatory weapon points than weapon-count"
                }
            }
        }
        settings = candidate
        val previousLocale = locale.apply(candidateLocale)
        val worldRuntime = ArenaWorldProvisioner(this)
        try {
            worldRuntime.applyRuntimeTuning(candidate)
            nameplates?.reconfigure(candidate.ui.nameplates)
            activeService.reconfigureRuntime()
        } catch (failure: Throwable) {
            settings = current
            locale.apply(previousLocale)
            runCatching { worldRuntime.applyRuntimeTuning(current) }.onFailure(failure::addSuppressed)
            runCatching { nameplates?.reconfigure(current.ui.nameplates) }.onFailure(failure::addSuppressed)
            runCatching(activeService::reconfigureRuntime).onFailure(failure::addSuppressed)
            throw failure
        }
        menu.replaceMenus(candidateLayouts)
        Unit
            } }
        }.thenCompose { it } }.handle { _, failure -> failure }.thenCompose { failure -> activeWork.onMain {
            if (pluginRuntime === lifecycle) reloading = false
            if (failure == null) Result.success(Unit) else {
                logger.log(Level.WARNING, "ArcEvents reload was rejected", failure)
                Result.failure(failure)
            }
        } }
    }

    private fun openConfiguredChatIsolation(
        candidate: ArcEventsConfig,
        activeService: ArcEventsGameplayBoundary,
    ): AutoCloseable? {
        if (!candidate.packetChatIsolationEnabled) return null
        return PacketEventsChatIsolation.open(activeService).also {
            logger.info("ArcEvents participant chat isolation enabled through PacketEvents")
        }
    }

    private fun openNameplateRenderer(
        options: PaperNameplateOptions,
        minimumViewAlignment: Double,
    ): PaperPlayerNameplates {
        val nativeVisibility = ViewAlignedPaperNameplateVisibilityPolicy(
            NativePaperNameplateVisibilityPolicy(options),
            minimumViewAlignment,
        )
        return PaperPlayerNameplates.open(
            plugin = this,
            options = options,
            displays = PacketPaperNameplateDisplayFactory(packetDisplays, options),
            visibility = PaperNameplateVisibilityPolicy { viewer, target ->
                nativeVisibility.canView(viewer, target) &&
                    service?.canViewNameplate(viewer.uniqueId, target.uniqueId) == true
            },
        )
    }

    private fun saveResourceIfMissing(path: String) {
        if (!Files.isRegularFile(dataFolder.toPath().resolve(path))) saveResource(path, false)
    }

    private companion object {
        const val HEALTH_REPORT_TICKS = 1_200L
    }
}

/** Final server disconnect clears client-only displays when their last cleanup tick is cancelled. */
internal fun packetDisplayRetirement(close: CompletableFuture<Void>, serverStopping: Boolean): CompletableFuture<Void> {
    if (!serverStopping) return close
    return close.exceptionally { failure ->
        var cause = failure
        while (cause is CompletionException && cause.suppressed.isEmpty()) cause = cause.cause ?: break
        if (cause !is CancellationException || cause.cause != null || cause.suppressed.isNotEmpty()) throw failure
        null
    }
}

/** Loaded worlds retain their generators and therefore this plugin's classloader. */
internal fun arenaGeneratorReplacementBarrier(worlds: Iterable<org.bukkit.World>): CompletableFuture<Unit> {
    val retained = worlds.filter { world ->
        val generator = world.generator
        generator is ZombiesArenaGenerator || generator is FishingArenaGenerator || generator is DisasterArenaGenerator || generator is TttCitadelChunkGenerator || generator is EmptyArenaChunkGenerator ||
            generator is ru.ruscrafting.events.paper.apocalypse.ApocalypseChunkGenerator || generator is ru.ruscrafting.events.paper.apocalypse.ApocalypseOriginalGenerator
    }.map { it.name }.sorted()
    return if (retained.isEmpty()) CompletableFuture.completedFuture(Unit)
    else CompletableFuture.failedFuture(IllegalStateException(
        "Code replacement requires coordinated restart or separately validated world evacuation and unload: ${retained.joinToString()}",
    ))
}
