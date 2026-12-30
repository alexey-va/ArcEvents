package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.network.QueueState
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class ZombiesDialogModelTest : StringSpec({
    "closed Zombies shows the invitation requirement in both locales with no public or admin start" {
        val root = Files.createTempDirectory("zombies-closed-")
        try {
            Files.writeString(root.resolve("config.yml"), """
                server-id: survival
                locale: {default: ru, use-client-locale: true}
                ui: {dialogs-enabled: true}
                arcade: {zombies: {arena: {enabled: false}}}
            """.trimIndent())
            val settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>(relaxed = true)
            every { player.hasPermission("arcevents.admin") } returns true
            val service = mockk<ArcEventsService>(relaxed = true)
            every { service.snapshot() } returns ServiceSnapshot("survival", NodeMode.RELAY, "parkour", true, true, true, null, 1, null, null, 0, 0, 0, 0, 0, 0)
            val displayed = mutableListOf<PaperDialogScreen>()
            val menu = ArcEventsDialogMenu(mockk(relaxed = true), service, locale, { settings }, { _, _, _ -> error("Unexpected action") },
                ClientProtocolResolver { MIN_DIALOG_PROTOCOL }, mainSlot = { 15 }) { _, screen, _, _, _ -> displayed += screen }
            val plain = PlainTextComponentSerializer.plainText()
            for ((language, invitation) in listOf(Locale.forLanguageTag("ru") to "по приглашению на Спавне", Locale.US to "by invitation only")) {
                every { player.locale() } returns language
                menu.open(player, EventsView.Main) shouldBe true
                val card = displayed.last().buttons.single { it.id.value == "action_arcade_zombies_practice_name" }
                plain.serialize(requireNotNull(card.tooltip)).contains(invitation) shouldBe true
                menu.open(player, EventsView.Arcade(EventMode.ZOMBIES)) shouldBe true
                val details = displayed.last()
                details.buttons.isEmpty() shouldBe true
                (details.exitButton != null) shouldBe true
                plain.serialize(details.body.single().text).contains(invitation) shouldBe true
            }
        } finally { root.toFile().deleteRecursively() }
    }

    "native zombies guide has localized rules and context-correct join start leave controls" {
        val root = Files.createTempDirectory("zombies-dialog-")
        try {
            Files.writeString(root.resolve("config.yml"), "locale:\n  default: ru\n  use-client-locale: true\nui:\n  dialogs-enabled: true\n")
            val settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>(relaxed = true)
            every { player.uniqueId } returns UUID.randomUUID()
            val service = mockk<ArcEventsService>(relaxed = true)
            every { service.snapshot() } returns ServiceSnapshot("test", NodeMode.HOST, "test", true, true, true, null, 1, null, null, 0, 0, 0, 0, 0, 0)
            val displayed = mutableListOf<PaperDialogScreen>()
            val menu = ArcEventsDialogMenu(mockk<PaperDialogRuntime>(), service, locale, { settings }, { _, _, _ -> },
                ClientProtocolResolver { MIN_DIALOG_PROTOCOL }, { false },
                mainSlot = { error("Unexpected root click on $it in Zombies") }) { _, screen, _, _, _ -> displayed += screen }
            val plain = PlainTextComponentSerializer.plainText()
            for (language in listOf(Locale.forLanguageTag("ru"), Locale.US)) {
                every { player.locale() } returns language
                val arena = locale.render("arena.zombies.name", player)
                menu.openArcade(player, EventMode.ZOMBIES, EventEntryStatus(null), false, false, arena, 22, 24, {}) shouldBe true
                val entry = displayed.last()
                entry.id shouldBe "events.zombies"
                entry.buttons.map { it.id.value } shouldBe listOf("action_arcade_zombies_solo_name", "action_arcade_zombies_team_name", "rules_zombies")
                val text = entry.body.joinToString("\n") { plain.serialize(it.text) }
                listOf("<waves>", "<minimum>", "<maximum>", "<queue_state>", "arcade.zombies").any(text::contains) shouldBe false
                text.contains("10") shouldBe true
                text.contains("1–4") shouldBe true
                menu.openArcade(player, EventMode.ZOMBIES, EventEntryStatus(QueueState.QUEUED), true, false, arena, 22, 24, {}) shouldBe true
                displayed.last().buttons.map { it.id.value } shouldBe listOf("action_arcade_start_name", "action_arcade_leave_name", "rules_zombies")
                menu.openArcade(player, EventMode.ZOMBIES, EventEntryStatus(null), false, true, arena, 22, 24, {}) shouldBe true
                displayed.last().buttons.map { it.id.value } shouldBe listOf("action_menu_event_evacuate_name", "rules_zombies")
                menu.openArcade(player, EventMode.ZOMBIES, EventEntryStatus(null, readFailed = true), false, false, arena, 22, 24, {}) shouldBe true
                displayed.last().buttons.map { it.id.value } shouldBe listOf("action_menu_event_refresh_name", "rules_zombies")
            }
            dialogFrontendSupported(true, MIN_DIALOG_PROTOCOL - 1, EventsView.Arcade(EventMode.ZOMBIES)) shouldBe false
            dialogFrontendSupported(false, MIN_DIALOG_PROTOCOL, EventsView.Arcade(EventMode.ZOMBIES)) shouldBe false
        } finally { root.toFile().deleteRecursively() }
    }
})
