package ru.ruscrafting.events.paper

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.generator.ChunkGenerator
import org.bukkit.generator.WorldInfo
import java.util.Random

class EmptyArenaChunkGenerator : ChunkGenerator() {
    // A blank import stage has no surface for Paper to find. The loaded arena uses its configured lobby.
    override fun getFixedSpawnLocation(world: World, random: Random): Location? =
        if (world.name.startsWith(ArenaStagingFiles.PREFIX)) Location(world, .5, 65.0, .5) else null

    override fun generateNoise(
        worldInfo: WorldInfo,
        random: Random,
        chunkX: Int,
        chunkZ: Int,
        chunkData: ChunkData,
    ) = Unit

    override fun shouldGenerateNoise(): Boolean = false
    override fun shouldGenerateSurface(): Boolean = false
    override fun shouldGenerateCaves(): Boolean = false
    override fun shouldGenerateDecorations(): Boolean = false
    override fun shouldGenerateMobs(): Boolean = false
    override fun shouldGenerateStructures(): Boolean = false
}
