package ru.ruscrafting.events.paper

import io.papermc.paper.event.player.PrePlayerAttackEntityEvent
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.UiSettings
import ru.ruscrafting.events.domain.FirearmId
import java.util.UUID
import java.util.logging.Level

internal data class WorldFirearmState(val id: FirearmId, val loaded: Int)

/** Owns ordinary ItemsAdder guns; event-tagged items remain exclusively with their match. */
class WorldFirearms(
    private val plugin: Plugin,
    private val firearms: TttFirearms,
    private val locale: ArcEventsLocale,
    private val scopes: TttScopes,
    private val itemIdentity: (ItemStack) -> String?,
    private val allowed: (Player) -> Boolean,
    private val canTarget: (Player, Entity) -> Boolean,
    private val shots: FirearmShots,
    displays: PaperPacketDisplays,
    ui: () -> UiSettings,
    protectedArena: (Location) -> Boolean,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val reloadSounds: () -> Boolean = { true },
    private val inExpedition: (Player) -> Boolean = { false },
) : AutoCloseable {
    private class Reload(
        val worldId: UUID,
        val slot: Int,
        val snapshot: ItemStack,
        val state: WorldFirearmState,
        val box: AmmoBox?,
    ) {
        var task: ScheduledTask? = null
        var presentation: AutoCloseable? = null
    }

    private val eventItemKey = NamespacedKey(plugin, "event_item")
    private val firearmKey = NamespacedKey(plugin, "world_firearm")
    private val loadedKey = NamespacedKey(plugin, "world_loaded_rounds")
    private val ammunition = WorldAmmunition(firearms, itemIdentity, eventItemKey)
    private val reloads = mutableMapOf<UUID, Reload>()
    private val controls = FirearmControls(shots, clock)
    private var closed = false
    private val gadgets = WorldGadgets(displays, ui, ::eligible, canTarget, protectedArena)

    /** Air interaction is natively pre-cancelled, so it must still reach the firing path. */
    fun interact(event: PlayerInteractEvent): Boolean {
        if (closed || event.hand != EquipmentSlot.HAND) return false
        if (event.action == Action.RIGHT_CLICK_AIR || event.action == Action.RIGHT_CLICK_BLOCK) {
            return useSupply(event)
        }
        if (event.action !in setOf(Action.LEFT_CLICK_AIR, Action.LEFT_CLICK_BLOCK) ||
            firearmId(event.player.inventory.itemInMainHand) == null
        ) return false
        val denied = event.action == Action.LEFT_CLICK_BLOCK && event.useItemInHand() == Event.Result.DENY
        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (!denied) fire(event.player)
        return true
    }

    private fun useSupply(event: PlayerInteractEvent): Boolean {
        val player = event.player
        if (event.clickedBlock?.type?.isInteractable == true && !player.isSneaking) return false
        val held = player.inventory.itemInMainHand
        if (held.type != Material.PAPER || held != event.item || held.itemMeta.persistentDataContainer.has(eventItemKey)) return false
        val key = itemIdentity(held) ?: return false
        val kind = GadgetKind.entries.firstOrNull { it.itemId == key } ?: return false
        // A right click in air may be pre-cancelled by vanilla. Respect explicit item-use denials.
        val denied = event.useItemInHand() == Event.Result.DENY
        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (denied) return true
        if (!eligible(player)) {
            feedback(player, "world-unavailable-actionbar")
        } else if (gadgets.launch(player, kind, held.asOne())) {
            if (player.gameMode != GameMode.CREATIVE) {
                player.inventory.setItemInMainHand(if (held.amount == 1) ItemStack.empty() else held.asQuantity(held.amount - 1))
            }
            if (kind != GadgetKind.DYNAMITE) player.swingMainHand()
        } else {
            val hint = when {
                gadgets.inUse(player.uniqueId, kind) -> "arcade.crown-busy"
                kind == GadgetKind.CRYSTAL -> "arcade.crown-mine-floor"
                else -> "weapon.world-unavailable-actionbar"
            }
            player.sendEventActionBar(locale.render(hint, player))
        }
        return true
    }

    /** A packet attack replaces native melee; synthetic Bukkit damage does not re-enter here. */
    fun attack(event: PrePlayerAttackEntityEvent): Boolean {
        if (closed || firearmId(event.player.inventory.itemInMainHand) == null) return false
        val denied = event.isCancelled
        event.isCancelled = true
        if (!denied) fire(event.player)
        return true
    }

    fun swap(event: PlayerSwapHandItemsEvent): Boolean {
        if (closed || firearmId(event.player.inventory.itemInMainHand) == null) return false
        val denied = event.isCancelled
        event.isCancelled = true
        if (!denied) reload(event.player)
        return true
    }

    internal fun state(item: ItemStack?): WorldFirearmState? {
        val id = firearmId(item) ?: return null
        if (item!!.amount != 1) return null
        val pdc = item.itemMeta.persistentDataContainer
        if (!pdc.has(firearmKey) && !pdc.has(loadedKey)) return WorldFirearmState(id, 0)
        if (pdc.get(firearmKey, PersistentDataType.STRING) != id.name) return null
        val loaded = pdc.get(loadedKey, PersistentDataType.INTEGER) ?: return null
        return WorldFirearmState(id, loaded).takeIf { loaded in 0..baseSpec(item).magazineSize }
    }

    internal fun ammoHudState(player: Player): FirearmAmmoHudState? {
        val held = player.inventory.itemInMainHand
        val state = state(held) ?: return null
        if (!eligible(player)) return null
        val spec = baseSpec(held)
        val box = boxFor(player, held)
        val reloading = player.uniqueId in reloads || scopes.isReloading(player.uniqueId)
        return FirearmAmmoHudState(
            loaded = state.loaded,
            capacity = spec.magazineSize,
            reserve = ammunition.reserve(player.inventory.storageContents, box),
            ammoBox = box,
            creative = player.gameMode == GameMode.CREATIVE,
            reloading = reloading,
            zoom = scopes.projectedZoom(player.uniqueId) ?: 1f,
            burstSize = firearms.selectedBurst(held, spec),
            reloadProgress = if (reloading) scopes.reloadProgress(player.uniqueId) else null,
        )
    }

    private fun firearmId(item: ItemStack?): FirearmId? {
        if (item == null || item.isEmpty || item.persistentDataContainer.has(eventItemKey)) return null
        return scopePreviewFirearm(itemIdentity(item))
    }

    private fun eligible(player: Player): Boolean = !closed && player.isOnline && !player.isDead &&
        player.gameMode in setOf(GameMode.SURVIVAL, GameMode.ADVENTURE, GameMode.CREATIVE) && allowed(player)

    private fun authorizedState(player: Player): WorldFirearmState? {
        if (!eligible(player)) {
            cancel(player.uniqueId)
            scopes.clear(player.uniqueId)
            feedback(player, "world-unavailable-actionbar")
            return null
        }
        val held = player.inventory.itemInMainHand
        if (held.amount != 1) {
            feedback(player, "world-stacked-actionbar")
            return null
        }
        val state = state(held) ?: run {
            feedback(player, "world-invalid-actionbar")
            return null
        }
        // Normalize before a reload captures its exact item snapshot, never during that lease.
        if (held.maxStackSize != 1) player.inventory.setItemInMainHand(singleFirearm(held))
        return state
    }

    private fun fire(player: Player): Boolean {
        val state = authorizedState(player) ?: return false
        val playerId = player.uniqueId
        if (player.gameMode == GameMode.CREATIVE) {
            reloads.remove(playerId)?.let { it.task?.cancel(); it.presentation?.close() }
        }
        if (playerId in reloads) return false
        scopes.cancelReload(playerId)
        val held = player.inventory.itemInMainHand
        val spec = spec(held)
        val box = boxFor(player, held)
        val worldId = player.world.uid
        val valid = { eligible(player) && player.world.uid == worldId }
        val target: (Entity) -> Boolean = { entity ->
            entity is LivingEntity && entity.uniqueId != playerId && entity.isValid && !entity.isDead &&
                entity.world.uid == worldId &&
                (entity !is Player || (entity.isOnline && entity.gameMode != GameMode.SPECTATOR))
        }
        return controls.fire(player, spec, firearms.selectedBurst(held, spec), state.loaded,
            { scopes.isAiming(playerId) }, valid, target,
            withLoaded = { item, rounds -> withLoaded(item, state.id, rounds, player) },
            hasReserve = { ammunition.reserve(player.inventory.storageContents, box) > 0 },
            reload = { reload(player, automatic = true) }, empty = {
                noAmmo(player, box)
                if (reloadSounds()) player.playSound(player.location, Sound.BLOCK_LEVER_CLICK, SoundCategory.PLAYERS, .7f, 1.7f)
            },
            busy = { feedback(player, "world-busy-actionbar") }) { entity, _, amount ->
            amount.isFinite() && amount > 0.0 && valid() && target(entity) &&
                (entity !is Player || entity.world.pvp) && canTarget(player, entity) &&
                (entity as LivingEntity).takeFirearmDamage(amount, player)
        }
    }

    private fun reload(player: Player, automatic: Boolean = false): Boolean {
        controls.cancel(player.uniqueId)
        val state = authorizedState(player) ?: return false
        if (player.gameMode == GameMode.CREATIVE) {
            cancel(player.uniqueId)
            scopes.clear(player.uniqueId)
            val snapshot = player.inventory.itemInMainHand.clone()
            val slot = player.inventory.heldItemSlot
            val worldId = player.world.uid
            scopes.animateReload(player, scopeTarget(snapshot, slot), spec(player.inventory.itemInMainHand).reloadTicks,
                sounds = reloadSounds(), stillCurrent = {
                    eligible(player) && player.gameMode == GameMode.CREATIVE && player.world.uid == worldId &&
                        player.inventory.heldItemSlot == slot && player.inventory.itemInMainHand == snapshot
                })
            return true
        }
        if (player.uniqueId in reloads) return false
        val spec = spec(player.inventory.itemInMainHand)
        if (state.loaded >= spec.magazineSize) {
            feedback(player, "magazine-full-actionbar")
            return false
        }
        val box = boxFor(player, player.inventory.itemInMainHand)
        if (ammunition.reserve(player.inventory.storageContents, box) == 0) {
            noAmmo(player, box)
            return false
        }
        if (!automatic) scopes.clear(player.uniqueId)
        val pending = Reload(player.world.uid, player.inventory.heldItemSlot,
            player.inventory.itemInMainHand.clone(), state, box)
        reloads[player.uniqueId] = pending
        try {
            pending.task = Tasks.scheduler.runLater(spec.reloadTicks.toLong()) { finishReload(player, pending) }
        } catch (failure: Exception) {
            reloads.remove(player.uniqueId, pending)
            plugin.logger.log(Level.WARNING,
                "World firearm reload scheduling failed player=${player.uniqueId} firearm=${state.id}", failure)
            feedback(player, "world-busy-actionbar")
            return false
        }
        pending.presentation = scopes.animateReload(player, scopeTarget(pending.snapshot, pending.slot), spec.reloadTicks,
            sounds = reloadSounds(), stillCurrent = {
                reloads[player.uniqueId] === pending && eligible(player) && player.gameMode != GameMode.CREATIVE &&
                    player.world.uid == pending.worldId && player.inventory.heldItemSlot == pending.slot &&
                    player.inventory.itemInMainHand == pending.snapshot
            })
        return true
    }

    private fun finishReload(player: Player, pending: Reload) {
        if (!reloads.remove(player.uniqueId, pending)) return
        try {
            completeReload(player, pending)
        } finally {
            pending.presentation?.close()
        }
    }

    private fun completeReload(player: Player, pending: Reload) {
        if (!eligible(player) || player.gameMode == GameMode.CREATIVE || player.world.uid != pending.worldId ||
            player.inventory.heldItemSlot != pending.slot
        ) return
        val before = player.inventory.storageContents
        val contents = before.copyOf()
        val held = contents.getOrNull(pending.slot) ?: return
        if (held != pending.snapshot || state(held) != pending.state) return
        val spec = spec(pending.snapshot)
        if (boxFor(player, held) != pending.box) return
        val consumed = ammunition.spend(player, contents, pending.box, spec.magazineSize - pending.state.loaded)
        if (consumed == null) {
            feedback(player, "box-space")
            return
        }
        if (consumed == 0) {
            noAmmo(player, pending.box)
            return
        }
        val replacement = withLoaded(held, pending.state.id, pending.state.loaded + consumed, player)
        contents[pending.slot] = replacement
        // Finish the plan before changing any slot, then commit in this same owning-thread callback.
        player.inventory.applyChangedSlots(before, contents)
    }

    private fun withLoaded(item: ItemStack, id: FirearmId, loaded: Int, player: Player): ItemStack = item.clone().also { replacement ->
        check(replacement.editMeta { meta ->
            meta.persistentDataContainer.set(firearmKey, PersistentDataType.STRING, id.name)
            meta.persistentDataContainer.set(loadedKey, PersistentDataType.INTEGER, loaded)
        }) { "Ordinary firearm metadata could not be updated: $id" }
        if (itemIdentity(item)?.startsWith("arcevents:world_") == true) {
            firearms.refreshWorldLore(item, replacement, player, firearms.spec(id))
        }
    }

    private fun boxFor(player: Player, held: ItemStack): AmmoBox? =
        if (inExpedition(player)) null else requireNotNull(packedFirearms[itemIdentity(held)]).ammoBox

    private fun noAmmo(player: Player, box: AmmoBox?) =
        feedback(player, box?.let { "need-box-${it.key}" } ?: "expedition-no-ammo")

    private fun baseSpec(item: ItemStack) = packedFirearms[itemIdentity(item)]?.let { it.spec(firearms.spec(it.profile)) }
        ?: firearms.spec(requireNotNull(firearmId(item)))

    private fun spec(item: ItemStack) = firearms.tunedSpec(item, baseSpec(item))

    internal fun editableSpec(player: Player) = player.inventory.itemInMainHand.let { held ->
        if (eligible(player) && state(held) != null) baseSpec(held) else null
    }


    private fun scopeTarget(item: ItemStack, slot: Int) = itemIdentity(item)?.let { packedScopeTarget(it, slot) }
        ?: FirearmScopeTarget(null, requireNotNull(firearmId(item)), slot)

    internal fun scopeTarget(player: Player): FirearmScopeTarget? {
        val held = player.inventory.itemInMainHand
        return if (eligible(player) && state(held) != null && player.uniqueId !in reloads) {
            scopeTarget(held, player.inventory.heldItemSlot)
        } else null
    }

    private fun feedback(player: Player, key: String) = player.sendEventActionBar(locale.render("weapon.$key", player))

    /** Inventory/scope changes cancel reloads without resetting the cross-weapon cooldown. */
    fun cancel(playerId: UUID) {
        controls.cancel(playerId)
        reloads.remove(playerId)?.let { pending ->
            pending.task?.cancel()
            pending.presentation?.close()
        }
        scopes.cancelReload(playerId)
    }

    fun clearGadgets(playerId: UUID) = gadgets.remove(playerId)

    fun forget(playerId: UUID) {
        clearGadgets(playerId)
        cancel(playerId)
        controls.forget(playerId)
    }

    override fun close() {
        closed = true
        gadgets.close()
        reloads.values.forEach {
            it.task?.cancel()
            it.presentation?.close()
        }
        reloads.clear()
        controls.clear()
    }
}
