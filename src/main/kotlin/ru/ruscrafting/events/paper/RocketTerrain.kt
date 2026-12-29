package ru.ruscrafting.events.paper

import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.math.BlockVector3
import com.sk89q.worldguard.WorldGuard
import com.sk89q.worldguard.protection.flags.Flags
import com.sk89q.worldguard.protection.flags.StateFlag
import com.sk89q.worldguard.protection.regions.ProtectedRegion
import io.github.pylonmc.rebar.block.BlockStorage
import me.angeschossen.lands.api.LandsIntegration
import org.bukkit.ExplosionResult
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.TileState
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Waterlogged
import org.bukkit.block.data.type.Bed
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import ru.arc.paper.protection.PaperBlockProtection
import java.util.logging.Level
import kotlin.math.abs
import kotlin.random.Random

private val claimWorlds = setOf("vanilla", "world_iris_survival", "world_nether", "world_the_end")
private val resourceWorlds = setOf("mining", "survival_nether", "vanilla_nether")

/** Bind only on Survival. A missing provider is never a wilderness answer. */
internal fun rocketTerrain(plugin: Plugin, serverId: String, arena: (Location) -> Boolean): (Player, Location) -> Unit {
    if (serverId != "survival") return { _, _ -> }
    val manager = plugin.server.pluginManager
    var warned = false
    fun unavailable(failure: Throwable) {
        if (!warned) plugin.logger.log(Level.WARNING,
            "RPG terrain damage suspended: cannot verify wilderness and explosion protection", failure)
        warned = true
    }
    val terrain = try {
        val provider = requireNotNull(manager.getPlugin("Lands")?.takeIf { it.isEnabled }) { "Lands is not enabled" }
        val wilderness = RocketWilderness(plugin, provider)
        val rebar = manager.getPlugin("Rebar")
        RocketTerrain(arena, wilderness::unclaimed, { block ->
            val guard = manager.getPlugin("WorldGuard")
            guard == null || guard.isEnabled && outsideRegions(block)
        }, { block ->
            // Rebar handles the explosion event itself. Never offer it a machine or its inventory.
            PaperBlockProtection.isProtected(block) ||
                rebar != null && (!rebar.isEnabled || BlockStorage.isRebarBlock(block))
        })
    } catch (failure: Exception) {
        unavailable(failure)
        return { _, _ -> }
    } catch (failure: LinkageError) {
        unavailable(failure)
        return { _, _ -> }
    }
    return { player, at ->
        try {
            terrain.detonate(player, at)
            warned = false
        } catch (failure: Exception) {
            unavailable(failure)
        } catch (failure: LinkageError) {
            unavailable(failure)
        }
    }
}

private class RocketWilderness(plugin: Plugin, private val provider: Plugin) {
    private val lands = LandsIntegration.of(plugin)
    @Volatile private var ready = false
    init { lands.onLoad { ready = true } }

    fun unclaimed(world: World, cx: Int, cz: Int): Boolean {
        check(provider.isEnabled && ready) { "Lands claim data unavailable" }
        val claims = lands.getWorld(world)
        // These resource worlds explicitly have no claims. If Lands starts managing one, honour it.
        if (claims == null) return world.name in resourceWorlds
        return claims.world === world && claims.getLandByUnloadedChunk(cx, cz) == null
    }
}

private fun outsideRegions(block: Block): Boolean {
    val manager = WorldGuard.getInstance().platform.regionContainer.get(BukkitAdapter.adapt(block.world)) ?: return false
    val regions = manager.getApplicableRegions(BlockVector3.at(block.x, block.y, block.z))
    return regions.regions.none { it.id != ProtectedRegion.GLOBAL_REGION } &&
        regions.queryState(null, Flags.OTHER_EXPLOSION, Flags.BLOCK_BREAK) != StateFlag.State.DENY
}

