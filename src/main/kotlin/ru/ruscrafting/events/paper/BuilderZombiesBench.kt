package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextColor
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
import java.util.Locale
import java.util.UUID

/** The table stays visible across the bunker. Aiming, stock and feedback belong to one survivor. */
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
    private val canView: (Player) -> Boolean = canCraft,
) : AutoCloseable {
    private val anchor = area.point(74, 70, -13).add(0.0, 0.0, -.25)
    private val centers = BuilderZombiesBenchModel.centers.mapValues { anchor.clone().add(it.value) }
    private val table = mutableListOf<PacketBlockDisplay>()
    private val inputs = mutableListOf<Interaction>()
    private val viewers = mutableMapOf<UUID, View>()
    private var closed = false

    private class Sample {
        val parts = mutableListOf<PacketBlockDisplay>()
        private var glow: Color? = null

        fun highlight(color: Color?) {
            if (glow == color) return
            for (part in parts) {
                if (color != null) part.glowColorOverride = color
                if (color == null || glow == null) part.isGlowing = color != null
            }
            glow = color
        }
    }

    private class Feedback(val crafted: Boolean, now: Long) {
        val until = now + 600
        val retryAt = if (crafted) until else now + 300
    }

    private class View(val player: Player) {
        val samples = mutableMapOf<ZombiesGear, Sample>()
        var label: PacketTextDisplay? = null
        var reading: Reading? = null
        var labelVisible = false
        var bounds: EventActionHudBounds? = null
        var near = false
        var actionTick: Int? = null
        val feedback = mutableMapOf<ZombiesGear, Feedback>()

        fun hideLabel() {
            if (!labelVisible) return
            label?.hideFrom(player.uniqueId)
            labelVisible = false
        }
    }

    /** Ignore unrelated inventory changes while the player is reading one recipe. */
    private data class Reading(
        val gear: ZombiesGear, val language: Locale, val catalog: Any,
        val points: Int, val copper: Int, val powder: Int, val iron: Int,
    )

    fun tick(viewers: Collection<Player>, now: Long) {
        if (closed) return
        val present = viewers.filter { player ->
            player.world === anchor.world && player.location.distanceSquared(anchor) <= 48 * 48 && canView(player) &&
                anchor.world.isChunkLoaded(anchor.blockX shr 4, anchor.blockZ shr 4)
        }
        this.viewers.values.filter { view -> present.none { it === view.player } }.forEach { forget(it.player.uniqueId) }
        if (present.isEmpty()) return
        if (table.isEmpty()) for (part in BuilderZombiesBenchModel.parts) {
            if (part.gear == null) table += block(part)
        }
        if (inputs.isEmpty() || inputs.any { !it.isValid }) {
            inputs.forEach(Entity::remove)
            inputs.clear()
            // Empty-hand right click against air sends no packet. A carrier only delivers the gesture.
            for (x in BuilderZombiesBenchModel.columns.values) {
                val at = anchor.clone().add(x / 16.0, BuilderZombiesBenchModel.SURFACE / 16.0, 0.0)
                val input = anchor.world.spawn(at, Interaction::class.java) {
                    it.isVisibleByDefault = false
                    it.isPersistent = false
                    it.isInvulnerable = true
                    it.isResponsive = true
                    it.interactionWidth = 1f
                    it.interactionHeight = BuilderZombiesBenchModel.SAMPLE_HEIGHT / 16f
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
            transformation = part.pose
            brightness = Display.Brightness(when {
                part.material == Material.OCHRE_FROGLIGHT -> 15
                part.gear != null -> 12
                else -> 10
            }, 0)
        }

    private fun show(view: View) {
        val player = view.player
        table.forEach { it.showTo(player) }
        inputs.forEach { player.showEntity(plugin, it) }
        for ((gear, parts) in BuilderZombiesBenchModel.samples) {
            val sample = Sample()
            view.samples[gear] = sample
            for (part in parts) block(part).also(sample.parts::add).showTo(player)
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
        if (closed || view.player !== player || player.world !== anchor.world || !canView(player) || !canCraft(player)) return false
        val gear = target(player.eyeLocation, reach(player)) ?: return false
        val tick = player.server.currentTick
        // Both buttons can report one gesture. After this tick only the chosen sample remains locked.
        if (view.actionTick == tick || now < (view.feedback[gear]?.retryAt ?: 0L)) return true
        view.actionTick = tick
        val crafted = director.canBuyGear(player.uniqueId, gear) && craft(player, gear)
        view.feedback[gear] = Feedback(crafted, now)
        update(view, now)
        if (sounds()) player.playSound(anchor, if (crafted) Sound.BLOCK_SMITHING_TABLE_USE
            else Sound.BLOCK_NOTE_BLOCK_BASS, .55f, if (crafted) 1.2f else .8f)
        if (crafted && particles()) player.spawnParticle(Particle.ELECTRIC_SPARK,
            centers.getValue(gear).clone().add(0.0, .12, -.33), 3, .15, .08, .04, .01)
        return true
    }

    private fun update(view: View, now: Long) {
        val player = view.player
        if (player.location.distanceSquared(anchor) > 49 || !canCraft(player)) {
            if (view.near) {
                view.hideLabel()
                view.samples.values.forEach { it.highlight(null) }
                view.near = false
            }
            return
        }
        view.near = true
        val eye = player.eyeLocation
        val reach = reach(player)
        val gear = target(eye, reach)
        if (gear == null) view.hideLabel() else showRecipe(view, gear, director.players.getValue(player.uniqueId))
        for ((sample, model) in view.samples) {
            val center = centers.getValue(sample)
            val feedback = view.feedback[sample]
            val color = when {
                sample == gear && feedback != null && now < feedback.until -> if (feedback.crafted) SUCCESS else DENIED
                sample == gear -> if (director.canBuyGear(player.uniqueId, sample)) Color.WHITE else UNAVAILABLE
                eye.z < anchor.z - .5 && eye.distanceSquared(center) <= reach * reach &&
                    director.canBuyGear(player.uniqueId, sample) && area.clearLine(eye, center) -> READY
                else -> null
            }
            model.highlight(color)
        }
    }

    private fun showRecipe(view: View, gear: ZombiesGear, state: ZombiesSurvivor) {
        val player = view.player
        val reading = Reading(gear, player.locale(), locale.generation,
            if (gear.pointCost(0) > 0) state.points else 0, if (gear.copper > 0) state.copper else 0,
            if (gear.powder > 0) state.powder else 0, if (gear.iron > 0) state.iron else 0)
        if (reading != view.reading) {
            val message = label(player, reading)
            val bounds = eventActionHudBounds(message)
            val at = anchor.clone().add(BuilderZombiesBenchModel.centers.getValue(gear).x, 1.72, -.32)
            val label = view.label ?: displays.spawnText(at, Component.empty()).apply {
                isVisibleByDefault = false
                billboard = Display.Billboard.VERTICAL
                viewRange = .2f
                backgroundColor = Color.fromARGB(195, 13, 18, 20)
                brightness = Display.Brightness(15, 15)
                view.label = this
            }
            if (view.reading != null && view.reading?.gear != gear) label.teleport(at)
            if (bounds.pixelWidth != view.bounds?.pixelWidth) label.lineWidth = bounds.pixelWidth
            if (bounds != view.bounds) label.transformation = BuilderZombiesBenchModel.labelPose(bounds)
            label.text(message)
            view.bounds = bounds
            view.reading = reading
        }
        if (!view.labelVisible) {
            view.label?.showTo(player)
            view.labelVisible = true
        }
    }

    private fun label(player: Player, reading: Reading): Component {
        fun text(key: String, vararg values: Pair<String, Component>) =
            locale.render("zombies.bench.$key", player, mapOf(*values))
        val gear = reading.gear
        val rows = mutableListOf(text("name.${gear.name.lowercase()}"))
        fun resource(key: String, icon: Component, cost: Int, have: Int) {
            if (cost == 0) return
            val stock = locale.text(have).color(TextColor.color(if (have < cost) DENIED.asRGB() else SUCCESS.asRGB()))
            rows += text("stock", "icon" to icon, "resource" to text("resource.$key"),
                "have" to stock, "cost" to locale.text(cost))
        }
        resource("points", ZombiesHudIcons.points, gear.pointCost(0), reading.points)
        resource("copper", ZombiesHudIcons.copper, gear.copper, reading.copper)
        resource("powder", ZombiesHudIcons.powder, gear.powder, reading.powder)
        resource("iron", ZombiesHudIcons.iron, gear.iron, reading.iron)
        return Component.join(JoinConfiguration.newlines(), rows)
    }

    fun forget(id: UUID) {
        val view = viewers.remove(id) ?: return
        view.label?.remove()
        view.samples.values.forEach { it.parts.forEach(PacketDisplay::remove) }
        table.forEach { it.hideFrom(id) }
        if (view.player.isOnline) inputs.forEach { view.player.hideEntity(plugin, it) }
        if (viewers.isEmpty()) clearTable()
    }

    private fun clearTable() {
        inputs.forEach(Entity::remove)
        inputs.clear()
        table.forEach(PacketDisplay::remove)
        table.clear()
    }

    override fun close() {
        closed = true
        viewers.keys.toList().forEach(::forget)
        clearTable()
    }

    private companion object {
        val READY = Color.fromRGB(0xF9B851)
        val UNAVAILABLE = Color.fromRGB(0xFFBE6B)
        val DENIED = Color.fromRGB(0xFF8468)
        val SUCCESS = Color.fromRGB(0x8AE68F)
    }
}
