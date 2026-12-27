package ru.ruscrafting.events.paper

import io.papermc.paper.event.player.AsyncChatEvent
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Item
import org.bukkit.entity.Pillager
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityInteractEvent
import org.bukkit.event.entity.FoodLevelChangeEvent
import org.bukkit.event.world.GenericGameEvent
import org.bukkit.event.entity.ProjectileHitEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerInteractAtEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.server.BroadcastMessageEvent
import org.bukkit.inventory.EquipmentSlot
import ru.arc.core.Tasks
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchPhase
import java.util.UUID

/** Only replay travel that was explicitly requested by this player, with the original home name. */
internal fun eventTravelCommand(input: String): String? {
    val command = input.removePrefix("/").trim()
    return when (command.substringBefore(' ').lowercase()) {
        "spawn", "arc:spawn", "stuck" -> "spawn".takeIf { ' ' !in command }
        "home", "huskhomes:home" -> command
        else -> null
    }
}

interface ArcEventsGameplayBoundary {
    fun pendingExit(playerId: UUID): Boolean = false
    fun leave(player: Player) = Unit
    fun leaveForTravel(player: Player, travel: () -> Boolean) = Unit
    fun useLocalPracticeSpawn(player: Player): Boolean = false
    fun cancelPendingTransfer(player: Player) = Unit
    fun handleJoin(player: Player)
    fun handleQuit(player: Player)
    fun handleChangedWorld(player: Player) = Unit
    fun withinArena(location: Location): Boolean
    fun withinProtectedArena(location: Location): Boolean = withinArena(location)
    fun isParticipant(playerId: UUID): Boolean
    fun isPracticeParticipant(playerId: UUID): Boolean = false
    fun isForeignPracticeLoot(playerId: UUID, item: Item): Boolean = false
    fun shouldCancelDamage(victimId: UUID, attackerId: UUID?, projectile: Boolean, projectileMatchId: UUID?): Boolean
    fun recordAttack(victimId: UUID, attackerId: UUID?)
    fun damageMultiplier(attackerId: UUID?): Double
    fun recordDamage(victim: Player, attacker: Player?, finalDamage: Double, lethal: Boolean)
    fun matchIdentity(): UUID? = null
    fun currentMode(): EventMode? = null
    fun choosingKit(playerId: UUID): Boolean = false
    fun interruptBreachHold(playerId: UUID, destination: Location? = null) {}
    fun phase(): MatchPhase?
    fun isAlive(playerId: UUID): Boolean
    fun useTraitorBlade(attacker: Player, victim: Player): Boolean
    fun eliminate(player: Player, killerId: UUID? = null)
    fun registerProjectile(projectile: Projectile): Boolean
    fun projectileMatchId(projectile: Projectile): UUID?
    fun handleProjectileHit(projectile: Projectile)
    fun handlesMatchChat(playerId: UUID): Boolean
    fun sendMatchChat(player: Player, message: Component)
    fun belongsToCurrentMatch(playerId: UUID, item: org.bukkit.inventory.ItemStack?): Boolean
    fun useSpecialItem(player: Player, kind: EventItemKind): Boolean
    fun useFirearm(player: Player): Boolean
    fun reloadFirearm(player: Player): Boolean
    fun toggleFirearmScope(player: Player): Boolean
    fun toggleScopePreview(player: Player): Boolean
    fun clearFirearmScope(playerId: UUID)
    fun isScopePreview(playerId: UUID): Boolean
    fun canDropLoot(player: Player, item: org.bukkit.inventory.ItemStack?): Boolean
    fun registerDroppedLoot(item: org.bukkit.entity.Item)
    fun canPickupLoot(player: Player, item: org.bukkit.entity.Item): Boolean
    fun handleLootPickup(player: Player, item: org.bukkit.entity.Item)
    fun cancelMapSpawnReturn(playerId: UUID, notify: Boolean = true)
    fun readBodyId(entity: Entity): UUID?
    fun inspectBody(player: Player, bodyId: UUID)
    fun isInternalTeleport(playerId: UUID, destination: Location?): Boolean
    fun isFishingParticipant(playerId: UUID): Boolean = false
    fun fishingAdventure(player: Player): FishingAdventure? = null
    fun handleFishing(event: PlayerFishEvent) = Unit
    fun handleFishingDamage(event: EntityDamageEvent): Boolean = false
    fun handleFishingInteract(event: PlayerInteractEvent): Boolean = false
    fun isZombiesParticipant(playerId: UUID): Boolean = false
    fun isBuilderZombiesParticipant(playerId: UUID): Boolean = false
    fun ownsBuilderZombiesMob(entity: Entity): Boolean = false
    fun zombiesAdventure(player: Player): ZombiesAdventure? = null
    fun handleZombiesDamage(event: EntityDamageEvent): Boolean = false
    fun handleZombiesMove(event: PlayerMoveEvent): Boolean = false
    fun handleZombiesMelee(player: Player, entity: Entity): Boolean = false
    fun handleZombiesTarget(event: org.bukkit.event.entity.EntityTargetLivingEntityEvent): Boolean = false
    fun practiceActorId(entity: Entity?): UUID? = null
    fun protectPracticeActor(event: EntityDamageEvent) = Unit
    fun handlePracticeMelee(player: Player, entity: Entity): Boolean = false
}

