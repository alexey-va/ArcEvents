package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.datacomponent.DataComponentTypes
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.entity.Snowball
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffectType
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.ruscrafting.events.config.ArcEventsConfig
import java.util.UUID

class TttSmokeGrenadesTest : StringSpec({
    "only the smoke offer and its issued match item use the smoke model" {
        TttRoundFixture().use { fixture ->
            val items = fixture.items
            val player = mockk<Player> { every { resourcePackStatus } returns Status.SUCCESSFULLY_LOADED }
            val offer = items.traitorOffers.single { it.kind == EventItemKind.TRAITOR_SMOKE }
            items.detectiveOffers.none { it.kind == offer.kind } shouldBe true
            val offered = items.offerItem(offer, player, "current")
            val issued = items.purchasedItem(offer.kind, player, "current")
            for (item in listOf(offered, issued)) {
                item.type shouldBe Material.FIREWORK_STAR
                item.getData(DataComponentTypes.ITEM_MODEL).toString() shouldBe "arc:event_gadgets/smoke_grenade"
                items.kind(item) shouldBe EventItemKind.TRAITOR_SMOKE
                items.belongsTo(item, "current") shouldBe true
                items.belongsTo(item, "other") shouldBe false
            }
            every { player.resourcePackStatus } returns Status.DECLINED
            val fallback = items.purchasedItem(offer.kind, player, "current")
            fallback.isDataOverridden(DataComponentTypes.ITEM_MODEL) shouldBe false
            issued.unsetData(DataComponentTypes.ITEM_MODEL)
            fallback shouldBe issued
        }
    }

    "TTT keeps the native projectile and match tags, a private throw and one audible cloud" {
        TttRoundFixture().use { fixture ->
            val plugin = fixture.paper.createSimplePlugin("SmokeTest")
            val scheduler = TestTaskScheduler()
            val arena = mockk<World>(relaxed = true)
            val match = UUID.randomUUID()
            var current = match
            val settings = fixture.currentSettings()
            var sounds = true
            val config = mockk<ArcEventsConfig> {
                every { smoke } returns settings.smoke
                every { ui } answers { settings.ui.copy(sounds = sounds, particles = false) }
            }
            fun viewer(x: Double, status: Status?) = mockk<Player>(relaxed = true) {
                every { resourcePackStatus } returns status
                every { isOnline } returns true
                every { world } returns arena
                every { location } answers { Location(arena, x, 64.0, 0.0) }
                every { eyeLocation } answers { location.add(0.0, 1.62, 0.0) }
            }
            val owner = viewer(0.0, null)
            val nearby = viewer(1.0, Status.DECLINED)
            val far = viewer(40.0, null)
            val matchKey = NamespacedKey(plugin, "projectile_match")
            val smokeKey = NamespacedKey(plugin, "smoke_match")
            fun shot() = mockk<Snowball>(relaxed = true) {
                val tags = ItemStack.of(Material.PAPER).itemMeta.persistentDataContainer
                tags.set(matchKey, PersistentDataType.STRING, current.toString())
                every { persistentDataContainer } returns tags
                every { uniqueId } returns UUID.randomUUID()
                every { isValid } returns true
                every { location } answers { Location(arena, 0.0, 64.0, 1.0) }
            }
            Tasks.withScheduler(scheduler) {
                TttSmokeGrenades(plugin, { config }, { current }, { listOf(owner, nearby, far) }).use { scene ->
                    val ball = shot()
                    every { owner.launchProjectile(Snowball::class.java) } returns ball
                    scene.launch(owner, match) shouldBe ball
                    verify { ball.item = match { it.type == Material.FIREWORK_STAR &&
                        it.getData(DataComponentTypes.ITEM_MODEL).toString() == "arc:event_gadgets/smoke_grenade" } }
                    verify { ball.isPersistent = false }
                    for (key in listOf(matchKey, smokeKey)) {
                        ball.persistentDataContainer.get(key, PersistentDataType.STRING) shouldBe match.toString()
                    }
                    verify(exactly = 1) { owner.playSound(any<Location>(), "arc:gadget_throw", SoundCategory.PLAYERS, .9f, 1f) }
                    verify(exactly = 0) { nearby.playSound(any<Location>(), any<Sound>(), SoundCategory.PLAYERS, any(), any()) }
                    scene.handleHit(ball) shouldBe true
                    scene.handleHit(ball) shouldBe true
                    scheduler.tick()
                    for (player in listOf(owner, nearby)) {
                        verify(exactly = 1) { player.addPotionEffect(match { it.type == PotionEffectType.BLINDNESS }) }
                        verify(exactly = 1) { player.addPotionEffect(match { it.type == PotionEffectType.DARKNESS }) }
                    }
                    scene.clear()
                    scheduler.timerCount() shouldBe 0
                    verify(exactly = 0) { ball.remove() }

                    val outdated = shot()
                    every { owner.launchProjectile(Snowball::class.java) } returns outdated
                    sounds = false
                    scene.launch(owner, match) shouldBe outdated
                    sounds = true
                    current = UUID.randomUUID()
                    scene.handleHit(outdated) shouldBe true
                    scheduler.timerCount() shouldBe 0

                    val pending = shot()
                    every { owner.launchProjectile(Snowball::class.java) } returns pending
                    sounds = false
                    scene.launch(owner, current) shouldBe pending
                    scene.clear()
                    verify(exactly = 1) { pending.remove() }
                    sounds = true
                    scene.handleHit(pending) shouldBe true
                    scheduler.timerCount() shouldBe 0
                    scheduler.tick()
                    verify(exactly = 1) { owner.addPotionEffect(match { it.type == PotionEffectType.BLINDNESS }) }
                    every { pending.isValid } returns false
                    scene.launch(owner, current) shouldBe null
                    scene.handleHit(pending) shouldBe true
                    scheduler.timerCount() shouldBe 0
                    verify(exactly = 1) { owner.playSound(any<Location>(), "arc:gadget_throw", SoundCategory.PLAYERS, .9f, 1f) }
                    verify(exactly = 1) { owner.playSound(any<Location>(), "arc:gadget_smoke", SoundCategory.PLAYERS, 1.15f, 1f) }
                    verify(exactly = 1) { nearby.playSound(any<Location>(), Sound.BLOCK_FIRE_EXTINGUISH, SoundCategory.PLAYERS, 1.15f, 1f) }
                    verify(exactly = 0) { far.playSound(any<Location>(), any<String>(), SoundCategory.PLAYERS, any(), any()) }
                }
            }
        }
    }
})
