package ru.ruscrafting.events.paper

import org.bukkit.Server
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val SOURCE_MANIFEST = ".arcevents-source.json"
internal const val SOURCE_ARTIFACTS = ".arcevents-source"
internal const val MAX_MANIFEST_BYTES = 16_384L
internal const val MAX_RESOURCE_BYTES = 64 * 1024 * 1024

/** WorldCreator.name uses minecraft:<lowercase name> for dedicated worlds since Paper 26.1. */
internal class ArenaWorldPaths(container: Path, level: Path? = null) {
    val container = container.toAbsolutePath().normalize()
    private val level = level?.toAbsolutePath()?.normalize()
    val root = this.level?.resolve("dimensions/minecraft") ?: this.container

    fun checkRoot() {
        require(Files.isDirectory(container, NOFOLLOW_LINKS) && (level == null ||
            level.parent == container && Files.isDirectory(level, NOFOLLOW_LINKS) &&
            Files.isDirectory(root.parent, NOFOLLOW_LINKS) && Files.isDirectory(root, NOFOLLOW_LINKS))) {
            "Unsafe arena world container"
        }
    }

    fun dedicated(name: String): Boolean {
        if (!NAME.matches(name) || name == "." || name == "..") return false
        val main = level?.fileName?.toString()?.lowercase() ?: return true
        return name.lowercase() !in setOf(main, "${main}_nether", "${main}_the_end", "overworld", "the_nether", "the_end")
    }

    fun folder(name: String): Path {
        require(dedicated(name)) { "ArcEvents requires a dedicated world with a simple name" }
        return root.resolve(if (level == null) name else name.lowercase())
    }

    /** Paper still imports separate named worlds on the first WorldCreator call. */
    fun source(name: String): Path {
        checkRoot()
        val destination = folder(name)
        val legacy = container.resolve(name)
        val source = if (level != null && !Files.notExists(legacy, NOFOLLOW_LINKS)) legacy else destination
        require(Files.notExists(source, NOFOLLOW_LINKS) || Files.isDirectory(source, NOFOLLOW_LINKS)) {
            "Unsafe arena world directory: $source"
        }
        return source
    }

    fun requireWorldData(source: Path) {
        val metadata = if (source.parent == container) "level.dat" else "data/paper/metadata.dat"
        require(Files.isRegularFile(source.resolve(metadata), NOFOLLOW_LINKS)) { "Arena is missing $metadata" }
    }

    /**
     * Paper moves native data and deletes the entire old root. Publish only our known files ahead of it.
     * A retry may find our identical metadata, never another dimension or a half-migrated world.
     */
    fun preserveOwnership(source: Path, template: String) {
        if (level == null || source.parent != container) return
        val destination = folder(source.fileName.toString())
        requireWorldData(source)
        // Paper recursively moves legacy data. Never let a linked subtree participate in the import.
        Files.walk(source).use { paths ->
            require(paths.noneMatch(Files::isSymbolicLink)) { "Legacy arena contains a symbolic link" }
        }
        val packaged = PackagedArenaTemplates.find(template)
        val files = buildMap {
            put(Path.of(ARENA_TEMPLATE_MARKER), 128L)
            if (packaged != null || ReviewedImportedArenaTemplates.find(template) != null)
                put(Path.of(SOURCE_MANIFEST), MAX_MANIFEST_BYTES)
            packaged?.files?.forEach { put(Path.of(SOURCE_ARTIFACTS, it.destination), MAX_RESOURCE_BYTES.toLong()) }
        }
        for ((relative, limit) in files) {
            val file = source.resolve(relative)
            require(!Files.isSymbolicLink(file.parent) && Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                Files.size(file) in 1..limit) { "Missing or unsafe legacy arena file: $relative" }
        }
        require(Files.readString(source.resolve(ARENA_TEMPLATE_MARKER)).trim() == template)
        if (!Files.notExists(destination, NOFOLLOW_LINKS)) {
            val expected = files.keys + files.keys.mapNotNull { it.parent } + setOf(Path.of(""))
            Files.walk(destination).use { paths ->
                val found = paths.limit(expected.size + 1L).map { path ->
                    require(!Files.isSymbolicLink(path)) { "Symbolic link in arena dimension" }
                    destination.relativize(path)
                }.toList().toSet()
                require(found == expected && files.keys.all { relative ->
                    Files.isRegularFile(destination.resolve(relative), NOFOLLOW_LINKS) &&
                        Files.mismatch(source.resolve(relative), destination.resolve(relative)) == -1L
                }) { "Refusing to merge legacy arena $source with existing dimension $destination" }
            }
            return
        }
        ArenaStagingFiles(root).publishOwned(destination.fileName.toString(), template) { stage ->
            for (relative in files.keys) {
                val target = stage.resolve(relative)
                Files.createDirectories(target.parent)
                Files.copy(source.resolve(relative), target, NOFOLLOW_LINKS)
            }
        }
    }

    companion object {
        private val NAME = Regex("[A-Za-z0-9_.-]+")

        // Keep the 1.21.11 ABI. A failure from the new API must never fall back to the old layout.
        fun from(server: Server): ArenaWorldPaths {
            val level = try {
                server.javaClass.getMethod("getLevelDirectory").invoke(server) as Path
            } catch (_: NoSuchMethodException) {
                null
            }
            return ArenaWorldPaths(server.worldContainer.toPath(), level)
        }
    }
}
