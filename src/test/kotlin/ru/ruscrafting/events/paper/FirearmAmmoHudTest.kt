package ru.ruscrafting.events.paper

import com.google.gson.GsonBuilder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.FluidCollisionMode
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.plugin.Plugin
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.staffspells.api.QuestGuidanceHudService
import ru.ruscrafting.events.domain.TttFirearmCatalog
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class FirearmAmmoHudTest : StringSpec({
    "an empty world gun names the required ammunition in both compact HUD locales" {
        for (language in listOf("ru", "en")) {
            val localized = ammoHudLocale(language)
            val hints = AmmoBox.entries.map { box ->
                val hud = firearmAmmoHudText(FirearmAmmoHudState(0, 1, 0, ammoBox = box), localized)
                (eventActionHudBounds(hud, ammunition = true).pixelWidth <= 164) shouldBe true
                plainAmmoHud(hud).lines().last().also { it.isNotBlank() shouldBe true }
            }
            hints.toSet().size shouldBe 3
        }
    }

    "all magazines show two compact localized rows with exact counters and no per-round text" {
        for (language in listOf("ru", "en")) {
            val localized = ammoHudLocale(language)
            val capacities = TttFirearmCatalog.specs.values.map { it.magazineSize }.toSet() + 64
            for (capacity in capacities) for (loaded in 0..capacity) {
                val text = firearmAmmoHudText(FirearmAmmoHudState(loaded, capacity, 2304), localized)
                val lines = plainAmmoHud(text).lines()
                lines.size shouldBe 2
                lines.first().startsWith("\uE103 $loaded/$capacity  \uE104 2304") shouldBe true
                lines.first().contains("\uE5B5") shouldBe (loaded < capacity)
                lines.last() shouldBe if (language == "ru") "🂠 Огонь  🂡 Прицел" else "🂠 Fire  🂡 Aim"
                listOf("|", "·", "ЛКМ", "ПКМ", "LMB", "RMB", "Shift").none(plainAmmoHud(text)::contains) shouldBe true
                text.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                val bounds = eventActionHudBounds(text, ammunition = true)
                bounds.lineCount shouldBe 2
                (bounds.pixelWidth <= 164) shouldBe true
            }
        }
    }

    "depleted ammunition, an absent reserve and unlimited creative ammunition stay distinct" {
        val local = ammoHudLocale("ru")
        val low = firearmAmmoHudText(FirearmAmmoHudState(2, 48, burstSize = 3), local)
        plainAmmoHud(low) shouldBe "\uE103 2/48  \uE5B5 Зарядить\n🂠 Огонь  ×3  🂡 Прицел"
        val empty = plainAmmoHud(firearmAmmoHudText(FirearmAmmoHudState(0, 48, 0), local))
        empty shouldBe "\uE103 0/48  \uE104 0\nНет патронов"
        val creative = plainAmmoHud(firearmAmmoHudText(FirearmAmmoHudState(0, 48, 0, creative = true), local))
        creative shouldBe "\uE103 ∞ Без расхода\n🂠 Огонь  🂡 Прицел"
        shouldThrow<IllegalArgumentException> { FirearmAmmoHudState(65, 64) }
        shouldThrow<IllegalArgumentException> { FirearmAmmoHudState(0, 0) }
        shouldThrow<IllegalArgumentException> { FirearmAmmoHudState(0, 65) }
        shouldThrow<IllegalArgumentException> { FirearmAmmoHudState(0, 48, -1) }
        shouldThrow<IllegalArgumentException> { FirearmAmmoHudState(0, 48, zoom = Float.NaN) }
    }

    "a reload replaces the controls with a single quiet fixed-width progress strip" {
        for (language in listOf("ru", "en")) for (creative in listOf(false, true)) {
            val local = ammoHudLocale(language)
            val state = FirearmAmmoHudState(7, 64, 2304, creative, reloading = true, burstSize = 64)
            val widths = (0..8).map { step ->
                val text = firearmAmmoHudText(state.copy(reloadProgress = step / 8.0), local)
                val lines = plainAmmoHud(text).lines()
                lines.size shouldBe 2
                lines.last() shouldBe "■".repeat(8)
                if (!creative) lines.first() shouldBe "\uE103 7/64  \uE104 2304"
                text.children().filter { it.color() == TextColor.color(0xFFD080) }
                    .sumOf { plainAmmoHud(it).length } shouldBe step
                eventActionHudBounds(text, ammunition = true).pixelWidth
            }
            (widths.distinct().single() <= 155) shouldBe true
            plainAmmoHud(firearmAmmoHudText(state, local)).lines().last() shouldBe "■".repeat(8)
        }
    }

    "steady counters, scope motion and sub-step reload motion do not parse locale templates" {
        val f = AmmoHudFixture()
        f.hud.use { hud ->
            hud.refresh(f.player)
            val initial = f.rendered
            (initial > 0) shouldBe true
            f.state = f.state!!.copy(zoom = 3f)
            repeat(5) { hud.refresh(f.player) }
            f.rendered shouldBe initial
            verify(exactly = 0) { f.parts.single().text(any()) }
            f.state = f.state!!.copy(reloading = true, reloadProgress = .25)
            hud.refresh(f.player)
            val reload = f.rendered
            f.state = f.state!!.copy(reloadProgress = .36)
            hud.refresh(f.player)
            f.rendered shouldBe reload
            f.state = f.state!!.copy(reloadProgress = .375)
            hud.refresh(f.player)
            (f.rendered > reload) shouldBe true
            verify(exactly = 2) { f.parts.single().text(any()) }
            val changed = f.rendered
            f.generation = Any()
            hud.refresh(f.player)
            (f.rendered > changed) shouldBe true
            val reloaded = f.rendered
            f.language = java.util.Locale.US
            hud.refresh(f.player)
            (f.rendered > reloaded) shouldBe true
            verify(exactly = 2) { f.parts.single().text(any()) }
        }
    }

    "shots reuse one owner-only native passenger without movement teleports or unchanged metadata" {
        val f = AmmoHudFixture()
        f.hud.use { hud ->
            hud.tick(listOf(f.player))
            repeat(3) { hud.tick(listOf(f.player)) }
            f.parts.size shouldBe 1
            val part = f.parts.single()
            verify(exactly = 1) { part.isVisibleByDefault = false; part.showTo(f.player); part.attachTo(f.player) }
            verify { part.billboard = Display.Billboard.CENTER; part.teleportDuration = 0 }
            verify(exactly = 1) { part.transformation = any() }
            verify(exactly = 0) { part.text(any()) }
            f.state = f.state!!.copy(loaded = 47)
            hud.refresh(f.player)
            hud.refresh(f.player)
            verify(exactly = 1) { part.text(any()) }
            f.position = Location(f.world, 28.0, 72.0, -32.0, 143f, -67f)
            hud.refresh(f.player)
            f.parts.size shouldBe 1
            verify(exactly = 0) { part.teleport(any()); part.isVisibleByDefault = true; f.player.inventory }
        }
        verify(exactly = 1) { f.parts.single().remove() }
        verify(exactly = 0) { f.displays.close(); f.displays.closeAsync() }
    }

    "the visible item card takes quest priority, renews its lease and releases it on every exit" {
        val f = AmmoHudFixture()
        val id = f.player.uniqueId
        val guidance = mockk<QuestGuidanceHudService>(relaxed = true)
        f.guidance = guidance
        f.state = f.state!!.copy(creative = true)
        f.hud.use { hud ->
            hud.tick(listOf(f.player))
            val first = f.parts.single()
            verifyOrder { guidance.setSuppressed(f.plugin, id, "event-action-hud", true); first.showTo(f.player) }
            f.nanos += 999_000_000L
            hud.tick(listOf(f.player))
            verify(exactly = 1) { guidance.setSuppressed(f.plugin, id, "event-action-hud", true) }
            f.nanos += 1_000_000L
            hud.tick(listOf(f.player))
            verify(exactly = 2) { guidance.setSuppressed(f.plugin, id, "event-action-hud", true) }
            f.state = null
            hud.tick(listOf(f.player))
            verifyOrder { first.remove(); guidance.setSuppressed(f.plugin, id, "event-action-hud", false) }
            f.state = FirearmAmmoHudState(2, 5)
            hud.tick(listOf(f.player))
            hud.clear(id) // Teleport clears immediately even when the item stays selected.
            verify(exactly = 2) { guidance.setSuppressed(f.plugin, id, "event-action-hud", false) }
            hud.tick(listOf(f.player))
        }
        verify(exactly = 3) { guidance.setSuppressed(f.plugin, id, "event-action-hud", false) }
    }

    "a missing or reloaded optional quest provider leaves the item card usable" {
        val f = AmmoHudFixture()
        val id = f.player.uniqueId
        val guidance = mockk<QuestGuidanceHudService>(relaxed = true)
        f.hud.use { hud ->
            hud.tick(listOf(f.player))
            val card = f.parts.single()
            verify(exactly = 1) { card.showTo(f.player) }
            f.guidance = guidance
            f.nanos += 1_000_000_000L
            hud.tick(listOf(f.player))
            verify(exactly = 1) { guidance.setSuppressed(f.plugin, id, "event-action-hud", true) }
            f.guidance = null
            f.state = f.state!!.copy(loaded = 4)
            f.nanos += 1_000_000_000L
            hud.tick(listOf(f.player))
            f.parts.single() shouldBe card
            verify(exactly = 1) { card.text(any()) }
        }
    }

    "no gun death spectator offline world change and explicit teleport cleanup retire the private card" {
        for (exit in listOf<(AmmoHudFixture) -> Unit>(
            { it.state = null }, { it.dead = true }, { it.mode = GameMode.SPECTATOR }, { it.online = false },
        )) {
            val f = AmmoHudFixture()
            f.hud.refresh(f.player)
            exit(f)
            f.hud.tick(listOf(f.player))
            f.hud.close()
            verify(exactly = 1) { f.parts.single().remove() }
        }
        val f = AmmoHudFixture()
        f.hud.refresh(f.player)
        f.world = ammoHudWorld()
        f.hud.refresh(f.player)
        f.parts.size shouldBe 2
        verify(exactly = 1) { f.parts[0].remove() }
        f.hud.clear(f.player.uniqueId) // Same-world teleport listener uses this immediate boundary.
        verify(exactly = 1) { f.parts[1].remove() }
        f.hud.refresh(f.player)
        f.hud.tick(emptyList())
        verify(exactly = 1) { f.parts[2].remove() }
        f.hud.close()
        f.hud.close()
        f.hud.refresh(f.player)
        f.parts.size shouldBe 3
    }

    "a timed action takes the existing owner's card and the current magazine returns on the same passenger" {
        val f = AmmoHudFixture()
        f.hud.use { hud ->
            hud.refresh(f.player)
            val part = f.parts.single()
            val hint = ammoHudLocale("ru")("zombies.card-revive", mapOf(
                "player" to Component.text("Aster"), "seconds" to Component.text(2)))
            f.action = hint
            repeat(2) { hud.refresh(f.player) }
            verify(exactly = 1) { part.text(hint); part.alignment = TextDisplay.TextAlignment.CENTER }
            f.action = null
            f.state = f.state!!.copy(loaded = 17)
            hud.refresh(f.player)
            f.parts.size shouldBe 1
            verify(exactly = 2) { part.alignment = TextDisplay.TextAlignment.LEFT }
            verify(exactly = 1) { part.isVisibleByDefault = false; part.showTo(f.player); part.attachTo(f.player) }
            verify(exactly = 1) { part.showTo(any<Player>()) }
            verify(exactly = 1) { part.pauseWhenNotObserved = false }
            verify(exactly = 0) { part.teleport(any()); part.remove() }
            f.state = null
            hud.refresh(f.player)
        }
        verify(exactly = 1) { f.parts.single().remove() }
    }

    "CENTER transform separates world-vertical passenger correction from camera-local magazine placement" {
        val bounds = EventActionHudBounds(184, 4)
        for (yaw in listOf(0f, 43f, 180f)) for (pitch in listOf(-85f, -37f, 0f, 76f))
            for (gap in listOf(.18, .23, .05, .36)) for (zoom in listOf(1f, 1.15f, 1.35f, 3f, 5f)) {
                val eye = Location(null, 13.0, 65.62, -21.0, yaw, pitch)
                val pose = eventActionHudPose(bounds, zoom, gap)
                for (fraction in listOf(1.0, .2)) {
                    val transform = eventActionHudTransformation(pose, bounds, eye, gap, fraction)
                    val forward = eye.direction.normalize()
                    val radians = Math.toRadians(yaw.toDouble())
                    val right = Vector(-cos(radians), 0.0, -sin(radians))
                    val down = forward.clone().crossProduct(right).normalize()
                    val t = transform.translation
                    val fromEye = right.clone().multiply(t.x.toDouble())
                        .subtract(down.clone().multiply(t.y + bounds.originUp * transform.scale.x))
                        .subtract(forward.clone().multiply(t.z.toDouble())).add(Vector(0.0, gap, 0.0))
                    fromEye.dot(right) shouldBe (pose.right * fraction plusOrMinus 1e-6)
                    fromEye.dot(down) shouldBe (pose.down * fraction plusOrMinus 1e-6)
                    fromEye.dot(forward) shouldBe (pose.forward * fraction plusOrMinus 1e-6)
                    (-pose.down - bounds.verticalRadius * pose.scale >= 2.5 * .14 * pose.scale / .28 - 1e-6) shouldBe true
                    pose.right shouldBe 0.0
                    val base = eventActionHudPose(bounds, 1f, gap)
                    val perspective = tan(Math.toRadians(35.0)) / tan(Math.toRadians(35.0 / zoom))
                    (pose.down * perspective) shouldBe (base.down plusOrMinus 1e-6)
                    (pose.scale * perspective) shouldBe (base.scale.toDouble() plusOrMinus 1e-6)
                    (transform.scale.x / fraction).toDouble() shouldBe (pose.scale.toDouble() plusOrMinus 1e-6)
                }
            }
    }

    "HUD lettering is readable at 720p while the largest magazine clears the aim and screen edge" {
        val projection = 672.0 / (2 * tan(Math.toRadians(35.0)))
        for (language in listOf("ru", "en")) for (creative in listOf(false, true)) {
            val text = firearmAmmoHudText(FirearmAmmoHudState(64, 64, 2304, creative), ammoHudLocale(language))
            val bounds = eventActionHudBounds(text, ammunition = true)
            val pose = eventActionHudPose(bounds)
            val pixelsPerFontPixel = .025 * pose.scale * projection / pose.forward
            (7 * pixelsPerFontPixel in 14.0..17.0) shouldBe true
            val halfHeight = bounds.verticalRadius * pose.scale
            // At reference FOV the whole card remains inside the image and above the center aim corridor.
            ((-pose.down + halfHeight) / pose.forward < tan(Math.toRadians(35.0))) shouldBe true
            ((-pose.down - halfHeight) / pose.forward > .35) shouldBe true
            (bounds.pixelWidth * pixelsPerFontPixel < 420) shouldBe true
        }
    }

    "wall correction pulls the complete card inward without changing angular size or loading chunks" {
        val f = AmmoHudFixture()
        f.hud.use { hud ->
            hud.refresh(f.player)
            val original = f.transforms.last()
            every { f.world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } answers {
                RayTraceResult(firstArg<Location>().toVector().add(secondArg<Vector>().clone().multiply(.7)))
            }
            hud.refresh(f.player)
            val nearer = f.transforms.last()
            (nearer.scale.x < original.scale.x) shouldBe true
            val gap = f.player.height - f.player.eyeHeight
            val beforeDown = original.translation.y + gap + eventActionHudBounds(f.texts.first(), ammunition = true).originUp * original.scale.y
            val afterDown = nearer.translation.y + gap + eventActionHudBounds(f.texts.first(), ammunition = true).originUp * nearer.scale.y
            (afterDown / nearer.translation.z) shouldBe (beforeDown / original.translation.z plusOrMinus 1e-6)
            verify { f.parts.single().interpolationDuration = 0 }
            every { f.world.isChunkLoaded(any<Int>(), any<Int>()) } returns false
            hud.refresh(f.player)
            verify(exactly = 1) { f.parts.single().remove() }
            verify(exactly = 0) { f.world.getChunkAt(any<Int>(), any<Int>()) }
        }
    }

    "representative HUD states export production text bounds and transforms for optional visual review" {
        val cases = listOf(
            "full48" to FirearmAmmoHudState(48, 48, 144),
            "low48" to FirearmAmmoHudState(8, 48, 144),
            "empty48" to FirearmAmmoHudState(0, 48, 144),
            "reload48" to FirearmAmmoHudState(7, 48, 144, reloading = true, reloadProgress = .6),
            "creative" to FirearmAmmoHudState(0, 48, 0, creative = true),
            "max64" to FirearmAmmoHudState(64, 64, 2304),
            "aim48" to FirearmAmmoHudState(48, 48, 144, zoom = 1.35f),
            "scope5" to FirearmAmmoHudState(5, 5, 20, zoom = 5f),
        )
        val legacy = LegacyComponentSerializer.builder().hexColors().build()
        val samples = listOf("ru", "en").flatMap { language ->
            val local = ammoHudLocale(language)
            cases.map { (name, state) ->
                val text = firearmAmmoHudText(state, local)
                val bounds = eventActionHudBounds(text, ammunition = true)
                val pose = eventActionHudPose(bounds, state.zoom)
                val transform = eventActionHudTransformation(pose, bounds, Location(null, 0.0, 1.62, 0.0), .18)
                mapOf("name" to name, "language" to language, "state" to state, "legacy" to legacy.serialize(text),
                    "bounds" to bounds, "pose" to pose,
                    "translation" to listOf(transform.translation.x, transform.translation.y, transform.translation.z))
            }
        }
        samples.size shouldBe 16
        System.getenv("ARC_EVENTS_AMMO_HUD_PREVIEW")?.let { output ->
            val path = Path.of(output)
            path.parent?.let(Files::createDirectories)
            Files.writeString(path, GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                "evidence" to "Production components and CENTER passenger transforms; offline font/model preview, not a Minecraft capture",
                "assumptions" to "70 degree base vertical FOV with tangent-ratio scope compensation; native FOV smoothing and other client FOV settings are not simulated",
                "samples" to samples,
            )))
        }
    }

    "the mode action cards have two centered readable lines above the aim in both languages" {
        val legacy = LegacyComponentSerializer.builder().hexColors().build()
        val samples = listOf("ru", "en").flatMap { language ->
            val local = ammoHudLocale(language)
            val cases = mapOf(
                "fishing.card-bite" to emptyMap(),
                "fishing.card-release" to mapOf("species" to local("fishing.species.lava_salmon", emptyMap())),
                "zombies.card-revive" to mapOf("player" to Component.text("GroundControl"), "seconds" to Component.text(2)),
            )
            cases.map { (key, values) ->
                val text = local(key, values)
                val bounds = eventActionHudBounds(text)
                val pose = eventActionHudPose(bounds)
                val transform = eventActionHudTransformation(pose, bounds, Location(null, 0.0, 1.62, 0.0), .18)
                bounds.lineCount shouldBe 2
                (bounds.pixelWidth <= 180) shouldBe true
                val halfHeight = bounds.verticalRadius * pose.scale
                ((-pose.down + halfHeight) / pose.forward < tan(Math.toRadians(35.0))) shouldBe true
                ((-pose.down - halfHeight) / pose.forward > .35) shouldBe true
                mapOf("key" to key, "language" to language, "legacy" to legacy.serialize(text),
                    "bounds" to bounds, "pose" to pose, "background" to EVENT_ACTION_HUD_BACKGROUND.asARGB(),
                    "translation" to listOf(transform.translation.x, transform.translation.y, transform.translation.z))
            }
        }
        System.getenv("ARC_EVENTS_ACTION_HUD_PREVIEW")?.let { output ->
            val path = Path.of(output)
            path.parent?.let(Files::createDirectories)
            Files.writeString(path, GsonBuilder().setPrettyPrinting().create().toJson(samples))
        }
    }
})

