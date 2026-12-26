package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketListenerPriority
import com.github.retrooper.packetevents.event.PacketReceiveEvent
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientKeepAlive
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerKeepAlive
import org.bukkit.entity.Player
import ru.ruscrafting.events.domain.ZombiesPhase
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/** One builder practice only. Player state and logging stay on the main thread. */
internal class ZombiesLatency(private val logger: Logger) : PacketListenerAbstract(PacketListenerPriority.MONITOR), AutoCloseable {
    private class Slot(val number: Int, val user: User?) {
        val link = ZombiesLink()
        val spikes = ZombiesSpikeLog()
        var shots = 0
        var last: String? = null
    }

    private val slots = linkedMapOf<UUID, Slot>()
    private val links = ConcurrentHashMap<User, ZombiesLink>()
    private var traceUntil = 0L
    private var previousPulse: Long? = null
    private var slowestPulse = 0L
    private var unregister: (() -> Unit)? = null

    fun start(players: Collection<Player>) {
        val api = PacketEvents.getAPI()
        players.forEachIndexed { index, player ->
            val slot = Slot(index + 1, api?.playerManager?.getUser(player))
            slots[player.uniqueId] = slot
            slot.user?.let { links[it] = slot.link }
        }
        if (links.isNotEmpty()) {
            unregister = { api.eventManager.unregisterListener(this) }
            api.eventManager.registerListener(this)
        }
    }

    override fun onPacketSend(event: PacketSendEvent) {
        val link = links[event.user] ?: return
        if (event.isCancelled) return
        link.outgoing.incrementAndGet()
        when (event.packetType) {
            PacketType.Play.Server.KEEP_ALIVE -> {
                val id = WrapperPlayServerKeepAlive(event).id
                link.sent(id, millis())
                event.tasksAfterSend.add(Runnable { link.written(id, millis()) })
            }
            PacketType.Play.Server.CHUNK_DATA -> link.chunks.incrementAndGet()
            PacketType.Play.Server.ENTITY_METADATA -> link.metadata.incrementAndGet()
            PacketType.Play.Server.ENTITY_EQUIPMENT -> link.equipment.incrementAndGet()
            PacketType.Play.Server.PARTICLE -> link.particles.incrementAndGet()
            PacketType.Play.Server.SET_SLOT, PacketType.Play.Server.SET_PLAYER_INVENTORY -> link.items.incrementAndGet()
        }
    }

    override fun onPacketReceive(event: PacketReceiveEvent) {
        val link = links[event.user] ?: return
        if (event.isCancelled) return
        link.incoming.incrementAndGet()
        if (event.packetType == PacketType.Play.Client.KEEP_ALIVE) {
            link.replied(WrapperPlayClientKeepAlive(event).id, millis())
        }
    }

    fun pulse(now: Long) {
        previousPulse?.let { slowestPulse = maxOf(slowestPulse, now - it) }
        previousPulse = now
        for ((user, link) in links) {
            if (!link.queueProbe(millis())) continue
            try {
                ChannelHelper.runInEventLoop(user.channel) { link.ranProbe(millis()) }
            } catch (_: RuntimeException) {
                // A channel can close between the disconnect and the main-thread quit event.
                links.remove(user, link)
                link.detach()
            }
        }
    }

    fun shot(id: UUID) {
        slots[id]?.let { it.shots++ }
    }

    fun report(players: List<Player>, now: Long, phase: ZombiesPhase, wave: Int, actors: Int, area: BuilderZombiesArea) {
        val gap = slowestPulse
        slowestPulse = 0L
        val trace = now < traceUntil
        val rows = players.mapNotNull { player ->
            val slot = slots[player.uniqueId] ?: return@mapNotNull null
            val at = player.location
            val sector = when {
                !area.outsideTunnel(at) -> "tunnel"
                at.y >= area.anchor.y + 8.5 -> "roof"
                area.atDefensePoint(at) -> "bunker"
                else -> "yard"
            }
            val ping = player.ping
            val connected = slot.user != null && links.containsKey(slot.user)
            val window = slot.link.take(millis())
            slot.last = "sector=$sector phase=$phase wave=$wave players=${players.size} actors=$actors " +
                "ping_ms=$ping max_two_tick_gap_ms=$gap slot=${slot.number} channel=$connected shots=${slot.shots} ${window.fields()}"
            slot.shots = 0
            slot.spikes.record(now, ping, gap, window) to slot
        }
        // Keep the unaffected teammate's simultaneous reading for comparison.
        if (trace || rows.any { it.first }) {
            for ((spike, slot) in rows) {
                val reason = if (spike) "spike" else if (trace) "trace" else "peer"
                logger.info("Zombies latency ${slot.last} reason=$reason")
            }
        }
    }

    fun debug(action: String, now: Long): String {
        when (action) {
            "on" -> traceUntil = now + 60_000
            "off" -> traceUntil = 0
        }
        val header = ArcEventsDebug.snapshot("zombies_latency" to "active", "trace_ms" to (traceUntil - now).coerceAtLeast(0),
            "players" to slots.size, "channels" to links.size)
        return header + slots.values.mapNotNull { it.last }.joinToString("") { "\nZombies latency $it" }
    }

