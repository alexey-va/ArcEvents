package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.datacomponent.DataComponentTypes
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.BoundingBox
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.UiSettings
import ru.ruscrafting.events.domain.ArcadeMatch
import ru.ruscrafting.events.domain.ArcadePlayer
import ru.ruscrafting.events.domain.ArcadeRules
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ParticipantStatus
import java.util.UUID
import kotlin.math.abs

class CrownGadgetsTest : StringSpec({
    "crown models keep match-only items and fall back to their original materials on pack failure" {
        TttRoundFixture().use { fixture ->
            val items = fixture.items
            val player = mockk<Player>()
            for ((kind, material, make) in listOf(
                Triple(EventItemKind.CROWN_GRENADE, Material.FIREWORK_STAR, items::crownGrenade),
                Triple(EventItemKind.CROWN_MINE, Material.AMETHYST_CLUSTER, items::crownMine),
            )) {
                every { player.resourcePackStatus } returns null
                val item = make(player, "round")
                item.type shouldBe material
                item.amount shouldBe 1
                items.kind(item) shouldBe kind
                items.belongsTo(item, "round") shouldBe true
                items.belongsTo(item, "another") shouldBe false
                item.getData(DataComponentTypes.ITEM_MODEL).toString() shouldBe "arc:event_gadgets/${kind.name.lowercase()}"
                item.itemMeta.persistentDataContainer.keys.map { it.key }.sorted() shouldBe listOf("event_item", "match_id")
                every { player.resourcePackStatus } returns Status.DECLINED
                val fallback = make(player, "round")
                fallback.isDataOverridden(DataComponentTypes.ITEM_MODEL) shouldBe false
                item.unsetData(DataComponentTypes.ITEM_MODEL)
                fallback shouldBe item
            }
        }
    }

    "the shared mine stays fixed to the support through every pulse regardless of its owner's pack" {
        withGadgets {
            every { owner.resourcePackStatus } returns Status.FAILED_DOWNLOAD
            val poses = mutableListOf<Transformation>()
            val frames = mutableListOf<Int>()
            var tick = 0
            every { display.transformation = any() } answers { frames += tick; poses += firstArg<Transformation>() }
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe true
            repeat(20) { tick++; scheduler.tick() }
            verify {
                displays.spawnItem(match { it.y == 64.2 }, match {
                    it.type == Material.AMETHYST_CLUSTER && it.getData(DataComponentTypes.ITEM_MODEL).toString() == "arc:event_gadgets/crown_mine"
                })
                display.billboard = Display.Billboard.FIXED
                display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            }
            verify { display.interpolationDuration = 2 }
            frames shouldBe listOf(0, 4, 6, 10, 14, 18)
            poses.map { it.scale.y } shouldBe listOf(.23f, .67f, .60f, .65f, .57f, .65f)
            poses.map { it.scale.x } shouldBe listOf(.54f, .62f, .60f, .60f, .60f, .60f)
            poses.zipWithNext().forEach { (a, b) ->
                for (p in listOf(0f, .5f, 1f)) {
                    val y = a.translation.y * (1 - p) + b.translation.y * p
                    val height = a.scale.y * (1 - p) + b.scale.y * p
                    (abs(64.2 + y - height / 2 - 64.0) < .00001) shouldBe true
                }
            }
            verify(exactly = 0) { owner.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any(), any()) }
            verify(exactly = 1) { owner.playSound(any<Location>(), Sound.BLOCK_IRON_TRAPDOOR_CLOSE, SoundCategory.PLAYERS, any(), 1f) }
            verify(exactly = 1) { owner.playSound(any<Location>(), Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.PLAYERS, any(), 1f) }
        }
    }

    "three volumetric items share one flight scale and fishing dynamite keeps its sprite" {
        withGadgets {
            val ownerId = owner.uniqueId
            every { world.getEntity(ownerId) } returns owner
            val poses = mutableListOf<Transformation>()
            every { display.transformation = any() } answers { poses += firstArg<Transformation>() }
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe true
            verify { displays.spawnItem(any(), match {
                it.type == Material.NETHER_STAR && it.getData(DataComponentTypes.ITEM_MODEL).toString() == "arc:event_gadgets/crown_grenade"
            }) }
            WorldGadgets(displays, { ui }, { true }, { _, _ -> true }, { false }).use { scenes ->
                for (kind in listOf(GadgetKind.FRAG, GadgetKind.SMOKE, GadgetKind.DYNAMITE)) {
                    scenes.launch(owner, kind, ItemStack.of(Material.PAPER)) shouldBe true
                }
                verify(exactly = 3) { display.billboard = Display.Billboard.FIXED }
                verify(exactly = 3) { display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE }
                verify(exactly = 1) { display.billboard = Display.Billboard.CENTER }
                poses.map { it.scale.y } shouldBe listOf(.4f, .4f, .4f)
            }
        }
    }

    "flight turns end at contact and each cue is sent once on its scene tick" {
        for (kind in GadgetKind.entries) withGadgets {
            val ownerId = owner.uniqueId
            every { world.getEntity(ownerId) } returns owner
            every { world.getNearbyPlayers(any<Location>(), 32.0) } returns listOf(owner)
            val poses = mutableListOf<Transformation>()
            val sounds = mutableListOf<Pair<Int, Any>>()
            var tick = 0
            every { display.transformation = any() } answers { poses += firstArg<Transformation>() }
            every { owner.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any(), any()) } answers {
                sounds += tick to secondArg<String>()
            }
            every { owner.playSound(any<Location>(), any<Sound>(), SoundCategory.PLAYERS, any(), any()) } answers {
                sounds += tick to secondArg<Sound>()
            }
            WorldGadgets(displays, { ui }, { true }, { _, _ -> true }, { false }).use { scenes ->
                when (kind) {
                    GadgetKind.CRYSTAL -> gadgets.use(owner, EventItemKind.CROWN_MINE)
                    GadgetKind.COMET -> gadgets.use(owner, EventItemKind.CROWN_GRENADE)
                    else -> scenes.launch(owner, kind, ItemStack.of(Material.PAPER))
                } shouldBe true
                repeat(115) { tick++; scheduler.tick() }
            }
            val hat = Sound.BLOCK_NOTE_BLOCK_HAT
            sounds shouldBe when (kind) {
                GadgetKind.CRYSTAL -> listOf(0 to "arc:gadget_deploy", 10 to hat, 14 to hat, 18 to hat, 20 to "arc:gadget_burst")
                GadgetKind.COMET -> listOf(0 to "arc:gadget_comet_throw", 13 to "arc:gadget_land", 17 to hat, 21 to hat,
                    23 to "arc:gadget_comet_burst")
                GadgetKind.FRAG -> listOf(0 to "arc:gadget_throw", 13 to "arc:gadget_land", 17 to hat, 21 to hat,
                    23 to "arc:gadget_burst")
                GadgetKind.SMOKE -> listOf(0 to "arc:gadget_throw", 13 to "arc:gadget_smoke")
                GadgetKind.DYNAMITE -> listOf(0 to Sound.ENTITY_SNOWBALL_THROW, 33 to Sound.ENTITY_GENERIC_EXPLODE)
            }
            scheduler.timerCount() shouldBe 0
            when (kind) {
                GadgetKind.CRYSTAL -> Unit
                GadgetKind.DYNAMITE -> poses.size shouldBe 0
                else -> {
                    verify { display.interpolationDuration = 1 }
                    poses.size shouldBe if (kind == GadgetKind.SMOKE) 13 else 14
                    val flight = poses.take(13)
                    flight.all { it.scale.y == .4f && it.translation.y == 0f } shouldBe true
                    flight.zipWithNext().all { (a, b) -> a.leftRotation.dot(b.leftRotation) in 0.95f..0.98f } shouldBe true
                    (abs(flight.first().leftRotation.z) > .02f) shouldBe true
                    if (kind == GadgetKind.SMOKE) {
                        verify(exactly = 1) { display.itemStack = match { it.isEmpty } }
                    } else {
                        val rest = poses.last()
                        rest.leftRotation.angle() shouldBe 0f
                        (abs(64.2 + rest.translation.y + (.875 - 8) * rest.scale.y / 16 - 64) < .00001) shouldBe true
                    }
                }
            }
        }
    }

    "instant wall contact keeps separate release and contact cues without a floor offset or repeated spin" {
        withGadgets {
            covered = true
            val poses = mutableListOf<Transformation>()
            every { display.transformation = any() } answers { poses += firstArg<Transformation>() }
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe true
            for (key in listOf("arc:gadget_comet_throw", "arc:gadget_land")) {
                verify(exactly = 1) { owner.playSound(any<Location>(), key, SoundCategory.PLAYERS, any(), 1f) }
            }
            scheduler.tick(10)
            poses.single().translation.y shouldBe 0f
            verify(exactly = 1) { owner.playSound(any<Location>(), "arc:gadget_land", SoundCategory.PLAYERS, any(), 1f) }
        }
    }

    "particle and audio preferences independently gate the scene without stopping the display" {
        for (audio in listOf(false, true)) withGadgets {
            every { ui.sounds } returns audio
            every { ui.particles } returns !audio
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe true
            scheduler.tick(23)
            verify(exactly = if (audio) 3 else 0) { owner.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any(), any()) }
            verify(exactly = if (audio) 2 else 0) { owner.playSound(any<Location>(), any<Sound>(), SoundCategory.PLAYERS, any(), any()) }
            verify(exactly = if (audio) 0 else 1) {
                owner.spawnParticle(Particle.FIREWORK, any<Location>(), 14, any<Double>(), any<Double>(), any<Double>(), any<Double>())
            }
            verify(exactly = if (audio) 0 else 51) {
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, listOf(owner), null, any<Double>(), any<Double>(), any<Double>(),
                    1, 0.0, 0.0, 0.0, 0.0, any<Particle.DustTransition>(), false)
            }
            verify(exactly = 14) { display.transformation = any() }
        }
    }

    "only accepted main hand actions without a client placement gesture swing the hand" {
        withGadgets {
            val service = mockk<ArcEventsGameplayBoundary>(relaxed = true)
            val item = mockk<ItemStack>()
            val ownerId = owner.uniqueId
            every { service.zombiesAdventure(owner) } returns null
            every { service.belongsToCurrentMatch(ownerId, item) } returns true
            var kind = EventItemKind.CROWN_MINE
            val listener = ArcEventsListener(service, mockk(), EventItemResolver { kind })
            fun use(action: Action, hand: EquipmentSlot = EquipmentSlot.HAND) =
                listener.onInteract(PlayerInteractEvent(owner, action, item, null, BlockFace.SELF, hand))
            every { service.useSpecialItem(owner, any()) } returns false
            use(Action.RIGHT_CLICK_AIR)
            every { service.useSpecialItem(owner, any()) } returns true
            use(Action.RIGHT_CLICK_BLOCK)
            use(Action.RIGHT_CLICK_AIR, EquipmentSlot.OFF_HAND)
            verify(exactly = 0) { owner.swingMainHand() }
            use(Action.RIGHT_CLICK_AIR)
            kind = EventItemKind.CROWN_GRENADE
            use(Action.RIGHT_CLICK_BLOCK)
            use(Action.RIGHT_CLICK_AIR)
            verify(exactly = 3) { owner.swingMainHand() }
        }
    }

    "world scenes reject protected actors, stop at arena boundaries, and spare blocks" {
        withGadgets {
            every { world.getEntity(owner.uniqueId) } returns owner
            every { world.getEntity(botId) } returns bot
            every { bot.uniqueId } returns botId
            every { world.getNearbyEntities(any<Location>(), any<Double>(), any<Double>(), any<Double>()) } returns listOf(bot)
            every { world.getNearbyPlayers(any<Location>(), 32.0) } returns listOf(owner)
            var protected = true
            var arena = false
            var active = true
            var health = 20.0
            every { bot.health } answers { health }
            every { bot.damage(6.0, owner) } answers { health -= 6.0 }
            WorldGadgets(displays, { ui }, { active }, { _, _ -> !protected }, { arena }).use { scenes ->
                val item = ItemStack.of(Material.PAPER)
                scenes.launch(owner, GadgetKind.CRYSTAL, item) shouldBe true
                scheduler.tick(24)
                health shouldBe 20.0
                protected = false
                every { bot.isInvulnerable } returns true
                scheduler.tick(20)
                every { bot.isInvulnerable } returns false
                every { bot.hasMetadata("NPC") } returns true
                scheduler.tick(20)
                health shouldBe 20.0
                every { bot.hasMetadata("NPC") } returns false
                scheduler.tick(12)
                health shouldBe 14.0
                verify(exactly = 1) { bot.addPotionEffect(match { it.type == PotionEffectType.SLOWNESS }) }
                scenes.launch(owner, GadgetKind.CRYSTAL, item) shouldBe true
                arena = true
                scheduler.tick()
                scheduler.timerCount() shouldBe 0
                scenes.launch(owner, GadgetKind.COMET, item) shouldBe false
                arena = false
                scenes.launch(owner, GadgetKind.SMOKE, item) shouldBe true
                scheduler.tick(120)
                scheduler.timerCount() shouldBe 0
                health shouldBe 14.0
                verify(atLeast = 1) { owner.spawnParticle(org.bukkit.Particle.LARGE_SMOKE, any<Location>(), 30,
                    any<Double>(), any<Double>(), any<Double>(), any<Double>()) }
                scenes.launch(owner, GadgetKind.FRAG, item) shouldBe true
                active = false
                scheduler.tick()
                scheduler.timerCount() shouldBe 0
            }
        }
    }

    "a crystal waits for an exposed rival, warns for ten ticks and slows only an accepted hit" {
        withGadgets {
            covered = true
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe true
            scheduler.tick(24)
            covered = false
            protect(botId)
            scheduler.tick(20)
            protect(botId, false)
            scheduler.tick(11)
            hits.size shouldBe 0
            scheduler.tick()
            hits shouldBe listOf(botId to 6.0)
            verify(exactly = 1) { bot.addPotionEffect(match { it.type == PotionEffectType.SLOWNESS && it.duration == 40 }) }
            verify(exactly = 1) { display.remove() }
            scheduler.timerCount() shouldBe 0
        }
    }

    "a comet follows its arc to the floor before a single delayed hit" {
        withGadgets {
            targetZ = 13.216
            // The real packet display snapshots each pose. MockK would retain the mutable Location.
            val heights = mutableListOf<Double>()
            every { display.teleport(any()) } answers { heights += firstArg<Location>().y }
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe true
            scheduler.tick(22)
            hits.size shouldBe 0
            scheduler.tick()
            hits.single().first shouldBe botId
            (hits.single().second in 7.99..8.0) shouldBe true
            verify(exactly = 0) { bot.addPotionEffect(any()) }
            (heights.max() > 66.0) shouldBe true
            heights.last() shouldBe 64.2
            scheduler.timerCount() shouldBe 0
        }
    }

    "admission, one of each kind, cancellation and match replacement leave no stray scenes" {
        withGadgets {
            protect(owner.uniqueId)
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe false
            protect(owner.uniqueId, false)
            floor = false
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe false
            floor = true
            for (kind in listOf(EventItemKind.CROWN_MINE, EventItemKind.CROWN_GRENADE)) {
                gadgets.inUse(owner.uniqueId, kind) shouldBe false
                gadgets.use(owner, kind) shouldBe true
                gadgets.inUse(owner.uniqueId, kind) shouldBe true
                gadgets.use(owner, kind) shouldBe false
            }
            scheduler.timerCount() shouldBe 1
            gadgets.remove(owner.uniqueId)
            gadgets.inUse(owner.uniqueId, EventItemKind.CROWN_MINE) shouldBe false
            scheduler.timerCount() shouldBe 0
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe true
            match = match.copy(matchId = UUID.randomUUID())
            scheduler.tick()
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe false
            scheduler.timerCount() shouldBe 0
            verify(exactly = 3) { display.remove() }
            hits.size shouldBe 0
        }
    }

    "a rejected hit or a round ending inside hit cannot apply a status effect" {
        for (end in listOf(false, true)) withGadgets {
            onHit = { if (end) gadgets.close(); end }
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe true
            scheduler.tick(22)
            hits shouldBe listOf(botId to 6.0)
            verify(exactly = 0) { bot.addPotionEffect(any()) }
            verify(exactly = 1) { display.remove() }
            scheduler.timerCount() shouldBe 0
        }
    }

    "an unloaded boundary stops flight before tracing it and an untouched rune expires" {
        withGadgets {
            every { world.isChunkLoaded(0, 1) } returns false
            every { owner.eyeLocation } returns Location(world, 1.0, 65.62, 15.9)
            gadgets.use(owner, EventItemKind.CROWN_GRENADE) shouldBe false
            verify(exactly = 0) { world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) }
            targetZ = 18.0
            gadgets.use(owner, EventItemKind.CROWN_MINE) shouldBe true
            scheduler.tick(300)
            verify(exactly = 3) { display.transformation = any() }
            hits.size shouldBe 0
            scheduler.timerCount() shouldBe 0
        }
    }
})

