package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesRules
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.function.Consumer

class BuilderZombiesBenchTest : StringSpec({
    "all eight samples fit the reserved tiles and are reachable from one standing position" {
        val model = BuilderZombiesBenchModel
        model.samples.keys shouldBe ZombiesGear.entries.toSet()
        model.samples.keys.map { it.benchMaterial }.distinct().size shouldBe 8
        for (part in model.parts) {
            val b = part.box
            check(b.minX >= -2.5 && b.maxX <= 2.5 && b.minY >= 0 && b.maxY <= 3 && b.minZ >= -.5 && b.maxZ <= 1.5)
            part.pose.translation shouldBe b.min.toVector3f()
        }
        for ((gear, center) in model.centers) {
            for (x in listOf(0.0, center.x)) {
                val eye = Vector(x, 1.62, -2.4)
                val look = center.clone().subtract(eye)
                val hit = requireNotNull(model.pick(eye, look, 3.0))
                hit.gear shouldBe gear
                model.pick(eye, look, eye.distance(hit.point) - .001) shouldBe null
            }
        }
        val bounds = EventActionHudBounds(245, 3)
        val outer = model.labelPose(ZombiesGear.SMOKE, bounds)
        check(outer.translation.x > .7 && bounds.halfWidth * outer.scale.x + outer.translation.x <= 1.801)
        check(bounds.verticalRadius * outer.scale.y < .25)
        model.pick(Vector(0.0, 1.62, -2.0), Vector(0, 0, 1), 3.0) shouldBe null
        model.pick(Vector(0.0, 1.62, 1.0), Vector(0, 0, -1), 3.0) shouldBe null
    }

    "private recipes and fresh rays gate a single purchase, retirement invalidates every carrier" {
        MockBukkitTestRuntime.open().use { paper ->
            val root = Files.createTempDirectory("builder-zombies-bench-")
            try {
                Files.writeString(root.resolve("config.yml"), "locale:\n  use-client-locale: true\n")
                val settings = ArcEventsConfig.load(root)
                val locale = ArcEventsLocale(root) { settings }
                val plugin = paper.createSimplePlugin("ZombiesBenchTest")
                val world = mockk<World>()
                val anchor = Location(world, 74.5, 70.0, -14.5)
                val area = mockk<BuilderZombiesArea>()
                var clear = true
                every { area.point(74, 70, -15) } returns anchor
                every { area.clearLine(any(), any()) } answers { clear }
                every { world.isChunkLoaded(4, -1) } returns true
                val inputs = mutableListOf<Interaction>()
                every { world.spawn(any(), Interaction::class.java, any<Consumer<in Interaction>>()) } answers {
                    val input = mockk<Interaction>(relaxed = true)
                    every { input.isValid } returns true
                    thirdArg<Consumer<in Interaction>>().accept(input)
                    inputs += input
                    input
                }
                var aim = ZombiesGear.SMOKE
                val eye = anchor.clone().add(0.0, 1.62, -2.4)
                fun survivor(language: Locale): Player {
                    val player = mockk<Player>(relaxed = true)
                    every { player.uniqueId } returns UUID.randomUUID()
                    every { player.world } returns world
                    every { player.isOnline } returns true
                    every { player.locale() } returns language
                    every { player.getAttribute(any()) } returns null
                    every { player.location } answers { eye.clone().subtract(0.0, 1.62, 0.0) }
                    every { player.eyeLocation } answers {
                        val target = anchor.clone().add(BuilderZombiesBenchModel.centers.getValue(aim))
                        eye.clone().setDirection(target.toVector().subtract(eye.toVector()))
                    }
                    return player
                }
                val first = survivor(Locale.forLanguageTag("ru"))
                val second = survivor(Locale.US)
                val players = listOf(first, second)
                val director = ZombiesDirector(players.mapTo(mutableSetOf()) { it.uniqueId }, ZombiesRules(), 0, tunnel = true)
                val displays = mockk<PaperPacketDisplays>()
                val label1 = mockk<PacketTextDisplay>(relaxed = true)
                val label2 = mockk<PacketTextDisplay>(relaxed = true)
                val block = mockk<PacketBlockDisplay>(relaxed = true)
                every { displays.spawnText(any(), any()) } returnsMany listOf(label1, label2)
                every { displays.spawnBlock(any(), any()) } returns block
                val lines = mutableListOf<Component>()
                val plain = PlainTextComponentSerializer.plainText()
                every { label1.text(capture(lines)) } returns Unit
                var purchases = 0
                val bench = BuilderZombiesBench(plugin, area, displays, locale, director, { it in players },
                    { player, gear -> purchases++; director.buyGear(player.uniqueId, gear) }, { false }, { false })
                bench.tick(players, 0L)
                inputs.size shouldBe 4
                inputs.all(bench::owns) shouldBe true
                verify { label1.showTo(first); label2.showTo(second) }
                verify(exactly = 0) { label1.showTo(second); label2.showTo(first) }
                val locked = plain.serialize(lines.last())
                locked.contains("Нужен уровень 1") shouldBe true
                locked.contains("Не хватает 2") shouldBe true
                verify { label2.text(match { plain.serialize(it).contains("Requires level 1") }) }
                bench.click(first, 1L) shouldBe true
                purchases shouldBe 0
                director.grantSupplies(first.uniqueId, points = 500) shouldBe true
                aim = ZombiesGear.WIRE
                clear = false
                bench.click(first, 401L) shouldBe false
                clear = true
                bench.click(first, 402L) shouldBe true
                bench.click(first, 403L) shouldBe true
                bench.tick(players, 803L)
                bench.click(first, 803L) shouldBe true // Past the packet debounce, still showing the receipt.
                purchases shouldBe 1
                director.players.getValue(first.uniqueId).points shouldBe 500
                director.players.getValue(second.uniqueId).points shouldBe 500
                plain.serialize(lines.last()).contains("Получено") shouldBe true
                bench.tick(players, 1104L)
                plain.serialize(lines.last()).contains("Нужно 500") shouldBe true
                bench.click(first, 1104L) shouldBe true
                purchases shouldBe 2
                bench.forget(first.uniqueId)
                bench.click(first, 1500L) shouldBe false
                bench.click(second, 1500L) shouldBe true
                purchases shouldBe 3
                bench.close()
                bench.close()
                bench.click(second, 1900L) shouldBe false
                inputs.forEach { input ->
                    bench.owns(input) shouldBe false
                    verify(exactly = 1) { input.remove() }
                }
                verify(exactly = 1) { label1.remove(); label2.remove() }
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }
})
