package ru.ruscrafting.events.paper

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class ArenaWorldGeneratorRegistryTest : StringSpec({
    "original apocalypse resolves its content owner before enable and preserves the prototype identity" {
        val container = Files.createTempDirectory("arcevents-original-generator-")
        val original = Files.createDirectory(container.resolve("arcevents_apocalypse_v2"))
        Files.writeString(original.resolve(ARENA_TEMPLATE_MARKER), "apocalypse-original-v1:68200133")
        val deferred = EmptyArenaChunkGenerator()
        var requested: Long? = null
        ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), original.fileName.toString()) { seed ->
            requested = seed; deferred
        } shouldBe deferred
        requested shouldBe 68200133L
        val legacy = Files.createDirectory(container.resolve("arcevents_apocalypse_v1"))
        Files.writeString(legacy.resolve(ARENA_TEMPLATE_MARKER), "apocalypse-v1:68200133")
        (ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), legacy.fileName.toString()) is ru.ruscrafting.events.paper.apocalypse.ApocalypseChunkGenerator) shouldBe true
    }

    "packaged arena keeps an empty border generator across server restarts" {
        val container = Files.createTempDirectory("arcevents-generator-")
        val arena = Files.createDirectory(container.resolve("events_b5"))
        Files.writeString(arena.resolve(ARENA_TEMPLATE_MARKER), "ttt-minecraft-b5-v1\n")

        val firstLoad = ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString())
        val secondLoad = ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString())

        (firstLoad is EmptyArenaChunkGenerator) shouldBe true
        (secondLoad is EmptyArenaChunkGenerator) shouldBe true
    }

    "reviewed Counter-Strike world keeps an empty border generator across server restarts" {
        val container = Files.createTempDirectory("arcevents-cs2-generator-")
        val arena = Files.createDirectory(container.resolve("events_inferno"))
        Files.writeString(arena.resolve(ARENA_TEMPLATE_MARKER), "cs2-inferno-v1\n")

        (ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString()) is EmptyArenaChunkGenerator) shouldBe true
    }

    "built-in arena restores its deterministic generator" {
        val container = Files.createTempDirectory("arcevents-citadel-generator-")
        val arena = Files.createDirectory(container.resolve("events_citadel"))
        Files.writeString(arena.resolve(ARENA_TEMPLATE_MARKER), TttCitadelBlueprint.TEMPLATE + "\n")

        (ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString()) is TttCitadelChunkGenerator) shouldBe true
    }

    "fishing archipelago restores its deterministic generator" {
        val container = Files.createTempDirectory("arcevents-fishing-generator-")
        val arena = Files.createDirectory(container.resolve(FishingArenaGenerator.TEMPLATE))
        Files.writeString(arena.resolve(ARENA_TEMPLATE_MARKER), FishingArenaGenerator.TEMPLATE + "\n")

        (ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString()) is FishingArenaGenerator) shouldBe true
    }

    "retired minigame worlds retain their chunks and marker across upgrades" {
        val container = Files.createTempDirectory("arcevents-retired-")
        val retired = listOf("fishing-v1", "fishing-v2", "fishing-v3", "fishing-v4", "fishing-archipelago-v1",
            "zombies-zero-v1", "zombies-zero-v2", "zombies-zero-v3", "disasters-v1")
        for (template in retired) {
            val arena = Files.createDirectory(container.resolve(template))
            val marker = arena.resolve(ARENA_TEMPLATE_MARKER)
            Files.writeString(marker, "$template\n")
            (ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), template) is EmptyArenaChunkGenerator) shouldBe true
            Files.readString(marker) shouldBe "$template\n"
        }
    }

    "unowned worlds get no generator and corrupt owned markers fail closed" {
        val container = Files.createTempDirectory("arcevents-generator-boundary-")
        Files.createDirectory(container.resolve("ordinary_world"))
        ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), "ordinary_world") shouldBe null
        ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), "../ordinary_world") shouldBe null

        val arena = Files.createDirectory(container.resolve("events_unknown"))
        Files.writeString(arena.resolve(ARENA_TEMPLATE_MARKER), "unreviewed-template\n")
        shouldThrow<IllegalStateException> {
            ArenaWorldGeneratorRegistry.generatorFor(ArenaWorldPaths(container), arena.fileName.toString())
        }
    }
})
