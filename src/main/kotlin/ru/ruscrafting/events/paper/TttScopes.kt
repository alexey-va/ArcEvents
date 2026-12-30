package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketListenerPriority
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.event.UserDisconnectEvent
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.component.ComponentTypes
import com.github.retrooper.packetevents.protocol.component.builtin.item.ChargedProjectiles
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemModel
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemSwingAnimation
import com.github.retrooper.packetevents.protocol.item.ItemStack as PacketItemStack
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.player.ClientVersion
import com.github.retrooper.packetevents.protocol.player.Equipment
import com.github.retrooper.packetevents.protocol.player.EquipmentSlot as PacketEquipmentSlot
import com.github.retrooper.packetevents.resources.ResourceLocation
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityEquipment
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerAbilities
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPlayerInventory
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetCursorItem
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems
import io.github.retrooper.packetevents.util.SpigotConversionUtil
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.packedEventVisuals
import ru.ruscrafting.events.domain.FirearmId
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Level

internal fun firearmScopeZoom(id: FirearmId): Float = when (id) {
    FirearmId.VSS_VINTOREZ -> 3f
    FirearmId.MCMILLAN -> 5f
    FirearmId.AEK_971, FirearmId.RPL_20, FirearmId.VEPR_12 -> 1.35f
    FirearmId.FLINTLOCK, FirearmId.REVOLVER, FirearmId.HAND_CANNON, FirearmId.DOUBLE_BARREL,
    FirearmId.FIVE_SEVEN, FirearmId.G36, FirearmId.M1_GARAND -> 1.15f
}

/** A null match identifies an ordinary world item outside the event inventory. */
internal data class FirearmScopeTarget(val matchId: String?, val firearm: FirearmId, val heldSlot: Int, val nativeItemId: String? = null)

private const val SHOT_FRAMES = 3
private val HAND_FRAMES = listOf("hip", "aim", "equip_hip", "equip_aim")
private val FIRE_FRAMES = (1..SHOT_FRAMES).flatMap { listOf("fire_raw_$it", "fire_hip_$it", "fire_aim_$it") }
private val RETIRED_RAISE_FRAMES = listOf("raise_1", "raise_2", "raise_3")
private val SCOPE_MODEL_FRAMES = HAND_FRAMES + FIRE_FRAMES + RETIRED_RAISE_FRAMES +
    (0 until FirearmReloadAnimation.FRAME_COUNT).map(FirearmReloadAnimation::frameName)
private val ANIMATED_EVENT_PROFILES = FirearmId.entries.filterNot { it in packedEventVisuals }
// Creative must reject old transient keys too. Never resolve these to a movable raw model.
private val SCOPE_MODEL_KEYS = ANIMATED_EVENT_PROFILES.flatMap { id ->
    SCOPE_MODEL_FRAMES.map { frame -> sightModel(id, frame) }
}.toSet() + packedFirearms.filterValues { !it.animated }.keys.flatMap { identity ->
    (HAND_FRAMES + FIRE_FRAMES).map { frame -> packedSightModel(identity, frame) }
}
private val FIREARMS_BY_ID = FirearmId.entries.associateBy { it.name }
// Both live poses and previously saved client copies must use resources still present in the pack.
private val SIGHT_MODEL_ALIASES = buildMap {
    for (id in packedEventVisuals.keys) {
        put("arc:event_sights/${id.name.lowercase()}_raw", sightModel(id, "raw"))
    }
    val endpoints = listOf(0, FirearmReloadAnimation.FRAME_COUNT - 1).map(FirearmReloadAnimation::frameName)
    for (id in ANIMATED_EVENT_PROFILES) {
        for (frame in RETIRED_RAISE_FRAMES + endpoints) put(sightModel(id, frame), sightModel(id, "hip"))
    }
    for (identity in listOf("gold_guns:gold_g3a3", "gold_guns:gold_toz_34")) {
        put(packedSightModel(identity, "hip"), packedSightModel(identity, "raw"))
        for (frame in 1..SHOT_FRAMES) {
            put(packedSightModel(identity, "fire_raw_$frame"), packedSightModel(identity, "fire_hip_$frame"))
        }
    }
}

internal fun packedSightModel(identity: String, frame: String): String =
    "arc:event_sights/packed/${identity.replace(':', '/')}_$frame"

private fun sightModel(id: FirearmId, frame: String, nativeItemId: String? = null): String =
    (nativeItemId ?: packedEventVisuals[id]?.identity)?.let { packedSightModel(it, frame) }
        ?: "arc:event_sights/${id.name.lowercase()}_$frame"

private fun packetFirearm(item: PacketItemStack): FirearmId? {
    val data = item.getComponent(ComponentTypes.CUSTOM_DATA).orElse(null)
    val event = data?.getCompoundTagOrNull("PublicBukkitValues")
    if (data?.getCompoundTagOrNull("itemsadder") != null) return scopePreviewFirearm(nativeScopePreviewItemIdentity(data))
    return if (
        event?.getStringTagValueOrNull("arcevents:event_item") == EventItemKind.FIREARM.name
    ) FIREARMS_BY_ID[event.getStringTagValueOrNull("arcevents:firearm")]
    else FIREARMS_BY_ID[event?.getStringTagValueOrNull("arcevents:world_firearm")]
}

