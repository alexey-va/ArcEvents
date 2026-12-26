package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Directional
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesOffer
import ru.ruscrafting.events.domain.ZombiesOffer.MYSTERY
import ru.ruscrafting.events.domain.ZombiesOffer.POWER
import ru.ruscrafting.events.domain.ZombiesPhase
import ru.ruscrafting.events.domain.ZombiesStatus
import java.util.UUID
import java.util.logging.Level

/** Private rolls and upgrade prices, sharing only the empty cabinet and its input carriers. */
internal class BuilderZombiesArsenal(
    private val plugin: Plugin,
    private val area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val locale: ArcEventsLocale,
    private val director: ZombiesDirector,
    private val firearms: TttFirearms,
    private val matchId: UUID,
    private val standing: (Player) -> Boolean,
    private val give: (Player, FirearmId, ItemStack) -> Unit,
    private val sounds: () -> Boolean,
) : AutoCloseable {
    private val model = BuilderZombiesArsenalModel
    private val anchor = area.point(74, 70, -51)
    private val cabinet = mutableListOf<PacketBlockDisplay>()
    private val inputs = mutableListOf<Interaction>()
    private val views = mutableMapOf<UUID, View>()
    private val samples = mutableMapOf<FirearmId, ItemStack>()
    private var closed = false
    private var retryStationAt = 0L
    private var nextWarning = 0L

    private class Roll(val original: FirearmId, val cards: List<FirearmId>, val prize: ItemStack, val start: Long) {
        val weapon get() = cards.last()
        var shown = -1
    }

    private data class Feedback(val success: Boolean, val until: Long)

    private class View(val player: Player) {
        val handles = mutableListOf<PacketDisplay>()
        lateinit var gun: PacketItemDisplay
        lateinit var anvil: PacketBlockDisplay
        lateinit var caseLabel: PacketTextDisplay
        lateinit var powerLabel: PacketTextDisplay
        var roll: Roll? = null
        var shownPower = -1
        var caseAffordable: Boolean? = null
        var powerAffordable: Boolean? = null
        val feedback = mutableMapOf<ZombiesOffer, Feedback>()
        var actionTick: Int? = null
    }

    private fun active() = !closed && anchor.world.name == "builder_flat" &&
        (director.phase == ZombiesPhase.INTERMISSION || director.phase == ZombiesPhase.WAVE) &&
        anchor.world.isChunkLoaded(anchor.blockX shr 4, anchor.blockZ shr 4)

    private fun present(player: Player) = player.world === anchor.world && player.isOnline &&
        player.location.distanceSquared(anchor) <= 14 * 14 && standing(player) &&
        director.players[player.uniqueId]?.status == ZombiesStatus.ALIVE

    fun tick(players: Collection<Player>, now: Long) {
        if (closed || now < retryStationAt) return
        val active = active()
        val nearby = if (active) players.filter(::present) else emptyList()
        views.values.filter { view -> nearby.none { it === view.player } }.forEach {
            if (!active) cancel(it, refund = true)
            forget(it.player.uniqueId)
        }
        if (nearby.isEmpty()) return
        try {
            ensureStation()
        } catch (failure: Exception) {
            retire()
            retryStationAt = now + 5_000
            warn(now, failure)
            return
        }
        for (player in nearby) {
            val view = views[player.uniqueId] ?: View(player).also { views[player.uniqueId] = it }
            try {
                if (view.handles.isEmpty()) show(view)
                view.roll?.let { advance(view, it, now) }
                update(view, now)
            } catch (failure: Exception) {
                failed(view, now, failure)
            }
        }
    }

    private fun ensureStation() {
        if (cabinet.isEmpty()) model.cabinet.forEach { cabinet += block(it) }
        if (inputs.size != model.inputs.size || inputs.any { !it.isValid }) {
            inputs.forEach(Entity::remove)
            inputs.clear()
            // Empty-hand right clicks need a native carrier. The player's fresh ray decides the offer.
            for (x in model.inputs) {
                val at = anchor.clone().add(x / 16.0, 3.0 / 16, 2.0 / 16)
                val input = anchor.world.spawn(at, Interaction::class.java) {
                    it.isVisibleByDefault = false
                    it.isPersistent = false
                    it.isInvulnerable = true
                    it.isResponsive = true
                    it.interactionWidth = 1.25f
                    it.interactionHeight = 39f / 16
                }
                inputs += input
                views.values.forEach { it.player.showEntity(plugin, input) }
            }
        }
    }

    private fun block(part: BuilderZombiesArsenalModel.Part): PacketBlockDisplay {
        val data = part.material.createBlockData()
        if (part === model.anvil) (data as Directional).facing = BlockFace.EAST
        return displays.spawnBlock(anchor, data).apply {
            isVisibleByDefault = false
            viewRange = .5f
            brightness = Display.Brightness(part.light, 0)
            transformation = part.pose
        }
    }

    /** Packet props need only the configured material and visual model, never a playable match item. */
    private fun sample(id: FirearmId) = samples.getOrPut(id) {
        val item = firearms.firearmItem(id, null, matchId.toString())
        val modelData = item.itemMeta.customModelDataComponent
        ItemStack.of(item.type).apply {
            if (modelData.floats.isNotEmpty()) editMeta { it.setCustomModelDataComponent(modelData) }
        }
    }

    private fun show(view: View) {
        val player = view.player
        cabinet.forEach { it.showTo(player) }
        inputs.forEach { player.showEntity(plugin, it) }
        view.anvil = block(model.anvil).also { view.handles += it }
        view.gun = displays.spawnItem(anchor.clone().add(model.gun), sample(FirearmId.G36)).apply {
            view.handles += this
            isVisibleByDefault = false
            viewRange = .5f
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
            brightness = Display.Brightness(14, 0)
            transformation = model.gunPose()
            interpolationDuration = 2
        }
        fun label(x: Int) = displays.spawnText(anchor.clone().add(x / 16.0, 38.0 / 16, -2.9 / 16), Component.empty()).apply {
            view.handles += this
            isVisibleByDefault = false
            viewRange = .5f
            brightness = Display.Brightness(15, 0)
            backgroundColor = Color.fromARGB(0)
            isShadowed = true
        }
        view.caseLabel = label(-19)
        view.powerLabel = label(13)
        view.handles.forEach { it.showTo(player) }
    }

    fun owns(entity: Entity) = !closed && inputs.any { it === entity && it.isValid }

    private fun reach(player: Player) =
        (player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0).coerceIn(0.0, 4.5)

    private fun target(eye: Location, reach: Double): ZombiesOffer? {
        val local = eye.toVector().subtract(anchor.toVector())
        if (local.lengthSquared() > 64) return null
        val hit = model.pick(local, eye.direction, reach) ?: return null
        return hit.offer.takeIf { area.clearLine(eye, anchor.clone().add(hit.point)) }
    }

    fun click(player: Player, now: Long): Boolean {
        val id = player.uniqueId
        val view = views[id] ?: return false
        if (view.player !== player || !active() || !present(player)) return false
        val offer = target(player.eyeLocation, reach(player)) ?: return false
        val tick = player.server.currentTick
        // Both hands can report one gesture. After delivery, only the case keeps its cooldown.
        if (view.roll != null || view.actionTick == tick || now < (view.feedback[offer]?.until ?: 0L)) return true
        view.actionTick = tick
        try {
            val success = director.canBuy(id, offer) && when (offer) {
                POWER -> view.shownPower == director.players.getValue(id).power && director.buy(id, POWER)
                MYSTERY -> open(view, now)
                else -> false
            }
            view.feedback[offer] = Feedback(success, now + FEEDBACK_MS)
            if (!success) sound(player, Sound.BLOCK_NOTE_BLOCK_BASS, .7f)
            else if (offer == POWER) sound(player, Sound.BLOCK_ANVIL_USE, 1.25f)
            update(view, now)
        } catch (failure: Exception) {
            failed(view, now, failure)
        }
        return true
    }

    private fun equipped(player: Player, expected: FirearmId): Boolean {
        val state = firearms.state(player.inventory.getItem(0)) ?: return false
        return state.id == expected && state.matchId == matchId.toString()
    }

    private fun open(view: View, now: Long): Boolean {
        val player = view.player
        val id = player.uniqueId
        val current = director.players.getValue(id).weapon
        if (!equipped(player, current)) return false
        val cards = ZombiesDirector.MYSTERY_WEAPONS.filter { it != current }.shuffled().take(CARD_AT.size)
        val roll = Roll(current, cards, firearms.firearmItem(cards.last(), player, matchId.toString()), now)
        if (!director.reserveMystery(id, roll.weapon)) return false
        view.roll = roll
        advance(view, roll, now)
        return true
    }

    private fun advance(view: View, roll: Roll, now: Long) {
        val player = view.player
        val id = player.uniqueId
        check(view.gun.isValid) { "Arsenal display removed during a roll" }
        if (director.reservedMystery(id) != roll.weapon || director.players.getValue(id).weapon != roll.original ||
            !equipped(player, roll.original)) {
            cancel(view, refund = true)
            view.feedback.remove(MYSTERY)
            view.gun.transformation = model.gunPose()
            view.gun.itemStack = sample(FirearmId.G36)
            return
        }
        val age = now - roll.start
        val frame = CARD_AT.indexOfLast { age >= it }
        if (frame > roll.shown) {
            roll.shown = frame
            view.gun.itemStack = sample(roll.cards[frame])
            view.gun.transformation = model.gunPose(LIFTS[frame])
            sound(player, Sound.BLOCK_NOTE_BLOCK_HAT, 1.8f - .12f * frame)
        }
        if (age < ROLL_MS) return
        // This is the same synchronous, rollback-on-failure slot replacement as the arena box.
        give(player, roll.weapon, roll.prize)
        check(director.claimMystery(id) == roll.weapon) { "Arsenal reservation changed during delivery" }
        view.roll = null
        view.gun.transformation = model.gunPose()
        view.actionTick = player.server.currentTick
        view.feedback[MYSTERY] = Feedback(true, now + FEEDBACK_MS)
        sound(player, Sound.ENTITY_ITEM_PICKUP, 1.15f)
    }

    private fun update(view: View, now: Long) {
        val player = view.player
        val id = player.uniqueId
        val state = director.players.getValue(id)
        val affordable = state.points >= director.price(id, MYSTERY)
        if (view.caseAffordable != affordable) {
            label(view.caseLabel, player, MYSTERY, affordable, false)
            view.caseAffordable = affordable
        }
        val upgrade = director.canBuy(id, POWER)
        if (view.shownPower != state.power || view.powerAffordable != upgrade) {
            label(view.powerLabel, player, POWER, upgrade, state.power >= 3)
            view.shownPower = state.power
            view.powerAffordable = upgrade
        }
        val eye = player.eyeLocation
        val reach = reach(player)
        val aimed = target(eye, reach)
        fun outline(display: PacketDisplay, offer: ZombiesOffer, available: Boolean) {
            val center = anchor.clone().add(model.centers.getValue(offer))
            val feedback = view.feedback[offer]
            val color = when {
                view.roll != null && offer == MYSTERY -> if (view.roll?.shown == CARD_AT.lastIndex) SUCCESS else READY
                view.roll != null -> null
                feedback != null && now < feedback.until -> if (feedback.success) SUCCESS else DENIED
                aimed == offer -> if (available) Color.WHITE else DENIED
                available && eye.z > anchor.z + .75 && eye.distanceSquared(center) <= reach * reach &&
                    area.clearLine(eye, center) -> READY
                else -> null
            }
            display.isGlowing = color != null
            if (color != null) display.glowColorOverride = color
        }
        outline(view.gun, MYSTERY, affordable)
        outline(view.anvil, POWER, upgrade)
    }

    private fun label(sign: PacketTextDisplay, player: Player, offer: ZombiesOffer, affordable: Boolean, maxed: Boolean) {
        val name = if (offer == MYSTERY) "case" else if (maxed) "top" else "power"
        val title = locale.render("zombies.arsenal.$name", player)
        val key = if (affordable) "cost" else "short"
        val text = if (maxed) title else title.appendNewline().append(locale.render("zombies.arsenal.$key", player,
            mapOf("icon" to ZombiesHudIcons.points, "price" to locale.text(director.price(player.uniqueId, offer)))))
        val bounds = eventActionHudBounds(text, ammunition = false)
        val scale = minOf(.79, (if (offer == MYSTERY) 1.15 else .59) / bounds.halfWidth).toFloat()
        sign.lineWidth = bounds.pixelWidth
        sign.transformation = Transformation(Vector3f(0f, -bounds.originUp.toFloat() * scale, 0f),
            Quaternionf(), Vector3f(scale), Quaternionf())
        sign.text(text)
    }

    private fun sound(player: Player, sound: Sound, pitch: Float) {
        if (sounds()) player.playSound(anchor, sound, .45f, pitch)
    }

    private fun cancel(view: View, refund: Boolean) {
        val roll = view.roll ?: return
        view.roll = null
        val id = view.player.uniqueId
        if (director.reservedMystery(id) == roll.weapon) director.cancelMystery(id, refund)
    }

    private fun failed(view: View, now: Long, failure: Exception) {
        cancel(view, refund = true)
        forget(view.player.uniqueId)
        warn(now, failure)
    }

    private fun warn(now: Long, failure: Exception) {
        if (now < nextWarning) return
        nextWarning = now + 30_000
        plugin.logger.log(Level.WARNING, "Zombies arsenal failed match=$matchId", failure)
    }

    fun forget(id: UUID) {
        val view = views.remove(id) ?: return
        cancel(view, refund = false)
        view.handles.forEach(PacketDisplay::remove)
        cabinet.forEach { it.hideFrom(id) }
        if (view.player.isOnline) inputs.forEach { view.player.hideEntity(plugin, it) }
        if (views.isEmpty()) clearStation()
    }

    private fun clearStation() {
        inputs.forEach(Entity::remove)
        inputs.clear()
        cabinet.forEach(PacketDisplay::remove)
        cabinet.clear()
    }

    private fun retire() {
        views.values.toList().forEach {
            cancel(it, refund = true)
            forget(it.player.uniqueId)
        }
        clearStation()
    }

    override fun close() {
        closed = true
        retire()
        samples.clear()
    }

    companion object {
        const val ROLL_MS = 1_900L
        private const val FEEDBACK_MS = 600L
        private val CARD_AT = longArrayOf(0, 100, 300, 500, 700, 1_000, 1_400)
        private val LIFTS = floatArrayOf(.04f, .08f, .05f, .09f, .04f, .08f, .125f)
        private val READY = Color.fromRGB(0xF9B851)
        private val DENIED = Color.fromRGB(0xFF8468)
        private val SUCCESS = Color.fromRGB(0x8AE68F)
    }
}
