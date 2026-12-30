package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogScreen
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ArcadePlayer
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.ParticipantStatus
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class ArcEventsDialogMenuModelTest : StringSpec({
    "native domain exits close the dialog while inventory exits close the container" {
        val player = mockk<Player>(relaxed = true)
        var dialogCloses = 0

        ArcEventsMenu.closeSurfaceForPresentation(player, nativePresentation = true) { dialogCloses++ }
        dialogCloses shouldBe 1
        verify(exactly = 0) { player.closeInventory() }

        ArcEventsMenu.closeSurfaceForPresentation(player, nativePresentation = false) { dialogCloses++ }
        dialogCloses shouldBe 1
        verify(exactly = 1) { player.closeInventory() }
    }

    "native entry models expose purpose, footer and loading state" {
        val root = Files.createTempDirectory("arcevents-dialog-model-")
        try {
            copyResource("config.yml", root.resolve("config.yml"), replace = "dialogs-enabled: false", with = "dialogs-enabled: true")
            Files.createDirectories(root.resolve("lang"))
            copyResource("lang/en.yml", root.resolve("lang/en.yml"))
            copyResource("lang/ru.yml", root.resolve("lang/ru.yml"))
            val settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>(relaxed = true)
            every { player.uniqueId } returns UUID.randomUUID()
            every { player.isOnline } returns true
            every { player.locale() } returns Locale.US
            every { player.hasPermission("arcevents.play") } returns true
            val service = mockk<ArcEventsService>(relaxed = true)
            every { service.snapshot() } returns ServiceSnapshot("test", ru.ruscrafting.events.config.NodeMode.HOST, "test", true, true, true, null, 0, null, null, 0, 0, 0, 0, 0, 0)
            every { service.modeUnavailable(any()) } returns null
            every { service.isParticipant(any()) } returns false
            every { service.currentMode() } returns null
            val displayed = mutableListOf<PaperDialogScreen>()
            val layouts = ArcEventsMenuLayouts(root)
            val clicks = mutableListOf<Pair<EventsView, Int>>()
            val runtime = mockk<PaperDialogRuntime>(relaxUnitFun = true)
            every { runtime.willReturnAfterShow(player, any(), false) } returns false
            val menu = ArcEventsDialogMenu(runtime, service, locale, { settings },
                { _, view, slot -> clicks += view to slot }, ClientProtocolResolver { 771 }, { false },
                mainSlot = { layouts.slot(EventsView.Main, it) }) { _, screen, _, _, _ -> displayed += screen }

            menu.open(player, EventsView.Main) shouldBe true
            menu.open(player, EventsView.Help) shouldBe true
            menu.open(player, EventsView.Statistics) shouldBe true
            menu.openTttLoading(player, {}, {}) shouldBe true
            menu.openFishing(player, EventEntryStatus(null), {}) shouldBe true
            displayed.size shouldBe 5
            displayed.forEach { (it.exitButton != null) shouldBe true }
            displayed.first().exitButton!!.closeDialogBeforeAction shouldBe true
            displayed.drop(1).forEach { it.exitButton!!.closeDialogBeforeAction shouldBe false }
            displayed.map { it.id } shouldBe listOf("events.main", "events.help", "events.stats", "events.ttt", "events.fishing")
            displayed.first().body.isNotEmpty() shouldBe true
            displayed[3].buttons.isEmpty() shouldBe true
            displayed[3].body.isNotEmpty() shouldBe true
            val mainButtons = displayed.first().buttons.associate { button ->
                button.id.value to PlainTextComponentSerializer.plainText().serialize(button.label)
            }
            mainButtons.getValue("action_arcade_gungame_name") shouldContain "›"
            mainButtons.getValue("action_arcade_crown_name") shouldContain "Охота за короной ›"
            mainButtons.getValue("action_arcade_breach_name") shouldContain "Прорыв ›"
            mainButtons.getValue("action_arcade_disasters_name") shouldContain "›"
            mainButtons.getValue("action_arcade_fishing_name") shouldContain "›"
            PlainTextComponentSerializer.plainText().serialize(displayed.last().buttons.first().label) shouldContain "Начать одному"

            every { service.snapshot() } returns ServiceSnapshot("test", ru.ruscrafting.events.config.NodeMode.HOST, "test", true, true, true, null, 0,
                UUID.randomUUID(), ru.ruscrafting.events.domain.MatchPhase.ACTIVE, 2, 2, 1, 1, 0, 12)
            every { service.currentMode() } returns ru.ruscrafting.events.domain.EventMode.TTT
            menu.openFishing(player, EventEntryStatus(null, ReservationStartResult.BUSY), {}) shouldBe true
            PlainTextComponentSerializer.plainText().serialize(displayed.last().body.first().text) shouldContain "Идёт матч"
            displayed.last().buttons.map { it.id.value } shouldBe listOf("action_menu_event_refresh_name", "rules_fishing")
            val plain = PlainTextComponentSerializer.plainText()
            val busy = ReservationStartResult.BUSY
            val waiting = ru.ruscrafting.events.network.QueueState.QUEUED
            val reserved = ru.ruscrafting.events.network.QueueState.RESERVED
            menu.openFishing(player, EventEntryStatus(null, ReservationStartResult.ARENA_UNAVAILABLE), {}) shouldBe true
            plain.serialize(displayed.last().body.first().text) shouldContain "Арена пока не готова"
            menu.openFishing(player, EventEntryStatus(waiting, busy), {}) shouldBe true
            displayed.last().buttons.map { it.id.value } shouldBe listOf("action_menu_event_leave_name", "rules_fishing")
            plain.serialize(displayed.last().body.first().text) shouldContain "Вы в общей очереди"
            var checks = 0
            val click = mockk<PaperDialogClickContext>()
            every { click.player } returns player
            displayed.first().buttons.single { it.id.value == "action_arcade_crown_name" }.onClick.handle(click)
            clicks.removeLast() shouldBe (EventsView.Main to layouts.slot(EventsView.Main, "crown"))
            displayed[1].buttons.single { it.id.value == "rules_crown" }.onClick.handle(click)
            displayed.last().id shouldBe "events.rules.crown.0"
            plain.serialize(displayed.last().body.single().text) shouldContain "60 очков"
            val breach = EventsView.Arcade(EventMode.BREACH)
            displayed.first().buttons.single { it.id.value == "action_arcade_breach_name" }.onClick.handle(click)
            clicks.removeLast() shouldBe (EventsView.Main to layouts.slot(EventsView.Main, "breach"))
            displayed[1].buttons.single { it.id.value == "rules_breach" }.onClick.handle(click)
            displayed.last().id shouldBe "events.rules.breach.0"
            val rules = plain.serialize(displayed.last().body.single().text)
            listOf("3 побед", "90 с", "2–10", "3 с", "25 с", "4 с").forEach { rules shouldContain it }
            displayed.last().buttons.single { it.id.value == "next" }.onClick.handle(click)
            displayed.last().id shouldBe "events.rules.breach.1"
            val controls = plain.serialize(displayed.last().body.single().text)
            listOf("5 с", "1 G36", "2 Вепрь-12", "3 M1 Garand", "FN Five-seveN").forEach { controls shouldContain it }
            displayed.last().buttons.single { it.id.value == "previous" }.onClick.handle(click)
            displayed.last().id shouldBe "events.rules.breach.0"
            val join = layouts.slot(breach, "center")
            val start = layouts.slot(breach, "right")
            menu.openArcade(player, breach.mode, EventEntryStatus(null), false, false, Component.text("Deadwood"), join, start, {}) shouldBe true
            displayed.last().buttons.map { it.id.value } shouldBe listOf("action_arcade_join_name", "rules_breach")
            displayed.last().buttons.first().onClick.handle(click)
            clicks.removeLast() shouldBe (breach to join)
            menu.openArcade(player, breach.mode, EventEntryStatus(waiting), true, false, Component.text("Deadwood"), join, start, {}, queueSize = 2) shouldBe true
            displayed.last().buttons.map { it.id.value } shouldBe listOf("action_arcade_start_name", "action_arcade_leave_name", "rules_breach")
            displayed.last().buttons.first().onClick.handle(click)
            clicks.removeLast() shouldBe (breach to start)
            val route = EventEntryStatus(reserved, busy)
            menu.openFishing(player, route, {}, checkEntry = { checks++ }) shouldBe true
            displayed.last().buttons.map { it.id.value } shouldBe listOf("action_menu_event_check_route_name", "rules_fishing")
            val exit = displayed.last().buttons.first()
            plain.serialize(exit.label) shouldBe "Выйти из события"
            plain.serialize(exit.tooltip) shouldBe "Отменить вход или выйти из прошлого матча."
            plain.serialize(displayed.last().body.first().text) shouldContain "Матч скоро начнётся."
            displayed.last().buttons.first().onClick.handle(click)
            menu.openTtt(player, route, eventMenuPlan(reserved, true, false, false, false, false, false, false, false),
                Component.text("Inferno"), checkEntry = { checks++ }) shouldBe true
            displayed.last().buttons.first().id.value shouldBe "action_menu_event_check_route_name"
            displayed.last().buttons.first().onClick.handle(click)
            checks shouldBe 2

            val rootButtons = displayed.first().buttons
            plain.serialize(displayed.first().body.single().text) shouldContain "условия входа"
            val file = root.resolve("config.yml")
            Files.writeString(file, Files.readString(file).replace("statistics: {slot: 18}", "statistics: {slot: 26}")
                .replace("help: {slot: 22}", "help: {slot: 18}"))
            layouts.replace(layouts.prepare(root))
            rootButtons.single { it.id.value == "action_menu_main_help_name" }.onClick.handle(click)
            rootButtons.single { it.id.value == "action_menu_main_stats_name" }.onClick.handle(click)
            clicks shouldBe listOf(EventsView.Main to 18, EventsView.Main to 26)

            every { player.hasPermission("arcevents.admin") } returns true
            menu.open(player, EventsView.Main)
            displayed.last().buttons.map { it.id } shouldBe rootButtons.map { it.id }
            val panel = "action_menu_event_admin_panel_name"
            val arena = Component.text("Arena")
            every { service.isParticipant(player.uniqueId) } returns true
            every { service.arcadeSnapshot() } returns mockk {
                every { participants } returns mapOf(player.uniqueId to ArcadePlayer(player.uniqueId, "Tester", "host", ParticipantStatus.ALIVE))
            }
            for (mode in EventMode.entries) {
                every { service.currentMode() } returns mode
                val view = when (mode) {
                    EventMode.TTT -> EventsView.Ttt
                    EventMode.FISHING -> EventsView.Fishing
                    else -> EventsView.Arcade(mode)
                }
                fun openMode() = when (mode) {
                    EventMode.TTT -> menu.openTtt(player, route, eventMenuPlan(reserved, true, false,
                        true, true, false, true, false, false), arena)
                    EventMode.FISHING -> menu.openFishing(player, route, {})
                    else -> menu.openArcade(player, mode, route, false, true, arena, 22, 24, {})
                }
                every { player.hasPermission("arcevents.admin") } returns false
                openMode() shouldBe true
                val gameplay = displayed.last().buttons.map { it.id.value }
                gameplay.contains("action_menu_event_evacuate_name") shouldBe true
                gameplay.contains(panel) shouldBe false
                every { player.hasPermission("arcevents.admin") } returns true
                openMode() shouldBe true
                displayed.last().buttons.map { it.id.value } shouldBe gameplay + panel
                val manage = displayed.last().buttons.last()
                plain.serialize(manage.label) shouldBe "Админ-панель ›"
                plain.serialize(manage.tooltip) shouldBe "Открыть управление этим режимом."
                manage.closeDialogBeforeAction shouldBe false
                manage.onClick.handle(click)
                clicks.last() shouldBe (view to MODE_ADMIN_SLOT)
            }
            every { service.activeMatchId() } returns "match-one"
            every { service.leave(player) } returns Unit
            menu.open(player, EventsView.Apocalypse) shouldBe true
            val leave = displayed.last().buttons.single { it.id.value == "action_menu_event_check_route_name" }
            leave.onClick.handle(click)
            verify(exactly = 1) { service.leave(player) }
            every { service.activeMatchId() } returns "match-two"
            leave.onClick.handle(click)
            verify(exactly = 1) { service.leave(player) }
            displayed.last().buttons.single { it.id.value == panel }.onClick.handle(click)
            clicks.last() shouldBe (EventsView.Apocalypse to MODE_ADMIN_SLOT)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
})

private fun copyResource(name: String, target: java.nio.file.Path, replace: String? = null, with: String? = null) {
    val source = ArcEventsDialogMenuModelTest::class.java.classLoader.getResourceAsStream(name)!!.use { it.readBytes().decodeToString() }
    Files.writeString(target, if (replace != null && with != null) source.replace(replace, with) else source)
}
