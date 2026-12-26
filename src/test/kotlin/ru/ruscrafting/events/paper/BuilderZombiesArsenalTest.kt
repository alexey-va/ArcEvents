package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesOffer
import ru.ruscrafting.events.domain.ZombiesRules
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.function.Consumer

class BuilderZombiesArsenalTest : StringSpec({
    "south-facing case and anvil fit the alcove, with distinct rays and an empty seam" {
        val model = BuilderZombiesArsenalModel
        val parts = model.cabinet + model.anvil
        parts.minOf { it.bounds.minZ } shouldBe -.5
        for ((i, part) in parts.withIndex()) {
            val b = part.bounds
            check(b.minX >= -2.5 && b.maxX <= 1.5 && b.minY >= 0 && b.maxY < 3 && b.maxZ < 1.5)
            parts.drop(i + 1).none { it.bounds.overlaps(b) } shouldBe true
            part.pose.translation shouldBe b.min.toVector3f()
        }
        val eye = Vector(-.5, 1.62, 2.45)
        for ((offer, center) in model.centers) {
            val direction = center.clone().subtract(eye)
            val hit = requireNotNull(model.pick(eye, direction, 3.0))
            hit.offer shouldBe offer
            model.pick(eye, direction, eye.distance(hit.point) - .001) shouldBe null
        }
        model.pick(Vector(.125, 1.62, 2.5), Vector(0, 0, -1), 3.0) shouldBe null
        model.pick(Vector(-1.0, 1.62, -1.0), Vector(0, 0, 1), 3.0) shouldBe null
    }

    "even the longest barrel projects inside the two lights through the whole lift" {
        val model = BuilderZombiesArsenalModel
        val (left, right) = model.cabinet.filter { it.material == Material.OCHRE_FROGLIGHT }
            .map { it.bounds }.sortedBy { it.minX }
        val lining = model.cabinet.single { it.material == Material.LIGHT_GRAY_WOOL }.bounds
        // Outward-rounded X/Z bounds of the eight FIXED meshes after the native Y180 rotation.
        val extents = mapOf(
            FirearmId.G36 to doubleArrayOf(-1.713, 1.833, .049, .317),
            FirearmId.AEK_971 to doubleArrayOf(-2.066, 1.873, -.089, .247),
            FirearmId.RPL_20 to doubleArrayOf(-1.752, 1.511, -.172, .399),
            FirearmId.VEPR_12 to doubleArrayOf(-2.159, 1.775, -.093, .170),
            FirearmId.M1_GARAND to doubleArrayOf(-2.133, 1.760, -.131, .185),
            FirearmId.VSS_VINTOREZ to doubleArrayOf(-2.396, 1.710, -.105, .240),
            FirearmId.MCMILLAN to doubleArrayOf(-2.087, 1.965, -.388, .798),
            FirearmId.DOUBLE_BARREL to doubleArrayOf(-1.954, 2.112, .045, .231),
        )
        extents.keys shouldBe ZombiesDirector.MYSTERY_WEAPONS.toSet()
        for (lift in listOf(0f, .125f)) {
            val pose = model.gunPose(lift)
            for ((id, limits) in extents) {
                val (minX, maxX, minZ, maxZ) = limits
                val x = model.gun.x + pose.translation.x
                val z = model.gun.z + pose.translation.z
                check(z + minZ * pose.scale.z > lining.maxZ) { "$id touches the case lining" }
                // Check against the lining edge, including the visible inside faces of both uprights.
                for (eye in listOf(Vector(-.5, 1.62, 3.02), Vector(-.97, 1.62, 2.52), Vector(-1.5, 1.62, 2.38))) {
                    val depth = eye.z - z - maxZ * pose.scale.z
                    fun projected(edge: Double) = eye.x + (x + edge * pose.scale.x - eye.x) * (eye.z - lining.maxZ) / depth
                    check(projected(minX) > left.maxX + .03 && projected(maxX) < right.minX - .03) {
                        "$id crosses the illuminated frame from $eye at lift $lift"
                    }
                }
            }
        }
    }

    "private rolls equip once and respect replacement, cancellation, phase, prices and retirement" {
        MockBukkitTestRuntime.open().use { paper ->
            val root = Files.createTempDirectory("builder-zombies-arsenal-")
            try {
                Files.writeString(root.resolve("config.yml"), buildString {
                    appendLine("locale:\n  use-client-locale: true")
                    appendLine("weapons:\n  visuals:")
                    ZombiesDirector.MYSTERY_WEAPONS.forEachIndexed { index, id ->
                        appendLine("    ${id.name.lowercase()}: {material: PAPER, custom-model-data: ${3000 + index}}")
                    }
                })
                val settings = ArcEventsConfig.load(root)
                val locale = ArcEventsLocale(root) { settings }
                val plugin = paper.createSimplePlugin("ZombiesArsenalTest")
                val guns = TttFirearms(plugin, locale) { settings }
                val match = UUID.randomUUID()
                val world = mockk<World>()
                var worldName = "builder_flat"
                every { world.name } answers { worldName }
                every { world.isChunkLoaded(4, -4) } returns true
                val anchor = Location(world, 74.5, 70.0, -50.5)
                val area = mockk<BuilderZombiesArea>()
                var clear = true
                every { area.point(74, 70, -51) } returns anchor
                every { area.clearLine(any(), any()) } answers { clear }
                val inputs = mutableListOf<Interaction>()
                every { world.spawn(any(), Interaction::class.java, any<Consumer<in Interaction>>()) } answers {
                    val input = mockk<Interaction>(relaxed = true)
                    every { input.isValid } returns true
                    thirdArg<Consumer<in Interaction>>().accept(input)
                    inputs += input
                    input
                }
                var aim = ZombiesOffer.MYSTERY
                var serverTick = 0
                val eye = anchor.clone().add(-.5, 1.62, 2.45)
                fun survivor(language: Locale, name: String): Player {
                    val player = mockk<Player>(relaxed = true)
                    val inventory = paper.addPlayer(name).inventory
                    every { player.inventory } returns inventory
                    every { player.uniqueId } returns UUID.randomUUID()
                    every { player.world } returns world
                    every { player.server.currentTick } answers { serverTick }
                    every { player.isOnline } returns true
                    every { player.locale() } returns language
                    every { player.getAttribute(any()) } returns null
                    every { player.location } answers { eye.clone().subtract(0.0, 1.62, 0.0) }
                    every { player.eyeLocation } answers {
                        val target = anchor.clone().add(BuilderZombiesArsenalModel.centers.getValue(aim))
                        eye.clone().setDirection(target.toVector().subtract(eye.toVector()))
                    }
                    inventory.setItem(0, guns.firearmItem(FirearmId.FIVE_SEVEN, player, match.toString()))
                    return player
                }
                val first = survivor(Locale.forLanguageTag("ru"), "First")
                val second = survivor(Locale.US, "Second")
                val players = listOf(first, second)
                val id = first.uniqueId
                val other = second.uniqueId
                val director = ZombiesDirector(setOf(id, other), ZombiesRules(), 0, tunnel = true)
                val displays = mockk<PaperPacketDisplays>()
                val labels = mutableListOf<PacketTextDisplay>()
                val cards = mutableListOf<PacketItemDisplay>()
                val lines = mutableListOf<MutableList<Component>>()
                val preview = mutableListOf<ItemStack>()
                every { displays.spawnText(any(), any()) } answers {
                    val texts = mutableListOf<Component>()
                    lines += texts
                    mockk<PacketTextDisplay>(relaxed = true).also { sign ->
                        every { sign.text(capture(texts)) } returns Unit
                        labels += sign
                    }
                }
                every { displays.spawnItem(any(), any()) } answers {
                    mockk<PacketItemDisplay>(relaxed = true).also { gun ->
                        every { gun.isValid } returns true
                        if (cards.isEmpty()) every { gun.itemStack = capture(preview) } returns Unit
                        cards += gun
                    }
                }
                every { displays.spawnBlock(any(), any()) } returns mockk<PacketBlockDisplay>(relaxed = true)
                val delivered = mutableListOf<Pair<UUID, FirearmId>>()
                var failDelivery = false
                val arsenal = BuilderZombiesArsenal(plugin, area, displays, locale, director, guns, match,
                    { it in players }, { player, weapon, item ->
                        check(!failDelivery) { "Injected inventory failure" }
                        guns.state(item)?.matchId shouldBe match.toString()
                        guns.state(item)?.id shouldBe weapon
                        player.inventory.setItem(0, item)
                        delivered += player.uniqueId to weapon
                    }, { false })
                fun label(index: Int) = PlainTextComponentSerializer.plainText().serialize(lines[index].last())
                fun balance() = director.players.getValue(id).points
                fun click(player: Player, now: Long): Boolean {
                    serverTick = (now / 50).toInt()
                    return arsenal.click(player, now)
                }
                fun update(viewers: List<Player>, now: Long) {
                    serverTick = (now / 50).toInt()
                    arsenal.tick(viewers, now)
                }
                update(players, 0)
                inputs.isEmpty() shouldBe true
                click(first, 1) shouldBe false
                director.reachCourtyard(2) shouldBe true
                worldName = "arena"
                update(players, 3)
                inputs.isEmpty() shouldBe true
                worldName = "builder_flat"
                update(players, 4)
                inputs.size shouldBe 3
                inputs.all(arsenal::owns) shouldBe true
                verify { cards[0].showTo(first); cards[1].showTo(second) }
                verify(exactly = 0) { cards[0].showTo(second); cards[1].showTo(first); labels[0].showTo(second) }
                label(0) shouldBe "Оружейный кейс\n\uE101 650"
                label(3) shouldBe "Damage +35%\n\uE101 1000"
                click(first, 10) shouldBe true
                balance() shouldBe 500
                director.grantSupplies(id, points = 10_000) shouldBe true
                director.grantSupplies(other, points = 1_000) shouldBe true
                clear = false
                click(first, 700) shouldBe false
                clear = true
                click(first, 701) shouldBe true
                val winner = requireNotNull(director.reservedMystery(id))
                click(first, 702) shouldBe true
                click(second, 703) shouldBe true
                arsenal.forget(other)
                director.reservedMystery(other) shouldBe null
                director.players.getValue(other).points shouldBe 850 // Quit consumes only the owner's roll.
                for (offset in listOf(100L, 300L, 500L, 700L, 1000L, 1400L, BuilderZombiesArsenal.ROLL_MS - 1)) {
                    update(listOf(first), 701 + offset)
                }
                val shownModels = preview.map { it.itemMeta.customModelDataComponent.floats.single().toInt() }
                shownModels.distinct().size shouldBe 7
                shownModels.last() shouldBe settings.weapons.visual(winner).customModelData
                preview.all { guns.state(it) == null && !it.itemMeta.hasLore() } shouldBe true
                delivered.isEmpty() shouldBe true
                balance() shouldBe 9850
                update(listOf(first), 701 + BuilderZombiesArsenal.ROLL_MS)
                click(first, 2601) shouldBe true
                delivered shouldBe listOf(id to winner)
                director.players.getValue(id).weapon shouldBe winner
                director.reservedMystery(id) shouldBe null
                aim = ZombiesOffer.POWER
                click(first, 2602) shouldBe true // Same server tick as delivery.
                director.players.getValue(id).power shouldBe 0
                click(first, 2811) shouldBe true // The first anvil click 210 ms after delivery.
                director.players.getValue(id).power shouldBe 1
                balance() shouldBe 8850
                click(first, 2890) shouldBe true
                director.players.getValue(id).power shouldBe 1
                aim = ZombiesOffer.MYSTERY
                click(first, 2950) shouldBe true // Changing targets does not clear the case debounce.
                director.reservedMystery(id) shouldBe null
                click(first, 3400) shouldBe true
                check(director.reservedMystery(id) != winner)
                val changed = ZombiesDirector.MYSTERY_WEAPONS.first { it != winner }
                director.acceptAirdrop(id, false, changed) shouldBe true
                first.inventory.setItem(0, guns.firearmItem(changed, first, match.toString()))
                update(listOf(first), 5400)
                balance() shouldBe 8850
                director.players.getValue(id).weapon shouldBe changed
                delivered.size shouldBe 1
                click(first, 6000) shouldBe true
                director.cancelMystery(id, refund = true) shouldBe true
                update(listOf(first), 8000)
                balance() shouldBe 8850
                delivered.size shouldBe 1
                click(first, 9_000) shouldBe true
                first.inventory.setItem(0, guns.firearmItem(changed, first, "another-match"))
                update(listOf(first), 11_000)
                balance() shouldBe 8850
                delivered.size shouldBe 1
                guns.state(first.inventory.getItem(0))?.matchId shouldBe "another-match"
                first.inventory.setItem(0, guns.firearmItem(changed, first, match.toString()))

                aim = ZombiesOffer.POWER
                director.tick(30_000)
                for (i in 2..3) {
                    label(1) shouldBe "Урон +35%\n\uE101 ${i * 1000}"
                    val now = 30_000L + i * 1000
                    click(first, now) shouldBe true
                    click(first, now + 1) shouldBe true
                    director.players.getValue(id).power shouldBe i
                }
                label(1) shouldBe "Урон +105%"
                click(first, 34_000) shouldBe true
                balance() shouldBe 3850
                aim = ZombiesOffer.MYSTERY
                failDelivery = true
                click(first, 35_000) shouldBe true
                update(listOf(first), 37_000)
                balance() shouldBe 3850
                delivered.size shouldBe 1
                director.reservedMystery(id) shouldBe null
                failDelivery = false
                update(listOf(first), 37_100)
                click(first, 37_200) shouldBe true
                balance() shouldBe 3200
                arsenal.close()
                arsenal.close()
                balance() shouldBe 3850
                director.reservedMystery(id) shouldBe null
                click(first, 41_000) shouldBe false
                inputs.forEach { input ->
                    arsenal.owns(input) shouldBe false
                    verify(exactly = 1) { input.remove() }
                }
                (cards + labels).forEach { handle -> verify(exactly = 1) { handle.remove() } }
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }
})
