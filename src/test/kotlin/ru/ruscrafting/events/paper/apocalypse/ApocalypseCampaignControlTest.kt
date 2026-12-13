package ru.ruscrafting.events.paper.apocalypse

import com.google.gson.Gson
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import org.bukkit.OfflinePlayer
import org.bukkit.Server
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.redis.InMemoryRedis
import ru.arc.redis.network.RedisRequestTimeoutHandle
import ru.arc.redis.network.RedisRequestTimeoutScheduler
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.domain.apocalypse.CampaignMilestone
import ru.ruscrafting.events.domain.apocalypse.CampaignProgress
import ru.ruscrafting.events.network.CampaignFriend
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.NetworkSettings
import ru.ruscrafting.events.network.ApocalypseCampaignMessage
import ru.ruscrafting.events.network.RedisEventNetworkRepository
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class ApocalypseCampaignControlTest : StringSpec({
    "an unknown guest receives one clickable invitation on Spawn and can find it from Survival until host admission" {
        CampaignNodes().use { nodes -> with(nodes) {
            host.online += owner
            spawn.online += guest
            invite()
            val invitation = host.last()
            spawn.deliver(invitation, origin = "survival")
            spawn.deliver(invitation, origin = "unknown")
            survival.deliver(invitation)
            work.drain()
            received.size shouldBe 0
            now -= 250 // The relay's clock can lag behind the host.
            spawn.deliver(invitation)
            spawn.deliver(invitation)
            received.size shouldBe 0
            work.drain()
            received.single().clickEvent() shouldBe ClickEvent.runCommand("/events apocalypse join Owner")
            spawn.lookup() shouldBe listOf(CampaignFriend("Owner", false))
            spawn.online.clear()
            survival.online += guest
            survival.lookup() shouldBe listOf(CampaignFriend("Owner", false))
            host.online.clear()
            survival.lookup() shouldBe emptyList()

            host.online += listOf(owner, guest)
            survival.online.clear()
            val destination = ApocalypseDestination("Owner")
            host.control.resolve(guest, destination) shouldBe owner.uniqueId
            host.control.admitted(guest, owner.uniqueId)
            host.control.resolve(guest, destination) shouldBe null
            survival.lookup() shouldBe emptyList()
            host.interrupted = owner.uniqueId
            survival.lookup() shouldBe listOf(CampaignFriend("Owner", false))
            host.control.resolve(guest, destination) shouldBe owner.uniqueId
            host.interrupted = null
            host.control.resolve(guest, destination) shouldBe null
            val sent = host.redis.getPublishedMessages().size
            invite()
            received.size shouldBe 2
            host.redis.getPublishedMessages().size shouldBe sent
            host.control.loadFriends(guest).join() shouldBe listOf(CampaignFriend("Owner", false))
        } }
    }

    "cached guest UUIDs survive a name change and a companion can still find the offline owner's campaign until revocation" {
        CampaignNodes().use { nodes -> with(nodes) {
            host.online += owner
            host.cached["guest"] = guest
            survival.online += guest
            every { guest.name } returns "Renamed"
            invite()
            survival.deliver(host.last())
            work.drain()
            received.single().clickEvent() shouldBe ClickEvent.runCommand("/events apocalypse join Owner")
            survival.lookup() shouldBe listOf(CampaignFriend("Owner", false))
            host.control.command(owner, listOf("apocalypse", "companion", "Guest")) shouldBe true
            work.drain()
            host.control.command(owner, listOf("apocalypse", "invite", "NewFriend")) shouldBe true
            Gson().fromJson(host.last().message, ApocalypseCampaignMessage::class.java).visitorName shouldBe "NewFriend"
            host.online.clear()
            now += 300_000
            survival.lookup() shouldBe listOf(CampaignFriend("Owner", true, saved))
            spawn.lookup() shouldBe listOf(CampaignFriend("Owner", true, saved))
            host.control.resolve(guest, ApocalypseDestination("owner")) shouldBe owner.uniqueId
            val pending = CompletableFuture<Map<UUID, CampaignProgress>>()
            progress = pending
            val lookup = host.control.loadFriends(guest)
            lookup.isDone shouldBe false
            host.online += owner
            host.control.command(owner, listOf("apocalypse", "revoke", "Guest")) shouldBe true
            work.drain()
            pending.complete(mapOf(owner.uniqueId to saved))
            work.drain()
            lookup.join() shouldBe emptyList()
            survival.lookup() shouldBe emptyList()
            host.control.resolve(guest, ApocalypseDestination("Owner")) shouldBe null
        } }
    }

    "a 0.12.4 lookup stays a flat list of names and never invents a role" {
        CampaignNodes().use { nodes -> with(nodes) {
            host.online += owner
            invite()
            val lookup = spawn.control.loadFriends(guest)
            spawn.timeout()
            val legacy = spawn.last()
            legacy.channel shouldBe "arc:events:apocalypse:campaigns:v1"
            host.deliver(legacy)
            work.drain()
            host.last().message.contains("friends") shouldBe false
            spawn.deliver(host.last())
            work.drain()
            lookup.join() shouldBe listOf(CampaignFriend("Owner"))
        } }
    }

    "expired or malformed notices, wrong visitor replies and stale callbacks cannot grant or reopen access" {
        CampaignNodes().use { nodes -> with(nodes) {
            host.online += owner
            spawn.online += guest
            invite()
            val invitation = host.last()
            val gson = Gson()
            val notice = gson.fromJson(invitation.message, ApocalypseCampaignMessage::class.java)
            spawn.deliver(invitation.copy(message = gson.toJson(notice.copy(ownerName = "Owner\n/op Guest"))))
            now += 300_000
            spawn.deliver(invitation)
            work.drain()
            received.size shouldBe 0
            spawn.lookup() shouldBe emptyList()

            val lookup = spawn.control.loadFriends(guest)
            val request = spawn.last()
            val query = gson.fromJson(request.message, ApocalypseCampaignMessage::class.java)
            val other = ApocalypseCampaignMessage(UUID.randomUUID().toString(), guest.name, replyTo = query.id, friends = listOf(CampaignFriend("Other", false)))
            spawn.deliver(request.copy(message = gson.toJson(other)), origin = "parkour")
            work.drain()
            lookup.isDone shouldBe false
            spawn.timeout()
            spawn.timeout()
            work.drain()
            lookup.join() shouldBe null
            host.deliver(request)
            work.drain()
            spawn.deliver(host.last())
            work.drain()
            lookup.join() shouldBe null
            val pending = spawn.control.loadFriends(guest)
            spawn.control.close()
            work.drain()
            pending.join() shouldBe null
            spawn.redis.listenerCount(request.channel) shouldBe 0
        } }
    }
})