class ArcEventsListener(
    private val service: ArcEventsGameplayBoundary,
    private val menu: ArcEventsMenu,
    private val itemResolver: EventItemResolver,
    private val worldFirearms: WorldFirearms? = null,
    private val clearFirearmHud: (UUID) -> Unit = {},
    private val openShortcut: (Player) -> Boolean = { menu.openFirearmSettings(it, quiet = true) },
) : Listener {
    private val pendingEliminations = mutableSetOf<UUID>()
    private val bodyClicks = mutableMapOf<UUID, Pair<UUID, Int>>()

    private fun clearWeaponState(playerId: UUID) {
        clearFirearmHud(playerId)
        worldFirearms?.cancel(playerId)
        service.clearFirearmScope(playerId)
    }

    @EventHandler fun onJoin(event: PlayerJoinEvent) = service.handleJoin(event.player)
    @EventHandler fun onQuit(event: PlayerQuitEvent) {
        clearFirearmHud(event.player.uniqueId)
        worldFirearms?.forget(event.player.uniqueId)
        service.handleQuit(event.player)
    }

    // Cancel event-owned vanilla rewards before unrelated reward listeners observe a catch.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    fun onFish(event: PlayerFishEvent) = service.handleFishing(event)

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    fun onFishingTargetDamage(event: EntityDamageEvent) {
        if (event.damageSource.directEntity?.let(service::ownsBuilderZombiesMob) == true) {
            event.isCancelled = true
            return
        }
        if (event.entity is Pillager || event.damageSource.directEntity is Pillager) service.protectPracticeActor(event)
        service.handleFishingDamage(event)
        service.handleZombiesDamage(event)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onZombiesTarget(event: org.bukkit.event.entity.EntityTargetLivingEntityEvent) {
        if (event.target?.let(service::ownsBuilderZombiesMob) == true ||
            (event.entity as? Pillager)?.let(service::practiceActorId) != null || (event.target as? Pillager)?.let(service::practiceActorId) != null) {
            event.isCancelled = true
            return
        }
        service.handleZombiesTarget(event)
    }

    private fun isBuilderPracticeEntity(entity: Entity): Boolean = when (entity) {
        is Player -> service.isBuilderZombiesParticipant(entity.uniqueId)
        else -> service.ownsBuilderZombiesMob(entity)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBuilderMount(event: org.bukkit.event.entity.EntityMountEvent) {
        if (service.ownsBuilderZombiesMob(event.entity) || service.ownsBuilderZombiesMob(event.mount)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBuilderTransform(event: org.bukkit.event.entity.EntityTransformEvent) {
        if (service.ownsBuilderZombiesMob(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBuilderPortal(event: org.bukkit.event.entity.EntityPortalEvent) {
        if (service.ownsBuilderZombiesMob(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onBuilderBlockChange(event: EntityChangeBlockEvent) {
        if (isBuilderPracticeEntity(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onBuilderEntityInteract(event: EntityInteractEvent) {
        if (isBuilderPracticeEntity(event.entity)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onBuilderGameEvent(event: GenericGameEvent) {
        if (event.entity?.let(::isBuilderPracticeEntity) == true) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSneak(event: PlayerToggleSneakEvent) {
        if (event.isSneaking) return
        // Release and press can both arrive before the following objective tick.
        service.zombiesAdventure(event.player)?.stopRescuing(event.player.uniqueId)
            ?: service.interruptBreachHold(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDamage(event: EntityDamageEvent) {
        val victim = event.entity as? Player ?: return
        service.cancelMapSpawnReturn(victim.uniqueId)
        val damager = (event as? EntityDamageByEntityEvent)?.damager
        val projectile = damager as? Projectile
        val attacker = damager?.let(::attacker)
        val attackerId = attacker?.uniqueId ?: ((damager ?: event.damageSource.directEntity) as? Pillager)?.let(service::practiceActorId)
        val projectileMatchId = projectile?.let(service::projectileMatchId)
        val victimParticipates = service.isParticipant(victim.uniqueId)
        val attackerParticipates = attackerId?.let(service::isParticipant) == true
        if (!victimParticipates && !attackerParticipates && projectileMatchId == null &&
            (victim.bypassesEventProtection() || attacker?.bypassesEventProtection() == true)
        ) return
        if (service.withinProtectedArena(victim.location) && !victimParticipates) {
            event.isCancelled = true
            return
        }
        if (victim.uniqueId in pendingEliminations || attackerId in pendingEliminations) {
            event.isCancelled = true
            return
        }
        if (service.shouldCancelDamage(
                victim.uniqueId,
                attackerId,
                projectile = projectile != null,
                projectileMatchId = projectileMatchId,
            )
        ) {
            event.isCancelled = true
            return
        }
        if (!victimParticipates) return
        if (damager is Player && event.cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK &&
            service.useTraitorBlade(damager, victim)
        ) {
            event.isCancelled = true
            return
        }
        val multiplier = service.damageMultiplier(attackerId)
        if (attacker != null && multiplier < 1.0) event.damage *= multiplier
        val damage = event.finalDamage
        if (damage <= 0.0 || !damage.isFinite()) return
        val health = victim.health
        service.recordAttack(victim.uniqueId, attackerId)
        val phase = service.phase()
        val lethal = (phase == MatchPhase.ACTIVE || phase == MatchPhase.INTERMISSION) && service.isAlive(victim.uniqueId) && damage >= health
        service.recordDamage(victim, attacker, damage.coerceAtMost(health), lethal)
        if (lethal) {
            event.isCancelled = true
            // Settle the hit before a timer can award a crown point or a beacon victory.
            if (service.currentMode() == EventMode.CROWN || service.currentMode() == EventMode.BREACH) {
                service.eliminate(victim, attackerId)
                return
            }
            if (!pendingEliminations.add(victim.uniqueId)) return
            val matchId = service.matchIdentity()
            Tasks.scheduler.runLater(1L) {
                try {
                    if (victim.isOnline && service.matchIdentity() == matchId && service.phase() == phase) {
                        service.eliminate(victim, attackerId)
                    }
                } finally {
                    pendingEliminations.remove(victim.uniqueId)
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onProjectileLaunch(event: ProjectileLaunchEvent) {
        val shooter = event.entity.shooter as? Player ?: return
        val participates = service.isParticipant(shooter.uniqueId)
        if (!participates && shooter.bypassesEventProtection()) return
        if (!participates && service.withinProtectedArena(shooter.location)) {
            event.isCancelled = true
            return
        }
        if (participates && !service.registerProjectile(event.entity)) event.isCancelled = true
    }

    @EventHandler(ignoreCancelled = true)
    fun onProjectileHit(event: ProjectileHitEvent) = service.handleProjectileHit(event.entity)

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onChat(event: AsyncChatEvent) {
        if (service.handlesMatchChat(event.player.uniqueId)) {
            event.isCancelled = true
            val player = event.player
            val message = event.message()
            val matchId = service.matchIdentity()
            Tasks.scheduler.runSync {
                if (player.isOnline && service.matchIdentity() == matchId && service.handlesMatchChat(player.uniqueId)) {
                    service.sendMatchChat(player, message)
                }
            }
            return
        }
        event.viewers().removeIf { audience ->
            audience is Player && service.handlesMatchChat(audience.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBroadcast(event: BroadcastMessageEvent) {
        event.recipients.removeIf { recipient ->
            recipient is Player && service.handlesMatchChat(recipient.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    fun onInteract(event: PlayerInteractEvent) {
        val player = event.player
        val clicked = event.clickedBlock
        if (service.isBuilderZombiesParticipant(player.uniqueId)) {
            event.setUseInteractedBlock(Event.Result.DENY)
            event.setUseItemInHand(Event.Result.DENY)
            if (event.action == Action.PHYSICAL) return
            if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.LEFT_CLICK_BLOCK, Action.LEFT_CLICK_AIR) &&
                service.zombiesAdventure(player)?.interact(player, clicked?.location, worldTargetOnly = true) == true
            ) return
        }
        if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_BLOCK, Action.RIGHT_CLICK_AIR) &&
            service.zombiesAdventure(player)?.interact(player, clicked?.location) == true
        ) {
            event.isCancelled = true
            return
        }
        val station = clicked?.location?.let { service.zombiesAdventure(player)?.stationAt(it) }
        if (station != null) {
            event.isCancelled = true
            if (event.hand == EquipmentSlot.HAND && event.action == Action.RIGHT_CLICK_BLOCK) menu.openZombiesSupply(player, station)
            return
        }
        if (event.hand == EquipmentSlot.HAND && event.action == Action.RIGHT_CLICK_BLOCK &&
            clicked?.type == Material.BARREL && service.fishingAdventure(player) != null
        ) {
            event.isCancelled = true
            menu.openFishingTraderRoot(player)
            return
        }
        if (service.handleFishingInteract(event)) return
        val kind = itemResolver.kind(event.item) ?: run {
            if (worldFirearms?.interact(event) == true) return
            if (clicked?.type?.isInteractable == true && event.action == Action.RIGHT_CLICK_BLOCK && !player.isSneaking) return
            if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK) &&
                service.toggleScopePreview(player)
            ) event.isCancelled = true
            return
        }
        if (!service.belongsToCurrentMatch(player.uniqueId, event.item)) {
            event.isCancelled = true
            clearWeaponState(player.uniqueId)
            return
        }
        when (kind) {
            EventItemKind.GUIDE -> {
                event.isCancelled = true
                if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) {
                    menu.openRoot(player, EventsView.Help)
                }
            }
            EventItemKind.SHOP -> {
                event.isCancelled = true
                if (service.isZombiesParticipant(player.uniqueId)) {
                    if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) {
                        menu.openZombiesFieldKit(player)
                    }
                } else if (service.isFishingParticipant(player.uniqueId)) {
                    if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) {
                        menu.openFishingTraderRoot(player)
                    }
                } else menu.open(player, EventsView.Shop)
            }
            EventItemKind.CROWN_GRENADE, EventItemKind.CROWN_MINE,
            EventItemKind.TRAITOR_RADAR, EventItemKind.TRAITOR_SMOKE, EventItemKind.DETECTIVE_MEDKIT -> {
                event.isCancelled = true
                if (event.hand == EquipmentSlot.HAND && event.action in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) {
                    val used = service.useSpecialItem(player, kind)
                    // The client can already predict a placement swing for the cluster against a block.
                    if (used && (kind == EventItemKind.CROWN_GRENADE ||
                            kind == EventItemKind.CROWN_MINE && event.action == Action.RIGHT_CLICK_AIR)) player.swingMainHand()
                }
            }
            EventItemKind.FIREARM -> {
                event.isCancelled = true
                if (event.hand == EquipmentSlot.HAND) {
                    when (event.action) {
                        Action.LEFT_CLICK_AIR, Action.LEFT_CLICK_BLOCK -> service.useFirearm(player)
                        Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK -> service.toggleFirearmScope(player)
                        else -> Unit
                    }
                }
            }
            EventItemKind.ROUND_REPORT -> {
                event.isCancelled = true
                if (event.hand == EquipmentSlot.HAND) menu.openRoot(player, EventsView.Report)
            }
            EventItemKind.AMMUNITION, EventItemKind.FISHING_DYNAMITE,
            EventItemKind.FISHING_LIVE_CATCH, EventItemKind.FISHING_CATCH_BAG -> event.isCancelled = true
            else -> Unit
        }
    }

    // Attacking a nearby entity does not emit PlayerInteractEvent's left-click route.
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onFirearmAttack(event: PrePlayerAttackEntityEvent) {
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) &&
            service.zombiesAdventure(event.player)?.gunnerInput(event.player, fire = true) == true) {
            event.isCancelled = true
            return
        }
        if (service.fishingAdventure(event.player)?.melee(event.player, event.attacked) == true) {
            event.isCancelled = true
            return
        }
        if (event.attacked is Pillager && service.handlePracticeMelee(event.player, event.attacked)) {
            event.isCancelled = true
            return
        }
        if (event.attacked is org.bukkit.entity.Interaction &&
            service.zombiesAdventure(event.player)?.interactTarget(event.player, event.attacked) == true
        ) {
            event.isCancelled = true
            return
        }
        if (service.handleZombiesMelee(event.player, event.attacked) ||
            service.isBuilderZombiesParticipant(event.player.uniqueId)
        ) {
            // A bystander in melee range replaces the air click. Cancel melee but keep the match firearm gate.
            event.isCancelled = true
        } else if (worldFirearms?.attack(event) == true) return
        val player = event.player
        val held = player.inventory.itemInMainHand
        if (itemResolver.kind(held) != EventItemKind.FIREARM) return
        event.isCancelled = true
        if (service.belongsToCurrentMatch(player.uniqueId, held)) service.useFirearm(player)
        else clearWeaponState(player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHeldSlot(event: PlayerItemHeldEvent) = clearWeaponState(event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryOpen(event: InventoryOpenEvent) = clearWeaponState(event.player.uniqueId)

    @EventHandler fun onInventoryClose(event: InventoryCloseEvent) = clearWeaponState(event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGameModeChange(event: PlayerGameModeChangeEvent) {
        worldFirearms?.clearGadgets(event.player.uniqueId)
        clearWeaponState(event.player.uniqueId)
    }

    @EventHandler fun onDeath(event: PlayerDeathEvent) {
        worldFirearms?.clearGadgets(event.player.uniqueId)
        clearWeaponState(event.player.uniqueId)
    }

    @EventHandler fun onChangedWorld(event: PlayerChangedWorldEvent) {
        worldFirearms?.clearGadgets(event.player.uniqueId)
        clearWeaponState(event.player.uniqueId)
        service.handleChangedWorld(event.player)
    }

    @EventHandler(ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) {
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) || service.ownsBuilderZombiesMob(event.rightClicked)) {
            event.isCancelled = true
            if (event.hand == EquipmentSlot.HAND && event.rightClicked is org.bukkit.entity.Interaction) {
                val game = service.zombiesAdventure(event.player) ?: return
                if (!game.isGunner(event.player) && !game.boardTurret(event.player, event.rightClicked))
                    game.interactTarget(event.player, event.rightClicked)
            }
            return
        }
        // An Interaction consumes RMB on the client. Its general interact packet owns the item action once.
        val adventure = service.fishingAdventure(event.player)
        if (event.hand == EquipmentSlot.HAND && adventure?.handleHitboxUse(event.player, event.rightClicked, service::toggleFirearmScope) == true
        ) {
            event.isCancelled = true
            return
        }
        if (adventure?.isTraderNpc(event.rightClicked) == true) {
            event.isCancelled = true
            if (event.hand == EquipmentSlot.HAND && !adventure.feedHeldCatch(event.player, event.rightClicked) &&
                adventure.canUseTraderNpc(event.player, event.rightClicked)) menu.openFishingTraderRoot(event.player)
            return
        }
        interactEntity(event.player, event.rightClicked, event.hand) { event.isCancelled = true }
    }

    @EventHandler(ignoreCancelled = true)
    fun onInteractAtEntity(event: PlayerInteractAtEntityEvent) {
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) || service.ownsBuilderZombiesMob(event.rightClicked)) {
            // On shared handler lists the general event owns the one accepted gesture.
            if (event.handlers !== PlayerInteractEntityEvent.getHandlerList()) event.isCancelled = true
            return
        }
        if (service.fishingAdventure(event.player)?.isTraderNpc(event.rightClicked) == true) {
            // On 26.3 the same event also reaches onInteractEntity, which owns the trade.
            // Only legacy servers send a separate targeted click before the general click.
            if (event.handlers !== PlayerInteractEntityEvent.getHandlerList()) event.isCancelled = true
            return
        }
        interactEntity(event.player, event.rightClicked, event.hand) { event.isCancelled = true }
    }

    private fun interactEntity(player: Player, entity: Entity, hand: EquipmentSlot, cancel: () -> Unit) {
        val bodyId = service.readBodyId(entity) ?: return
        cancel()
        if (hand != EquipmentSlot.HAND) return
        val tick = player.server.currentTick
        val previous = bodyClicks[player.uniqueId]
        // A single click can send both interact-at and interact packets for the same body.
        if (previous?.first == bodyId && tick - previous.second in 0..1) return
        bodyClicks[player.uniqueId] = bodyId to tick
        service.inspectBody(player, bodyId)
        menu.open(player, EventsView.Body(bodyId))
    }

    @EventHandler fun onMenuClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        if (event is InventoryCreativeEvent &&
            (service.isScopePreview(player.uniqueId) || isScopeViewmodelItem(event.cursor))
        ) {
            event.isCancelled = true
            clearWeaponState(player.uniqueId)
            return
        }
        clearWeaponState(player.uniqueId)
        if (player.bypassesEventProtection() && !service.isFishingParticipant(player.uniqueId) && !service.isZombiesParticipant(player.uniqueId)) return
        if (event.view.topInventory.location?.let(service::withinProtectedArena) == true ||
            service.isParticipant(player.uniqueId) && service.phase() in CONTROLLED_PHASES
        ) event.isCancelled = true
    }

    @EventHandler fun onMenuDrag(event: InventoryDragEvent) {
        val player = event.whoClicked as? Player ?: return
        clearWeaponState(player.uniqueId)
        if (player.bypassesEventProtection() && !service.isFishingParticipant(player.uniqueId) && !service.isZombiesParticipant(player.uniqueId)) return
        if (event.view.topInventory.location?.let(service::withinProtectedArena) == true ||
            service.isParticipant(player.uniqueId) && service.phase() in CONTROLLED_PHASES
        ) event.isCancelled = true
    }

    @EventHandler(ignoreCancelled = true) fun onDrop(event: PlayerDropItemEvent) {
        clearWeaponState(event.player.uniqueId)
        if (event.player.bypassesEventProtection() && !service.isFishingParticipant(event.player.uniqueId) && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (service.canDropLoot(event.player, event.itemDrop.itemStack)) {
            service.registerDroppedLoot(event.itemDrop)
            return
        }
        if (service.withinProtectedArena(event.player.location) || service.isParticipant(event.player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
        }
    }
    @EventHandler(ignoreCancelled = true) fun onPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        if (service.isForeignPracticeLoot(player.uniqueId, event.item)) {
            event.isCancelled = true
            return
        }
        if (player.bypassesEventProtection() && !service.isFishingParticipant(player.uniqueId) && !service.isZombiesParticipant(player.uniqueId)) return
        if (service.canPickupLoot(player, event.item)) return
        if (service.withinProtectedArena(player.location) || service.isParticipant(player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
        }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true) fun onPickupCommitted(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        if (player.bypassesEventProtection() || service.canPickupLoot(player, event.item)) {
            service.handleLootPickup(player, event.item)
        }
    }
    @EventHandler(ignoreCancelled = true) fun onSwap(event: PlayerSwapHandItemsEvent) {
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) &&
            service.zombiesAdventure(event.player)?.isGunner(event.player) == true) {
            event.isCancelled = true
            return
        }
        if (event.player.isSneaking && openShortcut(event.player)) {
            event.isCancelled = true
            return
        }
        if (worldFirearms?.swap(event) == true) return
        if (service.isParticipant(event.player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
            if (service.phase() == MatchPhase.ACTIVE) service.reloadFirearm(event.player)
            return
        }
    }
    @EventHandler(ignoreCancelled = true) fun onBreak(event: BlockBreakEvent) {
        if (event.player.bypassesEventProtection() && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (service.withinProtectedArena(event.block.location) || service.isParticipant(event.player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
        }
    }
    @EventHandler(ignoreCancelled = true) fun onPlace(event: BlockPlaceEvent) {
        if (event.player.bypassesEventProtection() && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (service.withinProtectedArena(event.block.location) || service.isParticipant(event.player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
        }
    }
    @EventHandler(ignoreCancelled = true) fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        if (event.player.bypassesEventProtection() && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) || service.withinProtectedArena(event.block.location)) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onBucketFill(event: PlayerBucketFillEvent) {
        if (event.player.bypassesEventProtection() && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) || service.withinProtectedArena(event.block.location)) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onBlockBurn(event: BlockBurnEvent) {
        if (service.withinProtectedArena(event.block.location)) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onBlockIgnite(event: BlockIgniteEvent) {
        if ((event.ignitingEntity as? Player)?.bypassesEventProtection() == true) return
        if (service.withinProtectedArena(event.block.location)) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onBlockFlow(event: BlockFromToEvent) {
        if (service.withinProtectedArena(event.block.location) || service.withinProtectedArena(event.toBlock.location)) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onBlockExplode(event: BlockExplodeEvent) {
        if (service.withinProtectedArena(event.block.location) || event.blockList().any { service.withinProtectedArena(it.location) }) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onEntityExplode(event: EntityExplodeEvent) {
        if (service.withinProtectedArena(event.location) || event.blockList().any { service.withinProtectedArena(it.location) }) event.isCancelled = true
    }
    @EventHandler(ignoreCancelled = true) fun onFood(event: FoodLevelChangeEvent) {
        val player = event.entity as? Player ?: return
        if (player.bypassesEventProtection()) return
        if (service.isParticipant(player.uniqueId) && service.phase() in CONTROLLED_PHASES) {
            event.isCancelled = true
            player.foodLevel = 20
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        if (event is PlayerTeleportEvent) return
        if (service.choosingKit(event.player.uniqueId) && event.hasChangedPosition()) {
            event.setTo(event.from.clone().apply { yaw = event.to.yaw; pitch = event.to.pitch })
            return
        }
        if (service.handleZombiesMove(event)) return
        if (event.from.x != event.to.x || event.from.y != event.to.y || event.from.z != event.to.z) {
            service.cancelMapSpawnReturn(event.player.uniqueId)
        }
        if (event.player.bypassesEventProtection() && !service.isZombiesParticipant(event.player.uniqueId)) return
        if (!service.isParticipant(event.player.uniqueId) || service.phase() !in CONTROLLED_PHASES) return
        if (!service.withinArena(event.to)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreachMove(event: PlayerMoveEvent) {
        if (service.currentMode() == EventMode.BREACH && event.hasChangedPosition()) {
            service.interruptBreachHold(event.player.uniqueId, event.to)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreachTeleport(event: PlayerTeleportEvent) = onBreachMove(event)

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onTravel(event: PlayerCommandPreprocessEvent) {
        val player = event.player
        val command = eventTravelCommand(event.message)
        if (command == null) {
            val label = event.message.removePrefix("/").substringBefore(' ')
            if (isArcEventsCommandLabel(label) && event.message.substringAfter(' ', "").trim().equals("leave", true) &&
                service.pendingExit(player.uniqueId)) {
                // Capture only the exit intent. Inventory protection remains in force until the commit finishes.
                event.isCancelled = true
                service.leave(player)
            }
            return
        }
        val localSpawn = command == "spawn" && service.useLocalPracticeSpawn(player)
        if (!service.isParticipant(player.uniqueId) && !service.pendingExit(player.uniqueId)) {
            service.cancelPendingTransfer(player)
            if (localSpawn) event.message = "/cmi spawn"
            return
        }
        event.isCancelled = true
        service.leaveForTravel(player) { player.performCommand(if (localSpawn) "cmi spawn" else command) }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onTeleport(event: PlayerTeleportEvent) {
        clearWeaponState(event.player.uniqueId)
        if (service.isInternalTeleport(event.player.uniqueId, event.to)) return
        if (service.isParticipant(event.player.uniqueId) && !service.withinArena(event.to) &&
            !service.withinProtectedArena(event.to) && event.cause in setOf(PlayerTeleportEvent.TeleportCause.COMMAND, PlayerTeleportEvent.TeleportCause.PLUGIN)) {
            event.isCancelled = true
            val destination = event.to.clone()
            val cause = event.cause
            service.leaveForTravel(event.player) { event.player.teleport(destination, cause) }
            return
        }
        if (service.isBuilderZombiesParticipant(event.player.uniqueId) && !service.withinArena(event.to)) {
            event.isCancelled = true
            return
        }
        if (event.player.hasPermission(ADMIN_BYPASS_PERMISSION)) return
        val participant = service.isParticipant(event.player.uniqueId)
        if (!participant && service.withinProtectedArena(event.to)) {
            event.isCancelled = true
            return
        }
        if (!participant || service.phase() !in CONTROLLED_PHASES) return
        val destination = event.to
        if (!service.withinArena(destination)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        if (event.player.hasPermission(ADMIN_BYPASS_PERMISSION)) return
        if (!service.isParticipant(event.player.uniqueId) || service.phase() !in CONTROLLED_PHASES) return
        val label = event.message.removePrefix("/").substringBefore(' ')
        if (label.lowercase() in setOf("homes", "homelist", "huskhomes:homes", "huskhomes:homelist")) return
        if (!isArcEventsCommandLabel(label)) event.isCancelled = true
    }

    private fun attacker(entity: Entity): Player? = when (entity) {
        is Player -> entity
        is Projectile -> entity.shooter as? Player
        else -> null
    }

    private fun Player.bypassesEventProtection(): Boolean = hasPermission(ADMIN_BYPASS_PERMISSION) &&
        !service.isFishingParticipant(uniqueId) && !service.isZombiesParticipant(uniqueId) && !service.isPracticeParticipant(uniqueId) &&
        !(service.currentMode() == EventMode.BREACH && service.isParticipant(uniqueId))

    companion object {
        internal const val ADMIN_BYPASS_PERMISSION = "arcevents.admin"
        private val CONTROLLED_PHASES = setOf(
            MatchPhase.RESERVED,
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
