package ru.ruscrafting.events.paper

import io.papermc.paper.event.entity.EntityMoveEvent
import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.Plugin

/** Only the current match chooses targets and deals damage. Paper owns navigation, gravity and pushing. */
internal class BuilderZombieNavigator(
    private val plugin: Plugin,
    private val area: BuilderZombiesArea,
    private val owns: (Entity) -> Boolean,
    private val standing: (Player) -> Boolean,
) : Listener, AutoCloseable {
    internal class Pursuit(var lane: Int) {
        var nextPlan = 0L
        var destination: Location? = null
        var lastTarget: Location? = null
        var victim: Player? = null
        var detour = 0
    }

    private var registered = false
    private val pushes by lazy { registerCollisions() }
    private var cursor = 0
    private var first = 0
    private var pulse = 0L
    private var remaining = 0

    // Paper can skip EntityMoveEvent entirely when there are no listeners.
    // Keep this hot event off Survival, the arena host and idle Spawn.
    fun watchMovement(checkMove: (EntityMoveEvent) -> Unit) {
        plugin.server.pluginManager.registerEvent(EntityMoveEvent::class.java, this, EventPriority.HIGHEST, { _, raw ->
            val event = raw as EntityMoveEvent
            if (event.entity is Zombie && event.hasChangedPosition()) checkMove(event)
        }, plugin, true)
        registered = true
    }

    fun initialize(mob: Zombie): Pursuit {
        // A non-collidable actor also fails Paper's isPushable check, even for exempt UUIDs.
        // On older servers without the pair event, keep block physics and fail closed for pushes.
        mob.isCollidable = pushes
        // Never allow an actor to leave through a portal. Paper 26.3 also keeps portal cooldown
        // entities ticking outside activation range, where PEACEFUL rejects a native player target.
        mob.portalCooldown = 20 * 7_200
        mob.server.mobGoals.removeAllGoals(mob)
        mob.pathfinder.apply {
            setCanOpenDoors(false)
            setCanPassDoors(false)
            setCanFloat(false)
        }
        return Pursuit(cursor++)
    }

    private fun registerCollisions(): Boolean {
        // Added after the 1.21.11 compile baseline. Only subscribe while a practice is running.
        val type = try {
            Class.forName("io.papermc.paper.event.entity.EntityCollideWithEntityEvent").asSubclass(Event::class.java)
        } catch (_: ClassNotFoundException) {
            return false
        }
        val entities = type.getMethod("getEntities")
        plugin.server.pluginManager.registerEvent(type, this, EventPriority.HIGHEST, { _, event ->
            val pair = entities.invoke(event) as List<*>
            if (!allowCollision(pair[0] as Entity, pair[1] as Entity)) (event as Cancellable).isCancelled = true
        }, plugin, true)
        registered = true
        return true
    }

    internal fun allowCollision(first: Entity, second: Entity): Boolean {
        val a = first is Zombie && owns(first)
        val b = second is Zombie && owns(second)
        if (a == b) return true
        val other = if (a) second else first
        return other is Player && standing(other)
    }

    /** At most four native searches per two ticks across the whole match. */
    fun beginPulse(size: Int): Int {
        pulse++
        remaining = 4
        val start = first % size
        first = (start + remaining) % size
        return start
    }

    fun pursue(mob: Zombie, route: Pursuit, players: List<Pair<Player, Location>>) {
        val finder = mob.pathfinder
        if (players.isEmpty()) {
            if (mob.target != null) mob.target = null
            if (finder.hasPath()) finder.stopPathfinding()
            route.destination = null
            route.victim = null
            route.nextPlan = 0
            return
        }
        val at = mob.location
        val nearest = players.minBy { it.second.distanceSquared(at) }
        val preferred = players[route.lane.mod(players.size)]
        val distance = nearest.second.distanceSquared(at)
        val (victim, to) = if (distance <= 25 || distance * 2 + 225 < preferred.second.distanceSquared(at)) nearest else preferred
        // Keep our selection even if PEACEFUL declines the native target. Location paths still work.
        val current = mob.target
        if (route.victim !== victim || current != null && current !== victim) {
            route.victim = victim
            mob.target = victim
            route.nextPlan = 0
            route.destination = null
        }
        if (route.nextPlan > pulse || remaining == 0) return
        route.nextPlan = pulse + 4 + route.lane.mod(3)
        if (at.distanceSquared(to) <= 1.6 && area.clearLine(mob.eyeLocation, victim.eyeLocation)) {
            if (finder.hasPath()) finder.stopPathfinding()
            route.destination = null
            return
        }
        if (finder.hasPath() && (route.destination?.distanceSquared(at) ?: 0.0) > 4 &&
            (route.lastTarget?.distanceSquared(to) ?: Double.MAX_VALUE) < 4) return

        val goal = if (route.detour > 0) area.routePoint(at, route.detour) else area.chasePoint(at, to, route.lane)
        remaining--
        val path = goal?.takeIf(area::safePathNode)?.let(finder::findPath)
        val points = path?.points
        if (path == null || points.isNullOrEmpty() || points.any { !area.safePathNode(it) } ||
            !finder.moveTo(path, 1.0)) {
            if (finder.hasPath()) finder.stopPathfinding()
            // Shorten the detour when a native diagonal would cut back through a wreck.
            route.detour = when (route.detour) { 0 -> 5; 5 -> 1; else -> 0 }
            route.destination = null
            return
        }
        route.detour = 0
        route.destination = goal
        route.lastTarget = to
    }

    fun replan(mob: Zombie, route: Pursuit) {
        mob.pathfinder.stopPathfinding()
        route.detour = 1
        route.destination = null
        route.lane++
        route.nextPlan = pulse + 1
    }

    override fun close() {
        if (registered) HandlerList.unregisterAll(this)
        registered = false
    }
}
