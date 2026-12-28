package ru.ruscrafting.events.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.opentest4j.TestAbortedException
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.TttFirearmCatalog
import java.nio.file.Files
import java.nio.file.Path

class ArcEventsConfigTest : StringSpec({
    "combat and UI reads share one immutable snapshot until a validated reload" {
        val root = Files.createTempDirectory("arcevents-combat-snapshot-")
        try {
            val current = ArcEventsConfig.load(root)
            val first = current.weapons
            val ui = current.ui
            (current.weapons === first) shouldBe true
            (current.ui === ui) shouldBe true
            shouldThrow<UnsupportedOperationException> { (first.specs as MutableMap).clear() }
            shouldThrow<UnsupportedOperationException> { (first.visuals as MutableMap).clear() }
            shouldThrow<UnsupportedOperationException> { (first.lootEffect.customModelData as MutableMap).clear() }
            shouldThrow<UnsupportedOperationException> { (ui.menuItems as MutableMap).clear() }
            val file = root.resolve("config.yml")
            Files.writeString(file, Files.readString(file)
                .replace("  particles: true", "  particles: false")
                .replace("sound-preset: original", "sound-preset: sharp"))
            val next = ArcEventsConfig.inspect(root)
            ArcEventsReloadPolicy.validate(current, next, true, "default")
            next.ui.particles shouldBe false
            next.weapons.soundPreset shouldBe FirearmSoundPreset.SHARP
            current.ui.particles shouldBe true
            current.weapons.soundPreset shouldBe FirearmSoundPreset.ORIGINAL
        } finally { root.toFile().deleteRecursively() }
    }

    "arena lookups reuse the validated snapshot and cannot change another reader's protection" {
        val root = Files.createTempDirectory("arcevents-arena-snapshot-")
        try {
            val file = root.resolve("config.yml")
            ArcEventsConfig.load(root)
            val original = Files.readString(file)
                .replace("  spawns: []", "  spawns: ['1,64,1']")
                .replace("  loot-spawns: []", "  loot-spawns: ['2,64,1']")
            Files.writeString(file, original)
            val current = ArcEventsConfig.inspect(root)
            val arenas = current.arenas
            val arena = arenas.single()
            arena.enabled shouldBe false
            arena.playerSpawn.x shouldBe 1.0
            arena.lootSpawns.single().x shouldBe 2.0
            (current.arenas === arenas) shouldBe true
            (current.arena === arena) shouldBe true
            shouldThrow<UnsupportedOperationException> { (arenas as MutableList).clear() }
            shouldThrow<UnsupportedOperationException> { (arena.spawns as MutableList).clear() }
            shouldThrow<UnsupportedOperationException> { (arena.lootSpawns as MutableList).clear() }

            Files.writeString(file, original.replace("'1,64,1'", "'3,64,1'"))
            val candidate = ArcEventsConfig.inspect(root)
            ArcEventsReloadPolicy.validate(current, candidate, matchOrReservationActive = false)
            candidate.arena.playerSpawn.x shouldBe 3.0
            current.arena.playerSpawn.x shouldBe 1.0
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "event locations preserve world alphabet bounds and reject non-finite coordinates" {
        val point = EventLocation("world_0/Area-2.overworld".padEnd(64, 'a'), 0.0, -2048.0, 0.0)
        point.validated() shouldBe point
        point.copy(y = 2048.0).validated()
        for (invalid in listOf("", "a b", "line\n", point.world + "a")) {
            shouldThrow<IllegalArgumentException> { point.copy(world = invalid).validated() }
        }
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            shouldThrow<IllegalArgumentException> { point.copy(x = invalid).validated() }
            shouldThrow<IllegalArgumentException> { point.copy(y = invalid).validated() }
            shouldThrow<IllegalArgumentException> { point.copy(z = invalid).validated() }
        }
    }

    "muzzle sound presets validate strictly and reload during an active round" {
        val root = Files.createTempDirectory("arcevents-sound-preset-")
        try {
            val current = ArcEventsConfig.load(root)
            current.weapons.soundPreset shouldBe FirearmSoundPreset.ORIGINAL
            val configFile = root.resolve("config.yml")
            val original = Files.readString(configFile)
            for (preset in FirearmSoundPreset.entries) {
                Files.writeString(configFile, original.replace("sound-preset: original", "sound-preset: ${preset.name.lowercase()}"))
                val candidate = ArcEventsConfig.inspect(root)
                candidate.weapons.soundPreset shouldBe preset
                candidate.weapons.specs shouldBe current.weapons.specs
                shouldNotThrowAny { ArcEventsReloadPolicy.validate(current, candidate, true, "default") }
            }
            for (invalid in listOf("unknown", "default", "1", "''", "true")) {
                Files.writeString(configFile, original.replace("sound-preset: original", "sound-preset: $invalid"))
                shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }.message shouldBe
                    "weapons.sound-preset must be original, sharp, heavy, or echo"
                current.weapons.soundPreset shouldBe FirearmSoundPreset.ORIGINAL
            }
        } finally { root.toFile().deleteRecursively() }
    }

    "cosmetic VSS laser can reload during an active round" {
        val root = Files.createTempDirectory("arcevents-scope-laser-")
        try {
            val current = ArcEventsConfig.load(root)
            val configFile = root.resolve("config.yml")
            Files.writeString(configFile, Files.readString(configFile).replace(
                "scope-laser:\n    enabled: false", "scope-laser:\n    enabled: true",
            ))
            val candidate = ArcEventsConfig.inspect(root)
            candidate.weapons.scopeLaserEnabled shouldBe true
            shouldNotThrowAny { ArcEventsReloadPolicy.validate(current, candidate, true, "default") }
        } finally { root.toFile().deleteRecursively() }
    }

    "disposable player state is host-only and restart-only" {
        val root = Files.createTempDirectory("arcevents-player-state-mode-")
        try {
            val defaults = ArcEventsConfig.load(root)
            defaults.playerStateMode shouldBe PlayerStateMode.PRESERVE
            val configFile = root.resolve("config.yml")
            val hostConfig = Files.readString(configFile).replace("node-mode: RELAY", "node-mode: HOST")
            Files.writeString(configFile, hostConfig)
            val current = ArcEventsConfig.inspect(root)
            current.playerStateMode shouldBe PlayerStateMode.PRESERVE
            Files.writeString(configFile, hostConfig.replace("mode: PRESERVE", "mode: DISPOSABLE"))
            val disposable = ArcEventsConfig.inspect(root)
            disposable.playerStateMode shouldBe PlayerStateMode.DISPOSABLE
            shouldThrow<IllegalArgumentException> {
                ArcEventsReloadPolicy.validate(current, disposable, matchOrReservationActive = false)
            }

            Files.writeString(
                configFile,
                hostConfig.replace("node-mode: HOST", "node-mode: RELAY")
                    .replace("mode: PRESERVE", "mode: DISPOSABLE"),
            )
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally { root.toFile().deleteRecursively() }
    }

    "zombies configuration keeps its solo team arena and native supply interface under the host lease" {
        val root = Files.createTempDirectory("arcevents-zombies-config-")
        try {
            val relay = ArcEventsConfig.load(root)
            relay.arcade.zombies.minimumPlayers shouldBe 1
            relay.arcade.zombies.maximumPlayers shouldBe 4
            relay.zombies.waves shouldBe 10
            relay.arenas.none { it.id == "zombies" } shouldBe true
            val file = root.resolve("config.yml")
            val original = Files.readString(file).replace("node-mode: RELAY", "node-mode: HOST")
            Files.writeString(file, original)
            val host = ArcEventsConfig.inspect(root)
            host.arenas.single { it.id == "zombies" }.let {
                it.world shouldBe "arcevents_zombies_store"
                it.template shouldBe "zombies-store-v1"
                it.operational(4) shouldBe true
            }
            Files.writeString(file, original.replace("waves: 10", "waves: 12"))
            val changed = ArcEventsConfig.inspect(root)
            shouldNotThrowAny { ArcEventsReloadPolicy.validate(host, changed, false) }
            shouldThrow<IllegalArgumentException> { ArcEventsReloadPolicy.validate(host, changed, true, "zombies") }
            Files.writeString(file, original.replace("waves: 10", "waves: 21"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally { root.toFile().deleteRecursively() }
    }

    "previous bundled world names select fresh maps without rewriting an operator's custom world" {
        val root = Files.createTempDirectory("arcevents-map-upgrade-")
        try {
            ArcEventsConfig.load(root)
            val file = root.resolve("config.yml")
            val host = Files.readString(file).replace("node-mode: RELAY", "node-mode: HOST")
            Files.writeString(file, host.replace("arcevents_fishing_archipelago_v2", "arcevents_fishing_v4")
                .replace("arcevents_zombies_store", "arcevents_zombies_zero_v3")
                .replace("arcevents_disasters_coast", "arcevents_disasters"))
            val arenas = ArcEventsConfig.inspect(root).arenas.associateBy { it.id }
            arenas.getValue("disasters").world shouldBe "arcevents_disasters_coast"
            arenas.getValue("fishing").world shouldBe "arcevents_fishing_archipelago_v2"
            arenas.getValue("zombies").world shouldBe "arcevents_zombies_store"
            Files.writeString(file, host.replace("arcevents_fishing_archipelago_v2", "arcevents_fishing_archipelago"))
            ArcEventsConfig.inspect(root).arenas.single { it.id == "fishing" }.world shouldBe "arcevents_fishing_archipelago_v2"
            Files.writeString(file, host.replace("arcevents_fishing_archipelago_v2", "arcevents_lab_archipelago"))
            ArcEventsConfig.inspect(root).arenas.single { it.id == "fishing" }.world shouldBe "arcevents_lab_archipelago_v2"
            Files.writeString(file, host.replace("arcevents_fishing_archipelago_v2", "local_archipelago"))
            ArcEventsConfig.inspect(root).arenas.single { it.id == "fishing" }.world shouldBe "local_archipelago"
        } finally { root.toFile().deleteRecursively() }
    }

    "fishing is solo and reloads tuned rules only between expeditions" {
        val root = Files.createTempDirectory("arcevents-fishing-config-")
        try {
            val current = ArcEventsConfig.load(root)
            current.arcade.fishing.minimumPlayers shouldBe 1
            current.arcade.fishing.maximumPlayers shouldBe 1
            current.arcade.fishing.countdownSeconds shouldBe 0
            val original = Files.readString(root.resolve("config.yml"))
            Files.writeString(root.resolve("config.yml"), original.replace("catches-per-island: 3", "catches-per-island: 2"))
            val candidate = ArcEventsConfig.inspect(root)
            candidate.fishing.catchesPerIsland shouldBe 2
            shouldNotThrowAny { ArcEventsReloadPolicy.validate(current, candidate, false) }
            shouldThrow<IllegalArgumentException> { ArcEventsReloadPolicy.validate(current, candidate, true, "default") }
            Files.writeString(root.resolve("config.yml"), original.replace("node-mode: RELAY", "node-mode: HOST"))
            val host = ArcEventsConfig.inspect(root)
            host.arenas.single { it.id == "fishing" }.let { arena ->
                arena.world shouldBe "arcevents_fishing_archipelago_v2"
                arena.template shouldBe "fishing-archipelago-v2"
                arena.playerSpawn.z shouldBe 17.5
                arena.playerSpawn.pitch shouldBe 16f
                arena.operational(1) shouldBe true
            }
            current.arenas.none { it.id == "fishing" } shouldBe true
        } finally { root.toFile().deleteRecursively() }
    }

    "fishing prices are configurable positive session credits and reject active reloads" {
        val root = Files.createTempDirectory("arcevents-fishing-prices-")
        try {
            val current = ArcEventsConfig.load(root)
            current.fishing.islands shouldBe 5
            current.arcade.fishing.roundSeconds shouldBe 1800
            val original = Files.readString(root.resolve("config.yml"))
            Files.writeString(root.resolve("config.yml"), original.replace("      knife: 25", "      knife: 30"))
            val candidate = ArcEventsConfig.inspect(root)
            candidate.fishing.prices.getValue(ru.ruscrafting.events.domain.FishingOffer.KNIFE) shouldBe 30
            shouldNotThrowAny { ArcEventsReloadPolicy.validate(current, candidate, false) }
            shouldThrow<IllegalArgumentException> { ArcEventsReloadPolicy.validate(current, candidate, true, "default") }
            Files.writeString(root.resolve("config.yml"), original.replace("      ammo: 8", "      ammo: 0"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally { root.toFile().deleteRecursively() }
    }

    "native trader cannot be disabled during an active fishing expedition" {
        val root = Files.createTempDirectory("arcevents-fishing-dialogs-")
        try {
            ArcEventsConfig.load(root)
            val configFile = root.resolve("config.yml")
            val original = Files.readString(configFile).replace("node-mode: RELAY", "node-mode: HOST")
                .replace("dialogs-enabled: false", "dialogs-enabled: true")
            Files.writeString(configFile, original)
            val current = ArcEventsConfig.inspect(root)
            Files.writeString(configFile, original.replace("dialogs-enabled: true", "dialogs-enabled: false"))
            val candidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny { ArcEventsReloadPolicy.validate(current, candidate, false) }
            shouldThrow<IllegalArgumentException> { ArcEventsReloadPolicy.validate(current, candidate, true, "fishing") }
        } finally { root.toFile().deleteRecursively() }
    }

    "bundled defaults are a safe relay with a disabled arena" {
        val root = Files.createTempDirectory("arcevents-config-")
        try {
            val config = ArcEventsConfig.load(root)
            config.serverId shouldBe "parkour"
            config.nodeMode shouldBe NodeMode.RELAY
            config.arena.enabled shouldBe false
            config.arena.template shouldBe ""
            config.arena.operational(config.ttt.maximumPlayers) shouldBe false
            config.weapons.enabled shouldBe true
            config.weapons.scopeLaserEnabled shouldBe false
            config.weapons.dnaSeconds shouldBe 90
            config.weapons.visual(FirearmId.MCMILLAN).material shouldBe "NETHERITE_SHOVEL"
            config.weapons.visual(FirearmId.MCMILLAN).customModelData shouldBe 0
            config.weapons.visuals.keys shouldBe FirearmId.entries.toSet()
            config.weapons.specs shouldBe TttFirearmCatalog.specs
            config.weapons.lootEffect.enabled shouldBe false
            config.eventControls shouldBe EventControlSettings(
                creatorControlsEnabled = true,
                creatorArenaSelectionEnabled = true,
                adminOverrideEnabled = true,
            )
            config.gameplay.preparationRations shouldBe 4
            config.gameplay.clearInventory shouldBe true
            config.gameplay.medkitHealing shouldBe 8.0
            config.gameplay.traitorBladeCost shouldBe 2
            config.gameplay.detectiveArmorCost shouldBe 1
            config.ttt.countdownSeconds shouldBe 8
            config.ui.dialogsEnabled shouldBe false
            config.ui.lootDisplays shouldBe true
            config.ui.lootDisplay shouldBe LootDisplaySettings(
                enabled = true,
                height = 0.18,
                scale = 0.78,
                viewRange = 0.75,
                animationStepTicks = 5L,
                rotationTicks = 40,
                particleIntervalTicks = 10,
            )
            config.arenaRuntime shouldBe ArenaRuntimeSettings(
                viewDistance = 6,
                simulationDistance = 4,
                preserveImportedDisplays = true,
                maxImportedDisplays = 256,
            )
            config.ui.nameplates shouldBe NameplateSettings(
                enabled = true,
                reconcilePeriodTicks = 2L,
                maxDistance = 32.0,
                lineWidth = 180,
                viewRange = 0.5,
                scale = 0.95,
                verticalOffset = 0.55,
                shadowed = false,
                background = NameplateBackgroundSettings(80, 11, 15, 18),
                hideInvisibleTargets = true,
                hideSpectatorTargets = true,
                requireLineOfSight = true,
                minimumViewAlignment = 0.5,
                healthPriority = 200,
                summaryPriority = 100,
            )
            config.packetChatIsolationEnabled shouldBe true
            config.localChat shouldBe LocalChatSettings(
                enabled = true,
                closeDistance = 8.0,
                normalDistance = 24.0,
                maximumDistance = 36.0,
            )
            config.ui.back shouldBe UiItemSettings("BLUE_STAINED_GLASS_PANE", 11013)
            config.ui.menuItems["main-ttt-spyglass"] shouldBe UiItemSettings("SPYGLASS", 0)
            config.debug.enabled shouldBe false
            config.debug.allowedServerIds shouldBe setOf("lab")
            config.debugMutationsAllowed shouldBe false
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "menu materials and model data are runtime configuration" {
        val root = Files.createTempDirectory("arcevents-menu-item-")
        try {
            ArcEventsConfig.load(root)
            val path = root.resolve("config.yml")
            Files.writeString(path, Files.readString(path).replace(
                "main-ttt-spyglass: {material: SPYGLASS}",
                "main-ttt-spyglass: {material: AMETHYST_SHARD, custom-model-data: 731}",
            ))

            ArcEventsConfig.inspect(root).ui.menuItems["main-ttt-spyglass"] shouldBe
                UiItemSettings("AMETHYST_SHARD", 731)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "live reload separates immediate next-match route-bound and restart-only settings" {
        val root = Files.createTempDirectory("arcevents-reload-")
        try {
            val current = ArcEventsConfig.load(root)
            val original = Files.readString(root.resolve("config.yml"))

            Files.writeString(root.resolve("config.yml"), original.replace("scale: 0.95", "scale: 0.7"))
            val nameplateCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, nameplateCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("round-seconds: 600", "round-seconds: 480"))
            val gameplayCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, gameplayCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("bossbar: true", "bossbar: false"))
            val uiCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, uiCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("heartbeat-seconds: 5", "heartbeat-seconds: 6"))
            val networkCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, networkCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("maximum-distance: 36.0", "maximum-distance: 40.0"))
            val localChatCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, localChatCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("minimum-players: 4", "minimum-players: 5"))
            val capacityCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, capacityCandidate, matchOrReservationActive = true, activeArenaId = "default")
            }

            Files.writeString(root.resolve("config.yml"), original.replace("return-to-origin: true", "return-to-origin: false"))
            val routeCandidate = ArcEventsConfig.inspect(root)
            withClue("route-bound setting") {
                shouldThrow<IllegalArgumentException> {
                    ArcEventsReloadPolicy.validate(
                        current,
                        routeCandidate,
                        matchOrReservationActive = false,
                    )
                }.message shouldBe "network.return-to-origin requires a restart"
            }

            Files.writeString(root.resolve("config.yml"), original.replace("max-displays: 256", "max-displays: 128"))
            val sanitationCandidate = ArcEventsConfig.inspect(root)
            shouldThrow<IllegalArgumentException> {
                ArcEventsReloadPolicy.validate(current, sanitationCandidate, matchOrReservationActive = false)
            }.message shouldBe "imported decoration sanitation requires a restart"

            Files.writeString(root.resolve("config.yml"), original.replace("    enabled: true\n\nui:", "    enabled: false\n\nui:"))
            val packetIsolationCandidate = ArcEventsConfig.inspect(root)
            shouldThrow<IllegalArgumentException> {
                ArcEventsReloadPolicy.validate(current, packetIsolationCandidate, matchOrReservationActive = false)
            }.message shouldBe "chat.packet-isolation.enabled requires a restart"

            Files.writeString(root.resolve("config.yml"), original.replace("damage-per-pellet: 13.0", "damage-per-pellet: 12.0"))
            val weaponBalanceCandidate = ArcEventsConfig.inspect(root)
            shouldNotThrowAny {
                ArcEventsReloadPolicy.validate(current, weaponBalanceCandidate, matchOrReservationActive = false)
            }
            shouldThrow<IllegalArgumentException> {
                ArcEventsReloadPolicy.validate(
                    current,
                    weaponBalanceCandidate,
                    matchOrReservationActive = true,
                    activeArenaId = "default",
                )
            }.message shouldBe "weapons.catalog can reload only while idle"

            val arenaIdentitySource = if ("  world: pvp" in original) {
                original.replaceFirst("  world: pvp", "  world: event_pvp")
            } else {
                original + "\narena:\n  world: event_pvp\n"
            }
            Files.writeString(root.resolve("config.yml"), arenaIdentitySource)
            val arenaIdentityCandidate = ArcEventsConfig.inspect(root)
            withClue("arena identity") {
                shouldThrow<IllegalArgumentException> {
                    ArcEventsReloadPolicy.validate(current, arenaIdentityCandidate, matchOrReservationActive = false)
                }.message shouldBe "arena ids, worlds, templates, enablement, and bounds require a plugin restart"
            }

            Files.writeString(root.resolve("config.yml"), original.replace("server-id: parkour", "server-id: spawn"))
            val identityCandidate = ArcEventsConfig.inspect(root)
            withClue("server identity") {
                shouldThrow<IllegalArgumentException> {
                    ArcEventsReloadPolicy.validate(current, identityCandidate, matchOrReservationActive = false)
                }.message shouldBe "server-id requires a restart"
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "loading an older operator config merges new defaults once without replacing overrides" {
        val root = Files.createTempDirectory("arcevents-config-upgrade-")
        try {
            Files.writeString(root.resolve("config.yml"), "locale:\n  default: en\n")
            ArcEventsConfig.inspect(root).useClientLocale shouldBe false

            val upgraded = ArcEventsConfig.load(root)
            val once = Files.readAllBytes(root.resolve("config.yml"))
            upgraded.defaultLocale shouldBe "en"
            upgraded.useClientLocale shouldBe false
            upgraded.eventControls.creatorControlsEnabled shouldBe true
            upgraded.ui.lootDisplay.scale shouldBe 0.78
            upgraded.localChat.maximumDistance shouldBe 36.0
            Files.readString(root.resolve("config.yml")).contains("\narena:") shouldBe false
            Files.readString(root.resolve("config.yml")).contains("\narenas:") shouldBe false
            Files.readString(root.resolve("config.yml")).contains("\nweapons:") shouldBe false

            ArcEventsConfig.load(root)
            Files.readAllBytes(root.resolve("config.yml")).toList() shouldBe once.toList()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "local chat distances are finite ordered and bounded" {
        val root = Files.createTempDirectory("arcevents-local-chat-")
        try {
            ArcEventsConfig.load(root)
            val original = Files.readString(root.resolve("config.yml"))
            Files.writeString(root.resolve("config.yml"), original.replace("normal-distance: 24.0", "normal-distance: 8.0"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
                .message shouldBe "chat.local distances must increase from close to normal to maximum"

            Files.writeString(root.resolve("config.yml"), original.replace("maximum-distance: 36.0", "maximum-distance: 129.0"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
                .message shouldBe "chat.local.maximum-distance must be between 1 and 128"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "Breach requires a kit countdown and at most five players per side" {
        val root = Files.createTempDirectory("arcevents-breach-settings-")
        try {
            val rules = ArcEventsConfig.load(root).arcade.breach
            rules.minimumPlayers shouldBe 2
            rules.maximumPlayers shouldBe 10
            rules.roundSeconds shouldBe 90
            val config = root.resolve("config.yml")
            val original = Files.readString(config)
            val prefix = original.substringBefore("  breach:\n")
            val suffix = original.removePrefix(prefix)
            for ((from, to) in listOf("maximum-players: 10" to "maximum-players: 11", "countdown-seconds: 5" to "countdown-seconds: 0")) {
                Files.writeString(config, prefix + suffix.replaceFirst(from, to))
                shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    "nameplate config rejects unsafe renderer values" {
        val root = Files.createTempDirectory("arcevents-nameplate-")
        try {
            ArcEventsConfig.load(root)
            val original = Files.readString(root.resolve("config.yml"))
            Files.writeString(root.resolve("config.yml"), original.replace("vertical-offset: 0.55", "vertical-offset: 8.0"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
                .message shouldBe "ui.nameplates.vertical-offset must be between -2 and 4"

            Files.writeString(root.resolve("config.yml"), original.replace("minimum-view-alignment: 0.5", "minimum-view-alignment: 1.5"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
                .message shouldBe "ui.nameplates.minimum-view-alignment must be between -1 and 1"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "enabled host arenas support distinct bounded player spawns and retain the common return point" {
        val root = Files.createTempDirectory("arcevents-arena-")
        try {
            Files.writeString(root.resolve("config.yml"), validHostConfig(spawnCount = 0))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
            Files.writeString(root.resolve("config.yml"), validHostConfig(spawnCount = 1))
            ArcEventsConfig.inspect(root).arena.operational(16) shouldBe true
            ArcEventsConfig.inspect(root).arena.playerSpawn shouldBe ArcEventsConfig.inspect(root).arena.spawns.single()
            val distributed = validHostConfig(spawnCount = 4)
            Files.writeString(root.resolve("config.yml"), distributed)
            val arena = ArcEventsConfig.inspect(root).arena
            arena.spawns.size shouldBe 4
            arena.spawnFor(1, 2).x shouldBe 5.0
            arena.spawnFor(4, 5) shouldBe arena.playerSpawn

            Files.writeString(root.resolve("config.yml"), distributed.replace("'4,65,4,0,0'", "'3.5,65,3.5,0,0'"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
            Files.writeString(root.resolve("config.yml"), distributed.replace("'4,65,4,0,0'", "'400,65,4,0,0'"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "loot catalog rejects two coordinates inside the same block" {
        val bounds = EventBounds(EventLocation("arena", 0.0, 60.0, 0.0), EventLocation("arena", 10.0, 80.0, 10.0))
        val arena = ArenaSettings(
            id = "test",
            enabled = true,
            world = "arena",
            template = "",
            lobby = EventLocation("arena", 1.5, 65.0, 1.5),
            spectator = EventLocation("arena", 2.5, 65.0, 2.5),
            bounds = bounds,
            spawns = listOf(EventLocation("arena", 3.5, 65.0, 3.5)),
            lootSpawns = listOf(EventLocation("arena", 4.1, 65.1, 4.1), EventLocation("arena", 4.9, 65.9, 4.9)),
            weaponCount = 1,
        )

        arena.operational(16) shouldBe false
    }

    "a missing profile in a sparse ops checkout is never populated by the test" {
        val root = Files.createTempDirectory("arcevents-sparse-ops-")
        try {
            val absent = root.resolve("parkour/plugins/ArcEvents")
            shouldThrow<java.nio.file.NoSuchFileException> { inspectProfile(absent) }
            Files.exists(absent) shouldBe false
        } finally { root.toFile().deleteRecursively() }
    }

    "reviewed Parkour host offers six combat maps, disasters and fishing while Zombies is being built" {
        val config = inspectProfile(opsRoot().resolve("parkour/plugins/ArcEvents"))

        config.zombiesArenaEnabled shouldBe false
        config.builderZombiesWorld shouldBe null
        config.retiredZombiesWorld shouldBe "arcevents_zombies_store"
        config.arenas.map(ArenaSettings::id) shouldBe listOf(
            "deadwood",
            "inferno",
            "mirage",
            "nuke",
            "riot-in-prison",
            "ttt-minecraft-b5",
            "disasters",
            "fishing",
        )
        config.defaultArenaId shouldBe "inferno"
        config.canHostBreach shouldBe true
        config.arenas.all { it.operational(config.ttt.maximumPlayers) } shouldBe true
        val classicMaps = config.arenas.filter { it.id in setOf("inferno", "mirage", "nuke", "ttt-minecraft-b5") }
        classicMaps.all { it.spawns.size == 1 && it.lootSpawns.size >= 32 && it.weaponCount == 30 } shouldBe true
        val prison = config.arenas.single { it.id == "riot-in-prison" }
        prison.spawns.size shouldBe 16
        prison.lootSpawns.size shouldBe 40
        prison.weaponCount shouldBe 30
        val deadwood = config.arenas.single { it.id == "deadwood" }
        deadwood.spawns.size shouldBe 16
        deadwood.lootSpawns.isEmpty() shouldBe true
        deadwood.weaponCount shouldBe 0
        config.weapons.visuals.mapValues { (_, visual) -> visual.customModelData } shouldBe mapOf(
            FirearmId.FLINTLOCK to 12367,
            FirearmId.REVOLVER to 12364,
            FirearmId.HAND_CANNON to 2100009,
            FirearmId.DOUBLE_BARREL to 12374,
            FirearmId.FIVE_SEVEN to 2100002,
            FirearmId.G36 to 2100003,
            FirearmId.AEK_971 to 2100001,
            FirearmId.RPL_20 to 2100006,
            FirearmId.VEPR_12 to 2100007,
            FirearmId.M1_GARAND to 2100004,
            FirearmId.VSS_VINTOREZ to 2100008,
            FirearmId.MCMILLAN to 2100005,
        )
        config.ui.lootDisplays shouldBe true
        config.packetChatIsolationEnabled shouldBe true
        config.weapons.lootEffect.enabled shouldBe false
        config.weapons.lootEffect.customModelData.values.toSet() shouldBe setOf(2, 3, 4, 5, 6)
    }

    "native world items and practice share Parkour's Gold Guns models" {
        val host = inspectProfile(opsRoot().resolve("parkour/plugins/ArcEvents"))
        val spawn = inspectProfile(opsRoot().resolve("classic/plugins/ArcEvents"))
        val survival = inspectProfile(opsRoot().resolve("classic_survival/plugins/ArcEvents"))
        host.weapons.visuals.values.map { it.material }.toSet() shouldBe setOf("PAPER")
        spawn.weapons.visuals shouldBe host.weapons.visuals
        for (id in packedEventVisuals.keys) {
            survival.weapons.visual(id) shouldBe host.weapons.visual(id)
        }
    }

    "old stock visual pairs migrate without touching custom models or the event catalog" {
        val root = Files.createTempDirectory("arcevents-visuals-")
        try {
            val path = root.resolve("config.yml")
            val initial = ArcEventsConfig.load(root)
            val original = Files.readString(path)
            val old = original
                .replace("flintlock: {material: IRON_HORSE_ARMOR, custom-model-data: 0}", "flintlock: {material: CROSSBOW, custom-model-data: 2100101}")
                .replace("revolver: {material: IRON_HORSE_ARMOR, custom-model-data: 0}", "revolver: {material: CROSSBOW, custom-model-data: 2100102}")
                .replace("hand_cannon: {material: BLAZE_ROD, custom-model-data: 0}", "hand_cannon: {material: CROSSBOW, custom-model-data: 2100104}")
                .replace("double_barrel: {material: CROSSBOW, custom-model-data: 0}", "double_barrel: {material: CROSSBOW, custom-model-data: 2100103}")
            Files.writeString(path, old)
            repeat(2) {
                val upgraded = ArcEventsConfig.load(root).weapons
                upgraded.specs shouldBe initial.weapons.specs
                upgraded.visual(FirearmId.FLINTLOCK) shouldBe FirearmVisualSettings("PAPER", 12367)
                upgraded.visual(FirearmId.REVOLVER) shouldBe FirearmVisualSettings("PAPER", 12364)
                upgraded.visual(FirearmId.HAND_CANNON) shouldBe FirearmVisualSettings("PAPER", 2100009)
                upgraded.visual(FirearmId.DOUBLE_BARREL) shouldBe FirearmVisualSettings("PAPER", 12374)
            }
            Files.writeString(path, old.replace("2100101", "9876").replace("CROSSBOW, custom-model-data: 2100102", "PAPER, custom-model-data: 2100102"))
            val custom = ArcEventsConfig.inspect(root).weapons
            custom.visual(FirearmId.FLINTLOCK) shouldBe FirearmVisualSettings("CROSSBOW", 9876)
            custom.visual(FirearmId.REVOLVER) shouldBe FirearmVisualSettings("PAPER", 2100102)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "a weapon pickup cannot be configured with zero reserve ammunition" {
        val root = Files.createTempDirectory("arcevents-ammo-")
        try {
            ArcEventsConfig.load(root)
            val original = Files.readString(root.resolve("config.yml"))
            Files.writeString(
                root.resolve("config.yml"),
                original.replace("pickup-ammo-minimum: 12", "pickup-ammo-minimum: 0"),
            )
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "an existing relay without an allowlist receives the current production origins" {
        val root = Files.createTempDirectory("arcevents-relay-origins-")
        try {
            Files.writeString(root.resolve("config.yml"), "server-id: survival\narena:\n  enabled: false\n")
            listOf(ArcEventsConfig.inspect(root), ArcEventsConfig.load(root)).forEach { config ->
                config.serverId shouldBe "survival"
                config.hostServer shouldBe "parkour"
                config.nodeMode shouldBe NodeMode.RELAY
                config.playerStateMode shouldBe PlayerStateMode.PRESERVE
                config.network.allowedOrigins shouldBe setOf("spawn", "survival", "parkour")
                config.arenas.any { it.enabled } shouldBe false
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "the host and production relays agree on the origins for entry and return" {
        val host = inspectProfile(opsRoot().resolve("parkour/plugins/ArcEvents"))
        val relays = mapOf("classic/plugins" to "spawn", "classic_survival/plugins" to "survival")
        val origins = setOf("spawn", "survival", "parkour")
        host.serverId shouldBe "parkour"
        host.network.allowedOrigins shouldBe origins
        for ((path, serverId) in relays) {
            val relay = inspectProfile(opsRoot().resolve("$path/ArcEvents"))
            relay.serverId shouldBe serverId
            relay.zombiesArenaEnabled shouldBe false
            relay.builderZombiesWorld shouldBe if (relay.serverId == "spawn") "builder_flat" else null
            relay.hostServer shouldBe host.serverId
            relay.network.allowedOrigins shouldBe origins
        }
    }

    "loading every reviewed runtime profile is byte stable" {
        listOf(
            "classic/plugins/ArcEvents/config.yml",
            "classic_survival/plugins/ArcEvents/config.yml",
            "parkour/plugins/ArcEvents/config.yml",
            "scripts/lab/plugin-configs/ArcEvents/config.yml",
        ).forEach { relative ->
            val root = Files.createTempDirectory("arcevents-byte-stable-")
            try {
                val target = root.resolve("config.yml")
                Files.copy(opsRoot().resolve(relative), target)
                val before = Files.readAllBytes(target)

                ArcEventsConfig.load(root)

                withClue(relative) {
                    Files.readAllBytes(target).toList() shouldBe before.toList()
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }

    "built-in templates require a host and a dedicated safe world" {
        val root = Files.createTempDirectory("arcevents-template-")
        try {
            val valid = validHostConfig(spawnCount = 1)
                .replace("world: pvp", "world: arcevents_ttt")
                .replace("  lobby:", "  template: citadel-v1\n  lobby:")
            ArcEventsConfig.inspect(root.also { Files.writeString(it.resolve("config.yml"), valid) }).arena.template shouldBe "citadel-v1"

            Files.writeString(root.resolve("config.yml"), valid.replace("world: arcevents_ttt", "world: pvp"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }

            Files.writeString(root.resolve("config.yml"), valid.replace("node-mode: HOST", "node-mode: RELAY"))
            shouldThrow<IllegalArgumentException> { ArcEventsConfig.inspect(root) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "debug mutations require both the feature flag and an exact allowed server id" {
        val root = Files.createTempDirectory("arcevents-debug-")
        try {
            val base = validHostConfig(spawnCount = 1)
            Files.writeString(root.resolve("config.yml"), base.replace(
                "debug: {enabled: false}",
                "debug: {enabled: true, allowed-server-ids: [lab]}",
            ))
            ArcEventsConfig.inspect(root).debugMutationsAllowed shouldBe false

            Files.writeString(root.resolve("config.yml"), base.replace(
                "debug: {enabled: false}",
                "debug: {enabled: true, allowed-server-ids: [parkour]}",
            ))
            ArcEventsConfig.inspect(root).debugMutationsAllowed shouldBe true
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "production Redis profile inherits the exact ARC connection in memory" {
        val root = Files.createTempDirectory("arcevents-redis-")
        val dataRoot = root.resolve("ArcEvents")
        val arcRoot = root.resolve("ARC")
        try {
            Files.createDirectories(dataRoot.resolve("modules"))
            Files.createDirectories(arcRoot.resolve("modules"))
            Files.writeString(
                dataRoot.resolve("modules/redis.yml"),
                redisConfig(inherit = true, host = "wrong-host", port = 1, password = "wrong-secret"),
            )
            Files.writeString(
                arcRoot.resolve("modules/redis.yml"),
                redisConfig(inherit = false, host = "redis.internal", port = 25001, password = "production-secret"),
            )

            val redis = ArcEventsRedisBootstrap.load(dataRoot, ArcEventsConfig.load(dataRoot))

            redis.host shouldBe "redis.internal"
            redis.port shouldBe 25001
            redis.username shouldBe "default"
            redis.password shouldBe "production-secret"
            redis.serverName shouldBe "parkour"
            Files.readString(dataRoot.resolve("modules/redis.yml")).contains("wrong-host") shouldBe true
            Files.readString(dataRoot.resolve("modules/redis.yml")).contains("production-secret") shouldBe false
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "isolated Redis profile remains independent from ARC" {
        val root = Files.createTempDirectory("arcevents-isolated-redis-")
        try {
            Files.createDirectories(root.resolve("modules"))
            Files.writeString(
                root.resolve("modules/redis.yml"),
                redisConfig(inherit = false, host = "127.0.0.1", port = 16379, password = "lab-secret"),
            )

            val redis = ArcEventsRedisBootstrap.load(root, ArcEventsConfig.load(root))

            redis.host shouldBe "127.0.0.1"
            redis.port shouldBe 16379
            redis.password shouldBe "lab-secret"
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "inheritance fails closed when ARC Redis is disabled" {
        val root = Files.createTempDirectory("arcevents-disabled-redis-")
        val dataRoot = root.resolve("ArcEvents")
        val arcRoot = root.resolve("ARC")
        try {
            Files.createDirectories(dataRoot.resolve("modules"))
            Files.createDirectories(arcRoot.resolve("modules"))
            Files.writeString(
                dataRoot.resolve("modules/redis.yml"),
                redisConfig(inherit = true, host = "wrong-host", port = 1, password = "wrong-secret"),
            )
            Files.writeString(
                arcRoot.resolve("modules/redis.yml"),
                redisConfig(inherit = false, host = "redis.internal", port = 25001, password = "secret")
                    .replace("enabled: true", "enabled: false"),
            )

            shouldThrow<IllegalArgumentException> {
                ArcEventsRedisBootstrap.load(dataRoot, ArcEventsConfig.load(dataRoot))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}) {
    companion object {
        // Config creates a bundled default if its target is absent, even on inspect.
        private fun inspectProfile(source: Path): ArcEventsConfig {
            val root = Files.createTempDirectory("arcevents-inspect-")
            try {
                Files.copy(source.resolve("config.yml"), root.resolve("config.yml"))
                return ArcEventsConfig.inspect(root)
            } finally { root.toFile().deleteRecursively() }
        }

        private fun opsRoot(): Path = System.getProperty("ruscrafting.opsRoot")?.let(Path::of)
            ?: throw TestAbortedException("RusCrafting ops checkout is not configured")

        private fun redisConfig(inherit: Boolean, host: String, port: Int, password: String): String = """
            |enabled: true
            |inherit-connection-from-arc: $inherit
            |host: $host
            |port: $port
            |username: default
            |password: $password
            |server-name: parkour
            |main-server: false
        """.trimMargin() + "\n"

        private fun validHostConfig(spawnCount: Int): String {
            val spawns = (1..spawnCount).joinToString("\n") { "    - '${it + 2},65,${it + 2},0,0'" }
            return """
                |enabled: true
                |server-id: parkour
                |node-mode: HOST
                |host-server: parkour
                |network:
                |  enabled: true
                |  allowed-origins: [spawn, survival, parkour]
                |  queue-entry-seconds: 300
                |  reservation-seconds: 45
                |  heartbeat-seconds: 5
                |  heartbeat-stale-seconds: 20
                |  transfer-on-reservation: true
                |  return-to-origin: true
                |locale: {default: ru, use-client-locale: true}
                |ui:
                |  sounds: true
                |  particles: true
                |  bossbar: true
                |  dialogs-enabled: true
                |  filler: {material: BLACK_STAINED_GLASS_PANE, custom-model-data: 0}
                |ttt:
                |  minimum-players: 4
                |  maximum-players: 16
                |  preparation-seconds: 12
                |  countdown-seconds: 8
                |  round-seconds: 600
                |  post-round-seconds: 12
                |  traitor-player-ratio: 4
                |  detective-minimum-players: 6
                |  traitor-credits: 2
                |  detective-credits: 1
                |  body-despawn-seconds: 600
                |arena:
                |  enabled: true
                |  world: pvp
                |  lobby: '1,65,1,0,0'
                |  spectator: '2,65,2,0,0'
                |  minimum: '0,60,0'
                |  maximum: '100,100,100'
                |  spawns:
                |$spawns
                |debug: {enabled: false}
            """.trimMargin() + "\n"
        }
    }
}
