package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDifficulty
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesRules
import java.nio.file.Files
import java.util.Locale
import java.util.UUID

class ZombiesSupplyDialogTest : StringSpec({
    "the field kit replaces an installed turret's purchase action with localized progress and the final level" {
        val root = Files.createTempDirectory("zombies-supply-")
        try {
            Files.writeString(root.resolve("config.yml"), "locale:\n  default: ru\n  use-client-locale: true\n")
            val settings = ArcEventsConfig.load(root)
            val locale = ArcEventsLocale(root) { settings }
            val player = mockk<Player>(relaxed = true)
            val id = UUID.randomUUID()
            every { player.uniqueId } returns id
            val director = ZombiesDirector(setOf(id), ZombiesRules.forDifficulty(ZombiesDifficulty.EASY), 0)
            director.grantSupplies(id, iron = 8, points = 3000) shouldBe true
            repeat(2) { director.buyGear(id, ZombiesGear.BENCH) shouldBe true }
            val game = mockk<ZombiesAdventure>()
            every { game.director } returns director
            every { game.canOpenFieldKit(player) } returns true
            val service = mockk<ArcEventsService>()
            every { service.zombiesAdventure(player) } returns game
            val runtime = mockk<PaperDialogRuntime>()
            val screen = slot<PaperDialogScreen>()
            every { runtime.openInFlow(player, capture(screen), any(), any(), any()) } returns Unit
            val menu = ZombiesSupplyDialog(runtime, service, locale)
            val plain = PlainTextComponentSerializer.plainText()
            fun open(progress: TurretProgress?): String {
                every { game.turretProgress(player) } returns progress
                menu.openFieldKit(player)
                screen.captured.buttons.any { it.id.value == "turret" } shouldBe (progress == null)
                return plain.serialize(screen.captured.body.single().text)
            }
            for (language in listOf(Locale.forLanguageTag("ru"), Locale.US)) {
                every { player.locale() } returns language
                open(null)
                val first = open(TurretProgress(TurretLevel.I, 1))
                first.contains("1/2") shouldBe true
                first.contains("1800") shouldBe true
                val second = open(TurretProgress(TurretLevel.II, 3))
                second.contains("3/5") shouldBe true
                second.contains("1600") shouldBe true
                val last = open(TurretProgress(TurretLevel.III, 6))
                last.contains("III") shouldBe true
                last.contains("1400") shouldBe true
                last.contains("6/") shouldBe false
                listOf(first, second, last).any { it.contains("zombies.field.") || it.contains("<level>") } shouldBe false
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
})
