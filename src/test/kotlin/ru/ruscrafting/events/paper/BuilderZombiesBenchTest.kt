package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Color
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
    "four samples rest on the worktop and can be picked from the same standing position" {
        val model = BuilderZombiesBenchModel
        model.samples.keys.toList() shouldBe listOf(ZombiesGear.WIRE, ZombiesGear.WALL, ZombiesGear.FRAG, ZombiesGear.TURRET)
        model.samples.keys.map { it.benchMaterial }.distinct().size shouldBe 4
        model.parts.maxOf { it.box.maxZ } shouldBe .75 // The rear edge meets the wall at Z -12.
        for ((i, part) in model.parts.withIndex()) {
            val b = part.box
            check(b.minX >= -2.5 && b.maxX <= 2.5 && b.minY >= 0 && b.maxY <= 1.625 && b.minZ >= -.5 && b.maxZ <= .75)
            part.pose.translation shouldBe b.min.toVector3f()
            model.parts.drop(i + 1).none { it.box.overlaps(b) } shouldBe true
        }
        for ((gear, center) in model.centers) {
            val sample = model.samples.getValue(gear)
            sample.minOf { it.box.minY } shouldBe model.SURFACE / 16.0
            val x0 = model.columns.getValue(gear) / 16.0
            for (part in sample) {
                val b = part.box
                check(b.minX >= x0 - .5 && b.maxX <= x0 + .5 && b.minZ >= -.5 && b.maxZ <= .5)
                check(b.maxY <= (model.SURFACE + model.SAMPLE_HEIGHT) / 16.0)
            }
            for (x in listOf(0.0, center.x)) {
                val eye = Vector(x, 1.62, -2.4)
                val look = center.clone().subtract(eye)
                val hit = requireNotNull(model.pick(eye, look, 3.0))
                hit.gear shouldBe gear
                eye.distance(hit.point).isFinite() shouldBe true
                model.pick(eye, look, eye.distance(hit.point) - .001) shouldBe null
            }
        }
        for (bounds in listOf(EventActionHudBounds(100, 2), EventActionHudBounds(245, 3))) {
            val scale = model.labelPose(bounds).scale
            check(bounds.halfWidth * scale.x <= .961 && bounds.verticalRadius * scale.y <= .241)
        }
        fun front(x: Double, y: Double) = model.pick(Vector(x, y, -2.4), Vector(0, 0, 1), 3.0)
        front(0.0, 1.2) shouldBe null // Gap between two samples, inside the native carriers.
        front(.5, .82) shouldBe null // Timber worktop.
        front(1.7, 1.22) shouldBe null // Air between the wire strands.
        front(-1.125, 1.38)?.gear shouldBe ZombiesGear.TURRET // Muzzle.
        model.pick(Vector(.5, 1.22, 1.0), Vector(0, 0, -1), 3.0) shouldBe null
    }

    "the bunker keeps its table while recipes, changes and input stay local to each survivor" {
        MockBukkitTestRuntime.open().use { paper ->
            val root = Files.createTempDirectory("builder-zombies-bench-")
            try {
                Files.writeString(root.resolve("config.yml"), "locale:\n  use-client-locale: true\n")
                val settings = ArcEventsConfig.load(root)
                val locale = ArcEventsLocale(root) { settings }
                val plugin = paper.createSimplePlugin("ZombiesBenchTest")
                val world = mockk<World>()
                val anchor = Location(world, 74.5, 70.0, -12.75)
                val area = mockk<BuilderZombiesArea>()
                var clear = true
                every { area.point(74, 70, -13) } answers { Location(world, 74.5, 70.0, -12.5) }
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
                var aim = ZombiesGear.FRAG
                var serverTick = 0
                val eye = anchor.clone().add(0.0, 1.62, -15.0)
                fun survivor(language: Locale): Player {
                    val player = mockk<Player>(relaxed = true)
                    every { player.uniqueId } returns UUID.randomUUID()
                    every { player.world } returns world
                    every { player.server.currentTick } answers { serverTick }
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
                director.grantSupplies(first.uniqueId, copper = 1, powder = 3) shouldBe true
                val displays = mockk<PaperPacketDisplays>()
                val label1 = mockk<PacketTextDisplay>(relaxed = true)
                val label2 = mockk<PacketTextDisplay>(relaxed = true)
                val block = mockk<PacketBlockDisplay>(relaxed = true)
                every { displays.spawnText(any(), any()) } returnsMany listOf(label1, label2)
                every { displays.spawnBlock(any(), any()) } returns block
                val lines = mutableListOf<Component>()
                val colors = mutableListOf<Color>()
                val glowing = mutableListOf<Boolean>()
                val plain = PlainTextComponentSerializer.plainText()
                every { label1.text(capture(lines)) } returns Unit
                every { block.glowColorOverride = capture(colors) } returns Unit
                every { block.isGlowing = capture(glowing) } returns Unit
                var purchases = 0
                var craftEnabled = false
                var visible = true
                val bench = BuilderZombiesBench(plugin, area, displays, locale, director, { craftEnabled },
                    { player, gear -> purchases++; director.buyGear(player.uniqueId, gear) }, { false }, { false },
                    { visible && it in players })
                fun click(player: Player, now: Long): Boolean {
                    serverTick = (now / 50).toInt()
                    return bench.click(player, now)
                }
                bench.tick(players, 0L)
                inputs.size shouldBe 4
                inputs.all(bench::owns) shouldBe true
                verify { block.showTo(first); block.showTo(second) }
                verify(exactly = 0) { displays.spawnText(any(), any()); area.clearLine(any(), any()) }
                glowing.size shouldBe 0
                eye.z = anchor.z - 39.0
                bench.tick(players, 20L)
                click(first, 22L) shouldBe false
                eye.z = anchor.z - 2.4
                bench.tick(players, 30L)
                click(first, 32L) shouldBe false
                craftEnabled = true
                bench.tick(players, 40L)
                verify { label1.showTo(first); label2.showTo(second) }
                verify(exactly = 0) { label1.showTo(second); label2.showTo(first) }
                plain.serialize(lines.single()) shouldBe "Осколочная граната\n\uE105 Медь 1 из 2\n\uE106 Порох 3 из 2"
                fun stockColor(node: Component, number: String): Int? =
                    if (node is TextComponent && node.content() == number) node.color()?.value()
                    else node.children().firstNotNullOfOrNull { stockColor(it, number) }
                stockColor(lines.single(), "1") shouldBe 0xFF8468
                stockColor(lines.single(), "3") shouldBe 0x8AE68F
                verify { label2.text(match { plain.serialize(it) == "Frag grenade\n\uE105 Copper 0 of 2\n\uE106 Gunpowder 0 of 2" }) }
                val initialColors = colors.size
                val initialToggles = glowing.size
                check(initialColors > 0 && initialToggles > 0)
                repeat(6) { bench.tick(players, 50L + it * 100) }
                colors.size shouldBe initialColors
                glowing.size shouldBe initialToggles
                verify(exactly = 1) { label1.lineWidth = any(); label1.transformation = any(); label1.showTo(first) }
                click(first, 700L) shouldBe true
                purchases shouldBe 0
                director.grantSupplies(first.uniqueId, points = 500) shouldBe true
                bench.tick(players, 800L)
                lines.size shouldBe 1 // Neither the failed click nor unrelated points change this recipe.
                director.grantSupplies(first.uniqueId, copper = 1) shouldBe true
                click(first, 999L) shouldBe true // A denied sample still has a 300 ms retry delay.
                purchases shouldBe 0
                aim = ZombiesGear.WIRE
                clear = false
                click(first, 1101L) shouldBe false
                clear = true
                click(first, 1102L) shouldBe true
                click(first, 1103L) shouldBe true
                aim = ZombiesGear.FRAG
                click(first, 1104L) shouldBe true // A second event in the same tick cannot craft another sample.
                purchases shouldBe 1
                click(first, 1312L) shouldBe true // A separate gesture 210 ms after the wire.
                purchases shouldBe 2
                director.players.getValue(first.uniqueId).copper shouldBe 0
                director.players.getValue(first.uniqueId).powder shouldBe 1
                aim = ZombiesGear.WIRE
                bench.tick(players, 1503L)
                click(first, 1701L) shouldBe true // Changing targets does not reset the wire cooldown.
                purchases shouldBe 2
                director.players.getValue(first.uniqueId).points shouldBe 500
                director.players.getValue(second.uniqueId).points shouldBe 500
                plain.serialize(lines.last()) shouldBe "Колючая проволока\n\uE101 Очки 500 из 500"
                click(first, 1702L) shouldBe true
                purchases shouldBe 3
                plain.serialize(lines.last()) shouldBe "Колючая проволока\n\uE101 Очки 0 из 500"
                aim = ZombiesGear.TURRET
                bench.tick(players, 1800L)
                plain.serialize(lines.last()) shouldBe "Турель\n\uE107 Железо 0 из 4"
                director.grantSupplies(first.uniqueId, iron = 4) shouldBe true
                bench.tick(players, 2000L)
                plain.serialize(lines.last()) shouldBe "Турель\n\uE107 Железо 4 из 4"
                click(first, 2010L) shouldBe true
                director.players.getValue(first.uniqueId).iron shouldBe 0
                purchases shouldBe 4
                eye.z = anchor.z - 15
                repeat(3) { bench.tick(players, 2050L + it * 100) }
                click(first, 2300L) shouldBe false
                val firstId = first.uniqueId
                val secondId = second.uniqueId
                verify(exactly = 1) { label1.hideFrom(firstId); label2.hideFrom(secondId) }
                verify(exactly = 0) { block.remove(); block.hideFrom(any<UUID>()); label1.remove() }
                eye.z = anchor.z - 2.4
                aim = ZombiesGear.WALL
                bench.tick(players, 2350L)
                plain.serialize(lines.last()) shouldBe "Баррикада\n\uE101 Очки 0 из 800"
                visible = false
                click(second, 2400L) shouldBe false
                visible = true
                bench.forget(first.uniqueId)
                aim = ZombiesGear.WIRE
                click(first, 2500L) shouldBe false
                click(second, 2500L) shouldBe true
                purchases shouldBe 5
                director.grantSupplies(second.uniqueId, copper = 2, powder = 2) shouldBe true
                aim = ZombiesGear.FRAG
                click(second, 2550L) shouldBe true // A different sample is ready on the next server tick.
                purchases shouldBe 6
                bench.close()
                bench.close()
                click(second, 2900L) shouldBe false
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
