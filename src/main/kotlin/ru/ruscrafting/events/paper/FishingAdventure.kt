package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Cod
import org.bukkit.entity.Drowned
import org.bukkit.entity.ElderGuardian
import org.bukkit.entity.Entity
import org.bukkit.entity.Fish
import org.bukkit.entity.FishHook
import org.bukkit.entity.Guardian
import org.bukkit.entity.Interaction
import org.bukkit.entity.Item
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mob
import org.bukkit.entity.Phantom
import org.bukkit.entity.Player
import org.bukkit.entity.PufferFish
import org.bukkit.entity.Salmon
import org.bukkit.entity.Silverfish
import org.bukkit.entity.Spider
import org.bukkit.entity.TropicalFish
import org.bukkit.entity.Villager
import org.bukkit.event.block.Action
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.domain.FishingCatch
import ru.ruscrafting.events.domain.FishingGear
import ru.ruscrafting.events.domain.FishingOffer
import ru.ruscrafting.events.domain.FishingOfferKind
import ru.ruscrafting.events.config.UiSettings
import ru.ruscrafting.events.domain.FishingPhase
import ru.ruscrafting.events.domain.FishingProgress
import ru.ruscrafting.events.domain.FishingRules
import java.time.Duration
import java.util.EnumMap
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.math.abs

