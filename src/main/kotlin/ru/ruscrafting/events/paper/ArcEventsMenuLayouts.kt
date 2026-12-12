package ru.ruscrafting.events.paper

import ru.arc.config.Config
import ru.arc.menu.MenuCatalog
import ru.arc.menu.MenuContract
import ru.arc.menu.MenuElementId
import ru.arc.menu.MenuElementLayout
import ru.arc.menu.MenuId
import ru.arc.menu.MenuLayout
import ru.arc.menu.MenuLayoutParser
import ru.arc.menu.MenuRegionId
import ru.arc.menu.MenuSlot
import ru.arc.paper.menu.PaperMenuConfiguration
import java.nio.file.Path

class ArcEventsMenuLayouts(dataRoot: Path) {
    private var configuration = PaperMenuConfiguration(loadConfiguration(dataRoot), emptyMap())

    fun prepare(dataRoot: Path): PaperMenuConfiguration =
        PaperMenuConfiguration(loadConfiguration(dataRoot), emptyMap())
    fun replace(candidate: PaperMenuConfiguration) {
        configuration = candidate
    }
    fun current(): PaperMenuConfiguration = configuration
    fun slot(view: EventsView, element: String): Int =
        configuration.catalog.require(menu(view)).slot(MenuElementId.of(element)).index
    fun region(view: EventsView, region: String): List<Int> =
        configuration.catalog.require(menu(view)).region(MenuRegionId.of(region)).map { it.index }
    fun modeAdminSlot(view: EventsView): Int? =
        configuration.catalog.require(menu(view)).elements[ADMIN_ELEMENT]?.slots?.singleOrNull()?.index

    companion object {
        val MAIN = MenuId.of("main")
        val HELP = MenuId.of("help")
        val TTT = MenuId.of("ttt")
        val ARCADE = MenuId.of("arcade")
        val STATISTICS = MenuId.of("statistics")
        val ADMIN = MenuId.of("admin")
        val ARENAS = MenuId.of("arenas")
        val SHOP = MenuId.of("shop")
        val ROSTER = MenuId.of("roster")
        val BODY = MenuId.of("body")
        val REPORT = MenuId.of("report")
        val COMBAT = MenuId.of("combat")
        private val ADMIN_ELEMENT = MenuElementId.of("admin")

        private fun elements(vararg ids: String) = ids.mapTo(linkedSetOf(), MenuElementId::of)
        private fun regions(vararg ids: String) = ids.mapTo(linkedSetOf(), MenuRegionId::of)

        private val modeContract = MenuContract(requiredElements = elements("overview", "left", "center", "right", "arena", "help", "back", "evacuate"),
            optionalElements = setOf(ADMIN_ELEMENT))
        val CONTRACTS = linkedMapOf(
            MAIN to MenuContract(requiredElements = elements("ttt", "gungame", "crown", "breach", "disasters", "fishing", "zombies", "apocalypse", "statistics", "help"),
                optionalElements = setOf(ADMIN_ELEMENT)),
            HELP to MenuContract(requiredElements = elements("innocent", "traitor", "detective", "flow", "evidence", "weapons", "controls", "back")),
            TTT to modeContract,
            ARCADE to modeContract,
            STATISTICS to MenuContract(requiredElements = elements("summary", "back")),
            ADMIN to MenuContract(requiredElements = elements("status", "arenas", "start", "stop", "reload", "recover", "back")),
            ARENAS to MenuContract(requiredElements = elements("auto", "back"), requiredRegions = regions("arenas")),
            SHOP to MenuContract(requiredElements = elements("credits", "back"), requiredRegions = regions("offers")),
            ROSTER to MenuContract(requiredElements = elements("back"), requiredRegions = regions("players")),
            BODY to MenuContract(requiredElements = elements("victim", "time", "cause", "dna", "call", "roster", "back")),
            REPORT to MenuContract(requiredElements = elements("summary", "combat", "back"), requiredRegions = regions("participants")),
            COMBAT to MenuContract(requiredElements = elements("back", "previous", "next"), requiredRegions = regions("entries")),
        )

        fun menu(view: EventsView): MenuId = when (view) {
            EventsView.Main -> MAIN
            EventsView.Help, EventsView.EventHelp -> HELP
            EventsView.Ttt -> TTT
            EventsView.Fishing -> error("Fishing uses the native dialog only")
            EventsView.Apocalypse -> error("Apocalypse opens directly when native dialogs are unavailable")
            is EventsView.Arcade -> ARCADE
            EventsView.Statistics -> STATISTICS
            EventsView.Arenas, EventsView.EventArenas -> ARENAS
            EventsView.Shop -> SHOP
            EventsView.Roster -> ROSTER
            is EventsView.Body -> BODY
            EventsView.Report -> REPORT
            is EventsView.CombatLog -> COMBAT
        }

        fun loadConfiguration(dataRoot: Path): MenuCatalog =
            MenuLayoutParser.require(Config(dataRoot, "config.yml"), "ui.layouts", CONTRACTS).also { catalog ->
                mapOf(ARENAS to ("arenas" to 8), SHOP to ("offers" to 3), ROSTER to ("players" to 16),
                    REPORT to ("participants" to 16), COMBAT to ("entries" to 16)).forEach { (menu, requirement) ->
                    val actual = catalog.require(menu).region(MenuRegionId.of(requirement.first)).size
                    require(actual >= requirement.second) {
                        "ArcEvents menu '$menu' region '${requirement.first}' needs at least ${requirement.second} slots, got $actual"
                    }
                }
            }.let { catalog ->
                catalog.copy(layouts = catalog.layouts.mapValues { (id, layout) ->
                    if (id == TTT || id == ARCADE) withModeAdminSlot(layout) else layout
                })
            }

        /** Profiles saved before mode panels used the last row for navigation and left its right edge free. */
        private fun withModeAdminSlot(layout: MenuLayout): MenuLayout {
            if (ADMIN_ELEMENT in layout.elements) return layout
            val occupied = layout.elements.values.flatMap { it.slots }.toSet()
            val slot = (0 until layout.rows * MenuSlot.COLUMNS).map(MenuSlot::of).lastOrNull { it !in occupied } ?: return layout
            return layout.copy(elements = layout.elements + (ADMIN_ELEMENT to MenuElementLayout.button(ADMIN_ELEMENT, slot)))
        }
    }
}