private fun withGadgets(test: GadgetFixture.() -> Unit) {
    MockBukkitTestRuntime.open().use {
        val scheduler = TestTaskScheduler()
        Tasks.withScheduler(scheduler) {
            val fixture = GadgetFixture(scheduler)
            fixture.gadgets.use { fixture.test() }
        }
    }
}

private class GadgetFixture(val scheduler: TestTaskScheduler) {
    val owner = mockk<Player>(relaxed = true)
    val bot = mockk<LivingEntity>(relaxed = true)
    val botId = UUID.randomUUID()
    val world = mockk<World>(relaxed = true)
    val display = mockk<PacketItemDisplay>(relaxed = true)
    val displays = mockk<PaperPacketDisplays>(relaxed = true)
    val ui = mockk<UiSettings>(relaxed = true)
    var covered = false
    var floor = true
    var targetZ = 2.0
    var onHit = { true }
    val hits = mutableListOf<Pair<UUID, Double>>()

    init {
        every { owner.uniqueId } returns UUID.randomUUID()
        every { owner.isOnline } returns true
        every { owner.resourcePackStatus } returns null
        every { owner.location } answers { Location(world, 1.0, 64.0, 1.0) }
        every { owner.eyeLocation } answers { owner.location.add(0.0, 1.62, 0.0) }
        every { bot.location } answers { Location(world, 1.0, 64.0, targetZ) }
        every { bot.boundingBox } answers { BoundingBox(.7, 64.0, targetZ - .3, 1.3, 65.8, targetZ + .3) }
        for (entity in listOf(owner, bot)) {
            every { entity.world } returns world
            every { entity.isValid } returns true
        }
        every { world.minHeight } returns -64
        every { world.maxHeight } returns 320
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.rayTraceBlocks(any(), any(), any(), FluidCollisionMode.NEVER, true) } answers {
            val from = firstArg<Location>()
            val ray = secondArg<Vector>()
            when {
                floor && ray.y < 0 && from.y + ray.y * thirdArg<Double>() <= 64.0 ->
                    RayTraceResult(from.toVector().add(ray.clone().multiply((64.0 - from.y) / ray.y)), BlockFace.UP)
                covered -> RayTraceResult(from.toVector(), BlockFace.NORTH)
                else -> null
            }
        }
        every { displays.spawnItem(any(), any()) } returns display
        every { ui.particles } returns true
        every { ui.sounds } returns true
    }

    private val actors = mapOf(owner.uniqueId to owner, botId to bot)
    var match = ArcadeMatch(UUID.randomUUID(), 1, EventMode.CROWN, MatchPhase.ACTIVE,
        actors.keys.associateWith { ArcadePlayer(it, "Rival", "spawn", ParticipantStatus.ALIVE) }, ArcadeRules(), 0)
    val gadgets = CrownGadgets(match.matchId, { match }, actors::get, displays, { ui },
        { _, id, damage -> hits += id to damage; onHit() }, { 1_000L })

    fun protect(id: UUID, enabled: Boolean = true) {
        val player = match.participants.getValue(id).copy(protectedUntilMs = if (enabled) 1_001L else 1_000L)
        match = match.copy(participants = match.participants + (id to player))
    }
}