private class CampaignNodes : AutoCloseable {
    private val root = Files.createTempDirectory("arcevents-campaign-nodes-")
    private val locale = ArcEventsConfig.load(root).let { config -> ArcEventsLocale(root) { config } }
    val work = CampaignAccessTestWork()
    var now = 1_000_000L
    val received = mutableListOf<Component>()
    val owner = player("Owner")
    val guest = player("Guest").also { player ->
        every { player.sendMessage(any<Component>()) } answers { received += firstArg<Component>() }
    }
    val saved = CampaignProgress(CampaignMilestone.MAP, CampaignMilestone.LOG)
    var progress = CompletableFuture.completedFuture(mapOf(owner.uniqueId to saved))
    val host = Node("parkour")
    val spawn = Node("spawn")
    val survival = Node("survival")

    init { work.drain() }

    fun invite() { host.control.command(owner, listOf("apocalypse", "invite", "Guest")) shouldBe true }

    private fun player(username: String): Player = mockk(relaxed = true) {
        every { uniqueId } returns UUID.randomUUID()
        every { name } returns username
        every { isOnline } returns true
        every { hasPermission("arcevents.play") } returns true
    }

    inner class Node(node: String) {
        val online = mutableListOf<Player>()
        val cached = mutableMapOf<String, OfflinePlayer>()
        val redis = InMemoryRedis { node }
        lateinit var timeout: () -> Unit
        private val server = mockk<Server> {
            every { getPlayer(any<UUID>()) } answers { online.find { it.uniqueId == firstArg<UUID>() } }
            every { getPlayerExact(any()) } answers { online.find { it.name.equals(firstArg<String>(), true) } }
            every { getOfflinePlayerIfCached(any()) } answers { cached[firstArg<String>().lowercase()] }
        }
        private val plugin = mockk<Plugin> {
            every { server } returns this@Node.server
            every { logger } returns Logger.getAnonymousLogger()
        }
        private val config = mockk<ArcEventsConfig> {
            every { serverId } returns node
            every { hostServer } returns "parkour"
            every { network } returns NetworkSettings(true, setOf("spawn", "survival", "parkour"), 300, 45, 5, 20, true, true)
        }
        private val ownerId = owner.uniqueId
        var interrupted: UUID? = null
        private val runtime = mockk<ApocalypseRuntime> {
            every { campaignOwnerOf(ownerId) } returns ownerId
            every { interruptedCampaign(any()) } answers { interrupted }
            every { isBusy(any()) } returns false
            every { campaignProgress(setOf(ownerId)) } answers { progress }
        }
        private val access = if (node == "parkour") ApocalypseCampaignAccess(root, work) { now } else null
        val control = ApocalypseCampaignControl(plugin, locale, access, work, { runtime }, {}, {},
            RedisEventNetworkRepository(redis), config, RedisRequestTimeoutScheduler { _, action ->
                timeout = action
                RedisRequestTimeoutHandle {}
            }) { now }

        fun last() = redis.getPublishedMessages().last()
        fun deliver(wire: InMemoryRedis.PublishedMessage, origin: String = wire.originServer) =
            redis.simulateExternalMessage(wire.channel, wire.message, origin)

        fun lookup(): List<CampaignFriend>? {
            val result = control.loadFriends(guest)
            host.deliver(last())
            work.drain()
            result.isDone shouldBe false
            deliver(host.last())
            work.drain()
            result.isDone shouldBe true
            return result.join()
        }
    }

    override fun close() {
        listOf(host, spawn, survival).forEach { it.control.close() }
        root.toFile().deleteRecursively()
    }
}