private fun plainAmmoHud(text: Component) = PlainTextComponentSerializer.plainText().serialize(text)

private fun ammoHudLocale(language: String): (String, Map<String, Component>) -> Component {
    val catalog = requireNotNull(FirearmAmmoHudTest::class.java.getResourceAsStream("/lang/$language.yml"))
        .use { YamlConfiguration.loadConfiguration(InputStreamReader(it)) }
    return { key, values -> MiniMessage.miniMessage().deserialize(requireNotNull(catalog.getString(key)),
        TagResolver.resolver(values.map { (name, value) -> Placeholder.component(name, value) })) }
}

private fun ammoHudWorld() = mockk<World>(relaxed = true).apply {
    every { uid } returns UUID.randomUUID()
    every { isChunkLoaded(any<Int>(), any<Int>()) } returns true
    every { rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } returns null
}

private class AmmoHudFixture {
    var world = ammoHudWorld()
    var position = Location(world, 0.0, 64.0, 0.0)
    var state: FirearmAmmoHudState? = FirearmAmmoHudState(48, 48, 144)
    var online = true
    var dead = false
    var mode = GameMode.SURVIVAL
    val parts = mutableListOf<PacketTextDisplay>()
    val texts = mutableListOf<Component>()
    val transforms = mutableListOf<Transformation>()
    val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns UUID.randomUUID()
        every { world } answers { this@AmmoHudFixture.world }
        every { location } answers { position.clone().also { it.world = this@AmmoHudFixture.world } }
        every { eyeLocation } answers { location.add(0.0, 1.62, 0.0) }
        every { eyeHeight } returns 1.62
        every { height } returns 1.8
        every { isOnline } answers { online }
        every { isValid } returns true
        every { isDead } answers { dead }
        every { gameMode } answers { mode }
    }
    val displays = mockk<PaperPacketDisplays>(relaxed = true) {
        every { spawnText(any(), any()) } answers {
            texts += secondArg<Component>()
            mockk<PacketTextDisplay>(relaxed = true) {
                every { isValid } returns true
                every { transformation = any() } answers { transforms += firstArg<Transformation>() }
            }.also(parts::add)
        }
    }
    private val local = ammoHudLocale("ru")
    var action: Component? = null
    var guidance: QuestGuidanceHudService? = null
    val plugin = mockk<Plugin>(relaxed = true) {
        every { server.servicesManager.load(QuestGuidanceHudService::class.java) } answers { guidance }
    }
    var nanos = 0L
    var language: java.util.Locale = java.util.Locale.forLanguageTag("ru")
    var generation = Any()
    var rendered = 0
    val hud = EventActionHud(displays, eventActionQuestSuppression(plugin), { nanos }) { _, previous ->
        action?.let { EventActionHudFrame(it) } ?: state?.hudFrame(previous, language, generation) { key, values ->
            rendered++
            local(key, values)
        }
    }
}