/** Trace a short fan through air and soft blocks. Protected cells stop the ray just like bedrock. */
internal class RocketTerrain(
    private val arena: (Location) -> Boolean,
    private val unclaimed: (World, Int, Int) -> Boolean,
    private val outsideRegion: (Block) -> Boolean,
    private val protected: (Block) -> Boolean = PaperBlockProtection::isProtected,
    private val publish: (EntityExplodeEvent) -> Boolean = { it.callEvent() },
) {
    fun detonate(player: Player, at: Location) {
        val world = at.world
        if (world.name !in claimWorlds && world.name !in resourceWorlds || arena(at)) return
        val chunks = mutableMapOf<Long, Boolean>()
        val costs = mutableMapOf<Long, Double>()
        val candidates = linkedMapOf<Block, Material>()
        fun accessible(x: Int, y: Int, z: Int): Boolean {
            if (y !in world.minHeight until world.maxHeight) return false
            val cx = x shr 4
            val cz = z shr 4
            return world.isChunkLoaded(cx, cz) && chunks.getOrPut(org.bukkit.Chunk.getChunkKey(cx, cz)) {
                unclaimed(world, cx, cz)
            }
        }
        fun allowed(block: Block): Boolean {
            val location = block.location
            return world.worldBorder.isInside(location) && !arena(location) && !protected(block) && outsideRegion(block)
        }
        if (!accessible(at.blockX, at.blockY, at.blockZ) || !allowed(at.block)) return
        for (step in steps) {
            var strength = Random.nextDouble(2.5, 3.0)
            var previous = Long.MIN_VALUE
            val point = at.toVector()
            while (strength > 0) {
                val x = point.blockX
                val y = point.blockY
                val z = point.blockZ
                val key = Block.getBlockKey(x, y, z)
                if (previous != key) {
                    if (!accessible(x, y, z)) break
                    val cost = costs.getOrPut(key) {
                        val block = world.getBlockAt(x, y, z)
                        if (!allowed(block)) Double.POSITIVE_INFINITY else resistance(block)
                    }
                    strength -= cost
                    if (strength <= 0) break
                    if (cost > 0) {
                        val block = world.getBlockAt(x, y, z)
                        candidates[block] = block.type
                    }
                    previous = key
                }
                strength -= STEP
                point.add(step)
            }
        }
        if (candidates.isEmpty()) return
        // Zero yield: a single nugget must not turn into a vein of ore or XP.
        val event = EntityExplodeEvent(player, at.clone(), candidates.keys.toMutableList(), 0f, ExplosionResult.DESTROY_WITH_DECAY)
        if (!publish(event) || event.isCancelled || !player.isOnline || player.world !== world || player.isDead) return
        chunks.clear()
        if (!accessible(at.blockX, at.blockY, at.blockZ) || !allowed(at.block)) return
        // Listeners may veto, remove, add or replace blocks. Only the original intersection is ours.
        val retained = event.blockList().toHashSet()
        for ((block, type) in candidates) {
            if (block !in retained || !accessible(block.x, block.y, block.z) || block.type != type ||
                !allowed(block) || !resistance(block).isFinite()) continue
            block.setType(Material.AIR, true)
        }
    }

    private fun resistance(block: Block): Double {
        val type = block.type
        if (type.isAir) return 0.0
        if (type.hardness < 0f || type.blastResistance > 8f || type == Material.TNT ||
            type == Material.NOTE_BLOCK || type == Material.TRIPWIRE || block.isLiquid ||
            block.getState(false) is TileState) return Double.POSITIVE_INFINITY
        val data = block.blockData
        if (data is Bisected || data is Bed || data is Waterlogged && data.isWaterlogged) return Double.POSITIVE_INFINITY
        return .12 + .25 * type.blastResistance
    }

    private companion object {
        const val STEP = .4
        val steps = buildList {
            for (x in -2..2) for (y in -2..2) for (z in -2..2) {
                if (maxOf(abs(x), abs(y), abs(z)) == 2) add(Vector(x, y, z).normalize().multiply(STEP))
            }
        }
    }
}