    fun forget(id: UUID) {
        slots.remove(id)?.user?.let { links.remove(it) }
    }

    override fun close() {
        links.clear()
        slots.clear()
        val release = unregister
        unregister = null
        try {
            release?.invoke()
        } catch (failure: Exception) {
            logger.warning("Zombies latency listener already inactive (${failure.javaClass.simpleName})")
        }
    }

    private companion object {
        fun millis() = System.nanoTime() / 1_000_000L
    }
}

/** PacketEvents observes only non-silent traffic. No packet contents or identifiers leave this object. */
internal class ZombiesLink {
    private class Request(val sent: Long, var written: Long? = null)
    internal data class Window(
        val before: Long?, val write: Long?, val reply: Long?, val pending: Long?, val loop: Long?,
        val inbound: Int, val outbound: Int, val chunks: Int, val metadata: Int, val particles: Int, val equipment: Int, val items: Int,
    ) {
        fun fields() = "ka_id_age_ms=${before ?: "-"} ka_write_ms=${write ?: "-"} ka_reply_ms=${reply ?: "-"} " +
            "ka_pending_ms=${pending ?: "-"} loop_ms=${loop ?: "-"} in=$inbound out=$outbound chunks=$chunks meta=$metadata " +
            "particles=$particles equipment=$equipment items=$items"
    }

    val incoming = AtomicInteger()
    val outgoing = AtomicInteger()
    val chunks = AtomicInteger()
    val metadata = AtomicInteger()
    val particles = AtomicInteger()
    val equipment = AtomicInteger()
    val items = AtomicInteger()
    private val requests = linkedMapOf<Long, Request>()
    private var slowest: Request? = null
    private var age: Long? = null
    private var reply: Long? = null
    private var probe: Long? = null
    private var loop: Long? = null

    @Synchronized fun queueProbe(now: Long): Boolean {
        if (probe != null) return false
        probe = now
        return true
    }

    @Synchronized fun detach() {
        probe = null
        requests.clear()
    }

    @Synchronized fun ranProbe(now: Long) {
        probe?.let { loop = maxOf(loop ?: 0L, now - it) }
        probe = null
    }

    @Synchronized fun sent(id: Long, now: Long) {
        if (requests.size >= 8) requests.remove(requests.keys.first())
        requests[id] = Request(now)
    }

    @Synchronized fun written(id: Long, now: Long) {
        requests[id]?.written = now
    }

    @Synchronized fun replied(id: Long, now: Long) {
        val request = requests.remove(id) ?: return
        val elapsed = now - request.sent
        // Purpur alternate keepalive uses Util.getMillis(). Other issuers may use arbitrary IDs.
        val before = (request.sent - id).takeIf { it in 0..30_000L }
        if (elapsed < 0 || elapsed + (before ?: 0L) < (reply ?: 0L) + (age ?: 0L)) return
        age = before
        slowest = request
        reply = elapsed
    }

    @Synchronized fun take(now: Long): Window {
        val oldest = requests.values.firstOrNull()?.let { now - it.sent }
        val queued = probe?.let { now - it }
        val write = slowest?.let { request -> request.written?.minus(request.sent) }
        val sample = Window(age, write, reply, oldest, listOfNotNull(loop, queued).maxOrNull(),
            incoming.getAndSet(0), outgoing.getAndSet(0), chunks.getAndSet(0), metadata.getAndSet(0),
            particles.getAndSet(0), equipment.getAndSet(0), items.getAndSet(0))
        slowest = null
        age = null
        reply = null
        loop = null
        return sample
    }
}

/** Report the first slow sample and every new peak. Only suppress repeated or falling values. */
internal class ZombiesSpikeLog {
    private var until = 0L
    private var highPing = 0
    private var highGap = 0L
    private var highLoop = 0L
    private var highKeepAlive = 0L

    fun record(now: Long, ping: Int, gap: Long, window: ZombiesLink.Window): Boolean {
        val loop = window.loop ?: 0L
        val keepAlive = maxOf((window.before ?: 0L) + (window.reply ?: 0L), window.pending ?: 0L)
        val newWindow = now >= until
        val log = (ping >= 150 && (newWindow || ping > highPing)) ||
            (gap >= 250 && (newWindow || gap > highGap)) ||
            (loop >= 100 && (newWindow || loop > highLoop)) ||
            (keepAlive >= 200 && (newWindow || keepAlive > highKeepAlive))
        if (log && newWindow) until = now + 5_000
        highPing = if (newWindow) ping else maxOf(highPing, ping)
        highGap = if (newWindow) gap else maxOf(highGap, gap)
        highLoop = if (newWindow) loop else maxOf(highLoop, loop)
        highKeepAlive = if (newWindow) keepAlive else maxOf(highKeepAlive, keepAlive)
        return log
    }
}
