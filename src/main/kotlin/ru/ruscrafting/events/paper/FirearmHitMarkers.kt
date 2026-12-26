package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.event.PacketListenerAbstract
import com.github.retrooper.packetevents.event.PacketListenerPriority
import com.github.retrooper.packetevents.event.PacketSendEvent
import com.github.retrooper.packetevents.event.UserDisconnectEvent
import com.github.retrooper.packetevents.netty.channel.ChannelHelper
import com.github.retrooper.packetevents.protocol.packettype.PacketType
import com.github.retrooper.packetevents.protocol.player.User
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerClearTitles
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleSubtitle
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleText
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleTimes
import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/** Observe ordinary packets and emit private markers in the same order as the player's connection. */
internal class FirearmHitMarkers(private val tasks: LifecycleTaskScope, private val logger: Logger) :
    PacketListenerAbstract(PacketListenerPriority.MONITOR) {
    private val slots = ConcurrentHashMap<User, HitTitleSlot>()
    @Volatile private var closed = false

    init {
        PacketEvents.getAPI().eventManager.registerListener(this)
    }

    private fun slot(user: User) = slots.computeIfAbsent(user) { HitTitleSlot(it::sendPacketSilently) }

    fun show(player: Player, critical: Boolean, lethal: Boolean = false) {
        if (closed || !player.isOnline) return
        val user = PacketEvents.getAPI().playerManager.getUser(player) ?: return
        val current = slot(user)
        val ping = player.ping
        val token = Any()
        if (tasks.runLater(HitTitleSlot.TICKS) { onChannel(user) { slots[user]?.expire(token) } } == null) return
        onChannel(user) { if (!closed && slots[user] === current) current.flash(token, critical, lethal, ping) }
    }

    override fun onPacketSend(event: PacketSendEvent) {
        if (event.isCancelled) return
        val type = event.packetType
        if (type != PacketType.Play.Server.SET_TITLE_TIMES && type != PacketType.Play.Server.SET_TITLE_TEXT &&
            type != PacketType.Play.Server.SET_TITLE_SUBTITLE && type != PacketType.Play.Server.CLEAR_TITLES) return
        val current = if (closed) slots[event.user] ?: return else slot(event.user)
        when (type) {
            PacketType.Play.Server.SET_TITLE_TIMES -> with(WrapperPlayServerSetTitleTimes(event)) {
                current.times(fadeInTicks, stayTicks, fadeOutTicks)
            }
            PacketType.Play.Server.SET_TITLE_TEXT -> current.title()
            PacketType.Play.Server.SET_TITLE_SUBTITLE -> current.subtitle(WrapperPlayServerSetTitleSubtitle(event).subtitle)
            PacketType.Play.Server.CLEAR_TITLES -> current.clear(WrapperPlayServerClearTitles(event).reset)
        }
    }

    override fun onUserDisconnect(event: UserDisconnectEvent) {
        slots.remove(event.user)
    }

    private fun onChannel(user: User, action: () -> Unit): CompletableFuture<Unit> {
        val done = CompletableFuture<Unit>()
        try {
            ChannelHelper.runInEventLoop(user.channel) {
                try {
                    if (ChannelHelper.isOpen(user.channel)) action()
                    done.complete(Unit)
                } catch (failure: Exception) {
                    done.completeExceptionally(failure)
                }
            }
        } catch (failure: Exception) {
            done.completeExceptionally(failure)
        }
        return done.whenComplete { _, failure ->
            if (failure != null) logger.log(Level.WARNING, "Could not update firearm hit title", failure)
        }
    }

    fun closeAsync(): CompletableFuture<Unit> {
        closed = true
        val drains = slots.map { (user, current) -> onChannel(user) { current.release() } }
        return CompletableFuture.allOf(*drains.toTypedArray()).whenComplete { _, _ ->
            PacketEvents.getAPI().eventManager.unregisterListener(this)
            slots.clear()
        }.thenApply { Unit }
    }
}

/** Client title state for one connection. All calls run on its event loop. */
internal class HitTitleSlot(
    private val send: (PacketWrapper<*>) -> Unit,
    private val now: () -> Long = System::nanoTime,
) {
    private data class Times(val fadeIn: Int = 10, val stay: Int = 70, val fadeOut: Int = 20) {
        val duration = (fadeIn.toLong() + stay + fadeOut) * TICK_NS
    }

    private var saved = Times()
    private var titleEnd: Long? = null
    private var stagedSubtitle = false
    private var owner: Any? = null

    fun flash(token: Any, critical: Boolean, lethal: Boolean = false, pingMillis: Int = 0) {
        // Leave an extra one-way delay after a foreign title, capped for exceptional RTTs.
        // Our own duration is in client ticks and does not grow with latency.
        val grace = GRACE_NS + pingMillis.coerceIn(0, 500) * 500_000L
        if (stagedSubtitle || titleEnd?.let { now() - it < grace } == true) return
        if (owner == null) send(WrapperPlayServerSetTitleTimes(0, TICKS.toInt() - 1, 1))
        owner = token
        send(WrapperPlayServerSetTitleText(when {
            lethal -> ZombiesHudIcons.lethalHit
            critical -> ZombiesHudIcons.headHit
            else -> ZombiesHudIcons.bodyHit
        }))
    }

    fun expire(token: Any) {
        if (owner === token) release()
    }

    fun release() {
        if (owner == null) return
        owner = null
        // SET_TITLE_TIMES restarts a visible title. Retire our own glyph before restoring the clock.
        send(WrapperPlayServerClearTitles(false))
        send(WrapperPlayServerSetTitleTimes(saved.fadeIn, saved.stay, saved.fadeOut))
    }

    fun title() {
        release()
        stagedSubtitle = false
        titleEnd = now() + saved.duration
    }

    fun subtitle(text: Component) {
        release()
        // A subtitle may arrive before its title. A hit must never reveal or discard it.
        stagedSubtitle = text != Component.empty() && titleEnd?.let { now() - it < 0 } != true
    }

    fun times(fadeIn: Int, stay: Int, fadeOut: Int) {
        release()
        saved = Times(if (fadeIn < 0) saved.fadeIn else fadeIn, if (stay < 0) saved.stay else stay,
            if (fadeOut < 0) saved.fadeOut else fadeOut)
        val time = now()
        if (titleEnd?.let { time - it < 0 } == true) titleEnd = time + saved.duration
    }

    fun clear(reset: Boolean) {
        if (reset) {
            owner = null
            saved = Times()
        } else release()
        titleEnd = null
        stagedSubtitle = false
    }

    companion object {
        const val TICKS = 4L
        private const val TICK_NS = 50_000_000L
        // Allow two extra client ticks for network and render jitter.
        private const val GRACE_NS = 2 * TICK_NS
    }
}
