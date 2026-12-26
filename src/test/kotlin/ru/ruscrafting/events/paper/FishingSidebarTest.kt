package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.entity.Player
import ru.arc.dungeons.api.CompassStrip
import ru.arc.paper.api.ArcSidebarFrame
import ru.arc.paper.api.ArcSidebarHandle
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FishingProgress
import ru.ruscrafting.events.domain.FishingRules
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class FishingSidebarTest : StringSpec({
    "the opening message offers both a plain exit and a home portal in both languages" {
        val root = Files.createTempDirectory("fishing-exit-")
        try {
            Files.writeString(root.resolve("config.yml"), "locale:\n  use-client-locale: true\n")
            val settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>()
            for (tag in listOf("ru", "en")) {
                every { player.locale() } returns Locale.forLanguageTag(tag)
                val message = locale.render("fishing.start", player)
                val text = PlainTextComponentSerializer.plainText().serialize(message)
                text.contains(if (tag == "ru") "портал" else "portal", ignoreCase = true) shouldBe true
                message.iterable(ComponentIteratorType.DEPTH_FIRST).mapNotNull { it.clickEvent() }.toSet() shouldBe
                    setOf(ClickEvent.runCommand("/arcevents leave"), ClickEvent.runCommand("/home"))
            }
        } finally { root.toFile().deleteRecursively() }
    }

    "the sidebar keeps time with boss bars off and follows pickup, rod selection and payment in both languages" {
        val root = Files.createTempDirectory("fishing-sidebar-")
        try {
            val config = root.resolve("config.yml")
            Files.writeString(config, "locale:\n  use-client-locale: true\nui:\n  scoreboard: true\n  bossbar: false\n")
            var settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>()
            val id = UUID.randomUUID()
            every { player.uniqueId } returns id
            every { player.locale() } returns Locale.US
            every { player.inventory.heldItemSlot } returns 4
            val frames = mutableListOf<ArcSidebarFrame>()
            val sidebar = mockk<ArcSidebarHandle>(relaxed = true)
            every { sidebar.show(player, capture(frames)) } returns Unit
            val hud = TttHud(mockk(), { settings }, locale, mockk(), sidebar)
            val plain = PlainTextComponentSerializer.plainText()
            fun rows(progress: FishingProgress, seconds: Int = 1_799): List<String> {
                hud.updateFishingSidebar(player, progress, seconds)
                return frames.last().rows.map(plain::serialize)
            }
            val start = FishingProgress()
            rows(start) shouldBe listOf("Shipwreck shore", "1/5 · Time left 29:59", "", "◇ Cast between the buoys",
                "Defeated 0/3", "Bag 0 · 0💰")
            plain.serialize(frames.last().title) shouldBe "Islands of the Deep"
            frames.last().hiddenNameEntries shouldBe emptySet()
            val grounded = start.beginCast().recordCatch().placeCatch().damageCreature(1_000.0)
            rows(grounded).takeLast(3) shouldBe listOf("◇ Pick up your catch", "Defeated 1/3", "Bag 0 · 0💰")
            val carried = grounded.pickUpCatch()
            rows(carried).takeLast(3) shouldBe listOf("◇ Feed the trader", "Defeated 1/3", "Bag 1 · 0💰")
            every { player.inventory.heldItemSlot } returns 0
            rows(carried)[3] shouldBe "◇ Cast between the buoys"
            every { player.locale() } returns Locale.forLanguageTag("ru")
            rows(carried.feedCatch(), -1) shouldBe listOf("Берег кораблекрушения", "1/5 · Осталось 0:00", "",
                "◇ Забросьте между буями", "Победы 1/3", "В сумке 0 · 10💰")
            plain.serialize(locale.render("fishing.first-title", player)) shouldBe "Улов!"
            plain.serialize(locale.render("fishing.first-subtitle", player)) shouldBe "Развернитесь"
            plain.serialize(locale.render("fishing.card-release", player, mapOf(
                "species" to locale.text("Ракушка"),
            ))) shouldBe "Ракушка\nПКМ по настилу"
            plain.serialize(locale.render("fishing.target-name", player, mapOf(
                "species" to locale.text("Моллюск"), "health" to locale.text(14),
            ))) shouldBe "Моллюск ♥ 14"

            Files.writeString(config, "ui:\n  scoreboard: false\n")
            settings = ArcEventsConfig.load(root)
            hud.updateFishingSidebar(player, start, 10)
            hud.updateFishingSidebar(player, null, 0)
            verify(exactly = 2) { sidebar.hide(id) }
            frames.size shouldBe 5
        } finally { root.toFile().deleteRecursively() }
    }

    "one ARC strip turns from buoys to deck, tracks the live target and releases only its own bar" {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.addPlayer("Angler")
            val other = BossBar.bossBar(Component.text("Other"), 1f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS)
            player.showBossBar(other)
            val start = FishingProgress(FishingRules(catchesPerIsland = 1))
            val at = Location(player.world, 0.5, 65.0, 17.5)
            player.teleport(at)
            val trader = at.clone().add(8.0, 0.0, 0.0)
            FishingCompass(player).use { compass ->
                compass.refresh(start, trader)
                val strip = player.activeBossBars().single { it !== other }
                fun expect(bearing: Double, glyph: String = "◇") {
                    strip.name() shouldBe CompassStrip.render(player.location.yaw, bearing, glyph, 0xffcf70)
                    player.activeBossBars().count() shouldBe 2
                }
                expect(0.0)
                val caught = start.beginCast().recordCatch()
                compass.refresh(caught, null)
                expect(180.0)
                player.teleport(at.clone().apply { yaw = 180f })
                compass.refresh(caught, null)
                expect(180.0)
                val fight = caught.placeCatch()
                compass.refresh(fight, at.clone().add(0.0, 0.0, -3.0))
                expect(180.0, "⚔")
                compass.refresh(fight, at.clone().add(-3.0, 0.0, 0.0))
                expect(90.0, "⚔")
                compass.refresh(fight, null)
                strip.name() shouldBe CompassStrip.render(180f, emptyList())
                val grounded = fight.damageCreature(1_000.0)
                compass.refresh(grounded, at)
                expect(180.0, "↓")
                val ready = grounded.pickUpCatch()
                ready.objective(player) shouldBe "collect-bait"
                compass.refresh(ready, trader)
                expect(-90.0)
                val bait = ready.claimBossBait()
                compass.refresh(bait, trader)
                expect(0.0)
                val trophy = bait.beginCast().recordCatch().placeCatch().damageCreature(1_000.0).pickUpCatch()
                compass.refresh(trophy, trader)
                expect(-90.0)
                val passage = trophy.handInTrophy()
                compass.refresh(passage, null)
                expect(180.0, "⚑")
                compass.refresh(passage.close(), null)
                player.activeBossBars().single() shouldBe other
            }
            player.activeBossBars().single() shouldBe other
        }
    }
})
