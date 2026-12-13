package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.network.QueueEntry
import java.nio.file.Files
import java.util.UUID

class ArenaPoolTest : StringSpec({
    "Spawn leases a builder practice locally without exposing an arena to the network" {
        val root = Files.createTempDirectory("arcevents-builder-pool-")
        try {
            val default = ArcEventsConfig.load(root)
            val file = root.resolve("config.yml")
            Files.writeString(file, Files.readString(file).replace("server-id: parkour", "server-id: spawn"))
            val spawn = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ spawn }) { _, _ -> true }
            val publicArenas = pool.readyIds()
            val anchor = EventLocation("builder_flat", .5, 64.0, .5)
            val arena = ArenaSettings("builder-zombies", true, anchor.world, "", anchor, anchor, null, listOf(anchor), emptyList())
            val id = QueueEntry.newPracticeMatchId()
            ArenaPool({ default }) { _, _ -> true }.reserveBuilderPractice(id, arena) shouldBe null
            Files.writeString(file, Files.readString(file).replace("server-id: spawn", "server-id: parkour")
                .replace("node-mode: RELAY", "node-mode: HOST"))
            val host = ArcEventsConfig.inspect(root)
            val parkour = ArenaPool({ host }) { _, _ -> true }
            val original = parkour.readyIds()
            parkour.reserveBuilderPractice(id, arena) shouldBe arena
            parkour.release(id)
            parkour.readyIds() shouldBe original
            pool.reserveBuilderPractice(UUID.randomUUID(), arena) shouldBe null
            pool.reserveBuilderPractice(id, arena.copy(world = "build_flat")) shouldBe null
            pool.reserveBuilderPractice(id, arena) shouldBe arena
            pool.active() shouldBe arena
            pool.readyIds() shouldBe publicArenas
            pool.reserveBuilderPractice(QueueEntry.newPracticeMatchId(), arena) shouldBe null
            pool.release(UUID.randomUUID())
            pool.active() shouldBe arena
            pool.release(id)
            pool.active() shouldBe null
        } finally { root.toFile().deleteRecursively() }
    }

    "mode maps are ready defaults and stay inside their own explicit and auto choices" {
        val root = Files.createTempDirectory("arcevents-combat-pool-")
        try {
            val ready = mutableSetOf("alpha", "beta", "deadwood", "riot-in-prison")
            Files.writeString(root.resolve("config.yml"), hostConfig("beta", ready))
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { arena, _ -> arena.id in ready }
            val id = UUID(0L, 0L)

            pool.reserve(id, mode = EventMode.TTT)?.id shouldBe "riot-in-prison"
            pool.release(id)
            pool.reserve(id, mode = EventMode.GUN_GAME)?.id shouldBe "deadwood"
            pool.release(id)
            pool.reserve(id, "deadwood", EventMode.TTT) shouldBe null
            pool.reserve(id, "riot-in-prison", EventMode.GUN_GAME) shouldBe null
            pool.reserve(id, "alpha", EventMode.GUN_GAME)?.id shouldBe "alpha"
            pool.release(id)
            pool.reserve(id, "auto", EventMode.GUN_GAME)?.id shouldBe "alpha"
            pool.release(id)
            pool.reserve(UUID(0L, 2L), "auto", EventMode.TTT)?.id shouldBe "riot-in-prison"
            pool.clear()

            ready.remove("deadwood")
            pool.reserve(id, "deadwood", EventMode.GUN_GAME) shouldBe null
            pool.reserve(id, mode = EventMode.GUN_GAME)?.id shouldBe "beta"
        } finally { root.toFile().deleteRecursively() }
    }

    "zombies own a dedicated lease and cannot enter the ordinary combat rotation" {
        val root = Files.createTempDirectory("arcevents-zombies-pool-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { _, _ -> true }
            pool.selectNext("zombies") shouldBe false
            pool.reserve(UUID.randomUUID(), "zombies", ru.ruscrafting.events.domain.EventMode.GUN_GAME) shouldBe null
            val id = UUID.randomUUID()
            pool.reserve(id, mode = ru.ruscrafting.events.domain.EventMode.ZOMBIES)?.id shouldBe "zombies"
            pool.reserve(UUID.randomUUID(), mode = ru.ruscrafting.events.domain.EventMode.ZOMBIES) shouldBe null
            pool.release(id)
            (pool.reserve(UUID.randomUUID())?.id in listOf("alpha", "beta")) shouldBe true
        } finally { root.toFile().deleteRecursively() }
    }

    "fishing leases only its dedicated arena and leaves public rotation intact" {
        val root = Files.createTempDirectory("arcevents-fishing-pool-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { _, _ -> true }
            pool.selectNext("fishing") shouldBe false
            pool.reserve(UUID.randomUUID(), "fishing", ru.ruscrafting.events.domain.EventMode.GUN_GAME) shouldBe null
            pool.selectNext("beta") shouldBe true
            pool.reserve(UUID.randomUUID(), mode = ru.ruscrafting.events.domain.EventMode.FISHING)?.id shouldBe "fishing"
            pool.clear()
            (pool.reserve(UUID.randomUUID())?.id in listOf("alpha", "beta")) shouldBe true
        } finally { root.toFile().deleteRecursively() }
    }

    "disasters use their own arena without entering the combat rotation" {
        val root = Files.createTempDirectory("arcevents-mode-arena-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig() + "\narcade: {disasters: {arena: {enabled: true, world: arcevents_disasters}}}\n")
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { _, _ -> true }
            pool.selectNext("disasters") shouldBe false
            pool.reserve(UUID.randomUUID(), "disasters", ru.ruscrafting.events.domain.EventMode.GUN_GAME) shouldBe null
            pool.reserve(UUID.randomUUID(), "disasters", ru.ruscrafting.events.domain.EventMode.DISASTERS)?.id shouldBe "disasters"
            pool.clear()
            (pool.reserve(UUID.randomUUID())?.id in listOf("alpha", "beta")) shouldBe true
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "one-shot selection leases one ready arena until the matching release" {
        val root = Files.createTempDirectory("arcevents-pool-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { _, _ -> true }
            val matchId = UUID.fromString("00000000-0000-0000-0000-000000000042")

            pool.selectNext("beta") shouldBe true
            pool.reserve(matchId)?.id shouldBe "beta"
            pool.entries().first { it.id == "beta" }.active shouldBe true
            pool.entries().none { it.next } shouldBe true
            pool.reserve(UUID.randomUUID()) shouldBe null
            pool.release(UUID.randomUUID())
            pool.active()?.id shouldBe "beta"
            pool.release(matchId)
            pool.active() shouldBe null
            pool.selectNext("alpha") shouldBe true
            pool.clear()
            pool.entries().none { it.next || it.active } shouldBe true
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "automatic selection is reproducible for a match id" {
        val root = Files.createTempDirectory("arcevents-pool-deterministic-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val matchId = UUID.fromString("10000000-0000-0000-2000-000000000001")

            ArenaPool({ config }) { _, _ -> true }.reserve(matchId)?.id shouldBe
                ArenaPool({ config }) { _, _ -> true }.reserve(matchId)?.id
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "configured default arena is used until the creator chooses another map" {
        val root = Files.createTempDirectory("arcevents-pool-default-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig(defaultArena = "beta"))
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { _, _ -> true }

            pool.reserve(UUID.randomUUID())?.id shouldBe "beta"
            pool.clear()
            pool.selectNext("alpha") shouldBe true
            pool.reserve(UUID.randomUUID())?.id shouldBe "alpha"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "explicit automatic selection overrides the configured default arena" {
        val root = Files.createTempDirectory("arcevents-pool-explicit-auto-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig(defaultArena = "beta"))
            val config = ArcEventsConfig.inspect(root)
            val matchId = UUID.fromString("10000000-0000-0000-2000-000000000000")
            ArenaPool({ config }) { _, _ -> true }.reserve(matchId, "auto")?.id shouldBe "alpha"
            ArenaPool({ config }) { _, _ -> true }.apply {
                selectNext("auto")
            }.reserve(matchId)?.id shouldBe "alpha"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "configured default falls back to another ready arena" {
        val root = Files.createTempDirectory("arcevents-pool-default-fallback-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig(defaultArena = "beta"))
            val config = ArcEventsConfig.inspect(root)
            val pool = ArenaPool({ config }) { arena, _ -> arena.id == "alpha" }

            pool.reserve(UUID.randomUUID())?.id shouldBe "alpha"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "availability stops after the first ready arena" {
        val root = Files.createTempDirectory("arcevents-pool-availability-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val inspected = mutableListOf<String>()
            val pool = ArenaPool({ config }) { arena, _ ->
                inspected += arena.id
                arena.id == "alpha"
            }

            pool.anyReady() shouldBe true
            inspected shouldBe listOf("alpha")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "availability reuses a recent runtime inspection" {
        val root = Files.createTempDirectory("arcevents-pool-availability-cache-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val inspected = mutableListOf<String>()
            var current = config
            var now = 1_000L
            val pool = ArenaPool(
                settings = { current },
                ready = { arena, _ ->
                    inspected += arena.id
                    arena.id == "alpha"
                },
                clock = { now },
            )

            pool.anyReady() shouldBe true
            pool.anyReady() shouldBe true
            inspected shouldBe listOf("alpha")

            current = ArcEventsConfig.inspect(root)
            pool.anyReady() shouldBe true
            inspected shouldBe listOf("alpha", "alpha")

            now += 5 * 60_000L
            pool.anyReady() shouldBe true
            inspected shouldBe listOf("alpha", "alpha", "alpha")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "reload clears a selected arena that is no longer runtime ready" {
        val root = Files.createTempDirectory("arcevents-pool-reload-")
        try {
            Files.writeString(root.resolve("config.yml"), hostConfig())
            val config = ArcEventsConfig.inspect(root)
            val ready = mutableSetOf("alpha", "beta")
            val pool = ArenaPool({ config }) { arena, _ -> arena.id in ready }

            pool.selectNext("beta") shouldBe true
            ready.remove("beta")
            pool.reconfigure()

            pool.entries().none { it.next } shouldBe true
            pool.reserve(UUID.randomUUID(), "beta") shouldBe null
            pool.readyIds() shouldBe listOf("alpha")
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}) {
    companion object {
        private fun hostConfig(defaultArena: String = "", arenaIds: Set<String> = setOf("alpha", "beta")): String {
            val spawns = "      - '3,65,3,0,0'"
            fun arena(world: String) = """
                |    enabled: true
                |    world: $world
                |    template: ''
                |    lobby: '1,65,1,0,0'
                |    spectator: '2,65,2,0,0'
                |    minimum: '0,60,0'
                |    maximum: '100,100,100'
                |    spawns:
                |$spawns
                |    loot-spawns: []
            """.trimMargin()
            val arenas = arenaIds.joinToString("\n") { id -> "  $id:\n${arena("arena_$id")}" }
            return """
                |enabled: true
                |server-id: parkour
                |node-mode: HOST
                |host-server: parkour
                |default-arena: '$defaultArena'
                |network:
                |  enabled: true
                |  allowed-origins: [spawn, survival, parkour]
                |  queue-entry-seconds: 300
                |  reservation-seconds: 45
                |  heartbeat-seconds: 5
                |  heartbeat-stale-seconds: 20
                |  transfer-on-reservation: true
                |  return-to-origin: true
                |ttt: {minimum-players: 4, maximum-players: 16, preparation-seconds: 30, countdown-seconds: 8, round-seconds: 600, post-round-seconds: 12, traitor-player-ratio: 4, detective-minimum-players: 6, traitor-credits: 2, detective-credits: 1, body-despawn-seconds: 600}
                |arenas:
                |$arenas
            """.trimMargin() + "\n"
        }
    }
}
