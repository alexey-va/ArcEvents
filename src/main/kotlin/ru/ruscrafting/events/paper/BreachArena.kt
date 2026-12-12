package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.Vector
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.domain.BreachSite
import kotlin.math.abs

/** Deadwood v1, pasted at (0, 64, 0). Both formations face the log structure in the central street. */
internal object BreachArena {
    const val RADIUS = 3.0
    private val formation = listOf(0 to 0, 0 to -2, 0 to 2, 1 to -1, 1 to 1)
    private val centers = mapOf(
        BreachSite.A to Vector(44.5, 67.0, 21.0),
        BreachSite.B to Vector(48.5, 68.0, 51.5),
    )

    fun spawn(world: World, attacking: Boolean, index: Int): Location {
        val (back, offset) = formation[index]
        val x = if (attacking) 80.5 + back else 17.5 - back
        return Location(world, x, 68.0, 43.5 + offset, if (attacking) 90f else -90f, 0f)
    }

    fun center(world: World, site: BreachSite): Location = centers.getValue(site).toLocation(world)

    /** The authored points must never be used on a substituted shared arena. Check before taking inventory. */
    fun checkLayout(arena: ArenaSettings, world: World) {
        check(arena.id == "deadwood" && arena.template == "deadwood-v1" && arena.world == world.name)
        val bounds = requireNotNull(arena.bounds)
        fun checkPoint(point: Location) {
            check(bounds.contains(EventLocation(world.name, point.x, point.y, point.z)) && point.hasArenaFooting()) {
                "Breach point is outside the playable area at $point"
            }
        }
        for (index in formation.indices) {
            checkPoint(spawn(world, true, index))
            checkPoint(spawn(world, false, index))
        }
        for (site in BreachSite.entries) checkPoint(center(world, site))
    }

    /** The caller has already checked the match world. Y is the surface at the player's feet. */
    fun siteAt(location: Location): BreachSite? = centers.entries.firstOrNull { (_, point) ->
        val dx = location.x - point.x
        val dz = location.z - point.z
        abs(location.y - point.y) <= 0.5 && dx * dx + dz * dz <= RADIUS * RADIUS
    }?.key
}