/** Ammunition and lore can change between the accepted muzzle and its first inventory update. */
private fun packetTarget(item: PacketItemStack, slot: Int): FirearmScopeTarget? {
    if (item.isEmpty) return null
    val data = item.getComponent(ComponentTypes.CUSTOM_DATA).orElse(null) ?: return null
    val tags = data.getCompoundTagOrNull("PublicBukkitValues")
    val kind = tags?.getStringTagValueOrNull("arcevents:event_item")
    if (kind != null) {
        if (kind != EventItemKind.FIREARM.name) return null
        val match = tags.getStringTagValueOrNull("arcevents:match_id") ?: return null
        val id = FIREARMS_BY_ID[tags.getStringTagValueOrNull("arcevents:firearm")] ?: return null
        return FirearmScopeTarget(match, id, slot)
    }
    if (data.getCompoundTagOrNull("itemsadder") != null) {
        return nativeScopePreviewItemIdentity(data)?.let { packedScopeTarget(it, slot) }
    }
    val id = FIREARMS_BY_ID[tags?.getStringTagValueOrNull("arcevents:world_firearm")] ?: return null
    return FirearmScopeTarget(null, id, slot)
}

/** Creative copies can retain models from older packs. Only edit the outgoing copy. */
private fun projectSavedModel(
    item: PacketItemStack,
    model: ResourceLocation? = item.getComponent(ComponentTypes.ITEM_MODEL).orElse(null)?.modelLocation,
): PacketItemStack {
    if (model?.namespace != "arc" || !model.key.startsWith("event_sights/")) return item
    val replacement = SIGHT_MODEL_ALIASES[model.toString()]?.let(::ResourceLocation)
        ?: if (model.key.endsWith("_raw") && model.key.startsWith("event_sights/packed/voxelspawns_megaflintlocks/vs_")) {
            item.type.name
        } else return item
    return item.copy().also { it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(replacement)) }
}

/** Raw aliases keep the vendor geometry but disable the separate native equip-height dip. */
internal fun firearmClientItem(item: PacketItemStack, protocol: Int): PacketItemStack {
    if (protocol < ClientVersion.V_1_21_4.protocolVersion || item.isEmpty) return item
    val model = item.getComponent(ComponentTypes.ITEM_MODEL).orElse(null)?.modelLocation
    val current = projectSavedModel(item, model)
    if (current !== item || protocol < ClientVersion.V_1_21_11.protocolVersion) return firearmWithoutSwing(current, protocol)
    val identity = nativeScopePreviewItemIdentity(item.getComponent(ComponentTypes.CUSTOM_DATA).orElse(null))
    val packed = packedFirearms[identity]
    val firearm = if (identity == null) packetFirearm(item) else packed?.profile
    val vendorModel = identity != null ||
        item.getComponent(ComponentTypes.CUSTOM_MODEL_DATA_LISTS).orElse(null)?.floats?.firstOrNull()?.let { it.isFinite() && it > 0f } == true
    // Preserve operator-owned custom models and all temporary scope/reload frames.
    // Bundled event guns without resource-pack model data retain their portable vanilla fallback.
    val displayed = if (firearm != null && vendorModel && (model == null || model == item.type.name)) item.copy().also {
        // The incoming model controls hand lowering. Keep the vendor pose on the final shot tick.
        val raw = sightModel(firearm, "raw", identity.takeIf { packed?.animated == false })
        it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation(raw)))
    } else item
    return firearmWithoutSwing(displayed, protocol)
}

/** The crossbow renderer ignores the item's swing animation. */
internal fun firearmWithoutSwing(item: PacketItemStack, protocol: Int): PacketItemStack {
    val minimum = ClientVersion.V_1_21_11.protocolVersion
    if (protocol < minimum || item.isEmpty || item.type == ItemTypes.CROSSBOW || item.version.protocolVersion < minimum) return item
    val firearm = packetFirearm(item) != null ||
        item.getComponent(ComponentTypes.ITEM_MODEL).orElse(null)?.modelLocation?.toString() in SCOPE_MODEL_KEYS
    if (!firearm) return item
    // PacketEvents writes the server's item schema before ViaVersion translates it for the client.
    // 26.3 split swing into attack and interact. Writing the removed component encodes id -1.
    val split = ComponentTypes.SWING_ANIMATION.getId(item.version) < 0
    val attack = if (split) ComponentTypes.ATTACK_ANIMATION else ComponentTypes.SWING_ANIMATION
    val interact = if (split) ComponentTypes.INTERACT_ANIMATION else null
    // Duration 1 can become zero under Haste and produce NaN attack animation.
    val quiet = ItemSwingAnimation(ItemSwingAnimation.Type.NONE, 6)
    if (item.getComponent(attack).orElse(null) == quiet &&
        (interact == null || item.getComponent(interact).orElse(null) == quiet)) return item
    return item.copy().also {
        it.setComponent(attack, quiet)
        if (interact != null) it.setComponent(interact, quiet)
    }
}

internal fun isScopeViewmodelItem(item: ItemStack?): Boolean {
    val model = item?.takeUnless(ItemStack::isEmpty)?.itemMeta?.itemModel?.toString() ?: return false
    return model in SCOPE_MODEL_KEYS
}

