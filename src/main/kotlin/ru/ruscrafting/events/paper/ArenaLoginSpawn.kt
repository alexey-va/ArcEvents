package ru.ruscrafting.events.paper

import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent
import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.SpawnChangeEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.config.PlayerStateMode

/** A saved logout position must not place the next connection inside a released match. */
internal class ArenaLoginSpawn(private val server: Server, private val settings: () -> ArcEventsConfig) : Listener {
    private data class Snapshot(val lobby: Location, val arenas: List<Pair<World, EventBounds>>, val retired: List<World>) {
        fun protected(at: Location): Boolean {
            val source = at.world
            if (retired.any { it === source }) return true
            return arenas.any { (world, bounds) ->
                world === source && bounds.contains(EventLocation(bounds.minimum.world, at.x, at.y, at.z))
            }
        }
    }

    @Volatile private var snapshot: Snapshot? = null

    // Resolve worlds and their spawn on the server thread. Login only reads this immutable snapshot.
    fun refresh(except: World? = null) {
        val config = settings()
        val lobby = config.lobbyWorld
        snapshot = if (lobby == null || config.playerStateMode != PlayerStateMode.DISPOSABLE) null else {
            val arenas = config.arenas.mapNotNull { arena ->
                val bounds = arena.bounds?.takeIf { arena.enabled } ?: return@mapNotNull null
                server.getWorld(arena.world)?.takeUnless { it === except }?.let { it to bounds }
            }
            val retired = config.retiredArenaWorlds.mapNotNull { name -> server.getWorld(name)?.takeUnless { it === except } }
            server.getWorld(lobby)?.takeUnless { it === except }
                ?.let { Snapshot(it.spawnLocation.clone(), arenas, retired) }
                ?.takeUnless { it.protected(it.lobby) }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun loaded(event: WorldLoadEvent) = refresh()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun unloaded(event: WorldUnloadEvent) = refresh(event.world)

    @EventHandler(priority = EventPriority.MONITOR)
    fun moved(event: SpawnChangeEvent) = refresh()

    @EventHandler(priority = EventPriority.HIGHEST)
    fun login(event: AsyncPlayerSpawnLocationEvent) {
        val state = snapshot ?: return
        if (state.protected(event.spawnLocation)) event.spawnLocation = state.lobby.clone()
    }
}
