package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.api.ArcSidebarFrame
import ru.arc.paper.api.ArcSidebarHandle
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesOffer
import ru.ruscrafting.events.domain.ZombiesRules
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class BuilderZombiesSidebarTest : StringSpec({
    "guests and admins see just their current action and no commands once the match starts" {
        withBuilderSidebar {
            for (language in listOf(Locale.forLanguageTag("ru"), Locale.US)) {
                every { player.locale() } returns language
                val ru = language.language == "ru"
                every { player.hasPermission("arcevents.admin") } returns false
                update()
                title() shouldBe if (ru) "Зомби" else "Zombies"
                rows().size shouldBe 2
                rows().last() shouldBe "/events zombies ready"
                every { player.hasPermission("arcevents.admin") } returns true
                update()
                rows().size shouldBe 2
                rows().last() shouldBe "/events admin zombies start easy"
                update(ready = true)
                rows().last() shouldBe "/events zombies ready"
                val match = ZombiesDirector(setOf(id), ZombiesRules.forDifficulty(ZombiesDifficulty.EASY), 0L, tunnel = true)
                match.grantSupplies(id, copper = 14, powder = 9, iron = 7, points = 2000) shouldBe true
                update(match)
                title() shouldBe if (ru) "Зомби  Легко" else "Zombies  Easy"
                rows().first() shouldBe if (ru) "\uE101 Очки 2500" else "\uE101 Points 2500"
                rows().take(4).map { it.substringAfterLast(' ') } shouldBe listOf("2500", "14", "9", "7")
                rows().take(4).map { it.first() } shouldBe listOf('\uE101', '\uE105', '\uE106', '\uE107')
                rows().last().endsWith(" 1") shouldBe true
                rows().any { "/" in it || "·" in it || "admin" in it } shouldBe false
                frames.last().hiddenNameEntries shouldBe emptySet()
                rows().none { "%" in it } shouldBe true
                match.reachCourtyard(20L) shouldBe true
                match.buy(id, ZombiesOffer.POWER) shouldBe true
                update(match)
                rows().dropLast(1).last() shouldBe if (ru) "Урон +35%" else "Damage +35%"
                rows().first().endsWith(" 1500") shouldBe true
                match.down(id, 50L) shouldBe true
                update(match)
                rows().last().endsWith(" 0") shouldBe true
            }
        }
    }

    "the current roster alone supplies the counters, and identical snapshots do not republish" {
        withBuilderSidebar {
            val ally = UUID.randomUUID()
            val match = ZombiesDirector(setOf(id, ally), ZombiesRules.forDifficulty(ZombiesDifficulty.HARD), 0L, tunnel = true)
            repeat(8) { update(match) }
            frames.size shouldBe 1
            rows().last().endsWith(" 2/2") shouldBe true
            match.grantSupplies(ally, copper = 100) shouldBe true
            update(match)
            frames.size shouldBe 1
            match.down(ally, 100L) shouldBe true
            update(match)
            frames.size shouldBe 2
            rows().last().endsWith(" 1/2") shouldBe true
            match.grantSupplies(id, copper = 2) shouldBe true
            update(match)
            rows()[1].endsWith(" 2") shouldBe true
            frames.size shouldBe 3
            locale.apply(locale.prepare())
            update(match)
            frames.size shouldBe 4
            match.disconnect(id)
            repeat(2) { update(match) }
            verify(exactly = 1) { handle.hide(id) }
            update()
            frames.size shouldBe 5
            guide.update(player, ready = true, playing = true, director = null)
            verify(exactly = 2) { handle.hide(id) }
            guide.update(player, ready = false, playing = true, director = ZombiesDirector(setOf(ally), match.rules, 0L))
            frames.size shouldBe 5
        }
    }

    "the wave strip shows the current wave and remaining enemies without repeating sidebar data" {
        withBuilderSidebar {
            for (language in listOf(Locale.forLanguageTag("ru"), Locale.US)) {
                every { player.locale() } returns language
                val values = ZombiesHudIcons.waveValues + mapOf(
                    "wave" to locale.text(3), "total" to locale.text(15), "remaining" to locale.text(17))
                for (key in listOf("zombies.outpost.wave", "zombies.hud-wave")) {
                    val text = plain.serialize(locale.render(key, player, values))
                    text shouldBe if (language.language == "ru") "\uE100 Волна 3/15  \uE102 17" else "\uE100 Wave 3/15  \uE102 17"
                }
            }
        }
        for (glyph in listOf(ZombiesHudIcons.points, ZombiesHudIcons.copper, ZombiesHudIcons.iron,
            ZombiesHudIcons.powder, ZombiesHudIcons.wave, ZombiesHudIcons.enemy, ZombiesHudIcons.magazine,
            ZombiesHudIcons.reserve, ZombiesHudIcons.left, ZombiesHudIcons.right, ZombiesHudIcons.reload, ZombiesHudIcons.shift)) {
            glyph.color()?.value() shouldBe 0xFFFFFF
            glyph.shadowColor() shouldBe ShadowColor.none()
            glyph.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            glyph.decoration(TextDecoration.BOLD) shouldBe TextDecoration.State.FALSE
            val point = PlainTextComponentSerializer.plainText().serialize(glyph).codePointAt(0)
            glyph.font()?.asString() shouldBe if (point in 0xE100..0xE107) "arc:zombies_hud" else "minecraft:default"
        }
    }
})

private class BuilderSidebarFixture(val locale: ArcEventsLocale) {
    val id = UUID.randomUUID()
    val player = mockk<Player> {
        every { uniqueId } returns id
        every { locale() } returns Locale.forLanguageTag("ru")
        every { hasPermission("arcevents.admin") } returns false
    }
    val frames = mutableListOf<ArcSidebarFrame>()
    val handle = mockk<ArcSidebarHandle>(relaxed = true) {
        every { show(player, capture(frames)) } returns Unit
    }
    val guide = BuilderZombiesSidebar(handle, locale)
    val plain = PlainTextComponentSerializer.plainText()
    fun update(match: ZombiesDirector? = null, ready: Boolean = false) =
        guide.update(player, ready = ready, playing = match != null, director = match)
    fun rows() = frames.last().rows.map(plain::serialize)
    fun title() = plain.serialize(frames.last().title)
}

private fun withBuilderSidebar(test: BuilderSidebarFixture.() -> Unit) {
    val root = Files.createTempDirectory("builder-zombies-sidebar-")
    try {
        Files.writeString(root.resolve("config.yml"), "locale:\n  use-client-locale: true\n")
        val settings = ArcEventsConfig.load(root)
        BuilderSidebarFixture(ArcEventsLocale(root) { settings }).test()
    } finally {
        root.toFile().deleteRecursively()
    }
}
