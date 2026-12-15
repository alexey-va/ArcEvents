package ru.ruscrafting.events.paper

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class ArenaWorldPathsTest : FunSpec({
    test("modern dimensions keep their generator and native metadata across stage publication") {
        val container = Files.createTempDirectory("arena-dimensions")
        val worlds = ArenaWorldPaths(container, container.resolve("custom"))
        val root = Files.createDirectories(container.resolve("custom/dimensions/minecraft"))
        val directory = root.resolve("events_fishing")
        worlds.source("Events_Fishing") shouldBe directory
        ArenaWorldGeneratorRegistry.generatorFor(worlds, "custom") shouldBe null
        ArenaStagingFiles(worlds.root).createGeneratedWorld(directory.fileName.toString(), FishingArenaGenerator.TEMPLATE)
        (ArenaWorldGeneratorRegistry.generatorFor(worlds, "Events_Fishing") is FishingArenaGenerator) shouldBe true
        Files.writeString(directory.resolve("level.dat"), "stray legacy data")
        shouldThrow<IllegalArgumentException> { worlds.requireWorldData(directory) }
        Files.createDirectories(directory.resolve("data/paper"))
        Files.writeString(directory.resolve("data/paper/metadata.dat"), "native")
        worlds.requireWorldData(directory)
        Files.exists(container.resolve("Events_Fishing")) shouldBe false
    }

    test("Paper can remove the legacy root after generator selection without losing the source or marker") {
        val container = Files.createTempDirectory("arena-migration")
        val worlds = ArenaWorldPaths(container, container.resolve("custom"))
        Files.createDirectories(worlds.root)
        val name = "events_b5"
        val source = Files.createDirectory(container.resolve(name))
        val artifact = "$SOURCE_ARTIFACTS/map.schem"
        Files.writeString(source.resolve("level.dat"), "legacy")
        Files.writeString(source.resolve(ARENA_TEMPLATE_MARKER), "ttt-minecraft-b5-v1\n")
        Files.writeString(source.resolve(SOURCE_MANIFEST), "manifest")
        Files.createDirectory(source.resolve(SOURCE_ARTIFACTS))
        Files.writeString(source.resolve(artifact), "schematic")
        Files.createDirectory(source.resolve("region"))
        val destination = worlds.folder(name)
        repeat(2) {
            (ArenaWorldGeneratorRegistry.generatorFor(worlds, name) is EmptyArenaChunkGenerator) shouldBe true
            Files.readString(destination.resolve(artifact)) shouldBe "schematic"
            Files.readString(destination.resolve(SOURCE_MANIFEST)) shouldBe "manifest"
            Files.exists(destination.resolve("region")) shouldBe false
            Files.exists(destination.resolve("level.dat")) shouldBe false
            Files.isDirectory(source.resolve("region")) shouldBe true
        }
        Files.move(source, container.resolve("old-backup"))
        worlds.source(name) shouldBe destination
        (ArenaWorldGeneratorRegistry.generatorFor(worlds, name) is EmptyArenaChunkGenerator) shouldBe true
    }

    test("migration cannot adopt, overwrite or merge an existing dimension or follow links") {
        val container = Files.createTempDirectory("arena-collision")
        val worlds = ArenaWorldPaths(container, container.resolve("custom"))
        Files.createDirectories(worlds.root)
        val name = "events_fishing"
        val source = Files.createDirectory(container.resolve(name))
        val template = FishingArenaGenerator.TEMPLATE
        Files.writeString(source.resolve(ARENA_TEMPLATE_MARKER), template)
        Files.writeString(source.resolve("level.dat"), "legacy")
        val linkedRegion = Files.createSymbolicLink(source.resolve("region"), container)
        shouldThrow<IllegalArgumentException> { worlds.preserveOwnership(source, template) }
        Files.exists(worlds.folder(name)) shouldBe false
        Files.delete(linkedRegion)
        val destination = Files.createDirectory(worlds.folder(name))
        shouldThrow<IllegalArgumentException> { worlds.preserveOwnership(source, template) }
        Files.writeString(destination.resolve(ARENA_TEMPLATE_MARKER), template)
        val foreign = Files.writeString(destination.resolve("keep"), "foreign")
        shouldThrow<IllegalArgumentException> { worlds.preserveOwnership(source, template) }
        Files.readString(foreign) shouldBe "foreign"
        Files.move(destination, worlds.root.resolve("elsewhere"))
        Files.createSymbolicLink(destination, worlds.root.resolve("elsewhere"))
        shouldThrow<IllegalArgumentException> { worlds.preserveOwnership(source, template) }
        Files.readString(foreign) shouldBe "foreign"
        listOf("../events", "alias/../events", "custom", "custom_nether", "overworld", "the_end").forEach {
            shouldThrow<IllegalArgumentException> { worlds.source(it) }
        }
        Files.move(worlds.root, worlds.root.resolveSibling("original"))
        Files.createSymbolicLink(worlds.root, worlds.root.resolveSibling("original"))
        shouldThrow<IllegalArgumentException> { worlds.source(name) }
    }
})
