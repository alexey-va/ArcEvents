package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesSurvivor
import java.util.UUID

/** One match owns the cabinet. Each survivor sees their own outlines, recipe and result. */
internal class BuilderZombiesBench(
    private val plugin: Plugin,
    private val area: BuilderZombiesArea,
    private val displays: PaperPacketDisplays,
    private val locale: ArcEventsLocale,
    private val director: ZombiesDirector,
    private val canCraft: (Player) -> Boolean,
    private val craft: (Player, ZombiesGear) -> Boolean,
    private val sounds: () -> Boolean,
    private val particles: () -> Boolean,
) : AutoCloseable {
    private val anchor = area.point(74, 70, -15)
    private val cabinet = mutableListOf<PacketBlockDisplay>()
    private val inputs = mutableListOf<Interaction>()
    private val viewers = mutableMapOf<UUID, View>()
    private var closed = false

    private class View(val player: Player) {
        val samples = mutableMapOf<ZombiesGear, MutableList<PacketBlockDisplay>>()
        var label: PacketTextDisplay? = null
        var reading: Reading? = null
        var lastClick: Long? = null
        var feedbackUntil = 0L
        var feedback: ZombiesGear? = null
        var crafted = false
        var nextSpark = 0L
    }

    private data class Reading(val gear: ZombiesGear?, val state: ZombiesSurvivor, val success: Boolean)

    fun tick(viewers: Collection<Player>, now: Long) {
        if (closed) return
        val present = viewers.filter { player ->
            player.world === anchor.world && player.location.distanceSquared(anchor) <= 14 * 14 && canCraft(player) &&
                anchor.world.isChunkLoaded(anchor.blockX shr 4, anchor.blockZ shr 4)
        }
        this.viewers.values.filter { view -> present.none { it === view.player } }.forEach { forget(it.player.uniqueId) }
        if (present.isEmpty()) return
        if (cabinet.isEmpty()) for (part in BuilderZombiesBenchModel.parts) {
            if (part.gear == null) cabinet += block(part)
        }
        if (inputs.isEmpty() || inputs.any { !it.isValid }) {
            inputs.forEach(Entity::remove)
            inputs.clear()
            // Empty-hand right click against air sends no packet. A carrier only delivers the gesture.
            for (x in BuilderZombiesBenchModel.columns) {
                val at = anchor.clone().add(x / 16.0, 11.0 / 16, 0.0)
                val input = anchor.world.spawn(at, Interaction::class.java) {
                    it.isVisibleByDefault = false
                    it.isPersistent = false
                    it.isInvulnerable = true
                    it.isResponsive = true
                    it.interactionWidth = 1f
                    it.interactionHeight = 29f / 16
                }
                inputs += input
                this.viewers.values.forEach { it.player.showEntity(plugin, input) }
            }
        }
        for (player in present) {
            val view = this.viewers[player.uniqueId] ?: View(player).also {
                this.viewers[player.uniqueId] = it
                show(it)
            }
            update(view, now)
        }
    }

    private fun block(part: BuilderZombiesBenchModel.Part) =
        displays.spawnBlock(anchor, part.material.createBlockData()).apply {
            isVisibleByDefault = false
            viewRange = .5f
            transformation = part.pose
            brightness = Display.Brightness(when {
                part.material == Material.OCHRE_FROGLIGHT -> 15
                part.gear != null -> 12
                else -> 10
            }, 0)
        }

    private fun show(view: View) {
        val player = view.player
        cabinet.forEach { it.showTo(player) }
        inputs.forEach { player.showEntity(plugin, it) }
        for ((gear, parts) in BuilderZombiesBenchModel.samples) {
            val handles = mutableListOf<PacketBlockDisplay>()
            view.samples[gear] = handles
            for (part in parts) {
                val handle = block(part)
                handles += handle
                handle.showTo(player)
            }
        }
        val front = anchor.clone().add(0.0, 26.0 / 16, -.45).apply { yaw = 180f }
        view.label = displays.spawnText(front, Component.empty()).apply {
            isVisibleByDefault = false
            viewRange = .5f
            backgroundColor = Color.fromARGB(0)
            brightness = Display.Brightness(15, 15)
            showTo(player)
        }
    }

    fun owns(entity: Entity): Boolean = !closed && inputs.any { it === entity && it.isValid }

    private fun reach(player: Player) =
        (player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE)?.value ?: 3.0).coerceIn(0.0, 4.5)

    private fun target(eye: Location, reach: Double): ZombiesGear? {
        val local = eye.toVector().subtract(anchor.toVector())
        if (local.lengthSquared() > 49) return null
        val hit = BuilderZombiesBenchModel.pick(local, eye.direction, reach) ?: return null
        return hit.gear.takeIf { area.clearLine(eye, anchor.clone().add(hit.point)) }
    }

    /** Both buttons, including an air swing, always re-pick the nearest actually visible sample. */
    fun click(player: Player, now: Long): Boolean {
        val view = viewers[player.uniqueId] ?: return false
        if (closed || view.player !== player || !canCraft(player)) return false
        val gear = target(player.eyeLocation, reach(player)) ?: return false
        val previous = view.lastClick
        view.lastClick = now
        if (previous != null && now - previous < 300) return true
        // Never sell the next upgrade while its new price is still covered by the previous receipt.
        if (view.reading?.let { it.gear == gear && it.success } == true) return true
        view.feedback = gear
        view.feedbackUntil = now + 600
        view.crafted = director.canBuyGear(player.uniqueId, gear) && craft(player, gear)
        update(view, now)
        if (sounds()) player.playSound(anchor, if (view.crafted) Sound.BLOCK_SMITHING_TABLE_USE
            else Sound.BLOCK_NOTE_BLOCK_BASS, .55f, if (view.crafted) 1.2f else .8f)
        return true
    }

    private fun update(view: View, now: Long) {
        val player = view.player
        val state = director.players.getValue(player.uniqueId)
        val eye = player.eyeLocation
        val reach = reach(player)
        val gear = target(eye, reach)
        if (gear != view.feedback || now >= view.feedbackUntil) view.feedback = null
        val reading = Reading(gear, state, view.feedback != null && view.crafted)
        if (reading != view.reading) {
            val message = label(player, reading)
            val bounds = eventActionHudBounds(message)
            view.label?.apply {
                lineWidth = bounds.pixelWidth
                transformation = BuilderZombiesBenchModel.labelPose(gear, bounds)
                text(message)
            }
            view.reading = reading
        }
        for ((sample, parts) in view.samples) {
            val center = anchor.clone().add(BuilderZombiesBenchModel.centers.getValue(sample))
            val available = director.canBuyGear(player.uniqueId, sample)
            val color = when {
                sample == view.feedback -> if (view.crafted) SUCCESS else DENIED
                sample == gear -> if (available) Color.WHITE else DENIED
                available && eye.z < anchor.z - .5 && eye.distanceSquared(center) <= reach * reach &&
                    area.clearLine(eye, center) -> READY
                else -> null
            }
            for (part in parts) {
                part.isGlowing = color != null
                if (color != null) part.glowColorOverride = color
            }
            if (sample == gear && available && view.feedback == null && now >= view.nextSpark && particles()) {
                view.nextSpark = now + 500
                for (side in listOf(-1, 1)) {
                    player.spawnParticle(Particle.ELECTRIC_SPARK, center.clone().add(.39 * side, .08, -.36),
                        0, -.05 * side, -.01, 0.0, 1.0)
                }
            }
        }
    }

    private fun label(player: Player, reading: Reading): Component {
        val (gear, state, success) = reading
        fun text(key: String, vararg values: Pair<String, Component>) =
            locale.render("zombies.bench.$key", player, mapOf(*values))
        val level = "level" to locale.text(state.bench)
        if (gear == null) return text("idle", level)
        val name = "gear" to text("name.${gear.name.lowercase()}")
        if (success) return if (gear == ZombiesGear.BENCH) text("upgraded", level) else text("done", name)
        if (gear == ZombiesGear.BENCH && state.bench >= 2) return text("max", name, level)
        val title = when {
            state.bench < gear.requiredBench -> text("locked", name, level, "required" to locale.text(gear.requiredBench))
            !director.canBuyGear(player.uniqueId, gear) -> name.second
            gear == ZombiesGear.BENCH -> text("upgrade", name, level, "next" to locale.text(state.bench + 1))
            else -> text("craft", name)
        }
        val rows = mutableListOf(title)
        fun resource(key: String, cost: Int, have: Int) {
            if (cost == 0) return
            rows += text(if (have < cost) "short" else "cost", "resource" to text("resource.$key"),
                "cost" to locale.text(cost), "have" to locale.text(have), "missing" to locale.text(cost - have))
        }
        resource("points", gear.pointCost(state.bench), state.points)
        resource("copper", gear.copper, state.copper)
        resource("powder", gear.powder, state.powder)
        resource("iron", gear.iron, state.iron)
        return Component.join(JoinConfiguration.newlines(), rows)
    }

    fun forget(id: UUID) {
        val view = viewers.remove(id) ?: return
        view.label?.remove()
        view.samples.values.forEach { it.forEach(PacketDisplay::remove) }
        cabinet.forEach { it.hideFrom(id) }
        if (view.player.isOnline) inputs.forEach { view.player.hideEntity(plugin, it) }
        if (viewers.isEmpty()) clearCabinet()
    }

    private fun clearCabinet() {
        inputs.forEach(Entity::remove)
        inputs.clear()
        cabinet.forEach(PacketDisplay::remove)
        cabinet.clear()
    }

    override fun close() {
        closed = true
        viewers.keys.toList().forEach(::forget)
        clearCabinet()
    }

    private companion object {
        val READY = Color.fromRGB(0xF9B851)
        val DENIED = Color.fromRGB(0xFF8468)
        val SUCCESS = Color.fromRGB(0x8AE68F)
    }
}
