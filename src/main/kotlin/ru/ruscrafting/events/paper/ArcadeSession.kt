package ru.ruscrafting.events.paper

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.config.PlayerStateMode
import ru.ruscrafting.events.domain.*
import ru.ruscrafting.events.network.QueueEntry
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import kotlin.math.ceil

/** Paper presentation for arcade modes. The existing host owns escrow, routing and the arena lease. */
class ArcadeSession(
    private val plugin: Plugin,
    private val settings: () -> ArcEventsConfig,
    private val locale: ArcEventsLocale,
    private val items: TttItems,
    private val firearms: TttFirearms,
    private val arenaPool: ArenaPool,
    private val network: EventNetworkCoordinator,
    private val escrow: PlayerStateEscrow,
    private val teleport: (Player, EventLocation) -> Unit,
    private val recover: (Player, (Result<PlayerRecovery?>) -> Unit) -> Unit,
    private val recovered: (Player, PlayerRecovery) -> Unit,
    private val clearWeaponState: (UUID) -> Unit,
    private val packetDisplays: PaperPacketDisplays,
    private val clock: () -> Long,
    private val hud: TttHud,
    private val work: EventWork? = null,
    private val practiceOpponent: (UUID) -> LivingEntity? = { null },
    private val chunkTickets: ru.arc.paper.chunk.PaperChunkTicketRegistry? = null,
    private val crownHit: (Player, UUID, Double) -> Boolean = { _, _, _ -> false },
) {
    val runtime = ArcadeMatchRuntime(clock)
    val current: ArcadeMatch? get() = runtime.current
    private var resultShown = false
    private var restoreAt = 0L
    private var hazardAt = 0L
    private var disasterFrames: ScheduledTask? = null
    private val bars = mutableMapOf<UUID, BossBar>()
    private val recentAttacks = RecentAttackLedger(clock = clock)
    private var hazardVictim: UUID? = null
    private var fishing: FishingAdventure? = null
    private var zombies: ZombiesAdventure? = null
    private var crown: CrownRound? = null
    private var breach: BreachRound? = null
    private var breachFrames: ScheduledTask? = null
    private var gadgets: CrownGadgets? = null
    internal var zombiesPracticeDifficulty: ZombiesDifficulty? = null
        private set
    internal var builderZombiesArea: BuilderZombiesArea? = null
        private set
    private var practiceRoster: PracticeRoster? = null
    private var practiceCompanions: ArcadePracticeCompanions? = null

    internal fun start(matchId: UUID, mode: EventMode, entries: List<QueueEntry>, players: List<Player>, rules: ArcadeRules,
        practice: PracticeRoster? = null, zombiesPracticeDifficulty: ZombiesDifficulty? = null,
        builderArea: BuilderZombiesArea? = null, builderAdmissionCurrent: () -> Boolean = { true }): CompletableFuture<Unit> {
        check(current == null)
        require(entries.map { UUID.fromString(it.playerId) }.toSet() == players.map { it.uniqueId }.toSet())
        require(players.distinctBy { it.uniqueId }.size == players.size)
        require(entries.all { it.mode == mode.id })
        check(players.none { escrow.pendingAnotherMatch(it.uniqueId, matchId) }) { "Player still has recovery from another match" }
        val arena = requireNotNull(arenaPool.active())
        resultShown = false
        require(practice == null || practice.matchId == matchId && players.singleOrNull()?.uniqueId == practice.ownerId)
        require(zombiesPracticeDifficulty == null || mode == EventMode.ZOMBIES && QueueEntry.isPracticeMatch(matchId))
        require(builderArea == null || zombiesPracticeDifficulty != null && players.size in 1..BuilderZombiesArea.MAX_PLAYERS &&
            arena.spawns.size == players.size && settings().playerStateMode == PlayerStateMode.PRESERVE)
        val extendedZombiesRound = zombiesPracticeDifficulty != null && zombiesPracticeDifficulty != ZombiesDifficulty.CLASSIC
        val matchRules = if (extendedZombiesRound) rules.copy(roundSeconds = 7_200) else rules
        runtime.start(matchId, mode, entries.map(QueueEntry::queuedPlayer) + practice?.bots.orEmpty(), matchRules,
            extendedZombiesRound = extendedZombiesRound)
        practiceRoster = practice
        this.zombiesPracticeDifficulty = zombiesPracticeDifficulty
        builderZombiesArea = builderArea
        var mutationAttempted = false
        val preservePlayerState = settings().playerStateMode == PlayerStateMode.PRESERVE
        val originWorlds = builderArea?.let { players.associateWith(Player::getWorld) }
        fun stillPreparing() = current?.let { live ->
            live.matchId == matchId && live.phase == MatchPhase.PREPARING && players.all { player ->
                player.isOnline && (builderArea == null || live.participants[player.uniqueId]?.status == ParticipantStatus.RESERVED)
            }
        } == true
        fun beforeBuilderTransfer() = stillPreparing() && builderAdmissionCurrent() &&
            originWorlds?.all { (player, world) -> player.world === world } != false
        val applyPlayer: (IndexedValue<Player>) -> Unit = apply@{ (slot, player) ->
            val preparing = current?.takeIf { it.matchId == matchId && it.phase == MatchPhase.PREPARING } ?: return@apply
            if (!player.isOnline || preparing.participants[player.uniqueId]?.status != ParticipantStatus.RESERVED) return@apply
            check(builderArea?.readyFor(arena.spawns) != false) { "The builder practice floor changed during preparation" }
            mutationAttempted = true
            resetPlayer(player)
            player.inventory.clear()
            player.inventory.armorContents = arrayOfNulls(4)
            player.inventory.setItemInOffHand(null)
            val point = if (preparing.mode == EventMode.BREACH)
                BreachRound.spawn(requireNotNull(plugin.server.getWorld(arena.world)), preparing, player.uniqueId)
            else arena.spawnFor(slot, players.size)
            if (mode == EventMode.FISHING) {
                val config = settings()
                val adventure = FishingAdventure(plugin, locale, items, firearms, config.fishing, matchId, player,
                    requireNotNull(plugin.server.getWorld(point.world)), teleport, ::hurt, {
                        if (current?.matchId == matchId && current?.phase == MatchPhase.ACTIVE && isAlive(player.uniqueId)) {
                            runtime.completeFishing(player.uniqueId)
                            showResult()
                        }
                    }, packetDisplays, clock, work, ui = { settings().ui })
                fishing = adventure
                // Admission is complete. Send the rod in the same mutation as the first teleport.
                adventure.equipForArrival()
            }
            teleport(player, point)
            if (preservePlayerState) player.saveData()
        }
        val mutatePlayers: () -> CompletableFuture<Unit> = {
            // At most three local players. Do not leave an early arrival unarmed across capture ticks.
            if (work == null || builderArea != null) {
                check(builderArea == null || beforeBuilderTransfer()) { "The builder practice roster changed during capture" }
                players.withIndex().forEach(applyPlayer)
                CompletableFuture.completedFuture(Unit)
            } else {
                val iterator = players.withIndex().iterator()
                work.capture(::stillPreparing) {
                    if (iterator.hasNext()) applyPlayer(iterator.next())
                    !iterator.hasNext()
                }
            }
        }
        val operation = runCatching {
            if (mode == EventMode.BREACH) {
                check(settings().canHostBreach)
                BreachArena.checkLayout(arena, requireNotNull(plugin.server.getWorld(arena.world)))
            }
            if (preservePlayerState) escrow.commitThenMutateStagesAsync(matchId, players,
                entries.associate { UUID.fromString(it.playerId) to it.originServer }, clock(),
                if (builderArea == null) ::stillPreparing else ::beforeBuilderTransfer,
            ) { mutatePlayers() }.thenApply { Unit } else mutatePlayers()
        }.getOrElse { CompletableFuture.failedFuture(it) }
        return operation.handle { _, failure -> failure }.thenCompose { failure -> onMain {
            if (failure != null) {
                if (!mutationAttempted && this.current?.matchId == matchId) {
                    if (preservePlayerState) {
                        runCatching { escrow.pendingPlayers(matchId) }.onSuccess { pending ->
                            players.filter { it.uniqueId !in pending }.forEach { runtime.markRecoveryApplied(it.uniqueId) }
                        }
                    } else players.forEach { runtime.markRecoveryApplied(it.uniqueId) }
                }
                throw failure
            }
            check(stillPreparing() && players.all { builderArea?.contains(it.location) != false }) { "Arcade preparation superseded" }
            if (mode == EventMode.FISHING) requireNotNull(fishing).prepareAsync()
            else CompletableFuture.completedFuture(Unit)
        } }.thenCompose { it }
    }

    private fun <T> onMain(action: () -> T): CompletableFuture<T> = if (work == null) {
        runCatching(action).fold(CompletableFuture<T>::completedFuture, CompletableFuture<T>::failedFuture)
    } else work.onMain(action)

    fun confirmRoster(): Boolean = try {
        openRound()
    } catch (failure: Exception) {
        plugin.logger.log(Level.SEVERE, "ArcEvents could not open ${current?.mode} ${current?.matchId}", failure)
        cancel(MatchEndReason.SHUTDOWN)
        false
    }

    private fun openRound(): Boolean {
        if (current?.phase != MatchPhase.PREPARING) return false
        val match = runtime.beginCountdown()
        if (match.mode == EventMode.BREACH) {
            startBreach(match)
            return true
        }
        online().forEach { player ->
            val title = when (match.mode) {
                EventMode.GUN_GAME, EventMode.CROWN -> locale.render("opening.${match.mode.id}-title", player)
                EventMode.DISASTERS -> locale.render("opening.disasters-title", player, mapOf("hazard" to hazardName(player)))
                EventMode.FISHING -> locale.render("opening.fishing-title", player)
                EventMode.ZOMBIES -> if (builderZombiesArea != null) locale.render("zombies.outpost.title", player)
                    else locale.render("zombies.wave-title", player, mapOf("wave" to locale.text(1), "total" to locale.text(zombiesRules().waves)))
                EventMode.TTT, EventMode.BREACH -> error("This mode owns its introduction")
            }
            val objective = when {
                builderZombiesArea != null -> "zombies.outpost.objective"
                match.mode == EventMode.DISASTERS -> "arcade.hazard-${hazardId()}-guide"
                else -> "opening.${match.mode.id}"
            }
            player.showEventOpening(title, locale.render(objective, player))
        }
        if (builderZombiesArea != null || match.mode == EventMode.FISHING && match.rules.countdownSeconds == 0) {
            // The roster is final and the players have landed with their kits. Start in this turn.
            tick()
            return current?.phase == MatchPhase.ACTIVE
        }
        updateHud(match)
        return true
    }

    private fun startBreach(match: ArcadeMatch) {
        val arena = requireNotNull(arenaPool.active())
        val world = requireNotNull(plugin.server.getWorld(arena.world))
        val round = BreachRound(world, locale, items, firearms, BreachMarkers(packetDisplays, world))
        breach = round
        var config = settings()
        var ui = config.ui
        fun frame() {
            val before = current ?: return
            if (breach !== round || before.matchId != match.matchId ||
                before.phase != MatchPhase.ACTIVE && before.phase != MatchPhase.COUNTDOWN) return
            val viewers = online()
            val bot = practiceRoster?.bots?.singleOrNull()?.playerId?.let { id ->
                practiceOpponent(id)?.let { id to it }
            }
            val after = runtime.tick(round.holds(before, viewers, bot))
            if (after.phase == MatchPhase.RESOLVING) {
                showResult()
                return
            }
            val latest = settings()
            if (latest !== config) {
                config = latest
                ui = latest.ui
            }
            val changed = round.sync(after, viewers, clock(), ui) { player, point ->
                clearWeaponState(player.uniqueId)
                resetPlayer(player)
                teleport(player, point)
            }
            if (changed) updateHud(after)
        }
        frame()
        // The ordinary arcade tick is once a second. Observe an interrupted hold on the very next game tick.
        breachFrames = Tasks.scheduler.runTimer(1L, 1L) {
            runCatching { frame() }.onFailure { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents could not update Breach ${match.matchId}", failure)
                if (breach === round) cancel(MatchEndReason.SHUTDOWN)
            }
        }
    }

    fun choosingKit(id: UUID): Boolean = current?.let { match ->
        match.breach?.stage == BreachStage.READY &&
            (match.phase == MatchPhase.PREPARING || match.phase == MatchPhase.COUNTDOWN || match.phase == MatchPhase.ACTIVE) &&
            isParticipant(id)
    } == true

    fun interruptBreachHold(id: UUID, destination: Location?) {
        val hold = current?.breach?.holds?.get(id) ?: return
        if (destination == null || breach?.siteAt(destination) != hold.site) runtime.interruptBreachHold(id)
    }

    fun breachPaused(): Boolean = current?.let { match ->
        match.breach != null && (match.breach.stage == BreachStage.READY || clock() >= (match.deadlineMs ?: 0L))
    } == true

    fun participant(id: UUID): ArcadePlayer? = current?.participants?.get(id)
    fun isParticipant(id: UUID) = participant(id)?.status?.let { it != ParticipantStatus.RESTORED } == true
    fun isAlive(id: UUID) = participant(id)?.status == ParticipantStatus.ALIVE
    fun secondsRemaining(): Int = if (current?.mode == EventMode.DISASTERS && current?.phase == MatchPhase.ACTIVE)
        ceil((hazardAt - clock()).coerceAtLeast(0) / 1000.0).toInt() else runtime.phaseSecondsRemaining()

    fun tick() {
        val before = current ?: return
        // Async recovery can mark the final participant restored between host ticks.
        // COMPLETED still owns the arena until the durable recovery gate releases it.
        if (before.phase in setOf(MatchPhase.RESTORING, MatchPhase.COMPLETED)) { restorePlayers(); return }
        if (before.phase == MatchPhase.CANCELLED) { beginRestoration(); return }
        if (before.phase == MatchPhase.RESOLVING) {
            showResult()
            if (clock() >= restoreAt) beginRestoration()
            return
        }
        if (before.phase == MatchPhase.PREPARING) return
        if (before.mode == EventMode.BREACH) {
            updateHud(before)
            return
        }
        val now = clock()
        val match = runtime.tick()
        if (match.phase == MatchPhase.RESOLVING) { showResult(); return }
        if (match.phase != before.phase) {
            when (match.phase) {
                MatchPhase.ACTIVE -> {
                    val roster = online()
                    val arena = requireNotNull(arenaPool.active())
                    if (match.mode == EventMode.CROWN) {
                        val actor = { id: UUID -> plugin.server.getPlayer(id) ?: practiceOpponent(id) }
                        crown = CrownRound(match, locale, { settings().ui.sounds }, actor)
                        gadgets = CrownGadgets(match.matchId, { current }, actor, packetDisplays, { settings().ui }, crownHit, clock)
                    }
                    // Builder practice and fishing already reset and equipped the party during preparation.
                    if (builderZombiesArea == null && match.mode != EventMode.FISHING) roster.forEachIndexed { slot, player ->
                        resetPlayer(player)
                        spawn(player, arena, arena.spawnFor(slot, roster.size))
                        giveLoadout(player)
                    }
                    if (practiceRoster != null && match.mode in setOf(EventMode.DISASTERS, EventMode.FISHING)) {
                        practiceCompanions = ArcadePracticeCompanions(plugin, packetDisplays, roster.single(), match.mode,
                            match.matchId, locale, practiceRoster?.bots?.singleOrNull()).also { it.start() }
                    }
                    if (match.mode == EventMode.DISASTERS) {
                        practiceCompanions?.resetRound()
                        beginHazard(match, now)
                        roster.forEach { player -> player.sendEventMessage(locale.render("arcade.disaster-warning", player,
                            mapOf("hazard" to hazardName(player), "seconds" to locale.text(DisastersFootprint.WARNING_MS / 1_000)))) }
                    }
                    if (match.mode == EventMode.ZOMBIES) {
                        val adventure = ZombiesAdventure(plugin, locale, items, firearms, zombiesRules(),
                            match.matchId, roster.first().world, roster,
                            active = { current?.matchId == match.matchId && current?.phase == MatchPhase.ACTIVE },
                            isAlive = ::isAlive,
                            revivePlayer = { player ->
                                val spectator = player.gameMode == GameMode.SPECTATOR
                                runtime.reviveZombies(player.uniqueId)
                                resetPlayer(player)
                                if (spectator) {
                                    val nearby = zombies?.respawnPoint()
                                    if (nearby != null) teleport(player, EventLocation(nearby.world.name, nearby.x, nearby.y, nearby.z, -90f, 0f))
                                    else spawn(player)
                                }
                            }, hurt = ::hurt, killed = runtime::recordZombieKill,
                            complete = { won ->
                                if (current?.matchId == match.matchId && current?.phase == MatchPhase.ACTIVE) {
                                    runtime.completeZombies(won, zombies?.director?.completedWaves ?: 0)
                                    showResult()
                                }
                            }, clearWeaponState = clearWeaponState, displays = packetDisplays,
                            sounds = { settings().ui.sounds }, particles = { settings().ui.particles }, clock = clock,
                            builderArea = builderZombiesArea, chunkTickets = chunkTickets)
                        zombies = adventure
                        adventure.start()
                    }
                    if (match.mode == EventMode.FISHING) {
                        try {
                            requireNotNull(fishing).start()
                        } catch (failure: Exception) {
                            plugin.logger.log(Level.SEVERE, "Could not start fishing match ${match.matchId}", failure)
                            cancel(MatchEndReason.ADMIN)
                            return
                        }
                    }
                }
                else -> Unit
            }
        }
        if (match.phase == MatchPhase.ACTIVE) {
            if (match.mode.isRespawningPvp) {
                crown?.tick(match, now, online()) { player ->
                    clearWeaponState(player.uniqueId)
                    giveLoadout(player)
                }
                match.participants.values.filter { it.status == ParticipantStatus.DEAD && (it.respawnAtMs ?: Long.MAX_VALUE) <= now }
                    .forEach { state ->
                        val bot = practiceRoster?.bots?.any { it.playerId == state.playerId } == true
                        val player = if (bot) null else plugin.server.getPlayer(state.playerId)?.takeIf(Player::isOnline) ?: return@forEach
                        if (runtime.respawn(state.playerId).phase == MatchPhase.RESOLVING) { showResult(); return }
                        if (player != null) {
                            resetPlayer(player)
                            spawn(player)
                            giveLoadout(player)
                            player.sendEventMessage(locale.render("arcade.respawn", player))
                        }
                    }
            } else if (match.mode == EventMode.DISASTERS) {
                tickDisasters()
            } else if (match.mode == EventMode.FISHING) {
                fishing?.tick()
                fishing?.let { practiceCompanions?.tick(it.snapshot().stage, "", true) }
            }
            else if (match.mode == EventMode.ZOMBIES) zombies?.tick()
        }
        current?.let(::updateHud)
    }

    fun cancel(reason: MatchEndReason) {
        val match = current ?: return
        if (match.phase == MatchPhase.COMPLETED) return
        if (match.phase == MatchPhase.RESTORING) { restorePlayers(); return }
        if (match.phase == MatchPhase.RESOLVING) { beginRestoration(); return }
        if (match.phase != MatchPhase.CANCELLED) runtime.cancel(reason)
        beginRestoration()
    }

    fun disconnect(player: Player) {
        if (!isParticipant(player.uniqueId)) return
        val wasCountingDown = current?.phase == MatchPhase.COUNTDOWN
        val after = runtime.disconnect(player.uniqueId)
        if (practiceRoster?.ownerId == player.uniqueId && current?.phase in setOf(MatchPhase.ACTIVE, MatchPhase.PREPARING, MatchPhase.COUNTDOWN)) {
            runtime.cancel(MatchEndReason.ADMIN)
        }
        // PlayerQuitEvent still exposes the departing player as online; restoring there rejects teleport.
        val departingMatchId = current?.takeIf { it.phase == MatchPhase.CANCELLED || it.phase == MatchPhase.RESOLVING }?.matchId
        if (departingMatchId != null) Tasks.scheduler.runLater(1L) {
            val live = current?.takeIf { it.matchId == departingMatchId } ?: return@runLater
            if (live.phase == MatchPhase.CANCELLED || live.phase == MatchPhase.RESOLVING && online().isEmpty()) beginRestoration()
        }
        if (wasCountingDown) cleanup("title") { player.clearTitle() }
        clearPlayerEffects(player)
        cleanup("gadgets") { gadgets?.remove(player.uniqueId) }
        cleanup("zombies") { zombies?.disconnect(player) }
        cleanup("crown") { crown?.syncHolder(after, online()) }
        if (after.phase == MatchPhase.RESOLVING) cleanup("result") { showResult() }
    }

    private inline fun cleanup(part: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            plugin.logger.log(Level.WARNING, "ArcEvents ${current?.matchId} cleanup failed for $part", failure)
        }
    }

    private fun clearPlayerEffects(player: Player) {
        cleanup("fishing") { closeFishing() }
        cleanup("weapons") { clearWeaponState(player.uniqueId) }
        cleanup("HUD") { removeHud(player) }
    }

    fun markRecovered(player: Player, recovery: PlayerRecovery) {
        val match = current ?: return
        if (match.matchId != recovery.matchId || player.uniqueId !in match.participants) return
        // Release gameplay locks before presentation cleanup can throw.
        runtime.markRecoveryApplied(player.uniqueId)
        if (!player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player) return
        clearPlayerEffects(player)
        cleanup("restored zombies") { zombies?.disconnect(player, restored = true) }
    }

    // The host refreshes the HUD once per second. A player action can fall between that tick and the deadline.
    fun crownFinished(): Boolean {
        val match = current ?: return false
        if (match.mode != EventMode.CROWN) return false
        if (match.phase != MatchPhase.ACTIVE) return true
        if (runtime.tick().phase != MatchPhase.RESOLVING) return false
        showResult()
        return true
    }

    fun shouldCancelDamage(victimId: UUID, attackerId: UUID?, projectile: Boolean, projectileMatchId: UUID?): Boolean {
        val match = current ?: return false
        if (projectileMatchId != null && projectileMatchId != match.matchId) return true
        val victim = participant(victimId)?.takeUnless { it.status == ParticipantStatus.RESTORED }
        val attacker = attackerId?.let(::participant)?.takeUnless { it.status == ParticipantStatus.RESTORED }
        if (victim == null && attacker == null) return projectileMatchId != null
        if (match.phase != MatchPhase.ACTIVE || victim?.status != ParticipantStatus.ALIVE) return true
        if (projectile && projectileMatchId != match.matchId) return true
        if (attackerId != null && attacker?.status != ParticipantStatus.ALIVE) return true
        if (crownFinished()) return true
        if (match.mode == EventMode.BREACH) return !match.canBreachDamage(attackerId, victimId, clock())
        if (match.mode == EventMode.FISHING) return attackerId != null || hazardVictim != victimId
        if (match.mode == EventMode.ZOMBIES) return attackerId != null || hazardVictim != victimId
        if (match.mode == EventMode.DISASTERS) return !match.disasterActive || (attackerId != null) || hazardVictim != victimId
        val now = clock()
        if ((victim.protectedUntilMs ?: 0) > now || (attacker?.protectedUntilMs ?: 0) > now) return true
        return false
    }

    fun recordAttack(victim: UUID, attacker: UUID?, firearmId: FirearmId?) {
        val match = current ?: return
        if ((match.mode == EventMode.CROWN || match.mode == EventMode.GUN_GAME && firearmId != null) &&
            attacker != null && isAlive(attacker) && isAlive(victim)) {
            recentAttacks.record(match.matchId, victim, attacker, firearmId)
        }
    }

    fun eliminate(player: Player, killerId: UUID?, knifeKill: Boolean = false) {
        val before = current ?: return
        if (before.phase != MatchPhase.ACTIVE || !isAlive(player.uniqueId)) return
        val recent = recentAttacks.consume(before.matchId, player.uniqueId)
        val killer = killerId ?: recent?.attackerId?.takeUnless { before.mode == EventMode.CROWN }
        val firearmId = recent?.takeIf { !knifeKill && it.attackerId == killer }?.firearmId
        val botKnife = before.mode == EventMode.GUN_GAME && practiceRoster?.bots?.any { it.playerId == killer } == true &&
            before.participants[killer]?.stage == GunGameProgression.knifeStage
        val gadget = before.mode == EventMode.CROWN && recent != null && recent.attackerId == killer && recent.firearmId == null
        val after = runtime.eliminate(player.uniqueId, killer, knifeKill || botKnife, firearmId, crownGadget = gadget)
        if (after.participants[player.uniqueId]?.status != ParticipantStatus.DEAD) {
            if (after.phase == MatchPhase.RESOLVING) showResult()
            return
        }
        if (before.mode == EventMode.ZOMBIES) {
            zombies?.down(player)
            return
        }
        gadgets?.remove(player.uniqueId)
        clearWeaponState(player.uniqueId)
        player.gameMode = GameMode.SPECTATOR
        player.inventory.clear()
        player.inventory.setItemInOffHand(null)
        if (after.mode == EventMode.BREACH) {
            if (after.phase == MatchPhase.ACTIVE) player.sendEventMessage(locale.render("arcade.breach-out", player))
            onElimination(before, after, killer)
            return
        }
        val seconds = if (after.mode.isRespawningPvp) after.rules.respawnSeconds else ceil((hazardAt - clock()).coerceAtLeast(0) / 1000.0).toInt()
        if (after.mode != EventMode.FISHING) player.sendEventMessage(locale.render("arcade.eliminated", player, mapOf("seconds" to locale.text(seconds))))
        onElimination(before, after, killer)
    }

    fun useKnife(attacker: Player, victim: Player): Boolean {
        val match = current ?: return false
        if (match.mode != EventMode.GUN_GAME || participant(attacker.uniqueId)?.stage != GunGameProgression.knifeStage) return false
        if (items.kind(attacker.inventory.itemInMainHand) != EventItemKind.ARCADE_KNIFE ||
            !items.belongsTo(attacker.inventory.itemInMainHand, match.matchId.toString())) return false
        if (shouldCancelDamage(victim.uniqueId, attacker.uniqueId, false, null)) return false
        eliminate(victim, attacker.uniqueId, knifeKill = true)
        return true
    }

    internal fun eliminatePracticeFighter(victim: UUID, killer: UUID, firearm: FirearmId?) {
        val before = current ?: return
        if (!before.mode.isArcadePvp || before.phase != MatchPhase.ACTIVE || practiceRoster?.bots?.none { it.playerId == victim } != false) return
        val after = runtime.eliminate(victim, killer, knifeKill = before.mode == EventMode.GUN_GAME && firearm == null,
            firearmId = firearm, crownGadget = before.mode == EventMode.CROWN && firearm == null)
        onElimination(before, after, killer)
    }

    private fun onElimination(before: ArcadeMatch, after: ArcadeMatch, killer: UUID?) {
        val old = killer?.let(before.participants::get)
        val scored = killer?.let(after.participants::get)
        if (old != null && scored != null && scored.kills > old.kills) {
            plugin.server.getPlayer(scored.playerId)?.let { player ->
                if (old.stage != scored.stage) { clearWeaponState(scored.playerId); giveLoadout(player) }
                if (settings().ui.sounds) player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, .7f, 1.75f)
            }
        }
        crown?.syncHolder(after, online())
        if (after.phase == MatchPhase.RESOLVING) showResult()
    }

    fun useCrownGadget(player: Player, kind: EventItemKind): Boolean {
        val match = current ?: return false
        val held = player.inventory.itemInMainHand
        if (match.mode != EventMode.CROWN || match.phase != MatchPhase.ACTIVE || !isAlive(player.uniqueId) ||
            held.amount != 1 || items.kind(held) != kind || !items.belongsTo(held, match.matchId.toString())) return false
        if (crownFinished()) return false
        if ((participant(player.uniqueId)?.protectedUntilMs ?: 0L) > clock()) {
            player.sendEventActionBar(locale.render("arcade.crown-protected", player))
            return false
        }
        val effects = gadgets ?: return false
        if (!effects.use(player, kind)) {
            val hint = when {
                effects.inUse(player.uniqueId, kind) -> "arcade.crown-busy"
                kind == EventItemKind.CROWN_MINE -> "arcade.crown-mine-floor"
                else -> return false
            }
            player.sendEventActionBar(locale.render(hint, player))
            return false
        }
        player.inventory.setItemInMainHand(org.bukkit.inventory.ItemStack.empty())
        player.inventory.heldItemSlot = 0
        return true
    }

    fun sendChat(player: Player, message: Component) {
        val sender = participant(player.uniqueId) ?: return
        if (sender.status in setOf(ParticipantStatus.DISCONNECTED, ParticipantStatus.RESTORED)) return
        val cooperative = current?.mode == EventMode.ZOMBIES
        val living = cooperative || sender.status in setOf(ParticipantStatus.ALIVE, ParticipantStatus.RESERVED)
        val teams = current?.breach
        online().filter {
            (teams == null || teams.team(player.uniqueId) == teams.team(it.uniqueId)) &&
                (cooperative || (participant(it.uniqueId)?.status in setOf(ParticipantStatus.ALIVE, ParticipantStatus.RESERVED)) == living)
        }
            .forEach { viewer -> viewer.sendEventMessage(locale.render(if (living) "chat.match-message" else "chat.spectator-message", viewer,
                mapOf("range" to locale.render("chat.range.global", viewer), "player" to Component.text(player.name), "message" to message))) }
    }

    fun status(player: Player) {
        val match = current ?: return
        if (!isParticipant(player.uniqueId)) {
            player.sendEventMessage(locale.render("match.unavailable", player))
            return
        }
        if (match.mode == EventMode.FISHING && match.phase == MatchPhase.ACTIVE && fishing != null) {
            player.sendEventMessage(requireNotNull(fishing).hud())
            return
        }
        if (match.mode == EventMode.ZOMBIES && zombies != null) {
            player.sendEventMessage(requireNotNull(zombies).hud(player))
            return
        }
        if (match.mode == EventMode.BREACH && (match.phase == MatchPhase.ACTIVE || match.phase == MatchPhase.COUNTDOWN)) {
            player.sendEventMessage(requireNotNull(breach).hud(match, player, secondsRemaining()))
            return
        }
        if (match.mode == EventMode.CROWN && match.phase == MatchPhase.ACTIVE) {
            player.sendEventMessage(requireNotNull(crown).hud(match, player, clock(), secondsRemaining()))
            return
        }
        player.sendEventMessage(locale.render("arcade.status", player, mapOf(
            "mode" to modeName(player), "phase" to locale.render("phase.${match.phase.name.lowercase()}", player),
            "seconds" to locale.text(secondsRemaining()), "score" to locale.text(participant(player.uniqueId)?.let { if (match.mode == EventMode.GUN_GAME) it.kills else it.score } ?: 0),
        )))
    }

    internal fun pvpFirearm(id: UUID): FirearmId? = when (current?.mode) {
        EventMode.CROWN -> requireNotNull(crown).weapon
        EventMode.BREACH -> BreachRound.KITS.first()
        else -> GunGameProgression.firearmAt(requireNotNull(participant(id)).stage)
    }

    private fun giveLoadout(player: Player) {
        val match = requireNotNull(current)
        player.inventory.clear()
        player.inventory.setItemInOffHand(null)
        if (!match.mode.isRespawningPvp) return
        val firearm = pvpFirearm(player.uniqueId)
        if (firearm == null) player.inventory.setItem(0, items.arcadeKnife(player, match.matchId.toString()))
        else {
            player.inventory.setItem(0, firearms.firearmItem(firearm, player, match.matchId.toString()))
            if (match.mode == EventMode.CROWN) {
                player.inventory.setItem(1, items.crownGrenade(player, match.matchId.toString()))
                player.inventory.setItem(2, items.crownMine(player, match.matchId.toString()))
            }
            val reserve = if (match.mode == EventMode.CROWN) 9..12 else 1..4
            for (slot in reserve) player.inventory.setItem(slot, firearms.ammunition(player, match.matchId.toString(), 64))
        }
        player.inventory.heldItemSlot = 0
    }

    private fun spawn(player: Player, arena: ArenaSettings = requireNotNull(arenaPool.active()), initial: EventLocation? = null) {
        if (current?.mode?.isRespawningPvp != true) { teleport(player, arena.playerSpawn); return }
        val world = requireNotNull(plugin.server.getWorld(arena.world))
        val distributedSpawns = arena.spawns.size > 1
        fun safe(point: EventLocation): Boolean {
            val location = Location(world, point.x, point.y, point.z)
            return (!distributedSpawns || world.isChunkLoaded(location.blockX shr 4, location.blockZ shr 4)) && location.hasArenaFooting()
        }
        if (distributedSpawns && initial != null && safe(initial)) {
            teleport(player, initial)
            return
        }
        val points = if (distributedSpawns) arena.spawns else arena.lootSpawns + arena.spawns
        val humans = online().filter { it.uniqueId != player.uniqueId && isAlive(it.uniqueId) }.map(Player::getLocation)
        val bots = practiceRoster?.bots.orEmpty().filter { isAlive(it.playerId) }.mapNotNull { practiceOpponent(it.playerId)?.location }
        val opponents = (humans + bots).filter { it.world === world }
        val solo = distributedSpawns && humans.isEmpty() && bots.isNotEmpty()
        val chosen = points.asSequence().filter(::safe).maxByOrNull { point ->
            val distanceSquared = opponents.minOfOrNull { at ->
                val dx = at.x - point.x
                val dz = at.z - point.z
                dx * dx + dz * dz
            } ?: 0.0
            // A distant spawn can leave the only opponent outside the solo player's simulation area.
            if (solo && distanceSquared > 26.0 * 26.0) -distanceSquared else distanceSquared
        } ?: error("No safe arcade spawn remains")
        teleport(player, chosen)
    }

    private fun resetPlayer(player: Player) {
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
    }

    private fun prepareHazard() {
        val match = requireNotNull(current)
        hazardAt = clock() + match.rules.intermissionSeconds * 1000L
        online().filter { participant(it.uniqueId)?.status in setOf(ParticipantStatus.ALIVE, ParticipantStatus.RESERVED) }.forEach { player ->
            resetPlayer(player)
            spawn(player)
            player.sendEventMessage(locale.render("arcade.disaster-warning", player, mapOf("hazard" to hazardName(player), "seconds" to locale.text(match.rules.intermissionSeconds))))
            player.sendEventMessage(locale.render("arcade.hazard-${hazardId()}-guide", player))
        }
        practiceCompanions?.resetRound()
    }

    private fun tickDisasters() {
        val match = requireNotNull(current)
        val now = clock()
        if (now < hazardAt) return
        if (!match.disasterActive) {
            beginHazard(match, now)
            return
        }
        closeDisasters()
        val changed = runtime.completeDisaster()
        val values = mapOf("round" to locale.text(changed.disasterRound), "total" to locale.text(changed.rules.disasterRounds))
        for (player in online()) {
            val scored = changed.participants.getValue(player.uniqueId).score > match.participants.getValue(player.uniqueId).score
            player.sendEventMessage(locale.render(if (scored) "arcade.disaster-survived" else "arcade.round-complete", player, values))
            if (scored && settings().ui.sounds) player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, .65f, 1.35f)
        }
        if (changed.phase == MatchPhase.RESOLVING) showResult() else prepareHazard()
    }

    private fun beginHazard(match: ArcadeMatch, now: Long) {
        runtime.beginDisaster()
        hazardAt = now + match.rules.disasterSeconds * 1000L
        val storm = DisastersRound(match.disasterRound, now, hazardAt)
        val world = requireNotNull(arenaPool.active()).world
        val bot = practiceRoster?.bots?.singleOrNull()?.playerId
        practiceCompanions?.tick(match.disasterRound, hazardId(), true)
        fun frame() {
            val active = current ?: return
            if (active.matchId != match.matchId || active.phase != MatchPhase.ACTIVE || !active.disasterActive ||
                active.disasterRound != match.disasterRound || clock() >= hazardAt) return
            val viewers = online().filter { it.world.name == world }
            val players = viewers.filter { isAlive(it.uniqueId) }.associateBy(Player::getUniqueId)
            val actors = players.mapValues { it.value.location }.toMutableMap()
            if (bot != null && isAlive(bot)) practiceCompanions?.location()?.let { actors[bot] = it }
            val ui = settings().ui
            storm.tick(clock(), actors, viewers, ui.particles, ui.sounds) { id, damage ->
                if (id == bot) {
                    if (practiceCompanions?.hitByHazard(damage) == true) runtime.eliminate(id, null)
                } else players[id]?.let { hurt(it, damage) }
            }
        }
        frame()
        disasterFrames = Tasks.scheduler.runTimer(4L, 4L) {
            runCatching { frame() }.onFailure { failure ->
                plugin.logger.log(Level.SEVERE, "ArcEvents disaster frame failed for ${match.matchId}", failure)
                cancel(MatchEndReason.SHUTDOWN)
            }
        }
    }

    private fun closeDisasters() {
        disasterFrames?.cancel()
        disasterFrames = null
    }

    private fun hurt(player: Player, amount: Double) {
        check(hazardVictim == null) { "Nested hazard damage is not allowed" }
        hazardVictim = player.uniqueId
        try { player.damage(amount) } finally { hazardVictim = null }
    }

    private fun showResult() {
        val match = current ?: return
        if (resultShown || match.phase != MatchPhase.RESOLVING) return
        resultShown = true
        closeCrown()
        val finishedBreach = breach
        closeBreach()
        val completedWaves = zombies?.director?.completedWaves ?: 0
        closeFishing()
        closeZombies()
        closePracticeCompanions()
        restoreAt = clock() + match.rules.postRoundSeconds * 1000L
        closeDisasters()
        val winners = match.winners.mapNotNull { match.participants[it]?.playerName }.sorted().joinToString(", ")
        online().forEach { player ->
            clearWeaponState(player.uniqueId)
            if (match.mode == EventMode.ZOMBIES) removeHud(player)
            if (finishedBreach != null) {
                removeHud(player)
                finishedBreach.result(match, player)
                return@forEach
            }
            if (match.mode == EventMode.CROWN) {
                removeHud(player)
                requireNotNull(crown).result(match, player, winners)
                return@forEach
            }
            val result = if (match.mode == EventMode.FISHING) locale.render(
                if (player.uniqueId in match.winners) "fishing.result-success" else if (match.endReason == MatchEndReason.TIMEOUT) "fishing.result-timeout" else "fishing.result-defeat", player,
            ) else if (match.mode == EventMode.ZOMBIES) locale.render(
                if (player.uniqueId in match.winners) "zombies.result-success" else if (match.endReason == MatchEndReason.TIMEOUT) "zombies.result-timeout" else "zombies.result-defeat", player,
                mapOf("wave" to locale.text(completedWaves), "kills" to locale.text(match.participants.getValue(player.uniqueId).kills)),
            ) else locale.render("arcade.result", player, mapOf("winners" to if (winners.isEmpty()) locale.render("arcade.no-winners", player) else Component.text(winners)))
            player.sendEventMessage(result)
            player.showTitle(Title.title(modeName(player), result, Title.Times.times(Duration.ofMillis(150), Duration.ofSeconds(4), Duration.ofMillis(400))))
        }
        if (practiceRoster == null && zombiesPracticeDifficulty == null) match.participants.values.forEach { participant ->
            runCatching {
                network.recordStats(participant.playerId) { it.recordArcade(match.matchId, participant, participant.playerId in match.winners) }
            }.onFailure { plugin.logger.log(Level.WARNING, "ArcEvents could not submit arcade statistics", it) }
        }
        if (zombiesPracticeDifficulty == null) {
            runCatching { network.announceEnded(match.matchId, null, requireNotNull(match.endReason)) }
                .onFailure { plugin.logger.log(Level.WARNING, "ArcEvents could not announce arcade result", it) }
        }
    }

    private fun beginRestoration() {
        val match = current ?: return
        if (match.phase !in setOf(MatchPhase.RESOLVING, MatchPhase.CANCELLED)) return
        runtime.beginRestoring()
        cleanup("breach") { closeBreach() }
        cleanup("crown") { closeCrown() }
        crown = null
        cleanup("fishing") { closeFishing() }
        cleanup("zombies") { closeZombies() }
        cleanup("practice") { closePracticeCompanions() }
        cleanup("disasters") { closeDisasters() }
        recentAttacks.clear()
        online().forEach(::clearPlayerEffects)
        restorePlayers()
    }

    private fun restorePlayers() {
        val match = current ?: return
        online(includeDisconnected = true).forEach { player ->
            recover(player) { result ->
                result.onSuccess { recovery -> if (recovery != null) recovered(player, recovery) }
                    .onFailure { plugin.logger.log(Level.SEVERE, "ArcEvents arcade recovery failed for ${player.uniqueId}", it) }
            }
        }
        val onlineIds = match.participants.keys.filterTo(mutableSetOf()) { plugin.server.getPlayer(it)?.isOnline == true }
        if (onlineIds.isNotEmpty()) {
            val pending = runCatching { escrow.pendingPlayers(match.matchId) }.getOrElse { return }
            val restoredIds = requireNotNull(current).participants.values.filter { it.status == ParticipantStatus.RESTORED }.mapTo(mutableSetOf()) { it.playerId }
            if (EventRecoveryGate.blocked(onlineIds, pending, restoredIds)) return
        }
        arenaPool.release(match.matchId)
        runtime.release()
        practiceRoster = null
        zombiesPracticeDifficulty = null
        builderZombiesArea = null
        bars.clear()
    }

    private fun updateHud(match: ArcadeMatch) {
        val ui = settings().ui
        fun publish(player: Player, text: Component, progress: Float, color: BossBar.Color): BossBar {
            val bar = bars.getOrPut(player.uniqueId) {
                BossBar.bossBar(text, progress, color, BossBar.Overlay.PROGRESS).also(player::showBossBar)
            }
            if (bar.name() != text) bar.name(text)
            if (bar.progress() != progress) bar.progress(progress)
            return bar
        }
        online().forEach { player ->
            if (match.mode == EventMode.ZOMBIES && match.phase != MatchPhase.COUNTDOWN) {
                val adventure = zombies
                if (ui.bossBar && match.phase == MatchPhase.ACTIVE && adventure != null) {
                    // In the server pack only white progress bars have a transparent track.
                    publish(player, adventure.hud(player), adventure.progress(), BossBar.Color.WHITE)
                } else removeHud(player)
                return@forEach
            }
            val state = match.participants.getValue(player.uniqueId)
            if (match.mode == EventMode.FISHING && match.phase == MatchPhase.ACTIVE) {
                hud.updateFishingSidebar(player, fishingAdventure(player)?.snapshot(), secondsRemaining())
                if (ui.scoreboard) {
                    removeHud(player)
                    return@forEach
                }
            }
            val values = mapOf("mode" to modeName(player), "seconds" to locale.text(secondsRemaining()),
                "score" to locale.text(if (match.mode == EventMode.GUN_GAME) state.kills else state.score), "stage" to locale.text(state.stage + 1),
                "total" to locale.text(GunGameProgression.knifeStage + 1), "round" to locale.text((match.disasterRound + 1).coerceAtMost(match.rules.disasterRounds)), "rounds" to locale.text(match.rules.disasterRounds))
            val text = if (match.mode == EventMode.BREACH) requireNotNull(breach).hud(match, player, secondsRemaining())
                else if (match.phase == MatchPhase.COUNTDOWN) locale.render("arcade.countdown", player, values)
                else if (match.mode == EventMode.CROWN) requireNotNull(crown).hud(match, player, clock(), secondsRemaining())
                else if (match.mode == EventMode.FISHING && match.phase == MatchPhase.ACTIVE && !ui.scoreboard) fishing?.hud()
                ?: locale.render("arcade.fishing-hud", player, values)
                else if (match.mode == EventMode.DISASTERS) locale.render("arcade.disasters-hud", player, values + ("hazard" to hazardName(player)))
                else locale.render("arcade.${match.mode.id}-hud", player, values)
            if (ui.bossBar) {
                val duration = when {
                    match.breach?.stage == BreachStage.ARMED -> BreachState.ARMED_SECONDS
                    match.phase == MatchPhase.COUNTDOWN || match.breach?.stage == BreachStage.READY -> match.rules.countdownSeconds
                    else -> if (match.mode == EventMode.DISASTERS) {
                        if (match.disasterActive) match.rules.disasterSeconds else match.rules.intermissionSeconds
                    } else match.rules.roundSeconds
                }
                val progress = when {
                    match.mode == EventMode.CROWN && match.phase == MatchPhase.ACTIVE ->
                        (match.crownHolder?.let { match.participants.getValue(it).score } ?: 0).toFloat() / CrownHunt.TARGET
                    else -> (secondsRemaining().toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                }
                val color = when (match.mode) {
                    EventMode.ZOMBIES -> BossBar.Color.WHITE
                    EventMode.FISHING -> BossBar.Color.BLUE
                    else -> BossBar.Color.YELLOW
                }
                val bar = publish(player, text, progress, color)
                if (match.breach != null) bar.color(when {
                    match.breach.stage == BreachStage.ARMED -> BossBar.Color.RED
                    match.breach.team(player.uniqueId) == BreachTeam.AZURE -> BossBar.Color.BLUE
                    else -> BossBar.Color.YELLOW
                })
                if (match.mode == EventMode.DISASTERS && match.phase == MatchPhase.ACTIVE) bar.color(when (DisasterHazard.forRound(match.disasterRound)) {
                    DisasterHazard.METEORS -> BossBar.Color.RED
                    DisasterHazard.LIGHTNING -> BossBar.Color.BLUE
                    DisasterHazard.FOG -> BossBar.Color.WHITE
                })
            } else {
                removeHud(player)
                if (match.mode == EventMode.BREACH) {
                    player.sendEventActionBar(requireNotNull(breach).hint(match, player, clock()) ?: text)
                } else if (match.phase == MatchPhase.COUNTDOWN || match.mode == EventMode.CROWN) player.sendEventActionBar(text)
            }
        }
    }

    private fun removeHud(player: Player) { bars.remove(player.uniqueId)?.let(player::hideBossBar) }
    fun handleFish(event: PlayerFishEvent) {
        if (!isParticipant(event.player.uniqueId) || current?.mode != EventMode.FISHING) return
        if (current?.phase != MatchPhase.ACTIVE || fishing == null) event.isCancelled = true
        else fishing?.handleFish(event)
    }
    fun handleFishingDamage(event: EntityDamageEvent): Boolean = fishing?.handleDamage(event) == true
    fun handleFishingInteract(event: PlayerInteractEvent): Boolean = fishing?.handleInteract(event) == true
    fun handleZombiesDamage(event: EntityDamageEvent): Boolean = zombies?.handleDamage(event) == true
    fun handleZombiesMove(event: org.bukkit.event.player.PlayerMoveEvent): Boolean = zombies?.handleMove(event) == true
    fun handleZombiesMelee(player: Player, entity: org.bukkit.entity.Entity): Boolean = zombies?.melee(player, entity) == true
    fun zombiesAdventure(player: Player): ZombiesAdventure? = zombies?.takeIf { it.belongsTo(player) }
    internal fun zombiesPracticeAdventure(): ZombiesAdventure? =
        zombies?.takeIf { zombiesPracticeDifficulty != null && current?.phase == MatchPhase.ACTIVE }

    private fun zombiesRules(): ZombiesRules = when (val difficulty = zombiesPracticeDifficulty) {
        null, ZombiesDifficulty.CLASSIC -> settings().zombies
        else -> ZombiesRules.forDifficulty(difficulty)
    }

    fun zombiesDirector(): ZombiesDirector? = zombies?.director
    fun zombiesBoxPhase(): String = zombies?.mysteryBoxPhase() ?: "-"
    fun zombiesBarricadeBoards(): String = zombies?.barricadeBoards()?.joinToString(",") ?: "-"
    fun handleZombiesTarget(event: org.bukkit.event.entity.EntityTargetLivingEntityEvent): Boolean = zombies?.handleTarget(event) == true
    fun ownsBuilderMob(entity: org.bukkit.entity.Entity): Boolean = zombies?.ownsBuilderMob(entity) == true
    fun fishingAdventure(player: Player): FishingAdventure? {
        val match = current ?: return null
        if (match.mode != EventMode.FISHING || match.phase != MatchPhase.ACTIVE || !isAlive(player.uniqueId)) return null
        return fishing?.takeIf { it.belongsTo(player) }
    }
    private fun closeBreach() {
        breachFrames?.cancel()
        breachFrames = null
        val round = breach
        breach = null
        round?.close()
    }

    private fun closeCrown() {
        crown?.clearHighlight()
        gadgets?.close()
        gadgets = null
    }

    private fun closePracticeCompanions() {
        val companions = practiceCompanions
        practiceCompanions = null
        companions?.close()
    }

    private fun closeFishing() {
        val owned = fishing ?: return
        fishing = null
        try {
            owned.close()
        } finally {
            current?.participants?.keys?.forEach(hud::hideFishingSidebar)
        }
    }
    private fun closeZombies() {
        val owned = zombies
        zombies = null
        owned?.close()
    }
    private fun online(includeDisconnected: Boolean = false): List<Player> = current?.participants?.values?.filter {
        it.status != ParticipantStatus.RESTORED && (includeDisconnected || it.status != ParticipantStatus.DISCONNECTED)
    }
        ?.mapNotNull { plugin.server.getPlayer(it.playerId)?.takeIf(Player::isOnline) }.orEmpty()
    private fun hazardId(): String = DisasterHazard.forRound(requireNotNull(current).disasterRound).id
    private fun hazardName(player: Player) = locale.render("arcade.hazard-${hazardId()}", player)
    private fun modeName(player: Player) = locale.render(
        if (builderZombiesArea != null) "zombies.builder-guide.title" else "arcade.${requireNotNull(current).mode.id}-name", player)
    private fun broadcast(key: String, values: Map<String, Component>) = online().forEach { it.sendEventMessage(locale.render(key, it, values)) }
}