/** Owns the temporary entities and Paper event edge for one personal fishing run. */
class FishingAdventure(
    private val plugin: Plugin,
    private val locale: ArcEventsLocale,
    private val items: TttItems,
    private val firearms: TttFirearms,
    private val rules: FishingRules,
    private val matchId: UUID,
    private val player: Player,
    private val world: org.bukkit.World,
    private val teleport: (Player, EventLocation) -> Unit,
    private val hurt: (Player, Double) -> Unit,
    private val complete: () -> Unit,
    private val displays: PaperPacketDisplays,
    private val clock: () -> Long = System::currentTimeMillis,
    private val work: EventWork? = null,
    private val ui: () -> UiSettings,
) {
    private enum class Motion(val travelMs: Long, val windupHeight: Double, val arcHeight: Double) {
        FLEE(530, 0.10, 0.90),
        CHARGE(410, 0.38, 0.20),
        LEAP(540, 0.42, 1.45),
        DIVE(500, 2.6, 0.0),
    }

    private data class CatchMove(
        val motion: Motion,
        val origin: Location,
        val landing: Location,
        val startedAt: Long,
        val windupMs: Long,
        val travelMs: Long,
        var hit: Boolean = false,
    )
    private data class Fuse(val id: UUID, val stage: Int, val detonatesAtMs: Long)
    private class GroundedCatch(val droppedAt: Location) {
        var floor: Location? = null
        var display: PacketItemDisplay? = null
        var hitbox: Interaction? = null
        var reportedFailure = false
    }
    private data class CatchBody(val mob: Mob, val hitbox: Interaction, val lungeWidth: Double, val lungeHeight: Double) {
        fun move(to: Location): Boolean {
            if (!mob.teleport(to)) return false
            hitbox.teleport(mob.location)
            return true
        }

        fun lungeCenter(): Vector = mob.location.add(0.0, lungeHeight / 2.0, 0.0).toVector()

        fun remove() {
            hitbox.remove()
            mob.remove()
        }
    }

    private val ownerKey = NamespacedKey(plugin, "fishing_owner")
    private val matchKey = NamespacedKey(plugin, "fishing_match")
    private val stageKey = NamespacedKey(plugin, "fishing_stage")
    private val bossKey = NamespacedKey(plugin, "fishing_boss")
    private val groundedKey = NamespacedKey(plugin, "fishing_grounded")
    private val ownerTag = "arcevents-fishing"
    private val matchIdString = matchId.toString()
    private var progress = FishingProgress(rules)
    private var catchBody: CatchBody? = null
    private var grounded: GroundedCatch? = null
    private var carriedId = 0L
    private var lastFeedTick = -1
    private var encounterLanding: Location? = null
    private val fuses = linkedMapOf<UUID, Fuse>()
    private val firearmItems = EnumMap<FishingGear, ItemStack>(FishingGear::class.java)
    private var appliedGear: FishingGear? = null
    private var travelMarker: PacketTextDisplay? = null
    private var traderMarker: PacketTextDisplay? = null
    private var traderNpc: Villager? = null
    private var hookId: UUID? = null
    private var bitingHook: FishHook? = null
    private var submergedSinceMs = 0L
    private var movement: CatchMove? = null
    private var moveNumber = 0
    private var combatTask: ScheduledTask? = null
    private val compass = FishingCompass(player)
    private var guidanceFailed = false
    private var nextMoveAtMs = 0L
    private var nextHitAcceptedAtMs = 0L
    private var started = false
    private var transitioning = false
    private val staleCleanupCancelled = java.util.concurrent.atomic.AtomicBoolean()
    private var closed = false
    private var completionSignalled = false

    fun snapshot(): FishingProgress = progress

    fun belongsTo(candidate: Player): Boolean =
        started && !closed && candidate.uniqueId == player.uniqueId && candidate.world.uid == world.uid

    /** The exact state and location gate shared by the ledger and native trader dialog. */
    fun canTrade(candidate: Player): Boolean {
        if (!belongsTo(candidate) || transitioning || !candidate.isOnline || candidate.isDead ||
            candidate.gameMode == GameMode.SPECTATOR || progress.phase !in setOf(FishingPhase.CASTING, FishingPhase.TROPHY)) return false
        return candidate.location.distanceSquared(point(FishingArenaGenerator.trader(stage()))) <= 25.0 ||
            traderNpc?.let { canUseTraderNpc(candidate, it) } == true
    }

    internal fun equipForArrival() {
        check(!closed && !started)
        player.inventory.heldItemSlot = 0
        syncLoadout()
    }

    internal fun prepareAsync(): CompletableFuture<Unit> = cleanupEntities(stale = true)

    /** Called on main only after cleanup and authoritative roster confirmation. */
    internal fun start() {
        check(!closed && !started && owns(player)) { "Fishing source changed before admission" }
        started = true
        combatTask = Tasks.scheduler.runTimer(1L, 1L) { tickCombat() }
        message("fishing.start")
    }

    private fun <T> onMain(action: () -> T): CompletableFuture<T> =
        work?.onMain(action) ?: runCatching { CompletableFuture.completedFuture(action()) }
            .getOrElse { CompletableFuture.failedFuture(it) }

    /** Session lifecycle/bounds tick; combat and fuses use the owned 1-tick task. */
    fun tick() {
        if (closed || !started || transitioning) return
        if (!player.isOnline || player.world.uid != world.uid || player.gameMode == GameMode.SPECTATOR) {
            close()
            return
        }
        enforceStageBounds()
        // Paper can discard a hook on a slot change without emitting a final fishing event.
        if (progress.phase == FishingPhase.BITE && hookId?.let(plugin.server::getEntity)?.isValid != true) {
            hookId = null
            bitingHook = null
            progress = progress.reelIn()
        }
        showTraderNpc()
        if (!firearms.enabled && progress.equippedGear.firearmId != null && player.inventory.getItem(2)?.isEmpty == false) {
            syncLoadout()
        }
        when (progress.phase) {
            FishingPhase.TRAVEL -> {
                traderMarker?.remove()
                traderMarker = null
                showTravelMarker()
                if (near(FishingArenaGenerator.exit(stage()), rules.stageTravelRadius)) transitionStage()
            }
            FishingPhase.TROPHY, FishingPhase.CASTING -> {
                travelMarker?.remove()
                travelMarker = null
                showTraderMarker()
            }
            else -> {
                travelMarker?.remove()
                travelMarker = null
                traderMarker?.remove()
                traderMarker = null
            }
        }
        if (progress.phase in setOf(FishingPhase.CREATURE, FishingPhase.BOSS)) ensureCreature()
        if (progress.phase == FishingPhase.GROUNDED) showGroundedCatch()
        if (progress.phase == FishingPhase.COMPLETE) signalCompletion()
    }

    fun close() {
        if (closed) return
        closed = true
        staleCleanupCancelled.set(true)
        combatTask?.cancel()
        combatTask = null
        runCatching { compass.close() }.onFailure { plugin.logger.warning("Fishing compass cleanup failed for $matchIdString: ${it.message}") }
        if (player.isOnline && player.world.uid == world.uid && !completionSignalled) runCatching { player.clearTitle() }
        progress = progress.close()
        nextHitAcceptedAtMs = 0L
        cleanupEntities(stale = false)
        catchBody = null
        grounded = null
        fuses.clear()
        movement = null
        travelMarker = null
        traderMarker = null
        traderNpc = null
    }

    fun handleFish(event: PlayerFishEvent) {
        if (event.player.uniqueId != player.uniqueId || event.player.world.uid != world.uid) return
        if (!started || transitioning) {
            cancelFishEvent(event)
            return
        }
        val hook = event.hook
        val ownedHook = hookId == hook.uniqueId
        if (closed) {
            cancelFishEvent(event)
            return
        }
        if (event.isCancelled) {
            cancelFishEvent(event)
            if (ownedHook) progress = progress.reelIn()
            return
        }
        if (event.state == PlayerFishEvent.State.FISHING) {
            val rod = if (event.hand == EquipmentSlot.OFF_HAND) player.inventory.itemInOffHand else player.inventory.itemInMainHand
            if (items.kind(rod) != EventItemKind.FISHING_ROD || !items.belongsTo(rod, matchIdString) ||
                progress.phase != FishingPhase.CASTING || progress.bag.size >= FishingRules.MAX_BAG ||
                hookId != null || !inFishingZone(player.location)
            ) {
                cancelFishEvent(event)
                if (progress.bag.size >= FishingRules.MAX_BAG) sendActionBar("fishing.bag-full")
                else if (progress.phase == FishingPhase.CASTING && !inFishingZone(player.location)) sendActionBar("fishing.invalid-catch")
                return
            }
            hookId = hook.uniqueId
            val waitScale = when (progress.rodLevel) { 0 -> 1.0; 1 -> 0.8; else -> 0.6 }
            val minWait = ceil(rules.minBiteTicks * waitScale).toInt().coerceAtLeast(1)
            val maxWait = ceil(rules.maxBiteTicks * waitScale).toInt().coerceAtLeast(minWait)
            hook.minWaitTime = minWait
            hook.maxWaitTime = maxWait
            hook.waitTime = ThreadLocalRandom.current().nextInt(minWait, maxWait + 1)
            progress = progress.beginCast()
            return
        }
        if (!ownedHook) {
            cancelFishEvent(event)
            return
        }
        when (event.state) {
            PlayerFishEvent.State.BITE -> {
                if (inCurrentFishingWater(hook.location)) {
                    bitingHook = hook
                } else {
                    cancelFishEvent(event)
                    progress = progress.reelIn()
                    sendActionBar("fishing.invalid-catch")
                }
            }
            PlayerFishEvent.State.CAUGHT_ENTITY -> {
                cancelFishEvent(event)
                progress = progress.reelIn()
                sendActionBar("fishing.invalid-catch")
            }
            PlayerFishEvent.State.CAUGHT_FISH -> {
                val validWater = inCurrentFishingWater(hook.location)
                cancelFishEvent(event)
                if (!validWater) {
                    progress = progress.reelIn()
                    sendActionBar("fishing.invalid-catch")
                    return
                }
                landCatch()
            }
            PlayerFishEvent.State.REEL_IN,
            PlayerFishEvent.State.FAILED_ATTEMPT,
            PlayerFishEvent.State.IN_GROUND -> {
                cancelFishEvent(event)
                progress = progress.reelIn()
            }
            else -> Unit
        }
    }

    /** Encounter health belongs to the match. Native hurt events never award another hit or drop. */
    fun handleDamage(event: EntityDamageEvent): Boolean {
        if (!isOwnedEntity(event.entity)) return false
        // An Interaction emits a preliminary damage event before Paper's PrePlayerAttackEntityEvent.
        // The responsive, healthless target must let the owner's normal weapon input reach that hook.
        if (progress.phase in setOf(FishingPhase.CREATURE, FishingPhase.BOSS) &&
            event.entity === catchBody?.hitbox && isCurrentEntity(event.entity) && event is EntityDamageByEntityEvent &&
            (event.damager as? Player)?.let(::belongsTo) == true
        ) return false
        event.isCancelled = true
        return true
    }

    /** A direct Paper attack or a narrowly missed swing with the owner's issued melee weapon. */
    fun melee(attacker: Player, attacked: Entity? = null): Boolean {
        if (!belongsTo(attacker) || !attacker.isOnline || attacker.isDead || attacker.gameMode == GameMode.SPECTATOR ||
            attacker.inventory.heldItemSlot != 1 || progress.phase !in setOf(FishingPhase.CREATURE, FishingPhase.BOSS)
        ) return false
        val body = catchBody ?: return false
        if (!isCurrentEntity(body.mob) || !isCurrentEntity(body.hitbox) ||
            attacked != null && attacked !== body.mob && attacked !== body.hitbox
        ) return false
        val item = attacker.inventory.itemInMainHand
        if (items.kind(item) != EventItemKind.FISHING_WEAPON || !items.belongsTo(item, matchIdString)) return false
        val gear = meleeGear(item) ?: return false
        val expectedGear = if (progress.equippedGear.firearmId == null) progress.equippedGear else bestMelee()
        if (gear != expectedGear || gear !in progress.ownedGear) return false
        val now = clock()
        if (now < nextHitAcceptedAtMs) return true

        val eye = attacker.eyeLocation
        val origin = eye.toVector()
        val reach = attacker.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0
        val box = body.hitbox.boundingBox
        val aim = if (attacked === body.mob || box.contains(origin)) origin else
            box.rayTrace(origin, eye.direction, reach)?.hitPosition ?: return true
        val contact = nearestPoint(body.mob.boundingBox, aim)
        if (contact.distanceSquared(origin) > reach * reach || !clearPath(origin, aim) || !clearPath(origin, contact)) return true

        nextHitAcceptedAtMs = now + gear.cooldownMillis
        damageEncounter(gear.meleeDamage, body.mob)
        return true
    }

    private fun nearestPoint(box: BoundingBox, point: Vector): Vector = Vector(
        point.x.coerceIn(box.minX, box.maxX), point.y.coerceIn(box.minY, box.maxY), point.z.coerceIn(box.minZ, box.maxZ),
    )

    private fun clearPath(from: Vector, to: Vector): Boolean {
        val direction = to.clone().subtract(from)
        val distance = direction.length()
        return distance <= 0.001 ||
            world.rayTraceBlocks(from.toLocation(world), direction, distance, FluidCollisionMode.NEVER, true) == null
    }

    /** Firearm ray bridge: current owner/match/stage/entity and equipped slot only. */
    fun isFirearmTarget(shooter: Player, entity: Entity, expectedMatchId: String): Boolean {
        if (!firearms.enabled || expectedMatchId != matchIdString || !owns(shooter) ||
            shooter.inventory.heldItemSlot != 2 || progress.phase !in setOf(FishingPhase.CREATURE, FishingPhase.BOSS)
        ) return false
        val gear = progress.equippedGear
        val firearmId = gear.firearmId ?: return false
        val state = firearms.state(shooter.inventory.getItem(2)) ?: return false
        val body = catchBody ?: return false
        return state.id == firearmId && state.matchId == matchIdString &&
            (entity === body.mob || entity === body.hitbox) && isCurrentEntity(body.mob) && isCurrentEntity(entity)
    }

    /** Applies shared firearm damage without the melee click cooldown. */
    fun hitByFirearm(shooter: Player, target: Entity, damage: Double, expectedMatchId: String, impact: Vector? = null): Boolean {
        if (!isFirearmTarget(shooter, target, expectedMatchId) || !damage.isFinite() || damage <= 0.0) return false
        val body = catchBody ?: return false
        if (target === body.hitbox) {
            val from = impact ?: shooter.eyeLocation.toVector()
            if (!clearPath(from, nearestPoint(body.mob.boundingBox, from))) return false
        }
        return damageEncounter(damage, body.mob)
    }

    fun handleInteract(event: PlayerInteractEvent): Boolean {
        if (closed || !started || event.player.uniqueId != player.uniqueId || event.player.world.uid != world.uid) return false
        if (transitioning) { event.isCancelled = true; return true }
        if (event.hand != EquipmentSlot.HAND) return false
        if (event.action == Action.LEFT_CLICK_AIR || event.action == Action.LEFT_CLICK_BLOCK) {
            return melee(event.player).also { if (it) event.isCancelled = true }
        }
        if (event.action !in setOf(Action.RIGHT_CLICK_AIR, Action.RIGHT_CLICK_BLOCK)) return false
        if (items.kind(event.item) == EventItemKind.FISHING_LIVE_CATCH) {
            event.isCancelled = true
            if (!owns(player) || progress.phase != FishingPhase.CAUGHT || player.inventory.heldItemSlot != 4 ||
                !items.belongsTo(event.item, matchIdString)
            ) return true
            val landing = catchPlacement(event)
            if (landing == null) {
                sendActionBar("fishing.place-ground")
                return true
            }
            val catch = requireNotNull(progress.encounter)
            // Keep the held catch until Paper has successfully created its sole encounter.
            try {
                spawnCreature(catch, announce = false, landing = landing)
            } catch (failure: Exception) {
                plugin.logger.log(java.util.logging.Level.WARNING, "Could not place fishing catch for match $matchIdString", failure)
                sendActionBar("fishing.place-failed")
                return true
            }
            encounterLanding = landing
            progress = progress.placeCatch()
            if (progress.totalCatches == 0) player.clearTitle()
            syncLoadout()
            player.inventory.heldItemSlot = 1
            message(if (catch.boss) "fishing.boss-summoned" else "fishing.creature-summoned")
            return true
        }
        if (progress.phase == FishingPhase.TRAVEL && near(FishingArenaGenerator.exit(stage()), rules.stageTravelRadius)) {
            event.isCancelled = true
            transitionStage()
            return true
        }
        return throwDynamite().also { if (it) event.isCancelled = true }
    }

    fun handleHitboxUse(candidate: Player, entity: Entity, toggleScope: (Player) -> Boolean): Boolean {
        if (!belongsTo(candidate) || !isCurrentEntity(entity)) return false
        val ground = grounded
        if (ground != null && entity === ground.hitbox) {
            val floor = ground.floor ?: return true
            if (!ground.reportedFailure && ground.display?.isValid == true &&
                canReach(candidate, floor.toVector().add(Vector(0.0, 0.04, 0.0)))) pickUpCatch(candidate, ground)
            return true
        }
        if (entity !== catchBody?.hitbox) return false
        if (isFirearmTarget(candidate, entity, matchIdString)) {
            toggleScope(candidate)
            return true
        }
        return throwDynamite()
    }

    private fun throwDynamite(): Boolean {
        val stack = player.inventory.getItem(3)
        if (player.inventory.heldItemSlot != 3 || items.kind(stack) != EventItemKind.FISHING_DYNAMITE) return false
        if (!owns(player) || !dynamiteInventoryConsistent() || progress.dynamite <= 0) {
            sendActionBar("fishing.dynamite-empty")
            return true
        }
        if (fuses.size >= 2) {
            sendActionBar("fishing.dynamite-busy")
            return true
        }
        val next = progress.consumeDynamite()
        if (next === progress) {
            sendActionBar("fishing.dynamite-empty")
            return true
        }
        val location = player.eyeLocation.clone().add(player.location.direction.normalize().multiply(0.6))
        if (!inStageBounds(location)) return true
        progress = next
        syncLoadout()
        val dropped = world.dropItem(location, items.fishingDynamite(player, matchIdString, 1))
        dropped.setCanPlayerPickup(false)
        dropped.setCanMobPickup(false)
        dropped.owner = player.uniqueId
        dropped.setPickupDelay(Int.MAX_VALUE)
        dropped.isPersistent = false
        dropped.velocity = player.location.direction.normalize().multiply(0.85).add(Vector(0.0, 0.2, 0.0))
        tag(dropped)
        fuses[dropped.uniqueId] = Fuse(dropped.uniqueId, progress.stage, clock() + 2_500L)
        message("fishing.dynamite-thrown")
        return true
    }

    private fun catchPlacement(event: PlayerInteractEvent): Location? {
        val floor = event.clickedBlock ?: return null
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.blockFace != BlockFace.UP) return null
        return catchLanding(floor)?.takeIf { player.eyeLocation.distanceSquared(it) <= 25.0 }
    }

    private fun catchLanding(floor: Block): Location? {
        if (floor.world.uid != world.uid || !floor.type.isSolid || floor.isLiquid) return null
        val box = floor.boundingBox
        if (box.widthX < 0.9 || box.widthZ < 0.9) return null
        val landing = Location(world, floor.x + 0.5, box.maxY, floor.z + 0.5)
        if (!inStageBounds(landing) || abs(landing.y - FishingArenaGenerator.SPAWN_Y) > 0.6) return null
        // A bounded 3x3 clearance also fits the largest boss; never alter arena blocks.
        for (x in -1..1) for (z in -1..1) for (y in 1..3) {
            val block = floor.getRelative(x, y, z)
            if (!block.isPassable || block.isLiquid) return null
        }
        if (traderNpc?.location?.distanceSquared(landing)?.let { it < 9.0 } == true) return null
        return landing
    }

    fun isTraderNpc(entity: Entity): Boolean =
        traderNpc === entity && isCurrentEntity(entity)

    private fun canReach(candidate: Player, contact: Vector): Boolean {
        if (!belongsTo(candidate) || transitioning || !candidate.isOnline || candidate.isDead ||
            candidate.gameMode == GameMode.SPECTATOR) return false
        val eye = candidate.eyeLocation.toVector()
        val reach = candidate.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0
        return eye.distanceSquared(contact) <= reach * reach && clearPath(eye, contact)
    }

    fun canUseTraderNpc(candidate: Player, entity: Entity): Boolean =
        isTraderNpc(entity) && progress.phase in setOf(FishingPhase.CASTING, FishingPhase.TROPHY) &&
            canReach(candidate, nearestPoint(entity.boundingBox, candidate.eyeLocation.toVector()))

    fun feedHeldCatch(candidate: Player, entity: Entity): Boolean {
        if (candidate.inventory.heldItemSlot != 4) return false
        val catch = progress.carriedCatch ?: return false
        if (!items.isCarriedCatch(candidate.inventory.itemInMainHand, matchIdString, catch, carriedId) ||
            !canUseTraderNpc(candidate, entity)) return false
        val tick = candidate.server.currentTick
        if (tick == lastFeedTick) return true
        val next = if (catch.boss) progress.handInTrophy() else progress.feedCatch()
        if (next === progress) return true
        replaceCarriedCatch(candidate, next)
        lastFeedTick = tick
        if (!catch.boss) {
            sendActionBar("fishing.fed", mapOf("value" to locale.text(catch.value)))
        } else if (progress.phase == FishingPhase.COMPLETE) {
            message("fishing.complete")
            signalCompletion()
        } else {
            message("fishing.travel-unlocked")
            showTravelMarker()
        }
        return true
    }

    /** Snapshot-checked atomic transactions used by the native merchant dialog. */
    fun trade(candidate: Player, expected: FishingProgress, action: String): Boolean {
        if (!canTrade(candidate) || progress !== expected) return false
        val before = progress
        val next: FishingProgress
        when {
            action == "eat" -> {
                val catch = before.carriedCatch ?: return false
                if (!items.isCarriedCatch(candidate.inventory.getItem(4), matchIdString, catch, carriedId)) return false
                val maxHealth = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
                if (player.health >= maxHealth && player.foodLevel >= 20) {
                    sendActionBar("fishing.food-full")
                    return false
                }
                next = before.eatCatch()
                if (next === before) return false
                replaceCarriedCatch(candidate, next)
                player.health = (player.health + 4.0).coerceAtMost(maxHealth)
                player.foodLevel = (player.foodLevel + 4).coerceAtMost(20)
                return true
            }
            action == "bait" -> next = before.claimBossBait()
            action.startsWith("equip:") -> {
                val gear = action.substringAfter(':').let { runCatching { FishingGear.valueOf(it) }.getOrNull() } ?: return false
                if (gear.firearmId != null && !firearms.enabled) return false
                next = before.equip(gear)
            }
            action.startsWith("buy:") -> {
                val offer = action.substringAfter(':').let { runCatching { FishingOffer.valueOf(it) }.getOrNull() } ?: return false
                if (offer.gear?.firearmId != null && !firearms.enabled) return false
                if (offer == FishingOffer.AMMO && !firearms.enabled) return false
                if (offer == FishingOffer.AMMO && ammoDestination() == null) {
                    sendActionBar("fishing.inventory-full")
                    return false
                }
                if (offer == FishingOffer.DYNAMITE && !dynamiteInventoryConsistent()) return false
                next = before.buy(offer)
                if (next === before) return false
                if (offer.kind == FishingOfferKind.GEAR) {
                    val bought = requireNotNull(offer.gear)
                    if (bought.firearmId != null && bought !in firearmItems) {
                        firearmItems[bought] = firearms.firearmItem(bought.firearmId, player, matchIdString).clone()
                    }
                }
                if (offer == FishingOffer.AMMO) {
                    val slot = requireNotNull(ammoDestination())
                    player.inventory.setItem(slot, firearms.ammunition(player, matchIdString, FishingRules.AMMO_PER_PURCHASE))
                }
            }
            else -> return false
        }
        if (next === before) return false
        progress = next
        syncLoadout()
        if (action == "bait") sendActionBar("fishing.bait-ready")
        return true
    }

    internal fun actionHint(): Component? {
        if (!belongsTo(player) || transitioning) return null
        fun issued(stack: ItemStack, kind: EventItemKind) =
            items.kind(stack) == kind && items.belongsTo(stack, matchIdString)

        return when (progress.phase) {
            FishingPhase.BITE -> {
                val hook = bitingHook ?: return null
                if (hook.uniqueId != hookId || !hook.isValid ||
                    !issued(player.inventory.itemInMainHand, EventItemKind.FISHING_ROD) &&
                    !issued(player.inventory.itemInOffHand, EventItemKind.FISHING_ROD)) return null
                localized("fishing.card-bite")
            }
            FishingPhase.CAUGHT -> {
                if (player.inventory.heldItemSlot != 4 ||
                    !issued(player.inventory.itemInMainHand, EventItemKind.FISHING_LIVE_CATCH)) return null
                val species = progress.encounter?.species ?: return null
                localized("fishing.card-release", mapOf("species" to localized("fishing.species.$species")))
            }
            FishingPhase.GROUNDED -> {
                if (grounded?.display?.isValid != true) return null
                val catch = progress.encounter ?: return null
                localized("fishing.card-pickup", mapOf("species" to localized("fishing.species.${catch.species}")))
            }
            FishingPhase.CASTING, FishingPhase.TROPHY -> {
                val catch = progress.carriedCatch ?: return null
                if (player.inventory.heldItemSlot != 4 ||
                    !items.isCarriedCatch(player.inventory.itemInMainHand, matchIdString, catch, carriedId)) return null
                localized(if (catch.boss) "fishing.card-trophy" else "fishing.card-feed",
                    mapOf("species" to localized("fishing.species.${catch.species}")))
            }
            else -> null
        }
    }

    fun hud(): Component = localized(
        "fishing.hud",
        mapOf(
            "stage" to locale.text(progress.stage + 1),
            "island" to localized("fishing.island.${stage().name.lowercase()}"),
            "total" to locale.text(rules.islands),
            "catches" to locale.text(progress.catchesOnStage),
            "needed" to locale.text(rules.catchesPerIsland),
            "coins" to locale.text(progress.coins),
            "bag" to locale.text(progress.bag.size),
            "phase" to locale.render("fishing.phase.${progress.phase.name.lowercase()}", player),
        ),
    )

    private fun landCatch() {
        val next = progress.recordCatch()
        if (next === progress) {
            sendActionBar(if (progress.bag.size >= FishingRules.MAX_BAG) "fishing.bag-full" else "fishing.invalid-catch")
            return
        }
        progress = next
        val catch = requireNotNull(progress.encounter)
        val name = localized("fishing.species.${catch.species}")
        val shownName = if (catch.rare) Component.empty().append(localized("fishing.rare-prefix")).append(name) else name
        message("fishing.catch", mapOf("catches" to shownName))
        encounterLanding = null
        syncLoadout()
        player.inventory.heldItemSlot = 4
        if (progress.totalCatches == 0) {
            player.showTitle(Title.title(localized("fishing.first-title"), localized("fishing.first-subtitle"),
                Title.Times.times(Duration.ofMillis(120), Duration.ofSeconds(3), Duration.ofMillis(300))))
        }
    }

    private fun targetName(catch: FishingCatch, health: Double): Component {
        val name = localized("fishing.species.${catch.species}")
        return localized("fishing.target-name", mapOf(
            "species" to if (catch.rare) localized("fishing.rare-prefix").append(name) else name,
            "health" to locale.text(ceil(health).toInt()),
        ))
    }

    private fun spawnCreature(catch: FishingCatch, announce: Boolean = true, landing: Location? = encounterLanding) {
        val spawn = landing ?: point(FishingArenaGenerator.catchLanding(stage()))
        val type: Class<out Mob> = when (catch.species) {
            "clam", "rockfish" -> Silverfish::class.java
            "ash_carp" -> Cod::class.java
            "shore_crab", "spider_crab" -> Spider::class.java
            "shrimp", "tuna", "lava_salmon" -> Salmon::class.java
            "reef_perch", "needlefish", "mackerel" -> Cod::class.java
            "reef_eel" -> Drowned::class.java
            "reef_piranha", "bowlfish", "pufferfish" -> PufferFish::class.java
            "seahorse", "ember_trout" -> TropicalFish::class.java
            "giant_piranha" -> Guardian::class.java
            "albatross" -> Phantom::class.java
            "lava_whale" -> ElderGuardian::class.java
            else -> Cod::class.java
        }
        val entity = world.spawn(spawn, type)
        try {
            entity.isPersistent = true
            entity.isSilent = true
            entity.isCustomNameVisible = true
            entity.isGlowing = true
            // Keep the established contact and terrain clearance for outgoing lunges.
            val lungeScale = when {
                entity is Silverfish -> 2.75
                entity is Fish && !catch.boss -> 1.65
                else -> 1.0
            }
            val lungeWidth = entity.width * lungeScale
            val lungeHeight = entity.height * lungeScale
            if (!catch.boss) entity.getAttribute(Attribute.SCALE)?.baseValue = when (entity) {
                is Silverfish -> 1.8
                is Fish -> 1.15
                else -> 0.8
            }
            val health = progress.creatureHealth.takeIf { it > 0.0 } ?: catch.maxHealth
            entity.customName(targetName(catch, health))
            entity.apply { setAI(false); isAware = false }
            entity.setGravity(false)
            tag(entity)
            entity.persistentDataContainer.set(bossKey, PersistentDataType.BYTE, (if (catch.boss) 1 else 0).toByte())
            val maximum = catch.maxHealth
            entity.getAttribute(Attribute.MAX_HEALTH)?.baseValue = maximum.coerceIn(1.0, 1_024.0)
            // The native attribute has a server-defined cap; logical encounter health remains authoritative.
            val visibleMaximum = entity.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
            entity.health = health.coerceIn(1.0, visibleMaximum)
            check(entity.isValid) { "Fishing encounter spawn was rejected" }
            catchBody = CatchBody(entity, spawnHitbox(entity), lungeWidth, lungeHeight)
        } catch (failure: Exception) {
            entity.remove()
            throw failure
        }
        movement = null
        moveNumber = 0
        nextMoveAtMs = clock() + minOf(600L, rules.attackIntervalTicks * 50L)
        nextHitAcceptedAtMs = 0L
        if (announce) {
            if (catch.boss) message("fishing.boss-summoned") else sendActionBar("fishing.creature-summoned")
        }
    }

    private fun spawnHitbox(mob: Mob): Interaction {
        val hitbox = world.spawn(mob.location, Interaction::class.java) {
            it.interactionWidth = maxOf(1.8, mob.width + 0.8).toFloat()
            it.interactionHeight = maxOf(1.35, mob.height + 0.45).toFloat()
            it.isResponsive = true
            it.isPersistent = false
            tag(it)
        }
        check(hitbox.isValid) { "Fishing hitbox spawn was rejected" }
        return hitbox
    }

    private fun ensureCreature() {
        val current = catchBody
        if (current != null && isCurrentEntity(current.mob)) {
            if (!isCurrentEntity(current.hitbox)) {
                current.hitbox.remove()
                catchBody = current.copy(hitbox = spawnHitbox(current.mob))
            } else if (current.hitbox.location.distanceSquared(current.mob.location) > 0.0001) {
                current.hitbox.teleport(current.mob.location)
            }
            return
        }
        current?.remove()
        catchBody = null
        movement = null
        val catch = progress.encounter ?: return
        spawnCreature(catch, announce = false)
        // Restoration is automatic. Repeating a notice every tick hid the combat instructions.
    }

    private fun renderGuidance(tick: Int) {
        val settings = ui()
        if (!settings.bossBar || !settings.scoreboard) compass.close()
        else compass.refresh(progress, when (progress.phase) {
            FishingPhase.BITE -> hookId?.let(plugin.server::getEntity)?.location
            FishingPhase.CREATURE, FishingPhase.BOSS -> catchBody?.mob?.location
            FishingPhase.GROUNDED -> grounded?.floor
            FishingPhase.TROPHY, FishingPhase.CASTING -> traderNpc?.location
            else -> null
        })
        if (!settings.particles) return
        if (progress.phase == FishingPhase.CASTING) {
            when (progress.objective(player)) {
                "casting", "cast-boss" -> FishingSpotFx.tick(player, stage(), tick)
            }
        }
        if (progress.phase == FishingPhase.CAUGHT && tick % FishingSpotFx.RELEASE_INTERVAL == 0) {
            val marker = point(FishingArenaGenerator.release(stage()))
            if (world.isChunkLoaded(marker.blockX shr 4, marker.blockZ shr 4) &&
                catchLanding(marker.block.getRelative(BlockFace.DOWN)) != null
            ) FishingSpotFx.release(player, stage(), tick)
        }
    }

    private fun tickCombat() {
        if (closed || !started || transitioning || !player.isOnline || player.world.uid != world.uid) return
        val now = clock()
        resolveFuses(now)
        if (closed || player.isDead || player.gameMode == GameMode.SPECTATOR) return
        val tick = plugin.server.currentTick
        if (!guidanceFailed && tick % 2 == 0) runCatching { renderGuidance(tick) }.onFailure { failure ->
            // A broken visual must never stop the task that owns combat and fuses.
            guidanceFailed = true
            runCatching { compass.close() }
            plugin.logger.log(java.util.logging.Level.WARNING, "Fishing guidance disabled for match $matchIdString", failure)
        }
        if (progress.phase != FishingPhase.CREATURE && progress.phase != FishingPhase.BOSS) return
        ensureCreature()
        val body = catchBody ?: return
        val creature = body.mob
        if (!inStageBounds(creature.location) ||
            creature.location.y !in (FishingArenaGenerator.WATER_SURFACE_Y - 1.0)..(FishingArenaGenerator.SPAWN_Y + 6.0)
        ) {
            body.move(encounterLanding ?: point(FishingArenaGenerator.catchLanding(stage())))
            movement = null
        }
        val move = movement ?: run {
            if (now < nextMoveAtMs || !playerInCurrentStage() || creature.location.distanceSquared(player.location) > 100.0) return
            planMove(body, now).also { movement = it }
        }
        val elapsed = now - move.startedAt
        if (elapsed < move.windupMs) {
            val lift = move.motion.windupHeight * (elapsed.toDouble() / move.windupMs).coerceIn(0.0, 1.0)
            body.move(move.origin.clone().add(0.0, lift, 0.0))
            return
        }
        val fraction = ((elapsed - move.windupMs).toDouble() / move.travelMs).coerceIn(0.0, 1.0)
        val offset = move.landing.toVector().subtract(move.origin.toVector()).multiply(fraction)
        val lift = move.motion.windupHeight * (1.0 - fraction) + 4.0 * fraction * (1.0 - fraction) * move.motion.arcHeight
        val before = body.lungeCenter()
        if (!body.move(move.origin.clone().add(offset).add(0.0, lift, 0.0))) return
        if (move.motion != Motion.FLEE && !move.hit && playerInCurrentStage()) {
            val target = player.boundingBox.expand(body.lungeWidth / 2.0, body.lungeHeight / 2.0, body.lungeWidth / 2.0)
            val after = body.lungeCenter()
            val flight = after.clone().subtract(before)
            if (target.contains(before) || target.contains(after) || flight.lengthSquared() > 0.0001 &&
                target.rayTrace(before, flight, flight.length()) != null) {
                move.hit = true
                hurt(player, if (progress.phase == FishingPhase.BOSS) 4.0 else 2.0)
                if (closed) return
            }
        }
        if (fraction < 1.0) return
        movement = null
        world.playSound(move.landing, Sound.ENTITY_COD_FLOP, 0.8f, if (progress.phase == FishingPhase.BOSS) 0.65f else 1.2f)
        world.spawnParticle(Particle.SPLASH, move.landing.clone().add(0.0, 0.12, 0.0), 8, 0.26, 0.1, 0.26, 0.03)
        val rest = if (move.motion == Motion.FLEE) 1_050L - progress.stage * 50L
            else (rules.attackIntervalTicks * 50L - progress.stage * 150L).coerceIn(950L, 1_650L)
        nextMoveAtMs = now + rest
        if (move.motion != Motion.FLEE) sendActionBar("fishing.braced")
    }

    private fun planMove(body: CatchBody, now: Long): CatchMove {
        val origin = body.mob.location
        val catch = requireNotNull(progress.encounter)
        val turn = moveNumber++
        // The camp teaches pursuit; the reef counters every third move, then the later islands counter more often.
        val strikes = catch.boss || when (progress.stage) {
            0 -> false
            1 -> turn % 3 == 2
            2 -> turn % 2 == 1
            else -> turn % 3 != 0
        }
        val motion = when {
            !strikes -> Motion.FLEE
            catch.species == "albatross" -> Motion.DIVE
            catch.species in setOf("reef_piranha", "giant_piranha", "bowlfish", "pufferfish", "lava_whale") -> Motion.LEAP
            else -> Motion.CHARGE
        }
        val towardPlayer = player.location.toVector().subtract(origin.toVector()).setY(0.0)
        val distance = towardPlayer.length()
        val heading = if (distance > 0.001) towardPlayer.multiply(1.0 / distance) else Vector(1.0, 0.0, 0.0)
        val landing = if (motion == Motion.FLEE) {
            // Angle the escape so the angler has to turn. Try another dry lane at the water's edge.
            val side = if (turn % 2 == 0) 1.0 else -1.0
            val away = heading.clone().multiply(-1.0)
            var furthest = origin
            for (angle in listOf(side * 0.55, -side * 0.9, side * 1.6, -side * 2.2, Math.PI)) {
                val point = dryLanding(body, origin, away.clone().rotateAroundY(angle), 2.6 + progress.stage * 0.20, motion)
                if (point.distanceSquared(origin) > furthest.distanceSquared(origin)) furthest = point
                if (furthest.distanceSquared(origin) >= 2.25) break
            }
            furthest
        } else {
            dryLanding(body, origin, heading, minOf(distance, (if (catch.boss) 5.0 else 3.7) + progress.stage * 0.4), motion)
        }
        val direction = landing.toVector().subtract(origin.toVector())
        if (direction.lengthSquared() > 0.001) origin.direction = direction
        val windup = if (motion == Motion.FLEE) 130L else
            (rules.telegraphTicks * 50L - progress.stage * 120L).coerceAtLeast(300L)
        if (strikes) {
            sendActionBar("fishing.telegraph")
            world.playSound(origin, Sound.ENTITY_FISHING_BOBBER_SPLASH, 0.75f, if (catch.boss) 0.7f else 1.4f)
        }
        return CatchMove(motion, origin, landing, now, windup, motion.travelMs - progress.stage * 24L)
    }

    private fun dryLanding(body: CatchBody, origin: Location, heading: Vector, distance: Double, motion: Motion): Location {
        val anchor = encounterLanding ?: point(FishingArenaGenerator.catchLanding(stage()))
        val leashSquared = maxOf(36.0, origin.distanceSquared(anchor))
        val steps = ceil(distance / 0.4).toInt()
        val clearance = ceil(body.lungeHeight + maxOf(motion.windupHeight, motion.arcHeight)).toInt()
        var landing = origin
        for (step in 1..steps) {
            val next = origin.clone().add(heading.clone().multiply(distance * step / steps))
            val feet = next.block
            if (!inStageBounds(next) || motion == Motion.FLEE && next.distanceSquared(anchor) > leashSquared ||
                !feet.getRelative(BlockFace.DOWN).type.isSolid || (0 until clearance).any { height ->
                    val block = feet.getRelative(0, height, 0)
                    !block.isPassable || block.isLiquid
                }
            ) break
            landing = next
        }
        return landing
    }

    private fun resolveFuses(now: Long) {
        fuses.values.toList().forEach { fuse ->
            val item = plugin.server.getEntity(fuse.id) as? Item
            if (item == null || !item.isValid || fuse.stage != progress.stage || now < fuse.detonatesAtMs) return@forEach
            fuses.remove(fuse.id)
            val location = item.location.clone()
            item.remove()
            if (!inStageBounds(location) || !isTaggedForThisMatch(item)) return@forEach
            world.spawnParticle(Particle.EXPLOSION, location, 1, 0.0, 0.0, 0.0, 0.0)
            world.spawnParticle(Particle.FLAME, location, 14, 0.35, 0.25, 0.35, 0.02)
            world.playSound(location, Sound.ENTITY_GENERIC_EXPLODE, 0.8f, 0.9f)
            val radiusSquared = 16.0
            if (playerInCurrentStage() && player.location.distanceSquared(location) <= radiusSquared) hurt(player, 6.0)
            if (progress.phase == FishingPhase.CASTING && inCurrentFishingWater(location)) {
                val bite = progress.beginCast().recordCatch().placeCatch()
                if (bite !== progress) {
                    progress = bite
                    encounterLanding = null
                    val catch = requireNotNull(progress.encounter)
                    syncLoadout()
                    player.inventory.heldItemSlot = 1
                    spawnCreature(catch)
                    catchBody?.mob?.let { damageEncounter(rules.dynamiteDamage, it) }
                }
            }
            val target = catchBody?.mob
            if (target != null && progress.phase in setOf(FishingPhase.CREATURE, FishingPhase.BOSS) &&
                target.location.distanceSquared(location) <= radiusSquared
            ) damageEncounter(rules.dynamiteDamage, target)
        }
        fuses.entries.removeIf { plugin.server.getEntity(it.key)?.isValid != true }
    }

    private fun damageEncounter(amount: Double, target: LivingEntity): Boolean {
        val body = catchBody ?: return false
        if (body.mob !== target || !isCurrentEntity(target) ||
            progress.phase !in setOf(FishingPhase.CREATURE, FishingPhase.BOSS)
        ) return false
        val next = progress.damageCreature(amount)
        if (next === progress) return false
        val previousPhase = progress.phase
        progress = next
        val contact = target.boundingBox.center.toLocation(world)
        target.playHurtAnimation(0f)
        world.spawnParticle(Particle.DAMAGE_INDICATOR, contact, 3, 0.14, 0.09, 0.14, 0.08)
        val sound = when (target) {
            is Salmon -> Sound.ENTITY_SALMON_HURT
            is PufferFish -> Sound.ENTITY_PUFFER_FISH_HURT
            is TropicalFish -> Sound.ENTITY_TROPICAL_FISH_HURT
            is ElderGuardian -> Sound.ENTITY_ELDER_GUARDIAN_HURT_LAND
            is Guardian -> Sound.ENTITY_GUARDIAN_HURT_LAND
            is Phantom -> Sound.ENTITY_PHANTOM_HURT
            else -> Sound.ENTITY_COD_HURT
        }
        world.playSound(contact, sound, 0.85f, if (previousPhase == FishingPhase.BOSS) 0.85f else 1.0f)
        if (progress.phase == FishingPhase.GROUNDED) {
            movement = null
            nextHitAcceptedAtMs = 0L
            grounded = GroundedCatch(target.location)
            showGroundedCatch()
            if (previousPhase == FishingPhase.BOSS) {
                message("fishing.boss-defeated")
            } else {
                sendActionBar(if (progress.catchesOnStage >= rules.catchesPerIsland) "fishing.quest-ready" else "fishing.creature-defeated")
            }
        } else {
            if (progress.stage == 0 && progress.phase == FishingPhase.CREATURE && movement == null) {
                nextMoveAtMs = minOf(nextMoveAtMs, clock() + 220L)
            }
            val visibleMax = target.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
            target.health = progress.creatureHealth.coerceIn(1.0, visibleMax)
            target.customName(targetName(requireNotNull(progress.encounter), progress.creatureHealth))
            sendActionBar("fishing.creature-hit", mapOf("health" to locale.text("%.1f".format(progress.creatureHealth))))
        }
        return true
    }

    /** Keep the defeated encounter until both its floor visual and its native right-click target exist. */
    private fun showGroundedCatch() {
        val ground = grounded ?: return
        val catch = progress.encounter ?: return
        if (!ground.reportedFailure && ground.display?.isValid == true && ground.hitbox?.let(::isCurrentEntity) == true) return
        try {
            val scale = if (catch.boss) 1f else 0.875f
            val floor = ground.floor ?: sequenceOf(ground.droppedAt, encounterLanding, point(FishingArenaGenerator.catchLanding(stage())))
                .filterNotNull().firstNotNullOfOrNull { supportedFloor(it, scale) }
                ?: error("No supported floor for ${catch.species} near ${ground.droppedAt}")
            ground.floor = floor
            val display = ground.display?.takeIf { it.isValid }
                ?: displays.spawnItem(floor, ItemStack.of(TttItems.fishingCatchMaterial(catch))).also { ground.display = it }
            display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            // Generated item caps sit at ±1/32 in NONE. Lay the broad face flat with its lower cap on the support.
            display.transformation = Transformation(Vector3f(0f, scale / 32f, 0f),
                Quaternionf().rotationX((Math.PI / 2).toFloat()), Vector3f(scale), Quaternionf())
            check(display.isValid) { "Fishing pickup display could not be shown" }
            val box = ground.hitbox?.takeIf(::isCurrentEntity) ?: catchBody?.hitbox?.takeIf(::isCurrentEntity)
                ?: world.spawn(floor, Interaction::class.java) { it.isPersistent = false; tag(it) }
            ground.hitbox = box
            check(box.teleport(floor) && isCurrentEntity(box)) { "Fishing pickup hitbox could not be placed" }
            box.interactionWidth = 1.15f
            box.interactionHeight = 0.55f
            box.isResponsive = true
            box.persistentDataContainer.set(groundedKey, PersistentDataType.BYTE, 1.toByte())
            catchBody?.mob?.remove()
            catchBody = null
            ground.reportedFailure = false
        } catch (failure: Exception) {
            if (!ground.reportedFailure) plugin.logger.log(java.util.logging.Level.WARNING,
                "Could not present defeated catch for fishing match $matchIdString; will retry", failure)
            ground.reportedFailure = true
        }
    }

    private fun supportedFloor(drop: Location, scale: Float): Location? {
        if (!inStageBounds(drop)) return null
        val center = Location(world, drop.blockX + 0.5, drop.y + 0.5, drop.blockZ + 0.5)
        val hit = world.rayTraceBlocks(center, Vector(0, -1, 0), 8.0, FluidCollisionMode.NEVER, true) ?: return null
        val block = hit.hitBlock ?: return null
        if (hit.hitBlockFace != BlockFace.UP || block.isLiquid) return null
        val top = hit.hitPosition.y - block.y
        val margin = (1.0 - scale) / 2.0
        val shape = block.collisionShape.boundingBoxes
        if (shape.none { abs(it.maxY - top) < 0.0001 && it.minX <= margin && it.maxX >= 1.0 - margin &&
                it.minZ <= margin && it.maxZ >= 1.0 - margin } || shape.any { it.maxY > top + 0.0001 }) return null
        return Location(world, center.x, hit.hitPosition.y, center.z)
    }

    private fun pickUpCatch(candidate: Player, ground: GroundedCatch) {
        val next = progress.pickUpCatch()
        if (next === progress) return
        val catch = requireNotNull(next.carriedCatch)
        try {
            replaceCarriedCatch(candidate, next)
        } catch (failure: Exception) {
            plugin.logger.log(java.util.logging.Level.WARNING, "Could not give fishing catch for match $matchIdString", failure)
            return
        }
        candidate.inventory.heldItemSlot = 4
        ground.hitbox?.remove()
        ground.display?.remove()
        grounded = null
        sendActionBar("fishing.picked-up", mapOf("species" to localized("fishing.species.${catch.species}")))
    }

    private fun replaceCarriedCatch(candidate: Player, next: FishingProgress) {
        val id = carriedId + 1
        val stack = next.carriedCatch?.let { items.fishingCarriedCatch(candidate, matchIdString, it, id) } ?: ItemStack.empty()
        candidate.inventory.setItem(4, stack)
        carriedId = id
        progress = next
    }

    private fun transitionStage() {
        if (transitioning || progress.phase != FishingPhase.TRAVEL || progress.isFinalStage) return
        val previous = progress
        val next = progress.travelToNextStage()
        if (next === progress) return
        val nextStage = FishingArenaStage.entries[next.stage]
        val spawn = FishingArenaGenerator.spawn(nextStage)
        transitioning = true
        fun stillTravelling() = !closed && work?.isCurrent() != false && progress === previous &&
            player.isOnline && player.world.uid == world.uid
        cleanupEntities(stale = false).thenCompose {
            onMain {
                if (!stillTravelling()) throw CancellationException("Fishing source changed before departure")
                val cx = spawn.x.toInt() shr 4
                val cz = spawn.z.toInt() shr 4
                val prepared = if (world.isChunkLoaded(cx, cz)) CompletableFuture.completedFuture(Unit)
                else world.getChunkAtAsync(cx, cz, true).thenApply {
                    checkNotNull(it) { "Fishing destination chunk could not be generated" }
                    Unit
                }
                // Paper completes this chunk future on main. Board in its callback while the chunk is loaded.
                prepared.thenApply {
                    if (!stillTravelling()) throw CancellationException("Fishing source changed during departure")
                    teleportTo(nextStage)
                    catchBody = null
                    fuses.clear()
                    traderNpc = null
                    movement = null
                    nextMoveAtMs = 0L
                    nextHitAcceptedAtMs = 0L
                    progress = next
                    transitioning = false
                    syncLoadout()
                    player.inventory.heldItemSlot = 0
                    player.updateInventory()
                    message("fishing.travel-started", mapOf(
                        "stage" to locale.text(progress.stage + 1), "island" to localized("fishing.island.${stage().name.lowercase()}"),
                    ))
                }
            }.thenCompose { it }
        }.whenComplete { _, failure ->
            if (failure != null && !closed && work?.isCurrent() != false) {
                plugin.logger.log(java.util.logging.Level.WARNING, "Could not board fishing passage for $matchIdString", failure)
                onMain {
                    if (!closed && progress === previous) {
                        transitioning = false
                        if (player.isOnline && player.world.uid == world.uid) {
                            teleportTo(stage())
                            sendActionBar("fishing.travel-retry")
                        }
                    }
                }
            }
        }
    }

    private fun syncLoadout() {
        if (closed) return
        val previous = appliedGear
        if (previous?.firearmId != null) {
            val live = firearms.state(player.inventory.getItem(2))
            if (live?.id == previous.firearmId && live.matchId == matchIdString) {
                firearmItems[previous] = player.inventory.getItem(2)!!.clone()
            }
        }
        player.inventory.setItem(0, items.fishingRod(player, matchIdString, progress.rodLevel))
        val melee = if (progress.equippedGear.firearmId == null) progress.equippedGear else bestMelee()
        player.inventory.setItem(1, items.fishingWeapon(player, matchIdString, melee))
        val equipped = progress.equippedGear
        if (equipped.firearmId == null) {
            player.inventory.setItem(2, ItemStack.empty())
        } else if (!firearms.enabled) {
            player.inventory.setItem(2, ItemStack.empty())
        } else {
            val existing = firearms.state(player.inventory.getItem(2))
            if (existing?.id != equipped.firearmId || existing.matchId != matchIdString) {
                val cached = firearmItems[equipped]
                player.inventory.setItem(2, cached?.clone() ?: firearms.firearmItem(equipped.firearmId, player, matchIdString, 0))
            }
        }
        appliedGear = equipped
        player.inventory.setItem(3, if (progress.dynamite > 0) items.fishingDynamite(player, matchIdString, progress.dynamite) else ItemStack.empty())
        player.inventory.setItem(4, when {
            progress.encounter != null && progress.phase == FishingPhase.CAUGHT ->
                items.fishingLiveCatch(player, matchIdString, localized("fishing.species.${progress.encounter!!.species}"))
            progress.carriedCatch != null ->
                items.fishingCarriedCatch(player, matchIdString, requireNotNull(progress.carriedCatch), carriedId)
            else -> ItemStack.empty()
        })
        player.inventory.setItem(8, items.fishingLedger(player, matchIdString))
        player.updateInventory()
    }

    private fun bestMelee(): FishingGear = progress.ownedGear
        .filter { it.firearmId == null }
        .maxByOrNull(FishingGear::meleeDamage) ?: FishingGear.KNUCKLES

    private fun meleeGear(item: ItemStack?): FishingGear? = when (item?.type) {
        Material.FLINT -> FishingGear.KNUCKLES
        Material.STONE_SWORD -> FishingGear.KNIFE
        Material.IRON_SWORD -> FishingGear.MACHETE
        else -> null
    }

    private fun dynamiteInventoryConsistent(): Boolean {
        val storage = player.inventory.storageContents
        val tagged = storage.indices.filter { slot ->
            val stack = storage[slot]
            items.kind(stack) == EventItemKind.FISHING_DYNAMITE && items.belongsTo(stack, matchIdString)
        }
        if (tagged.any { it != 3 }) return false
        val stack = storage.getOrNull(3)
        return if (progress.dynamite == 0) tagged.isEmpty() else
            tagged == listOf(3) && stack?.amount == progress.dynamite
    }

    private fun ammoDestination(): Int? = (9 until player.inventory.storageContents.size).firstOrNull { slot ->
        player.inventory.storageContents[slot]?.isEmpty != false
    }

    private fun showTravelMarker() {
        if (travelMarker?.isValid == true) return
        val location = point(FishingArenaGenerator.exit(stage())).add(0.0, 1.0, 0.0)
        travelMarker = spawnMarker(location, "fishing.travel-marker")
    }

    private fun showTraderMarker() {
        if (traderMarker?.isValid == true || progress.phase !in setOf(FishingPhase.CASTING, FishingPhase.TROPHY)) return
        val location = point(FishingArenaGenerator.trader(stage())).add(0.0, 1.4, 0.0)
        traderMarker = spawnMarker(location, "fishing.trader-marker")
    }

    private fun showTraderNpc() {
        if (traderNpc?.isValid == true) return
        traderNpc = world.spawn(point(FishingArenaGenerator.trader(stage())).add(0.0, 0.0, -2.0), Villager::class.java).also { npc ->
            npc.isPersistent = false
            npc.setAI(false)
            npc.isAware = false
            npc.isCollidable = false
            npc.customName(localized("fishing.trader-npc"))
            npc.isCustomNameVisible = true
            tag(npc)
        }
    }

    private fun spawnMarker(location: Location, key: String): PacketTextDisplay =
        displays.spawnText(location, localized(key)).also { display ->
            display.billboard = org.bukkit.entity.Display.Billboard.CENTER
            display.isShadowed = true
        }

    private fun enforceStageBounds() {
        val location = player.location
        val inside = if (progress.phase in setOf(FishingPhase.CREATURE, FishingPhase.BOSS, FishingPhase.GROUNDED)) {
            inStageBounds(location)
        } else {
            location.world.uid == world.uid && stage().containsShore(location.x, location.y, location.z)
        }
        if (!inside) {
            submergedSinceMs = 0L
            teleportTo(stage())
            return
        }
        val feet = player.location.block
        if (feet.type != Material.WATER && feet.getRelative(0, -1, 0).type != Material.WATER) {
            submergedSinceMs = 0L
            return
        }
        if (submergedSinceMs == 0L) submergedSinceMs = clock()
        if (clock() - submergedSinceMs >= 4_000L) {
            submergedSinceMs = 0L
            teleportTo(stage())
            sendActionBar("fishing.water-rescue")
        }
    }

    private fun inStageBounds(location: Location): Boolean =
        location.world.uid == world.uid && location.x in (stage().centerX - 29.0)..(stage().centerX + 29.0) &&
            location.z in -24.0..30.0 && location.y in 53.0..101.0

    private fun playerInCurrentStage(): Boolean = player.world.uid == world.uid && inStageBounds(player.location)

    private fun inFishingZone(location: Location): Boolean {
        val zone = FishingArenaGenerator.fishingZone(stage())
        return location.world.uid == world.uid && location.x in (zone.minX - rules.fishingRadius)..(zone.maxX + rules.fishingRadius) &&
            location.z in (zone.minZ - rules.fishingRadius)..(zone.maxZ + rules.fishingRadius) &&
            abs(location.y - zone.waterSurfaceY) <= rules.fishingRadius + 4.0
    }

    private fun inCurrentFishingWater(location: Location): Boolean {
        val zone = FishingArenaGenerator.fishingZone(stage())
        if (location.world.uid != world.uid || location.blockX !in zone.minX..zone.maxX ||
            location.blockZ !in zone.minZ..zone.maxZ ||
            location.blockY !in (zone.waterSurfaceY - zone.minimumDepth)..(zone.waterSurfaceY + 1)
        ) return false
        return location.block.type == Material.WATER || location.block.getRelative(0, -1, 0).type == Material.WATER
    }

    private fun near(point: FishingArenaPoint, radius: Double): Boolean =
        player.location.distanceSquared(point(point)) <= radius * radius

    private fun isOwnedEntity(entity: Entity): Boolean =
        entity.persistentDataContainer.get(ownerKey, PersistentDataType.STRING) == ownerTag

    private fun isCurrentEntity(entity: Entity): Boolean =
        entity.isValid && entity.world.uid == world.uid &&
            entity.persistentDataContainer.get(ownerKey, PersistentDataType.STRING) == ownerTag &&
            entity.persistentDataContainer.get(matchKey, PersistentDataType.STRING) == matchIdString &&
            entity.persistentDataContainer.get(stageKey, PersistentDataType.INTEGER) == progress.stage

    private fun isTaggedForThisMatch(entity: Entity): Boolean =
        entity.persistentDataContainer.get(ownerKey, PersistentDataType.STRING) == ownerTag &&
            entity.persistentDataContainer.get(matchKey, PersistentDataType.STRING) == matchIdString &&
            entity.persistentDataContainer.get(stageKey, PersistentDataType.INTEGER) == progress.stage

    private fun tag(entity: Entity) {
        entity.persistentDataContainer.set(ownerKey, PersistentDataType.STRING, ownerTag)
        entity.persistentDataContainer.set(matchKey, PersistentDataType.STRING, matchIdString)
        entity.persistentDataContainer.set(stageKey, PersistentDataType.INTEGER, progress.stage)
    }

    private fun cleanupEntities(stale: Boolean): CompletableFuture<Unit> {
        var markerFailure: Throwable? = null
        if (!stale) {
            listOfNotNull(travelMarker, traderMarker, grounded?.display).forEach { marker ->
                runCatching(marker::remove).onFailure { problem ->
                    if (markerFailure == null) markerFailure = problem else markerFailure!!.addSuppressed(problem)
                }
            }
            travelMarker = null
            traderMarker = null
        }
        val direct = if (stale) emptyList() else buildList {
            hookId?.let { plugin.server.getEntity(it)?.let(::add) }
            fuses.keys.forEach { plugin.server.getEntity(it)?.let(::add) }
            traderNpc?.let(::add)
            grounded?.hitbox?.let(::add)
            catchBody?.let { add(it.mob); add(it.hitbox) }
        }
        hookId = null
        bitingHook = null
        val cancelled = staleCleanupCancelled
        val cleaned = cleanupFishingEntities(world, ownerKey, ownerTag, matchKey, if (stale) null else matchIdString,
            stageKey, if (stale) null else progress.stage, direct, { stale && cancelled.get() }) { step ->
            val scheduled = work?.let {
                // A cancelled pre-admission sweep leaves only old tagged orphans for the next sweep;
                // it must not poison the durable cleanup drain of an otherwise healthy generation.
                if (stale) it.capture({ !cancelled.get() }, step) else it.cleanupNative(step)
            }
            scheduled ?: runCatching {
                while (!step()) { /* Immediate compatibility path; production uses the host queue. */ }
                CompletableFuture.completedFuture(Unit)
            }.getOrElse { CompletableFuture.failedFuture(it) }
        }
        return markerFailure?.let { failure ->
            CompletableFuture.allOf(cleaned, CompletableFuture.failedFuture<Unit>(failure)).thenApply { Unit }
        } ?: cleaned
    }

    private fun stage(): FishingArenaStage = FishingArenaStage.entries[progress.stage]
    private fun owns(candidate: Player): Boolean =
        candidate.uniqueId == player.uniqueId && candidate.world.uid == world.uid && candidate.isOnline
    private fun point(point: FishingArenaPoint): Location = Location(world, point.x, point.y, point.z, point.yaw, point.pitch)

    private fun teleportTo(stage: FishingArenaStage) {
        val destination = FishingArenaGenerator.spawn(stage)
        teleport(player, EventLocation(world.name, destination.x, destination.y, destination.z, destination.yaw, destination.pitch))
    }

    private fun signalCompletion() {
        if (completionSignalled || closed) return
        completionSignalled = true
        complete()
    }

    private fun localized(key: String, values: Map<String, Component> = emptyMap()): Component = locale.render(key, player, values)

    private fun message(key: String, values: Map<String, Component> = emptyMap()) {
        if (player.isOnline) player.sendEventMessage(localized(key, values))
    }

    private fun sendActionBar(key: String, values: Map<String, Component> = emptyMap()) {
        if (player.isOnline) player.sendEventActionBar(localized(key, values))
    }

    private fun cancelFishEvent(event: PlayerFishEvent) {
        event.isCancelled = true
        event.expToDrop = 0
        // CAUGHT_FISH creates a vanilla reward; CAUGHT_ENTITY points at an existing world entity.
        if (event.state == PlayerFishEvent.State.CAUGHT_FISH) (event.caught as? Item)?.remove()
        event.hook.remove()
        if (hookId == event.hook.uniqueId) {
            hookId = null
            bitingHook = null
        }
    }
}
