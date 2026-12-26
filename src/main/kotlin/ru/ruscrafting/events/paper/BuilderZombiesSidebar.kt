package ru.ruscrafting.events.paper

import org.bukkit.entity.Player
import ru.arc.paper.api.ArcSidebarFrame
import ru.arc.paper.api.ArcSidebarHandle
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesStatus
import java.util.Locale
import java.util.UUID

class BuilderZombiesSidebar(
    private val sidebar: ArcSidebarHandle,
    private val locale: ArcEventsLocale,
) {
    private data class Supplies(
        val difficulty: ZombiesDifficulty,
        val points: Int, val copper: Int, val powder: Int, val iron: Int,
        val bonus: Int, val revives: Int, val alive: Int, val squad: Int,
    )
    private data class View(val language: Locale, val generation: Any, val action: String?, val supplies: Supplies?)
    private val shown = mutableMapOf<UUID, View>()

    fun update(player: Player, ready: Boolean, playing: Boolean, director: ZombiesDirector?) {
        val id = player.uniqueId
        val supplies = if (playing) {
            val state = director?.players?.get(id)?.takeUnless { it.status == ZombiesStatus.LEFT } ?: return hide(id)
            val squad = director.players.values
            Supplies(director.rules.difficulty, state.points, state.copper, state.powder, state.iron,
                state.firearmBonusPercent, state.selfRevives, squad.count { it.status == ZombiesStatus.ALIVE },
                squad.count { it.status != ZombiesStatus.LEFT })
        } else null
        val action = when {
            playing -> null
            ready -> "ready"
            player.hasPermission("arcevents.admin") -> "admin"
            else -> "join"
        }
        val view = View(player.locale(), locale.generation, action, supplies)
        if (shown[id] == view) return
        val frame = if (supplies != null) match(player, supplies) else {
            // ARC and ArcEvents load Kotlin separately. Use the public three-argument constructor.
            ArcSidebarFrame(locale.render("$GUIDE.title", player),
                locale.lore("$GUIDE.$action", player).take(ArcSidebarFrame.MAX_ROWS), emptySet())
        }
        sidebar.show(player, frame)
        shown[id] = view
    }

    private fun match(player: Player, supplies: Supplies): ArcSidebarFrame {
        val difficulty = locale.render("$GUIDE.${supplies.difficulty.name.lowercase()}", player)
        val title = locale.render("$GUIDE.match", player, mapOf("difficulty" to difficulty))
        val resources = locale.lore("$GUIDE.resources", player, mapOf(
            "points_icon" to ZombiesHudIcons.points, "points" to locale.text(supplies.points),
            "copper_icon" to ZombiesHudIcons.copper, "copper" to locale.text(supplies.copper),
            "powder_icon" to ZombiesHudIcons.powder, "powder" to locale.text(supplies.powder),
            "iron_icon" to ZombiesHudIcons.iron, "iron" to locale.text(supplies.iron),
        ))
        val status = if (supplies.squad == 1) {
            locale.render("$GUIDE.solo", player, mapOf("revives" to locale.text(supplies.revives)))
        } else {
            locale.render("$GUIDE.squad", player, mapOf(
                "alive" to locale.text(supplies.alive), "squad" to locale.text(supplies.squad)))
        }
        val details = buildList {
            if (supplies.bonus > 0) add(locale.render("$GUIDE.power", player,
                mapOf("bonus" to locale.text(supplies.bonus))))
            add(status)
        }
        return ArcSidebarFrame(title, resources.take(ArcSidebarFrame.MAX_ROWS - details.size) + details, emptySet())
    }

    fun hide(playerId: UUID) {
        if (playerId !in shown) return
        sidebar.hide(playerId)
        shown.remove(playerId)
    }

    private companion object {
        const val GUIDE = "zombies.builder-guide"
    }
}