internal data class ScopeAbilities(
    val invulnerable: Boolean,
    val flying: Boolean,
    val flightAllowed: Boolean,
    val creative: Boolean,
    val flySpeed: Float,
    val walkingSpeed: Float,
) {
    fun packet(zoom: Float? = null) = WrapperPlayServerPlayerAbilities(
        invulnerable, flying, flightAllowed, creative, flySpeed,
        // Vanilla 1.21.11 FOV is (movement attribute / walkingSpeed + 1) / 2.
        // Only the client denominator changes; its movement attribute remains authoritative.
        if (zoom == null) walkingSpeed else walkingSpeed * zoom / (2 - zoom),
    )

    companion object {
        fun read(packet: WrapperPlayServerPlayerAbilities) = ScopeAbilities(
            packet.isInGodMode, packet.isFlying, packet.isFlightAllowed, packet.isInCreativeMode,
            packet.flySpeed, packet.fovModifier,
        )
    }
}

internal class ScopeConnection(
    val entityId: Int,
    val protocol: Int,
    val send: (PacketWrapper<*>) -> Unit,
    val execute: (() -> Unit) -> CompletableFuture<Unit>,
)

/** Paper owns admission and animation. Netty only reads detached frames and native abilities. */
class TttScopes internal constructor(
    private val connection: (Player) -> ScopeConnection?,
    private val packetItem: (ItemStack) -> PacketItemStack = SpigotConversionUtil::fromBukkitItemStack,
    private val authorized: (Player, FirearmScopeTarget) -> Boolean = { _, _ -> true },
    private val schedule: (Long, () -> Unit) -> ScheduledTask = { ticks, action ->
        Tasks.scheduler.runLater(ticks) { action() }
    },
    private val observers: (Player) -> Collection<Player> = { it.trackedBy },
    private val createLaser: ((Player) -> TttScopeLaser)? = null,
    private val laserEnabled: () -> Boolean = { false },
    private val refreshInventories: () -> Unit = {},
    private val refreshAbilities: (Player) -> Unit = {},
) : PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
    private data class Client(val playerId: UUID, val entityId: Int)
    private data class Frame(val model: String?, val zoom: Float?, val reloading: Boolean = false, val shot: Int = 0) {
        val twoHanded get() = zoom != null || reloading || shot != 0
    }
    private class Reload(
        val durationTicks: Int,
        val sounds: Boolean,
        val stillCurrent: () -> Boolean,
        val sourceItem: PacketItemStack,
        val cues: List<FirearmReloadAnimation.Cue>,
        val firstShotFrame: Int,
    ) {
        val recoveryTicks = if (firstShotFrame == 0) 0 else minOf(durationTicks - 1, SHOT_FRAMES + 1 - firstShotFrame)
        var elapsed = 0
        var lastFrame = -1
        var task: ScheduledTask? = null
    }
    private class Scope(
        val playerId: UUID,
        val player: Player,
        val target: FirearmScopeTarget,
        val connection: ScopeConnection,
    ) {
        val zoom = firearmScopeZoom(target.firearm)
        @Volatile var shotOnly = false
        val preview get() = target.matchId == null && !shotOnly
        val worldId = player.world.uid
        var aiming = true
        var shotTick = 0
        var motion = 0L
        var task: ScheduledTask? = null
        var poseTask: ScheduledTask? = null
        var laser: TttScopeLaser? = null
        var laserFailed = false
        @Volatile var reload: Reload? = null
        @Volatile var frame = Frame(model(target, "hip"), null)

        fun matches(item: PacketItemStack): Boolean {
            val source = reload?.sourceItem
            return if (source != null) item.type == source.type &&
                item.getComponent(ComponentTypes.CUSTOM_DATA) == source.getComponent(ComponentTypes.CUSTOM_DATA)
            else (frame.shot == 0 || item.amount == 1) && packetTarget(item, target.heldSlot) == target
        }
    }

    private val active = ConcurrentHashMap<UUID, Scope>()
    private val entities = ConcurrentHashMap<Int, Scope>()
    private val abilities = ConcurrentHashMap<Client, ScopeAbilities>()
    private val pending = ConcurrentHashMap.newKeySet<CompletableFuture<Unit>>()
    private val disconnected = ConcurrentLinkedQueue<Scope>()
    // Main-only; also retains a disconnected scope's next-tick callback until it reaches its identity fence.
    private val scheduled = mutableSetOf<ScheduledTask>()
    @Volatile private var closed = false
    private var closeCompletion: CompletableFuture<Unit>? = null
    private var unregister: () -> Unit = {}

    fun zoom(playerId: UUID): Float? = active[playerId]?.frame?.zoom
    fun isAiming(playerId: UUID): Boolean = active[playerId]?.let { it.aiming && it.frame.zoom != null } == true
    fun isReloading(playerId: UUID): Boolean = active[playerId]?.reload != null
    internal fun reloadProgress(playerId: UUID): Double? = active[playerId]?.reload?.let {
        it.elapsed.toDouble() / it.durationTicks
    }
    fun isPreview(playerId: UUID): Boolean = active[playerId]?.preview == true
    /** The muzzle solver needs the underlying pose, including the native left-hand offset during a hip burst. */
    fun hasViewmodel(playerId: UUID): Boolean = active[playerId]?.let { !it.shotOnly && it.frame.model != null } == true
    fun projectedZoom(playerId: UUID): Float? {
        val scope = active[playerId] ?: return null
        val baseline = abilities[Client(playerId, scope.connection.entityId)] ?: return null
        return scope.frame.zoom?.takeIf { baseline.walkingSpeed > 0f }
    }

    /** One accepted muzzle, independent of pellet count. Borrow the existing aim and its laser. */
    internal fun animateShot(player: Player, firearm: FirearmId) {
        drainDisconnected()
        val playerId = player.uniqueId
        val current = active[playerId]
        if (closed || current?.reload != null) return
        val held = packetItem(player.inventory.itemInMainHand)
        val target = packetTarget(held, player.inventory.heldItemSlot) ?: return
        if (target.firearm != firearm || held.amount != 1) return
        val scope = current?.takeIf { it.target == target } ?: run {
            val client = connection(player) ?: return
            if (client.protocol < ClientVersion.V_1_21_4.protocolVersion) return
            if (current != null) clear(playerId)
            Scope(playerId, player, target, client).also {
                it.aiming = false
                it.shotOnly = true
                active[playerId] = it
                entities[client.entityId] = it
            }
        }
        stopPose(scope)
        // A one-tick burst can arrive before recovery runs. Alternate peak and release in that case.
        advanceShot(scope, if (scope.frame.shot == 1) 2 else 1, held)
    }

    private fun advanceShot(scope: Scope, index: Int, first: PacketItemStack? = null) {
        try {
            val player = scope.player
            if ((scope.shotOnly && index > SHOT_FRAMES) || !valid(scope) ||
                player.inventory.heldItemSlot != scope.target.heldSlot || !authorized(player, scope.target)
            ) {
                clear(scope.playerId)
                return
            }
            val held = first ?: packetItem(player.inventory.itemInMainHand)
            if (held.amount != 1 || !scope.matches(held)) { clear(scope.playerId); return }
            val shot = if (index <= SHOT_FRAMES) index else 0
            scope.shotTick = player.server.currentTick
            showPose(scope, held, shotFrame(scope, shot))
            if (shot != 0) schedulePose(scope, 1L) { advanceShot(scope, index + 1) }
        } catch (failure: Exception) {
            runCatching { clear(scope.playerId) }
            Bukkit.getLogger().log(Level.WARNING, "ArcEvents shot presentation failed player=${scope.playerId}", failure)
        }
    }

    private fun shotFrame(scope: Scope, shot: Int): Frame {
        val pose = when {
            scope.shotOnly -> "raw"
            scope.aiming -> "aim"
            else -> "hip"
        }
        val name = if (shot == 0) pose else "fire_${pose}_$shot"
        return Frame(model(scope.target, name), scope.zoom.takeIf { scope.aiming }, shot = shot)
    }

    /** Cosmetic only: no inventory mutation, ammo authority or gameplay reload timer lives here. */
    internal fun animateReload(
        player: Player,
        target: FirearmScopeTarget,
        durationTicks: Int,
        sounds: Boolean = false,
        stillCurrent: () -> Boolean,
    ): AutoCloseable {
        var scope: Scope? = null
        try {
            drainDisconnected()
            if (closed || durationTicks <= 0) return AutoCloseable {}
            val client = connection(player) ?: return AutoCloseable {}
            if (client.protocol < ClientVersion.V_1_21_4.protocolVersion) return AutoCloseable {}
            val held = packetItem(player.inventory.getItem(target.heldSlot) ?: ItemStack.of(Material.AIR))
            // Manual reload has already cleared the pose. Auto reload can start on the muzzle tick
            // or just before the next pose task, so hand off only the frames that are still due.
            val firing = active[player.uniqueId]?.takeIf {
                it.player === player && it.connection.entityId == client.entityId && it.target == target &&
                    it.frame.shot != 0 && it.reload == null && it.matches(held)
            }
            if (firing == null) clear(player.uniqueId)
            if (held.isEmpty) return AutoCloseable {}
            val session = firing ?: Scope(player.uniqueId, player, target, client).also { it.aiming = false }
            scope = session
            val first = if (firing == null) 0 else firing.frame.shot + if (player.server.currentTick == firing.shotTick) 0 else 1
            val reload = Reload(durationTicks, sounds, stillCurrent, held.copy(), FirearmReloadAnimation.cues(target.firearm), first)
            if (!validReload(session, reload)) { clear(player.uniqueId); return AutoCloseable {} }
            stopPose(session)
            stopLaser(session)
            session.reload = reload
            active[session.playerId] = session
            entities[client.entityId] = session
            advanceReload(session, reload)
            return AutoCloseable {
                if (active[session.playerId] === session && session.reload === reload) finishReloadPresentation(session, reload)
            }
        } catch (failure: Exception) {
            scope?.let { if (active[it.playerId] === it) runCatching { clear(it.playerId) } }
            Bukkit.getLogger().log(Level.WARNING, "ArcEvents reload presentation failed player=${player.uniqueId} firearm=${target.firearm}", failure)
            return AutoCloseable {}
        }
    }

    /** LMB may interrupt a Creative cosmetic reload without affecting a normal aiming session. */
    internal fun cancelReload(playerId: UUID) {
        active[playerId]?.takeIf { it.reload != null }?.let { clear(playerId) }
    }

    private fun validReload(scope: Scope, reload: Reload): Boolean =
        scope.player.isOnline && !scope.player.isDead && scope.player.world.uid == scope.worldId &&
            scope.player.gameMode in PREVIEW_MODES && scope.player.inventory.heldItemSlot == scope.target.heldSlot &&
            connection(scope.player)?.entityId == scope.connection.entityId && reload.stillCurrent()

    private fun advanceReload(scope: Scope, reload: Reload) {
        if (active[scope.playerId] !== scope || scope.reload !== reload) return
        try {
            if (!validReload(scope, reload)) { clear(scope.playerId); return }
            if (reload.elapsed >= reload.durationTicks) { finishReloadPresentation(scope, reload); return }
            if (reload.elapsed < reload.recoveryTicks) {
                val shot = reload.firstShotFrame + reload.elapsed
                if (scope.frame.shot != shot) showPose(scope, reload.sourceItem, shotFrame(scope, shot))
            } else showReload(scope, reload)
            var task: ScheduledTask? = null
            val accepted = schedule(1L) {
                task?.let(scheduled::remove)
                if (active[scope.playerId] !== scope || scope.reload !== reload) return@schedule
                reload.task = null
                reload.elapsed++
                advanceReload(scope, reload)
            }
            task = accepted
            reload.task = accepted
            scheduled += accepted
        } catch (failure: Exception) {
            runCatching { clear(scope.playerId) }
            Bukkit.getLogger().log(Level.WARNING, "ArcEvents reload presentation failed player=${scope.playerId} firearm=${scope.target.firearm}", failure)
        }
    }

    private fun showReload(scope: Scope, reload: Reload) {
        val elapsed = reload.elapsed - reload.recoveryTicks
        val duration = reload.durationTicks - reload.recoveryTicks
        if (elapsed == 0) {
            scope.aiming = false
            scope.shotOnly = false
            refreshMovement(scope)
        }
        val frame = FirearmReloadAnimation.frame(elapsed, duration)
        val animated = scope.target.nativeItemId == null && scope.target.firearm in ANIMATED_EVENT_PROFILES
        val pose = FirearmReloadAnimation.pose(frame)
        if (elapsed == 0 || (animated && pose != FirearmReloadAnimation.pose(reload.lastFrame))) {
            val model = if (animated) model(scope.target, FirearmReloadAnimation.frameName(pose)) else null
            showPose(scope, reload.sourceItem, Frame(model, null, reloading = true), updateZoom = elapsed == 0)
        }
        if (reload.sounds && elapsed == 0 && duration > 1) {
            scope.player.playSound(scope.player, Sound.ITEM_ARMOR_EQUIP_LEATHER, SoundCategory.PLAYERS, .7f, 1.25f)
        }
        // Sampling fewer poses must not retime sounds. Keep at most one accent on a short tick.
        if (reload.sounds) reload.cues.lastOrNull { it.frame > reload.lastFrame && it.frame <= frame }?.let { cue ->
            scope.player.playSound(scope.player, cue.sound, SoundCategory.PLAYERS, 1f, cue.pitch)
        }
        reload.lastFrame = frame
    }

    private fun stopReload(scope: Scope) {
        scope.reload?.task?.let { it.cancel(); scheduled.remove(it) }
        scope.reload = null
    }

    private fun finishReloadPresentation(scope: Scope, reload: Reload) {
        if (active[scope.playerId] !== scope || scope.reload !== reload) return
        try {
            stopReload(scope)
            if (scope.frame.shot != 0 || !valid(scope) || !authorized(scope.player, scope.target)) { clear(scope.playerId); return }
            // Preserve the stable physical hip pose, cloning the current authoritative item.
            val held = packetItem(scope.player.inventory.getItem(scope.target.heldSlot) ?: ItemStack.of(Material.AIR))
            showPose(scope, held, Frame(model(scope.target, "hip"), null))
        } catch (failure: Exception) {
            runCatching { clear(scope.playerId) }
            Bukkit.getLogger().log(Level.WARNING, "ArcEvents reload restoration failed player=${scope.playerId}", failure)
        }
    }

    internal fun toggle(player: Player, target: FirearmScopeTarget): Boolean {
        drainDisconnected()
        val playerId = player.uniqueId
        active[playerId]?.let { scope ->
            if (scope.target == target) {
                if (scope.reload != null) return false
                if (!valid(scope) || !authorized(player, target)) { clear(playerId); return false }
                scope.shotOnly = false
                scope.aiming = !scope.aiming
                present(scope)
                return true
            }
            clear(playerId)
        }
        if (closed) return false
        val client = connection(player) ?: return false
        if (client.protocol < ClientVersion.V_1_21_4.protocolVersion) return false
        val scope = Scope(playerId, player, target, client)
        if (!valid(scope) || !authorized(player, target)) return false
        active[playerId] = scope
        entities[client.entityId] = scope
        present(scope)
        return true
    }

    private fun valid(scope: Scope): Boolean {
        if (!scope.player.isOnline || scope.player.isDead || scope.player.world.uid != scope.worldId || scope.player.gameMode !in PREVIEW_MODES ||
            connection(scope.player)?.entityId != scope.connection.entityId
        ) return false
        return abilities[Client(scope.playerId, scope.connection.entityId)]?.let { it.walkingSpeed > 0f } ?: true
    }

    private fun present(scope: Scope) {
        ++scope.motion
        stopLaser(scope)
        scope.laserFailed = false
        stopPose(scope)
        if (active[scope.playerId] !== scope) return
        // Transition aliases enable vanilla's render-interpolated equip motion between the two poses.
        // Swapping intermediate model transforms is a hard cut, even with one packet every tick.
        val frame = Frame(model(scope.target, if (scope.aiming) "equip_aim" else "equip_hip"), scope.zoom.takeIf { scope.aiming })
        refreshMovement(scope)
        val held = packetItem(scope.player.inventory.getItem(scope.target.heldSlot) ?: ItemStack.of(Material.AIR))
        showPose(scope, held, frame, updateZoom = true)
        if (!abilities.containsKey(Client(scope.playerId, scope.connection.entityId))) refreshAbilities(scope.player)
        schedulePose(scope, 6L) {
            if (!valid(scope) || !authorized(scope.player, scope.target)) { clear(scope.playerId); return@schedulePose }
            // Same geometry, swap animation disabled: ammo/lore updates must not lower the gun again.
            val held = packetItem(scope.player.inventory.getItem(scope.target.heldSlot) ?: ItemStack.of(Material.AIR))
            val pose = if (scope.aiming) "aim" else "hip"
            showPose(scope, held, Frame(model(scope.target, pose), scope.zoom.takeIf { scope.aiming }))
        }
        syncLaser(scope)
    }

    private fun syncLaser(scope: Scope) {
        if (!scope.aiming || scope.target.firearm != FirearmId.VSS_VINTOREZ || !laserEnabled()) {
            stopLaser(scope)
            scope.laserFailed = false
            return
        }
        if (scope.laser == null && !scope.laserFailed && createLaser != null) {
            try {
                scope.laser = createLaser.invoke(scope.player)
                updateLaser(scope, scope.motion)
            } catch (failure: Exception) {
                laserFailed(scope, failure)
            }
        }
    }

    private fun showPose(scope: Scope, held: PacketItemStack, frame: Frame, updateZoom: Boolean = false) {
        scope.frame = frame
        dispatch(scope.connection) {
            if (active[scope.playerId] !== scope) return@dispatch
            // A shot can supersede an equip model before Netty runs. Its zoom still belongs to the toggle.
            if (updateZoom) abilities[Client(scope.playerId, scope.connection.entityId)]?.let {
                scope.connection.send(it.packet(scope.frame.zoom))
            }
            if (scope.frame === frame) {
                scope.connection.send(WrapperPlayServerSetPlayerInventory(scope.target.heldSlot, aimedItem(held, frame, scope.connection.protocol)))
            }
        }
        sendObserverEquipment(scope, held)
    }

    private fun schedulePose(scope: Scope, ticks: Long, action: () -> Unit) {
        var task: ScheduledTask? = null
        val accepted = schedule(ticks) {
            task?.let(scheduled::remove)
            drainDisconnected()
            if (active[scope.playerId] !== scope || scope.poseTask !== task) return@schedule
            scope.poseTask = null
            action()
        }
        task = accepted
        scope.poseTask = accepted
        scheduled += accepted
    }

    private fun stopPose(scope: Scope) {
        scope.poseTask?.let { it.cancel(); scheduled.remove(it) }
        scope.poseTask = null
    }

    /** A client flight toggle need not produce a server abilities packet. Read its accepted state on Main. */
    private fun refreshMovement(scope: Scope) {
        abilities.computeIfPresent(Client(scope.playerId, scope.connection.entityId)) { _, baseline ->
            baseline.copy(
                flying = scope.player.isFlying,
                flightAllowed = scope.player.allowFlight,
                // CraftPlayer's public speeds are twice the native abilities values.
                flySpeed = scope.player.flySpeed / 2f,
                walkingSpeed = scope.player.walkSpeed / 2f,
            )
        }
    }

    private fun sendObserverEquipment(scope: Scope, held: PacketItemStack) {
        val frame = scope.frame
        val motion = scope.motion
        val item = observerItem(held, frame, scope.target.matchId != null)
        observers(scope.player).filter { it.uniqueId != scope.playerId && it.canSee(scope.player) }.forEach { observer ->
            val client = connection(observer) ?: return@forEach
            dispatch(client) {
                // A later toggle/clear owns its own restoration; obsolete queued poses must not win.
                if (active[scope.playerId] === scope && scope.motion == motion && scope.frame === frame) {
                    client.send(WrapperPlayServerEntityEquipment(scope.connection.entityId, listOf(Equipment(PacketEquipmentSlot.MAIN_HAND, item))))
                }
            }
        }
    }

    private fun updateLaser(scope: Scope, motion: Long) {
        if (!laserEnabled()) { stopLaser(scope); return }
        try {
            scope.laser?.update() ?: return
        } catch (failure: Exception) {
            laserFailed(scope, failure)
            return
        }
        var task: ScheduledTask? = null
        val accepted = schedule(1L) {
            task?.let(scheduled::remove)
            drainDisconnected()
            if (active[scope.playerId] !== scope || scope.motion != motion || scope.reload != null) return@schedule
            scope.task = null
            if (!valid(scope) || !authorized(scope.player, scope.target)) clear(scope.playerId)
            else updateLaser(scope, motion)
        }
        task = accepted
        scope.task = accepted
        scheduled += accepted
    }

    private fun laserFailed(scope: Scope, failure: Exception) {
        stopLaser(scope)
        scope.laserFailed = true
        Bukkit.getLogger().log(Level.WARNING, "ArcEvents scope laser failed for player=${scope.playerId}", failure)
    }

    private fun stopLaser(scope: Scope) {
        scope.task?.let { it.cancel(); scheduled.remove(it) }
        scope.task = null
        scope.laser?.close()
        scope.laser = null
    }

    private fun drainDisconnected() {
        while (true) {
            val scope = disconnected.poll() ?: return
            stopLaser(scope)
            stopPose(scope)
            stopReload(scope)
        }
    }

    /** Invalidations restore immediately; only an explicit second RMB lowers the model first. */
    fun clear(playerId: UUID) {
        drainDisconnected()
        val scope = active.remove(playerId) ?: return
        entities.remove(scope.connection.entityId, scope)
        stopLaser(scope)
        stopPose(scope)
        stopReload(scope)
        if (!scope.shotOnly) refreshMovement(scope)
        val realHeld = packetItem(scope.player.inventory.getItem(scope.target.heldSlot) ?: ItemStack.of(Material.AIR)).let {
            if (closed) it else firearmClientItem(it, scope.connection.protocol)
        }
        dispatch(scope.connection) {
            val replacement = active[playerId]
            // A raw hip shot never sends abilities, so it cannot take ownership of a queued zoom reset.
            if (!scope.shotOnly && (replacement == null ||
                    (replacement.shotOnly && replacement.connection.entityId == scope.connection.entityId))) {
                abilities[Client(playerId, scope.connection.entityId)]?.let { scope.connection.send(it.packet()) }
            }
            // A new session in this slot owns its projection. A different held
            // slot still needs the previous slot's client-only model removed.
            if (replacement == null || (replacement.connection.entityId == scope.connection.entityId &&
                    replacement.target.heldSlot != scope.target.heldSlot)) {
                scope.connection.send(WrapperPlayServerSetPlayerInventory(scope.target.heldSlot, realHeld))
            }
        }
        val currentHand = projectSavedModel(packetItem(scope.player.inventory.itemInMainHand))
        observers(scope.player).filter { it.uniqueId != playerId && it.canSee(scope.player) }.forEach { observer ->
            val client = connection(observer) ?: return@forEach
            dispatch(client) {
                if (active[playerId] == null) client.send(WrapperPlayServerEntityEquipment(scope.connection.entityId,
                    listOf(Equipment(PacketEquipmentSlot.MAIN_HAND, currentHand))))
            }
        }
    }

    internal fun validate(authorized: (Player, FirearmScopeTarget) -> Boolean) {
        drainDisconnected()
        active.entries.toList().forEach { (playerId, scope) ->
            val reload = scope.reload
            if (reload != null) {
                // Gameplay callback and all Paper reads stay on the owning thread.
                try {
                    if (!validReload(scope, reload)) clear(playerId)
                } catch (failure: Exception) {
                    clear(playerId)
                    Bukkit.getLogger().log(Level.WARNING, "ArcEvents reload validation failed player=$playerId", failure)
                }
            } else if (!valid(scope) || !authorized(scope.player, scope.target)) clear(playerId)
            else syncLaser(scope)
        }
    }

    fun clearAll() {
        drainDisconnected()
        active.keys.toList().forEach(::clear)
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closeCompletion?.let { return it }
        closed = true
        clearAll()
        // Restore authoritative inventory snapshots; this listener ignores sends after close.
        refreshInventories()
        scheduled.forEach(ScheduledTask::cancel)
        scheduled.clear()
        return CompletableFuture.allOf(*pending.toTypedArray()).whenComplete { _, _ ->
            abilities.clear()
            unregister()
        }.thenApply { Unit }.also { closeCompletion = it }
    }

    private fun dispatch(client: ScopeConnection, action: () -> Unit) {
        val completion = client.execute(action)
        pending += completion
        completion.whenComplete { _, _ -> pending.remove(completion) }
    }

    override fun onUserDisconnect(event: UserDisconnectEvent) {
        val playerId = event.user.uuid ?: return
        val entityId = event.user.entityId
        active[playerId]?.takeIf { it.connection.entityId == entityId }?.let {
            if (active.remove(playerId, it)) {
                entities.remove(entityId, it)
                disconnected.add(it)
            }
        }
        abilities.remove(Client(playerId, entityId))
    }

    override fun onPacketSend(event: PacketSendEvent) {
        if (closed || event.isCancelled) return
        val playerId = event.user.uuid ?: return
        if (event.packetType == PacketType.Play.Server.PLAYER_ABILITIES) {
            rewriteAbilities(playerId, event.user.entityId, WrapperPlayServerPlayerAbilities(event))
            event.markForReEncode(true)
            return
        }
        if (event.packetType == PacketType.Play.Server.ENTITY_EQUIPMENT) {
            val packet = WrapperPlayServerEntityEquipment(event)
            val source = entities[packet.entityId]?.takeUnless { it.playerId == playerId }
            val frame = source?.frame
            var updated: MutableList<Equipment>? = null
            for ((index, entry) in packet.equipment.withIndex()) {
                val projected = if (source != null && frame?.twoHanded == true &&
                    entry.slot == PacketEquipmentSlot.MAIN_HAND && source.matches(entry.item)
                ) observerItem(entry.item, frame, source.target.matchId != null) else projectSavedModel(entry.item)
                if (projected === entry.item) continue
                if (updated == null) updated = packet.equipment.toMutableList()
                updated[index] = Equipment(entry.slot, projected)
            }
            packet.equipment = updated ?: return
            event.markForReEncode(true)
            return
        }
        val scope = active[playerId]?.takeIf { it.connection.entityId == event.user.entityId }
        val protocol = event.clientVersion.protocolVersion
        var changed = false
        fun project(item: PacketItemStack, held: Boolean = false): PacketItemStack {
            val projected = if (held && scope != null && scope.matches(item)) aimedItem(item, scope.frame, protocol) else firearmClientItem(item, protocol)
            changed = changed || projected !== item
            return projected
        }
        when (event.packetType) {
            PacketType.Play.Server.SET_PLAYER_INVENTORY -> {
                val packet = WrapperPlayServerSetPlayerInventory(event)
                packet.stack = project(packet.stack, packet.slot == scope?.target?.heldSlot)
            }
            PacketType.Play.Server.SET_SLOT -> {
                val packet = WrapperPlayServerSetSlot(event)
                val held = scope != null && ((packet.windowId == 0 && packet.slot == HOTBAR_CONTAINER_START + scope.target.heldSlot) ||
                    (packet.windowId == -2 && packet.slot == scope.target.heldSlot))
                packet.item = project(packet.item, held)
            }
            PacketType.Play.Server.WINDOW_ITEMS -> {
                val packet = WrapperPlayServerWindowItems(event)
                val heldSlot = scope?.target?.heldSlot?.plus(HOTBAR_CONTAINER_START)
                packet.items = packet.items.mapIndexed { index, item -> project(item, packet.windowId == 0 && index == heldSlot) }
                packet.carriedItem.ifPresent { packet.setCarriedItem(project(it)) }
            }
            PacketType.Play.Server.SET_CURSOR_ITEM -> {
                val packet = WrapperPlayServerSetCursorItem(event)
                packet.stack = project(packet.stack)
            }
            else -> return
        }
        if (changed) event.markForReEncode(true)
    }

    internal fun rewriteAbilities(playerId: UUID, entityId: Int, packet: WrapperPlayServerPlayerAbilities) {
        val baseline = ScopeAbilities.read(packet)
        abilities[Client(playerId, entityId)] = baseline
        val scope = active[playerId]?.takeIf { it.connection.entityId == entityId } ?: return
        val frame = scope.frame
        if (frame.zoom == null || baseline.walkingSpeed <= 0f) return
        packet.fovModifier = baseline.packet(frame.zoom).fovModifier
    }

    private fun aimedItem(item: PacketItemStack, frame: Frame, protocol: Int): PacketItemStack =
        if (item.isEmpty || frame.model == null) firearmClientItem(item, protocol) else firearmWithoutSwing(
            item.copy().also { it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation(frame.model))) }, protocol,
        )

    /** Only remote equipment is a charged crossbow: native two-handed support for aim, fire and reload. */
    private fun observerItem(item: PacketItemStack, frame: Frame, matchWeapon: Boolean): PacketItemStack {
        if (item.isEmpty || frame.model == null || !frame.twoHanded) return projectSavedModel(item)
        // Remote match poses only render the frame. Inventory lore and match tags stay with the owner.
        val builder = PacketItemStack.builder().type(ItemTypes.CROSSBOW).amount(item.amount)
            .version(item.version).registryHolder(item.registryHolder)
        if (!matchWeapon) builder.components(item.copy().components)
        return builder.build().also {
            it.setComponent(ComponentTypes.ITEM_MODEL, ItemModel(ResourceLocation(frame.model)))
            it.setComponent(ComponentTypes.CHARGED_PROJECTILES, ChargedProjectiles(listOf(PacketItemStack.builder().type(ItemTypes.ARROW).build())))
        }
    }

    companion object {
        private const val HOTBAR_CONTAINER_START = 36
        private val PREVIEW_MODES = setOf(GameMode.SURVIVAL, GameMode.ADVENTURE, GameMode.CREATIVE)

        private fun model(target: FirearmScopeTarget, frame: String): String {
            val key = sightModel(target.firearm, frame, target.nativeItemId)
            return SIGHT_MODEL_ALIASES.getOrDefault(key, key)
        }

        internal fun open(displays: PaperPacketDisplays, laserEnabled: () -> Boolean, authorized: (Player, FirearmScopeTarget) -> Boolean): TttScopes = TttScopes(connection = { player ->
            PacketEvents.getAPI().playerManager.getUser(player)?.let { user ->
                ScopeConnection(user.entityId, user.clientVersion.protocolVersion, user::sendPacketSilently) { action ->
                    val completion = CompletableFuture<Unit>()
                    ChannelHelper.runInEventLoop(user.channel) {
                        runCatching { if (ChannelHelper.isOpen(user.channel)) action() }
                            .fold({ completion.complete(Unit) }, completion::completeExceptionally)
                    }
                    completion
                }
            }
        }, authorized = authorized, createLaser = { TttScopeLaser(it, displays) }, laserEnabled = laserEnabled,
            refreshInventories = { Bukkit.getOnlinePlayers().forEach(Player::updateInventory) },
            // CraftPlayer 1.21.11 sends an authoritative abilities packet even when the fly speed is unchanged.
            refreshAbilities = { it.flySpeed = it.flySpeed },
        ).also { scopes ->
            PacketEvents.getAPI().eventManager.registerListener(scopes)
            scopes.unregister = { PacketEvents.getAPI().eventManager.unregisterListener(scopes) }
            // Existing raw guns receive the component before the next click, including hot-load.
            scopes.refreshInventories()
        }
    }
}
