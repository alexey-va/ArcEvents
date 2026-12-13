package ru.ruscrafting.events.paper.apocalypse

import com.google.gson.Gson
import org.bukkit.entity.Player
import ru.arc.network.BackendServerId
import ru.arc.network.NetworkPlayerName
import ru.arc.paper.network.BackendTransfer
import ru.arc.paper.network.BackendTransferResult
import ru.arc.redis.RedisOperations
import ru.arc.redis.network.RedisArrivalTicket
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.paper.EventWork
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Null destination means the common world. A destination without a name is the player's own campaign. */
internal data class ApocalypseDestination(val ownerName: String? = null) {
    fun validate() { ownerName?.let(NetworkPlayerName::of) }
}

internal data class ApocalypseArrival(val origin: String, val destination: ApocalypseDestination? = null)

/** A bounded, exact-CAS arrival ticket. The host's player journal owns every admitted expedition. */
internal class ApocalypseNetwork(
    private val redis: RedisOperations,
    private val settings: () -> ArcEventsConfig,
    private val transfer: BackendTransfer,
    private val work: EventWork,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Ticket(val playerId: String, val origin: String, val host: String, val nonce: String, val at: Long,
                              val destination: ApocalypseDestination? = null)
    private data class ReturnTicket(val origin: String, val host: String, val nonce: String, val acknowledged: Boolean = false)
    private val gson = Gson()
    private val key = "arc:events:apocalypse:arrivals:v1"
    private val presence = "arc:events:apocalypse:host:v1"
    private val returns = "arc:events:apocalypse:returns:v1"

    fun advertise(ready: Boolean, campaigns: Boolean = false): CompletableFuture<*> {
        val server = settings().serverId
        val advertised = if (ready) clock().toString() else "0"
        return redis.saveMapEntries(presence, server, advertised, campaignPresence(server), if (campaigns) advertised else "0")
    }

    private fun campaignPresence(server: String) = "$server:campaigns"

    /** Returns the exact submitted ticket so this connection can retry while the host has not consumed it. */
    fun enter(player: Player, destination: ApocalypseDestination? = null, currentConnection: () -> Boolean): CompletableFuture<String?> {
        val id = player.uniqueId.toString()
        val c = settings()
        destination?.validate()
        // Old hosts reject this nonce shape instead of accidentally admitting a personal request to the common world.
        val nonce = (if (destination == null) "" else CAMPAIGN_NONCE) + UUID.randomUUID()
        val ticket = Ticket(id, c.serverId, c.hostServer, nonce, clock(), destination)
        val encoded = gson.toJson(ticket)
        val issued = ticket.receipt(encoded)
        return acknowledgeReturn(player.uniqueId, currentConnection).thenCompose {
            redis.loadMapEntries(presence, if (destination == null) c.hostServer else campaignPresence(c.hostServer))
        }.thenCompose { values ->
            val observed = values.firstOrNull()?.toLongOrNull() ?: 0
            check(clock() - observed in 0..c.network.heartbeatStaleSeconds * 1_000L) { "apocalypse host is unavailable" }
            redis.loadMapEntries(key, id)
        }.thenCompose { values ->
            val old = values.firstOrNull()
            val pending = old?.let { raw -> ticket(raw)?.takeIf { it.receipt(raw).isFresh(clock()) } }
            require(pending == null || pending.playerId == id && pending.origin == ticket.origin && pending.host == ticket.host &&
                sameDestination(pending.destination, ticket.destination)) { "arrival already pending" }
            // A cancelled queue check must not replace a newer request from this connection.
            work.onMain(currentConnection).thenCompose { current ->
                if (!current) CompletableFuture.completedFuture(false)
                else issued.issue(old).thenApply { saved -> check(saved) { "arrival changed" }; true }
            }
        }.thenCompose { saved ->
            if (!saved) CompletableFuture.completedFuture(null)
            else issued.send {
                work.onMain {
                    currentConnection() && issued.isFresh(clock()) &&
                        transfer.connect(player, issued.destination) == BackendTransferResult.SENT
                }
            }.thenApply { sent -> encoded.takeIf { sent } }
        }
    }

    /** A late cancellation can only retire this relay's exact, still unclaimed attempt. */
    fun cancelEntry(playerId: UUID, issued: String): CompletableFuture<Boolean> {
        val route = ticket(issued)
        if (route == null || route.playerId != playerId.toString() || route.origin != settings().serverId ||
            route.host != settings().hostServer) return CompletableFuture.completedFuture(false)
        return redis.compareAndSetMapEntry(key, route.playerId, issued, null)
    }

    fun retryEntry(player: Player, issued: String, currentConnection: () -> Boolean): CompletableFuture<Boolean> {
        val id = player.uniqueId.toString()
        val route = ticket(issued)
        if (route == null || route.playerId != id || route.origin != settings().serverId || route.host != settings().hostServer)
            return CompletableFuture.completedFuture(false)
        val receipt = route.receipt(issued)
        if (!receipt.isFresh(clock())) return CompletableFuture.completedFuture(false)
        return redis.loadMapEntries(key, id).thenCompose { values ->
            if (values.firstOrNull() != issued) CompletableFuture.completedFuture(false)
            else work.onMain {
                if (!currentConnection() || !receipt.isFresh(clock())) false else {
                    // The initial dispatch was accepted. A failed retry cannot revoke that in-flight arrival.
                    transfer.connect(player, receipt.destination)
                    true
                }
            }
        }
    }

    fun arrival(playerId: UUID, currentConnection: () -> Boolean): CompletableFuture<ApocalypseArrival?> {
        val local = settings()
        if (local.serverId != local.hostServer) return CompletableFuture.completedFuture(null)
        val id = playerId.toString()
        return redis.loadMapEntries(key, id).thenCompose { values ->
            val raw = values.single() ?: return@thenCompose CompletableFuture.completedFuture(null)
            val valid = ticket(raw) ?: return@thenCompose redis.compareAndSetMapEntry(key, id, raw, null).thenApply { null }
            if (valid.origin !in local.network.allowedOrigins) return@thenCompose CompletableFuture.completedFuture(null)
            valid.receipt(raw).consume(playerId, BackendServerId.of(local.serverId), clock) { work.onMain(currentConnection) }.thenApply { consumed ->
                if (consumed) ApocalypseArrival(valid.origin, valid.destination) else null
            }
        }
    }

    /** The host persists the issued nonce in PARKED before sending the player. There is no expiry. */
    fun prepareReturn(playerId: UUID, origin: String): CompletableFuture<String> {
        val current = settings()
        if (current.serverId != current.hostServer || origin !in current.network.allowedOrigins)
            return CompletableFuture.failedFuture(IllegalArgumentException("Unrecognized Apocalypse return route"))
        val ticket = ReturnTicket(origin, current.serverId, UUID.randomUUID().toString())
        val id = playerId.toString()
        return redis.loadMapEntries(returns, id).thenCompose { values ->
            val previous = values.firstOrNull()
            require(previous == null || returnTicket(previous).host == current.serverId) { "Return belongs to another host" }
            redis.compareAndSetMapEntry(returns, id, previous, gson.toJson(ticket))
        }.thenApply { saved ->
            check(saved) { "Apocalypse return changed during preparation" }
            ticket.nonce
        }
    }

    fun returnPending(playerId: UUID, origin: String, nonce: String): CompletableFuture<Boolean> {
        val expected = ReturnTicket(origin, settings().serverId, nonce)
        val id = playerId.toString()
        return redis.loadMapEntries(returns, id).thenCompose { values ->
            val raw = values.firstOrNull()
            if (raw == null) {
                // Missing Redis data does not prove arrival. Re-arm from the host's durable journal.
                redis.compareAndSetMapEntry(returns, id, null, gson.toJson(expected)).thenApply { saved ->
                    check(saved) { "Apocalypse return changed during recovery" }
                    true
                }
            } else {
                val actual = returnTicket(raw)
                check(actual.copy(acknowledged = false) == expected) { "Apocalypse return identity changed" }
                CompletableFuture.completedFuture(!actual.acknowledged)
            }
        }
    }

    fun clearAcknowledgedReturn(playerId: UUID, origin: String, nonce: String): CompletableFuture<Boolean> =
        redis.compareAndSetMapEntry(returns, playerId.toString(), gson.toJson(ReturnTicket(origin, settings().serverId, nonce, true)), null)

    fun cancelReturn(playerId: UUID, origin: String, nonce: String): CompletableFuture<Boolean> {
        val issued = gson.toJson(ReturnTicket(origin, settings().serverId, nonce))
        return redis.compareAndSetMapEntry(returns, playerId.toString(), issued, null).thenCompose { removed ->
            if (removed) CompletableFuture.completedFuture(true) else clearAcknowledgedReturn(playerId, origin, nonce)
        }
    }

    /** Only the recorded origin, observing the player on its current connection, can acknowledge this nonce. */
    fun acknowledgeReturn(playerId: UUID, currentConnection: () -> Boolean): CompletableFuture<Boolean> {
        val id = playerId.toString()
        val current = settings()
        return redis.loadMapEntries(returns, id).thenCompose { values ->
            val raw = values.firstOrNull() ?: return@thenCompose CompletableFuture.completedFuture(false)
            val ticket = returnTicket(raw)
            if (ticket.acknowledged || ticket.origin != current.serverId || ticket.host != current.hostServer) CompletableFuture.completedFuture(false)
            else work.onMain(currentConnection).thenCompose { present ->
                if (present) redis.compareAndSetMapEntry(returns, id, raw, gson.toJson(ticket.copy(acknowledged = true)))
                else CompletableFuture.completedFuture(false)
            }
        }
    }

    private fun returnTicket(raw: String): ReturnTicket {
        require(raw.length <= 512)
        return gson.fromJson(raw, ReturnTicket::class.java).also {
            BackendServerId.of(it.origin)
            BackendServerId.of(it.host)
            require(UUID.fromString(it.nonce).toString() == it.nonce)
        }
    }

    private fun ticket(raw: String): Ticket? = runCatching {
        require(raw.length <= 1024)
        gson.fromJson(raw, Ticket::class.java).also {
            val nonce = if (it.destination == null) it.nonce else {
                require(it.nonce.startsWith(CAMPAIGN_NONCE))
                it.destination.validate()
                it.nonce.removePrefix(CAMPAIGN_NONCE)
            }
            require(UUID.fromString(it.playerId).toString() == it.playerId && UUID.fromString(nonce).toString() == nonce)
            BackendServerId.of(it.origin)
            BackendServerId.of(it.host)
            require(it.at in 1..(Long.MAX_VALUE - TICKET_LIFETIME_MS))
        }
    }.getOrNull()

    private fun Ticket.receipt(raw: String) = RedisArrivalTicket(
        redis, key, UUID.fromString(playerId), BackendServerId.of(host), at, at + TICKET_LIFETIME_MS, raw,
    )

    private fun sameDestination(first: ApocalypseDestination?, second: ApocalypseDestination?): Boolean =
        if (first == null || second == null) first == second else first.ownerName.equals(second.ownerName, ignoreCase = true)

    companion object {
        private const val CAMPAIGN_NONCE = "campaign:"
        const val TICKET_LIFETIME_MS = 30_000L
    }
}
