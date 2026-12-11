package ru.ruscrafting.events.paper.apocalypse

import net.kyori.adventure.text.event.ClickEvent
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.network.NetworkPlayerName
import ru.arc.redis.network.ArcTaskRedisRequestTimeoutScheduler
import ru.arc.redis.network.RedisRequestResult
import ru.arc.redis.network.RedisRequestTimeoutScheduler
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.network.ApocalypseCampaignMessage
import ru.ruscrafting.events.network.RedisEventNetworkRepository
import ru.ruscrafting.events.paper.EventWork
import ru.ruscrafting.events.paper.sendEventMessage
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** Admits only an authenticated host connection. Remote player names are temporary invite addresses. */
internal class ApocalypseCampaignControl(
    private val plugin: Plugin,
    private val locale: ArcEventsLocale,
    private val access: ApocalypseCampaignAccess?,
    private val work: EventWork,
    private val runtime: () -> ApocalypseRuntime,
    private val openManage: (Player) -> Unit,
    private val openFriends: (Player) -> Unit,
    repository: RedisEventNetworkRepository,
    settings: ArcEventsConfig,
    timeoutScheduler: RedisRequestTimeoutScheduler = ArcTaskRedisRequestTimeoutScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val ready = access?.prepare()?.whenComplete { _, failure ->
        if (failure != null) plugin.logger.log(Level.SEVERE, "Could not load Apocalypse campaign access", failure)
    }
    private val channel = repository.openCampaigns(settings.serverId, settings.hostServer, settings.network.allowedOrigins,
        timeoutScheduler) { message ->
        work.onMain { receive(message) }.whenComplete { _, failure ->
            if (failure != null && work.isCurrent()) plugin.logger.log(Level.WARNING, "Could not process Apocalypse campaign message", failure)
        }
    }

    override fun close() = channel.close()

    fun isReady(): Boolean = ready?.let { it.isDone && !it.isCompletedExceptionally } == true

    fun canManage(player: Player): Boolean = isReady() && player.isOnline && player.hasPermission("arcevents.play") &&
        runtime().campaignOwnerOf(player.uniqueId) == player.uniqueId && !runtime().isBusy(player.uniqueId)

    fun resolve(player: Player, destination: ApocalypseDestination): UUID? {
        if (!isReady()) return null
        val requested = destination.ownerName ?: return player.uniqueId
        val owner = playerId(requested) ?: access?.namedCompanionCampaign(player.uniqueId, requested) ?: return null
        if (ownerPresent(owner)) access?.bindInvite(owner, player.uniqueId, player.name)
        return owner.takeIf { mayEnter(player, owner) }
    }

    fun mayEnter(player: Player, owner: UUID): Boolean = isReady() && player.isOnline && player.hasPermission("arcevents.play") &&
        access?.canEnter(owner, player.uniqueId, ownerPresent(owner)) == true

    fun mayReopen(player: Player, owner: UUID): Boolean = isReady() && player.hasPermission("arcevents.play") &&
        access?.canEnter(owner, player.uniqueId, ownerPresent = false) == true

    fun admitted(player: Player, owner: UUID) { access?.consumeInvite(owner, player.uniqueId) }

    fun friends(player: Player): List<String> = friends(player.uniqueId, player.name)

    private fun friends(id: UUID, name: String): List<String> {
        val acl = access ?: return emptyList()
        return (acl.pendingInvites(id, name).filter(::ownerPresent) + acl.companionCampaigns(id)).mapNotNull { owner ->
            plugin.server.getPlayer(owner)?.name ?: acl.companionOwnerName(owner)
        }.distinctBy { it.lowercase() }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /** Completes on the owning thread. Null means the host could not supply a current list. */
    fun loadFriends(player: Player): CompletableFuture<List<String>?> {
        if (access != null) return CompletableFuture.completedFuture(if (isReady()) friends(player) else null)
        val request = ApocalypseCampaignMessage(player.uniqueId.toString(), player.name)
        return channel.request(request).thenCompose { result -> work.onMain {
            if (result is RedisRequestResult.InfrastructureFailure)
                plugin.logger.log(Level.WARNING, "Apocalypse campaign lookup failed during ${result.phase}", result.cause)
            (result as? RedisRequestResult.Reply)?.message?.owners
        } }
    }

    private fun receive(message: ApocalypseCampaignMessage) {
        if (access != null) {
            if (message.ownerName != null) return
            val owners = if (isReady()) friends(UUID.fromString(message.visitorId), message.visitorName) else null
            channel.publish(ApocalypseCampaignMessage(message.visitorId, message.visitorName, replyTo = message.id, owners = owners))
        } else {
            val owner = message.ownerName ?: return
            val remaining = requireNotNull(message.expiresAt) - clock()
            if (remaining !in 1..ApocalypseCampaignAccess.INVITATION_MILLIS + CLOCK_SKEW_MS) return
            val target = if (message.visitorId == null) plugin.server.getPlayerExact(message.visitorName)
                else plugin.server.getPlayer(UUID.fromString(message.visitorId))
            if (target != null) notifyGuest(target, owner)
        }
    }

    private fun ownerPresent(owner: UUID): Boolean = plugin.server.getPlayer(owner)?.isOnline == true &&
        runtime().campaignOwnerOf(owner) == owner

    private fun playerId(name: String): UUID? = plugin.server.getPlayerExact(name)?.uniqueId
        ?: plugin.server.getOfflinePlayerIfCached(name)?.uniqueId

    fun command(player: Player, args: List<String>): Boolean {
        if (!args.firstOrNull().equals("apocalypse", true)) return false
        val action = args.getOrNull(1)?.lowercase(Locale.ROOT) ?: return false
        if (action !in ACTIONS) return false
        if (!player.hasPermission("arcevents.play")) {
            player.sendEventMessage(locale.render("command.no-permission", player)); return true
        }
        when (action) {
            "common", "my", "friends", "campaign" -> {
                if (args.size != 2) notice(player, "usage")
                else when (action) {
                    "common" -> runtime().enterDestination(player, null)
                    "my" -> runtime().enterDestination(player, ApocalypseDestination())
                    "friends" -> openFriends(player)
                    else -> if (canManage(player)) openManage(player) else notice(player, "manage-denied")
                }
            }
            else -> {
                val name = args.getOrNull(2)?.takeIf { args.size == 3 }?.let { NetworkPlayerName.parseOrNull(it)?.value }
                if (name == null) notice(player, "usage")
                else if (action == "join") runtime().enterDestination(player, ApocalypseDestination(name))
                else if (!canManage(player)) notice(player, "manage-denied")
                else when (action) {
                    "invite" -> invite(player, name)
                    else -> changeCompanion(player, name, action == "companion")
                }
            }
        }
        return true
    }

    private fun invite(player: Player, name: String) {
        val owner = player.uniqueId
        if (name.equals(player.name, true)) { notice(player, "already-owner"); return }
        val visitor = playerId(name)
        if (visitor != null && visitor in access?.companions(owner).orEmpty()) {
            notice(player, "already-companion", "player" to name); return
        }
        val expiresAt = clock() + ApocalypseCampaignAccess.INVITATION_MILLIS
        if (access?.invite(owner, visitor, name) != true) { notice(player, "invite-full"); return }
        val local = visitor?.let(plugin.server::getPlayer)
        if (local != null) notifyGuest(local, player.name)
        else runCatching { channel.publish(ApocalypseCampaignMessage(visitor?.toString(), name, player.name, expiresAt)) }
            .onFailure { plugin.logger.log(Level.WARNING, "Could not announce Apocalypse invitation owner=$owner", it) }
        notice(player, "invite-sent", "player" to name, "owner" to player.name)
    }

    private fun notifyGuest(target: Player, owner: String) {
        if (!target.isOnline || !target.hasPermission("arcevents.play")) return
        target.sendEventMessage(locale.render("apocalypse.campaign-control.invite-received", target,
            mapOf("owner" to locale.text(owner))).clickEvent(ClickEvent.runCommand("/events apocalypse join $owner")))
    }

    private fun changeCompanion(player: Player, name: String, approved: Boolean) {
        val visitor = playerId(name)
        if (visitor == null) { notice(player, "player-unknown"); return }
        if (visitor == player.uniqueId) { notice(player, "already-owner"); return }
        val acl = access ?: return
        acl.setCompanion(player.uniqueId, visitor, approved, ownerName = player.name, visitorName = name).whenComplete { _, failure -> work.onMain {
            if (plugin.server.getPlayer(player.uniqueId) !== player) return@onMain
            if (failure != null) {
                plugin.logger.log(Level.WARNING, "Could not change Apocalypse companion owner=${player.uniqueId}", failure)
                notice(player, "access-failed")
            } else notice(player, if (approved) "companion-added" else "companion-removed", "player" to name)
        } }
    }

    private fun notice(player: Player, key: String, vararg values: Pair<String, String>) {
        player.sendEventMessage(locale.render("apocalypse.campaign-control.$key", player,
            values.associate { (name, value) -> name to locale.text(value) }))
    }

    private companion object {
        const val CLOCK_SKEW_MS = 60_000L
        val ACTIONS = setOf("common", "my", "friends", "join", "campaign", "invite", "companion", "revoke")
    }
}
