package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.entity.Zombie
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector

/** Only the operator's crosshair can select a target. The lower gun can still hit cover. */
internal object BuilderTurretAim {
    data class Shot(val impact: Location, val target: Zombie?)

    fun trace(
        area: BuilderZombiesArea,
        eye: Location,
        pivot: Location,
        enemies: List<Zombie>,
        walls: List<BoundingBox>,
        range: Double,
    ): Shot? {
        if (!area.contains(eye) || !area.contains(pivot) || range <= 0.0 || !range.isFinite() ||
            !eye.yaw.isFinite() || !eye.pitch.isFinite()) return null

        // The pivot projects half a block forward. It must not poke through a wall beside the seat.
        val arm = Vector(pivot.x - eye.x, 0.0, pivot.z - eye.z)
        val reach = arm.length()
        if (reach > 0.0) {
            val base = Location(eye.world, eye.x, pivot.y, eye.z)
            if (obstruction(area, base, arm.multiply(1.0 / reach), reach, walls) != null)
                return Shot(pivot.clone(), null)
        }

        val origin = eye.toVector()
        val look = eye.direction
        var distance = range
        var target: Zombie? = null
        for (mob in enemies) {
            if (!mob.isValid || mob.isDead || mob.world !== eye.world) continue
            val hit = mob.boundingBox.rayTrace(origin, look, distance) ?: continue
            distance = origin.distance(hit.hitPosition)
            target = mob
        }
        val cover = obstruction(area, eye, look, distance, walls)
        val aim = cover ?: origin.add(look.multiply(distance))
        val direction = aim.clone().subtract(pivot.toVector())
        val length = direction.length()
        // A point directly under the seat or behind the barrel cannot turn the gun backwards.
        if (length < .0001 || arm.dot(direction) < 0.0) return Shot(pivot.clone(), null)
        direction.multiply(1.0 / length)
        val stop = obstruction(area, pivot, direction, minOf(length, range), walls)
        if (stop != null) return Shot(stop.toLocation(pivot.world), null)
        if (length > range) return Shot(pivot.clone().add(direction.multiply(range)), null)
        return Shot(aim.toLocation(eye.world), target.takeIf { cover == null })
    }

    /** Clip against loaded chunks and the private wrecks before querying native block shapes. */
    private fun obstruction(
        area: BuilderZombiesArea, from: Location, direction: Vector, distance: Double, walls: List<BoundingBox>,
    ): Vector? {
        val origin = from.toVector()
        var limit = area.loadedRange(from, direction, distance)
        var blocked = limit < distance
        for (wall in walls) {
            if (wall.contains(origin)) return origin
            val hit = wall.rayTrace(origin, direction, limit) ?: continue
            limit = origin.distance(hit.hitPosition)
            blocked = true
        }
        if (limit <= 0.0) return origin
        return from.world.rayTraceBlocks(from, direction, limit, FluidCollisionMode.NEVER, true)?.hitPosition
            ?: if (blocked) origin.add(direction.clone().multiply(limit)) else null
    }
}
