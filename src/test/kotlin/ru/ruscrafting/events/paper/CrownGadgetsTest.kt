package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.BoundingBox
import org.bukkit.util.RayTraceResult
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

class CrownGadgetsTest : StringSpec({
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
