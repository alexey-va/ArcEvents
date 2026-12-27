package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import ru.ruscrafting.events.config.ArcEventsLocale
import java.util.logging.Level

/** The private click target is also the mount. No proxy player, inventory swap or block is needed. */
internal class BuilderTurretSeat(
    private val plugin: Plugin,
    private val owner: Player,
    private val base: Location,
    private val visual: ZombiesGearVisual,
    private val locale: ArcEventsLocale,
    audience: List<Player>,
) : AutoCloseable {
    private fun spawn() = base.world.spawn(base, Interaction::class.java) {
        it.isVisibleByDefault = false
        it.isPersistent = false
        it.isInvulnerable = true
        it.isResponsive = true
        it.interactionWidth = 1.15f
        it.interactionHeight = 1f
    }
    private var seat = spawn()
    private var retryAt = 0L
    val valid get() = seat.isValid
    private var mounted = false
    private var burst = 0
    private var spent = 0
    private var reloadedAt = 0L
    private var nextRound = 0L
    private var nextHint = 0L
    private var lastDisplay = -1

    init {
        if (valid) audience.forEach { it.showEntity(plugin, seat) }
    }

    fun maintain(now: Long, audience: List<Player>) {
        if (valid || now < retryAt) return
        release()
        retryAt = now + 2000
        if (!base.world.isChunkLoaded(base.blockX shr 4, base.blockZ shr 4)) return
        seat = spawn()
        if (valid) audience.forEach { it.showEntity(plugin, seat) }
    }

    fun owns(entity: Entity) = entity === seat

    fun forget(player: Player) {
        if (player.isOnline && player !== owner) player.hideEntity(plugin, seat)
    }

    fun occupiedBy(player: Player) = mounted && player === owner && seat.isValid && player.vehicle === seat

    fun enter(player: Player, area: BuilderZombiesArea, now: Long): Boolean {
        if (owner !== player || !seat.isValid || player.isInsideVehicle || player.isSneaking ||
            player.world !== base.world || player.location.distanceSquared(base) > 16.0) return false
        val eye = player.eyeLocation
        val center = base.clone().add(0.0, .5, 0.0)
        val point = BoundingBox.of(center, .575, .5, .575).rayTrace(eye.toVector(), eye.direction, 4.0)
            ?.hitPosition?.toLocation(base.world) ?: return false
        if (!area.clearLine(eye, point)) return false
        if (!seat.addPassenger(player) || player.vehicle !== seat || !seat.isValid) {
            if (player.vehicle === seat) seat.removePassenger(player)
            return false
        }
        mounted = true
        burst = 0
        nextRound = maxOf(nextRound, now + 200)
        lastDisplay = -1
        try {
            visual.setGunner(player)
        } catch (failure: Exception) {
            release()
            plugin.logger.log(Level.WARNING, "Could not create the mounted turret view", failure)
            return false
        }
        return true
    }

    fun trigger(player: Player, now: Long) {
        refreshBelt(now)
        if (occupiedBy(player) && reloadedAt == 0L && burst == 0) burst = 3
    }

    private fun refreshBelt(now: Long) {
        if (reloadedAt != 0L && now >= reloadedAt) {
            reloadedAt = 0
            spent = 0
        }
    }

    /** Called once per two-tick field pulse. Never catch up with a volley after a lag spike. */
    fun round(now: Long, level: TurretLevel, inWave: Boolean): Int? {
        refreshBelt(now)
        if (!inWave) burst = 0
        val fire = inWave && reloadedAt == 0L && now >= nextRound && (burst > 0 || owner.currentInput.isJump)
        if (fire) {
            if (burst > 0) burst--
            nextRound = now + 100
            if (++spent >= level.magazine) {
                burst = 0
                reloadedAt = now + 3000
            }
        }
        val display = if (reloadedAt != 0L) 0 else level.magazine - spent
        if (display != lastDisplay || now >= nextHint) {
            nextHint = now + 1000
            lastDisplay = display
            val key = if (display == 0) "turret-belt" else "turret-controls"
            owner.sendEventActionBar(locale.render("zombies.field.$key", owner,
                ZombiesHudIcons.turretControls + ("shots" to locale.text(display))))
        }
        return if (fire) (spent - 1) % 3 else null
    }

    fun release() {
        if (!mounted) return
        mounted = false
        burst = 0
        try {
            visual.setGunner(null)
        } catch (failure: Exception) {
            plugin.logger.log(Level.WARNING, "Could not restore the automatic turret view", failure)
        } finally {
            if (owner.vehicle === seat) seat.removePassenger(owner)
        }
    }

    override fun close() {
        try {
            release()
        } finally {
            seat.remove()
        }
    }
}
