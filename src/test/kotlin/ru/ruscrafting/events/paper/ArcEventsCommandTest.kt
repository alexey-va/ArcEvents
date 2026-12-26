package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.BlockCommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.ZombiesDifficulty
import java.util.concurrent.CompletableFuture

class ArcEventsCommandTest : StringSpec({
    val plugin = mockk<Plugin>(relaxed = true) { every { isEnabled } returns true }
    val service = mockk<ArcEventsService>(relaxed = true)
    val settings = mockk<ArcEventsConfig>(relaxed = true)
    val command = mockk<Command>()
    val executor = ArcEventsCommand(plugin, service, mockk(), mockk(), mockk(), { settings }, { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
    lateinit var scheduler: TestTaskScheduler
    beforeTest { scheduler = TestTaskScheduler(); Tasks.install(scheduler) }
    afterTest { Tasks.reset() }

    "admin start completes a mode before an arena and stops at the final argument" {
        val sender = mockk<ConsoleCommandSender>(relaxed = true)
        every { sender.hasPermission("arcevents.play") } returns true
        every { sender.hasPermission("arcevents.admin") } returns true
        every { service.selectableArenaIds(EventMode.DISASTERS) } returns listOf("island")

        executor.onTabComplete(sender, command, "arcevents", arrayOf("ADMIN", "start", "dis")) shouldBe listOf("disasters")
        executor.onTabComplete(sender, command, "arcevents", arrayOf("admin", "START", "disasters", "I")) shouldBe listOf("island")
        executor.onTabComplete(sender, command, "arcevents", arrayOf("admin", "start", "unknown", "")) shouldBe emptyList()
        executor.onTabComplete(sender, command, "arcevents", arrayOf("admin", "start", "disasters", "island", "")) shouldBe emptyList()
        verify(exactly = 1) { service.selectableArenaIds(EventMode.DISASTERS) }
    }

    "crown and both Breach shortcuts open the chosen card without joining and are suggested only to players" {
        val player = mockk<Player>(relaxed = true) { every { hasPermission("arcevents.play") } returns true }
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission("arcevents.play") } returns true }
        val menu = mockk<ArcEventsMenu>(relaxed = true)
        val scoped = ArcEventsCommand(plugin, service, menu, mockk(), mockk(), { settings },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        scoped.onTabComplete(player, command, "events", arrayOf("Cr")) shouldBe listOf("crown")
        scoped.onTabComplete(console, command, "events", arrayOf("Cr")) shouldBe emptyList()
        scoped.onCommand(player, command, "events", arrayOf("crown")) shouldBe true
        verify(exactly = 1) { menu.openRoot(player, EventsView.Arcade(EventMode.CROWN)) }
        for (alias in listOf("breach", "cs")) {
            scoped.onTabComplete(player, command, "events", arrayOf(alias.uppercase())) shouldBe listOf(alias)
            scoped.onTabComplete(console, command, "events", arrayOf(alias)) shouldBe emptyList()
            scoped.onCommand(player, command, "events", arrayOf(alias.uppercase())) shouldBe true
        }
        verify(exactly = 2) { menu.openRoot(player, EventsView.Arcade(EventMode.BREACH)) }
        verify(exactly = 0) { service.joinQueue(player, any()) }
    }

    "Breach practice is admin-only and the map completion uses the mode's own pool" {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcevents.play") } returns true
        }
        val practice = mockk<ArcEventsService> {
            every { selectableArenaIds(EventMode.BREACH) } returns listOf("deadwood")
            every { startSoloTest(player, EventMode.BREACH) } returns CompletableFuture.completedFuture(ReservationStartResult.STARTED)
        }
        val locale = mockk<ArcEventsLocale> { every { render("command.no-permission", player) } returns Component.text("denied") }
        val scoped = ArcEventsCommand(plugin, practice, mockk(), mockk(), locale, { settings },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        val args = arrayOf("admin", "solo", "breach")
        scoped.onCommand(player, command, "events", args) shouldBe true
        verify(exactly = 0) { practice.startSoloTest(any(), any()) }
        every { player.hasPermission("arcevents.admin") } returns true
        scoped.onTabComplete(player, command, "events", arrayOf("admin", "start", "breach", "")) shouldBe listOf("auto", "deadwood")
        scoped.onCommand(player, command, "events", args) shouldBe true
        scheduler.executeImmediate()
        verify(exactly = 1) { practice.startSoloTest(player, EventMode.BREACH) }
    }

    "nested staff completion is permission gated and ordinary start only offers fishing" {
        val player = mockk<Player>(relaxed = true) { every { isOnline } returns true }
        every { player.hasPermission("arcevents.play") } returns true
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "solo", "")) shouldBe emptyList()
        listOf(
            arrayOf("admin", ""), arrayOf("admin", "player", ""), arrayOf("qa", "player", ""),
            arrayOf("debug", ""), arrayOf("debug", "kill", ""), arrayOf("help", ""), arrayOf("unknown", ""),
        ).forEach { executor.onTabComplete(player, command, "arcevents", it) shouldBe emptyList() }
        executor.onTabComplete(player, command, "arcevents", arrayOf("start", "")) shouldBe listOf("fishing")
        every { player.hasPermission("arcevents.admin") } returns true
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "solo", "")) shouldBe
            listOf("apocalypse", "breach", "crown", "disasters", "fishing", "gungame", "ttt", "zombies")
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "menu", "")) shouldBe
            listOf("apocalypse", "breach", "crown", "disasters", "fishing", "gungame", "ttt", "zombies")
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "apoc")) shouldBe
            listOf("apocalypse", "apocalypse-reset", "apocalypse-reset-plan")
        executor.onTabComplete(player, command, "arcevents", arrayOf("start", "G")) shouldBe listOf("gungame")
        every { player.hasPermission("arcevents.play") } returns false
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "")) shouldBe emptyList()
    }

    "admin opens explicit and current panels and shows a summary outside an event" {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { uniqueId } returns java.util.UUID.randomUUID()
            every { hasPermission("arcevents.admin") } returns true
        }
        val adminMenu = mockk<ArcEventsMenu>(relaxed = true)
        val locale = mockk<ArcEventsLocale>(relaxed = true) {
            every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
        }
        val scoped = ArcEventsCommand(plugin, service, adminMenu, mockk(), locale, { settings },
            { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
        val replies = mutableListOf<Component>()
        every { service.currentMode() } returns null
        every { service.adminStatus() } returns EventAdminStatus(null, 0, 3, 0)

        scoped.admin(player, listOf("apocalypse"), replies::add)
        scoped.admin(player, listOf("menu", "fishing"), replies::add)
        scoped.admin(player, emptyList(), replies::add)
        replies shouldBe listOf(Component.text("admin.summary"), Component.text("admin.panel-hint"))
        every { service.currentMode() } returns EventMode.TTT
        every { service.isParticipant(player.uniqueId) } returns true
        scoped.admin(player, emptyList(), replies::add)
        verify(exactly = 1) { adminMenu.openModeAdmin(player, EventMode.TTT) }
        verify(exactly = 1) { adminMenu.openApocalypseAdmin(player) }
        verify(exactly = 1) { adminMenu.openModeAdmin(player, EventMode.FISHING) }
    }

    "console reads cached queue and recovery without probing arenas, worlds or player inventories" {
        MockBukkitTestRuntime.open().use { paper ->
            val owner = paper.createSimplePlugin("EventsStatus")
            val config = ArcEventsConfig.load(owner.dataFolder.toPath())
            val messages = ArcEventsLocale(owner.dataFolder.toPath()) { config }
            val network = mockk<EventNetworkCoordinator> {
                every { nodeSnapshot() } returns emptyList()
                every { queueSize } returns 7
                every { queueUpdatedAtMs } returns 900L
            }
            val escrow = mockk<PlayerStateEscrow> { every { recoveryBacklog() } returns 2 }
            val pool = mockk<ArenaPool>()
            var connected = true
            val runtime = ArcEventsService(owner, { config }, messages, escrow, mockk(), mockk(), mockk(), mockk(),
                mockk(), network, mockk(), { connected }, pool, mockk(), mockk(), mockk(), clock = { 1000L })
            runtime.start()
            val handler = ArcEventsCommand(owner, runtime, mockk(), mockk(), messages, { config }, { error("reload") })
            val console = paper.server.consoleSender
            val plain = PlainTextComponentSerializer.plainText()
            while (console.nextComponentMessage() != null) Unit
            handler.onCommand(console, command, "events", arrayOf("ADMIN")) shouldBe true
            val summary = plain.serialize(requireNotNull(console.nextComponentMessage()))
            for (text in listOf("Матч на сервере", "в очереди 7", "Ждут восстановления 2", "/events admin start")) {
                summary.contains(text) shouldBe true
            }
            summary.contains("ARCEVENTS_") shouldBe false
            handler.onCommand(console, command, "events", arrayOf("dEbUg")) shouldBe true
            val snapshot = plain.serialize(requireNotNull(console.nextComponentMessage()))
            for (field in listOf("ARCEVENTS_DEBUG version=", "ready=true", "redis=up", "host_age_ms=unknown",
                "queue=7", "queue_age_ms=100", "recovery=2", "phase=idle", "cleanup_retry=false", "lab_actions=false")) {
                snapshot.contains(field) shouldBe true
            }
            connected = false
            handler.onCommand(console, command, "events", arrayOf("debug", "status")) shouldBe true
            val degraded = plain.serialize(requireNotNull(console.nextComponentMessage()))
            degraded.contains("redis=down") shouldBe true
            degraded.contains("queue=unknown") shouldBe true
            verify(exactly = 0) { pool.anyReady() }
            verify(exactly = 0) { escrow.pendingPlayers() }
        }
    }

    "debug rejects OP players, remote senders and nested attempts before routing or loading state" {
        val locale = mockk<ArcEventsLocale> { every { render("command.no-permission", any()) } returns Component.text("denied") }
        val guarded = ArcEventsCommand(plugin, mockk(), mockk(), mockk(), locale, { error("settings lookup") },
            { error("reload") }, apocalypse = mockk(), campaigns = mockk())
        val sources = listOf<CommandSender>(
            mockk<Player>(relaxed = true) { every { isOnline } returns true },
            mockk<RemoteConsoleCommandSender>(relaxed = true),
            mockk<BlockCommandSender>(relaxed = true),
            mockk<CommandSender>(relaxed = true),
        )
        for (source in sources) {
            every { source.hasPermission(any<String>()) } returns true
            every { source.isOp } returns true
            every { source.name } returns "CONSOLE"
            for (root in listOf("arcevents", "events", "arcevents:events")) {
                guarded.onTabComplete(source, command, root, arrayOf("deB")) shouldBe emptyList()
                for (args in listOf(arrayOf("DeBuG"), arrayOf("debug", "bootstrap"), arrayOf("admin", "DEBUG"),
                    arrayOf("qa", "debug"), arrayOf("apocalypse", "DeBuG"), arrayOf("debug", "zombies", "on"))) {
                    guarded.onCommand(source, command, root, args) shouldBe true
                }
                guarded.onTabComplete(source, command, root, arrayOf("DEBUG", "kill", "")) shouldBe emptyList()
                guarded.onTabComplete(source, command, root, arrayOf("DEBUG", "zombies", "")) shouldBe emptyList()
            }
            verify(exactly = 18) { source.sendMessage(Component.text("denied")) }
        }
    }

    "only local console snapshots with test commands disabled and QA actions retain both permission gates" {
        val console = mockk<ConsoleCommandSender>(relaxed = true)
        val lab = mockk<ArcEventsService>()
        val locale = mockk<ArcEventsLocale>(relaxed = true)
        val config = mockk<ArcEventsConfig>(relaxed = true)
        val handler = ArcEventsCommand(plugin, lab, mockk(), mockk(), locale, { config }, { error("reload") })
        every { lab.debugSnapshot() } returns "ARCEVENTS_DEBUG phase=idle"
        handler.onTabComplete(console, command, "events", arrayOf("de")) shouldBe listOf("debug")
        handler.onTabComplete(console, command, "events", arrayOf("DEBUG", "")) shouldBe listOf("status", "zombies")
        handler.onTabComplete(console, command, "events", arrayOf("DEBUG", "Zombies", "")) shouldBe listOf("off", "on", "status")
        every { lab.debugZombiesLatency(any()) } returns "ARCEVENTS_DEBUG zombies_latency=idle"
        for (args in listOf(arrayOf("debug", "zombies"), arrayOf("debug", "ZOMBIES", "on"), arrayOf("debug", "zombies", "off"),
            arrayOf("debug", "zombies", "mutate"), arrayOf("debug", "zombies", "on", "other"))) {
            handler.onCommand(console, command, "events", args) shouldBe true
        }
        verify(exactly = 3) { lab.debugZombiesLatency(any()) }
        verify(exactly = 1) { lab.debugZombiesLatency("status") }
        verify(exactly = 1) { lab.debugZombiesLatency("on") }
        verify(exactly = 1) { lab.debugZombiesLatency("off") }
        handler.onCommand(console, command, "events", arrayOf("DEBUG")) shouldBe true
        handler.onCommand(console, command, "events", arrayOf("debug", "cleanup")) shouldBe true
        verify(exactly = 1) { console.sendMessage(Component.text("ARCEVENTS_DEBUG phase=idle")) }
        val tester = mockk<Player>(relaxed = true) { every { isOnline } returns true }
        val request = arrayOf("qa", "cleanup")
        every { tester.hasPermission("arcevents.debug") } returns true
        every { config.debugEnabled } returns true
        every { config.debugMutationsAllowed } returns true
        handler.onCommand(tester, command, "events", request)
        every { tester.hasPermission("arcevents.qa") } returns true
        every { tester.hasPermission("arcevents.debug") } returns false
        handler.onCommand(tester, command, "events", request)
        every { tester.hasPermission("arcevents.debug") } returns true
        every { config.debugMutationsAllowed } returns false
        handler.onCommand(tester, command, "events", request)
        verify(exactly = 0) { lab.debugCleanup() }
        every { config.debugMutationsAllowed } returns true
        every { lab.debugCleanup() } returns DebugMutationResult.APPLIED
        handler.onCommand(tester, command, "events", request)
        verify(exactly = 1) { lab.debugCleanup() }
    }

    "QA completion follows the runtime gate and keeps players only in player arguments" {
        val sender = mockk<ConsoleCommandSender>(relaxed = true)
        every { sender.hasPermission("arcevents.play") } returns true
        every { sender.hasPermission("arcevents.qa") } returns true
        every { sender.hasPermission("arcevents.debug") } returns true
        val target = mockk<Player> { every { name } returns "Target" }
        every { plugin.server.onlinePlayers } returns listOf(target)
        every { settings.debugEnabled } returns false
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "")) shouldBe
            listOf("arenas", "network", "player", "recovery", "status")
        every { settings.debugEnabled } returns true
        every { settings.debugMutationsAllowed } returns false
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "ki")) shouldBe emptyList()
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "kill", "")) shouldBe emptyList()
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "player", "TA")) shouldBe listOf("Target")
        every { settings.debugMutationsAllowed } returns true
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "timer", "T")) shouldBe emptyList()
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "bootstrap", "auto", "Target")) shouldBe listOf("Target")
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "bootstrap", "auto", "target", "")) shouldBe emptyList()
        executor.onTabComplete(sender, command, "arcevents", arrayOf("qa", "role", "Target", "traitor", "")) shouldBe emptyList()
    }

    "Zombies admin practice uses the sender and debug bootstrap requires an explicit roster" {
        val zombiesService = mockk<ArcEventsService>()
        val config = mockk<ArcEventsConfig>(relaxed = true)
        val locale = mockk<ArcEventsLocale>(relaxed = true) {
            every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
        }
        val zombiesCommand = ArcEventsCommand(plugin, zombiesService, mockk(), mockk(), locale, { config },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcevents.play") } returns true
            every { hasPermission("arcevents.qa") } returns true
            every { hasPermission("arcevents.debug") } returns true
        }
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission("arcevents.play") } returns true
            every { hasPermission("arcevents.admin") } returns true
        }
        val start = arrayOf("admin", "zombies", "start", "HARD")
        every { zombiesService.startZombiesPractice(player, ZombiesDifficulty.HARD) } returns
            CompletableFuture.completedFuture(DebugMutationResult.APPLIED)

        zombiesCommand.onCommand(player, command, "arcevents", start) shouldBe true
        verify(exactly = 1) { locale.render("command.no-permission", player, emptyMap()) }
        every { player.hasPermission("arcevents.admin") } returns true
        every { zombiesService.canUseBuilderZombies(player) } returns false
        every { zombiesService.builderZombiesGuestNames(player) } returns emptyList()
        zombiesCommand.onCommand(console, command, "arcevents", start) shouldBe true
        zombiesCommand.onCommand(player, command, "arcevents", start + "OtherPlayer") shouldBe true
        verify(exactly = 0) { zombiesService.startZombiesPractice(any(), any()) }
        zombiesCommand.onTabComplete(console, command, "arcevents", arrayOf("admin", "zombies", "start", "")) shouldBe emptyList()
        zombiesCommand.onTabComplete(player, command, "arcevents", arrayOf("admin", "zombies", "start", "ha")) shouldBe listOf("hard", "hardcore")
        zombiesCommand.onCommand(player, command, "arcevents", start) shouldBe true
        scheduler.executeImmediate()
        verify(exactly = 1) { zombiesService.startZombiesPractice(player, ZombiesDifficulty.HARD) }

        val help = arrayOf("qa", "zombies")
        zombiesCommand.onCommand(player, command, "arcevents", help) shouldBe true
        verify(exactly = 1) { locale.render("qa.disabled", player, emptyMap()) }
        every { config.debugEnabled } returns true
        val difficulty = arrayOf("qa", "zombies", "difficulty", "hard")
        zombiesCommand.onCommand(player, command, "arcevents", difficulty) shouldBe true
        zombiesCommand.onTabComplete(player, command, "arcevents", arrayOf("qa", "zombies", "")) shouldBe emptyList()
        every { config.debugMutationsAllowed } returns true
        zombiesCommand.onCommand(player, command, "arcevents", help) shouldBe true
        verify(exactly = 1) { locale.render("qa.zombies-usage", player, emptyMap()) }
        zombiesCommand.onCommand(player, command, "arcevents", difficulty + "extra") shouldBe true
        zombiesCommand.onCommand(player, command, "arcevents", arrayOf("qa", "bootstrap", "zombies")) shouldBe true
        verify(exactly = 0) { zombiesService.debugZombiesDifficulty(any()) }
        verify(exactly = 0) { zombiesService.debugStartLocalAsync(any(), any(), any()) }
    }

    "closed Zombies commands explain the gate without starting a queue or private Parkour test" {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission(any<String>()) } returns true
        }
        val closed = mockk<ArcEventsConfig>(relaxed = true) {
            every { networkModeDisabled(EventMode.ZOMBIES) } returns true
        }
        val local = mockk<ArcEventsService>(relaxed = true)
        val locale = mockk<ArcEventsLocale>(relaxed = true)
        val scoped = ArcEventsCommand(plugin, local, mockk(), mockk(), locale, { closed },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        for (prefix in listOf(arrayOf("start"), arrayOf("admin", "start"), arrayOf("admin", "solo"))) {
            scoped.onTabComplete(player, command, "events", prefix + "z") shouldBe emptyList()
            scoped.onCommand(player, command, "events", prefix + "zombies") shouldBe true
        }
        scoped.onCommand(player, command, "events", arrayOf("admin", "zombies", "start", "easy")) shouldBe true
        verify(exactly = 4) { locale.lore("arcade.zombies-practice-lore", player) }
        verify(exactly = 0) { local.startFromQueue(any(), any(), any()) }
        verify(exactly = 0) { local.startSoloTest(any(), any()) }
        verify(exactly = 0) { local.startZombiesPractice(any(), any()) }
    }

    "Zombies consent routes exact player commands without exposing invitation tokens in completion" {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcevents.play") } returns true
        }
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission("arcevents.play") } returns true
        }
        val menu = mockk<ArcEventsMenu>(relaxed = true)
        val locale = mockk<ArcEventsLocale>(relaxed = true)
        val zombiesCommand = ArcEventsCommand(plugin, service, menu, mockk(), locale, { settings },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        val ready = arrayOf("zombies", "READY")

        every { service.canUseBuilderZombies(player) } returns false
        zombiesCommand.onTabComplete(player, command, "events", arrayOf("zombies", "")) shouldBe emptyList()
        every { service.canUseBuilderZombies(player) } returns true
        zombiesCommand.onTabComplete(player, command, "events", arrayOf("zombies", "Re")) shouldBe listOf("ready")
        zombiesCommand.onTabComplete(player, command, "events", arrayOf("zombies", "accept", "")) shouldBe emptyList()
        zombiesCommand.onTabComplete(console, command, "events", arrayOf("zombies", "")) shouldBe emptyList()

        zombiesCommand.onCommand(player, command, "events", arrayOf("zombies")) shouldBe true
        zombiesCommand.onCommand(player, command, "events", ready) shouldBe true
        zombiesCommand.onCommand(player, command, "events", ready + "extra") shouldBe true
        zombiesCommand.onCommand(console, command, "events", ready) shouldBe true
        zombiesCommand.onCommand(player, command, "events", arrayOf("zombies", "accept", "id")) shouldBe true
        zombiesCommand.onCommand(player, command, "events", arrayOf("zombies", "DECLINE", "id")) shouldBe true
        zombiesCommand.onCommand(player, command, "events", arrayOf("zombies", "accept", "id", "extra")) shouldBe true
        verify(exactly = 1) { menu.openRoot(player, EventsView.Arcade(EventMode.ZOMBIES)) }
        verify(exactly = 1) { service.toggleBuilderZombiesReady(player) }
        verify(exactly = 1) { service.answerBuilderInvitation(player, "id", true) }
        verify(exactly = 1) { service.answerBuilderInvitation(player, "id", false) }
        verify(exactly = 1) { locale.render("command.player-only", console, emptyMap()) }
    }

    "Zombies practice completes visible guests without duplicates and accepts the admin name once" {
        val tester = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { uniqueId } returns java.util.UUID.randomUUID()
            every { name } returns "Tester"
            every { hasPermission("arcevents.play") } returns true
        }
        val guest = mockk<Player> { every { uniqueId } returns java.util.UUID.randomUUID() }
        val second = mockk<Player> { every { uniqueId } returns java.util.UUID.randomUUID() }
        val hidden = mockk<Player>()
        val console = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission("arcevents.admin") } returns true }
        val zombiesService = mockk<ArcEventsService>()
        val locale = mockk<ArcEventsLocale>(relaxed = true)
        val zombiesCommand = ArcEventsCommand(plugin, zombiesService, mockk(), mockk(), locale, { settings },
            { CompletableFuture.completedFuture(Result.success(Unit)) })
        val start = arrayOf("admin", "zombies", "start", "HARD")
        every { plugin.server.getPlayerExact("Other") } returns null
        every { plugin.server.getPlayerExact("OtherPlayer") } returns guest
        every { plugin.server.getPlayerExact("ReadyGuest") } returns second
        every { plugin.server.getPlayerExact("HiddenGuest") } returns hidden
        every { tester.canSee(guest) } returns true
        every { tester.canSee(second) } returns true
        every { tester.canSee(hidden) } returns false
        zombiesCommand.onTabComplete(tester, command, "events", start + "") shouldBe emptyList()
        every { tester.hasPermission("arcevents.admin") } returns true
        every { zombiesService.canUseBuilderZombies(tester) } returns false
        every { zombiesService.builderZombiesGuestNames(tester) } returns emptyList()

        zombiesCommand.onCommand(tester, command, "events", start + "OtherPlayer") shouldBe true
        zombiesCommand.onTabComplete(tester, command, "events", start + "ot") shouldBe emptyList()
        verify(exactly = 1) { locale.render("debug.reason.builder-area-unavailable", tester, emptyMap()) }
        every { zombiesService.canUseBuilderZombies(tester) } returns true
        every { zombiesService.builderZombiesGuestNames(tester) } returns listOf("OtherPlayer", "ReadyGuest")
        zombiesCommand.onTabComplete(tester, command, "events", start + "ot") shouldBe listOf("OtherPlayer")
        zombiesCommand.onTabComplete(tester, command, "events", start + arrayOf("otherPLAYER", "")) shouldBe listOf("ReadyGuest")
        zombiesCommand.onTabComplete(tester, command, "events", start + arrayOf("OtherPlayer", "ReadyGuest", "")) shouldBe emptyList()
        zombiesCommand.onTabComplete(tester, command, "events", start + arrayOf("tester", "OtherPlayer", "")) shouldBe listOf("ReadyGuest")
        zombiesCommand.onCommand(tester, command, "events", start + "Other") shouldBe true
        zombiesCommand.onCommand(tester, command, "events", start + "HiddenGuest") shouldBe true
        zombiesCommand.onCommand(tester, command, "events", start + arrayOf("OtherPlayer", "otherplayer")) shouldBe true
        zombiesCommand.onCommand(console, command, "events", start + "OtherPlayer") shouldBe true
        verify(exactly = 2) { locale.render("debug.reason.player-not-found", tester, emptyMap()) }
        verify(exactly = 1) { locale.render("debug.reason.invalid-argument", tester, emptyMap()) }
        verify(exactly = 1) { locale.render("command.player-only", console, emptyMap()) }
        verify(exactly = 0) { zombiesService.startZombiesPractice(any(), any(), any()) }

        every { zombiesService.startZombiesPractice(tester, ZombiesDifficulty.HARD, listOf(guest)) } returns
            CompletableFuture.completedFuture(DebugMutationResult.APPLIED)
        zombiesCommand.onCommand(tester, command, "events", start + "OtherPlayer") shouldBe true
        zombiesCommand.onCommand(tester, command, "events", start + arrayOf("OtherPlayer", "tEsTeR")) shouldBe true
        verify(exactly = 2) { zombiesService.startZombiesPractice(tester, ZombiesDifficulty.HARD, listOf(guest)) }
        every { zombiesService.startZombiesPractice(tester, ZombiesDifficulty.HARD, listOf(guest, second)) } returns
            CompletableFuture.completedFuture(DebugMutationResult.APPLIED)
        zombiesCommand.onCommand(tester, command, "events", start + arrayOf("OtherPlayer", "ReadyGuest", "Tester")) shouldBe true
        verify(exactly = 1) { zombiesService.startZombiesPractice(tester, ZombiesDifficulty.HARD, listOf(guest, second)) }
        verify(exactly = 0) { zombiesService.startZombiesPractice(any(), any()) }
    }

    "sound selection rejects missing permission and invalid arguments before changing the shared preset" {
        val soundService = mockk<ArcEventsService>(relaxed = true)
        val locale = mockk<ArcEventsLocale> {
            every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
        }
        val soundCommand = ArcEventsCommand(plugin, soundService, mockk(), mockk(), locale, { settings },
            { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
        val player = mockk<Player>(relaxed = true) { every { isOnline } returns true }
        soundCommand.onCommand(player, command, "arcevents", arrayOf("admin", "sound", "1")) shouldBe true
        verify(exactly = 1) { locale.render("command.no-permission", player, emptyMap()) }

        every { player.hasPermission("arcevents.admin") } returns true
        for (args in listOf(arrayOf("admin", "sound"), arrayOf("admin", "sound", "unknown"),
            arrayOf("admin", "sound", "1", "2"))) {
            soundCommand.onCommand(player, command, "arcevents", args) shouldBe true
        }
        verify(exactly = 3) { locale.render("weapon.sound-usage", player, emptyMap()) }
        verify(exactly = 0) { soundService.selectFirearmSound(any()) }
    }

    "players and console use the same global sound aliases and default restores original" {
        val soundService = mockk<ArcEventsService>()
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcevents.admin") } returns true
        }
        val locale = mockk<ArcEventsLocale> {
            every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
        }
        val soundCommand = ArcEventsCommand(plugin, soundService, mockk(), mockk(), locale, { settings },
            { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission("arcevents.admin") } returns true
        }
        for (sender in listOf(player, console)) {
            for ((input, preset) in listOf(
                "1" to FirearmSoundPreset.SHARP, "SHARP" to FirearmSoundPreset.SHARP,
                "2" to FirearmSoundPreset.HEAVY, "heavy" to FirearmSoundPreset.HEAVY,
                "3" to FirearmSoundPreset.ECHO, "echo" to FirearmSoundPreset.ECHO,
                "ORIGINAL" to FirearmSoundPreset.ORIGINAL, "DEFAULT" to FirearmSoundPreset.ORIGINAL,
            )) {
                every { soundService.selectFirearmSound(preset) } returns java.util.concurrent.CompletableFuture.completedFuture(preset)
                soundCommand.onCommand(sender, command, "arcevents", arrayOf("ADMIN", "SOUND", input)) shouldBe true
                scheduler.executeImmediate()
                verify { locale.render("weapon.sound-selection", sender,
                    mapOf("preset" to Component.text("weapon.sound-preset-${preset.name.lowercase()}"))) }
            }
        }
        FirearmSoundPreset.entries.forEach { preset ->
            verify(exactly = 4) { soundService.selectFirearmSound(preset) }
        }
    }

    "sound selection waits for persistence and reports storage failure without success" {
        val soundService = mockk<ArcEventsService>()
        val sender = mockk<ConsoleCommandSender>(relaxed = true) { every { hasPermission("arcevents.admin") } returns true }
        val locale = mockk<ArcEventsLocale> {
            every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
        }
        val pending = java.util.concurrent.CompletableFuture<FirearmSoundPreset>()
        every { soundService.selectFirearmSound(FirearmSoundPreset.SHARP) } returns pending
        val soundCommand = ArcEventsCommand(plugin, soundService, mockk(), mockk(), locale, { settings },
            { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
        soundCommand.onCommand(sender, command, "arcevents", arrayOf("admin", "sound", "1")) shouldBe true
        scheduler.executeImmediate()
        verify(exactly = 0) { locale.render(any(), any(), any()) }
        pending.completeExceptionally(IllegalStateException("Redis unavailable"))
        scheduler.executeImmediate()
        verify(exactly = 1) { locale.render("command.failed", sender, mapOf("reason" to Component.text("reason.network"))) }
        verify(exactly = 0) { locale.render("weapon.sound-selection", any(), any()) }
    }

    "sound completion is available to admins including console and stops after the selected preset" {
        val player = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { hasPermission("arcevents.play") } returns true
        }
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "sound", "")) shouldBe emptyList()
        every { player.hasPermission("arcevents.admin") } returns true
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "so")) shouldBe listOf("solo", "sound")
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "sound", "")) shouldBe
            listOf("1", "2", "3", "default", "echo", "heavy", "original", "sharp")
        executor.onTabComplete(player, command, "arcevents", arrayOf("ADMIN", "SOUND", "H")) shouldBe listOf("heavy")
        executor.onTabComplete(player, command, "arcevents", arrayOf("admin", "sound", "1", "")) shouldBe emptyList()
        val console = mockk<ConsoleCommandSender>(relaxed = true) {
            every { hasPermission("arcevents.play") } returns true
            every { hasPermission("arcevents.admin") } returns true
        }
        executor.onTabComplete(console, command, "arcevents", arrayOf("admin", "so")) shouldBe listOf("sound")
        executor.onTabComplete(console, command, "arcevents", arrayOf("admin", "sound", "")) shouldBe
            listOf("1", "2", "3", "default", "echo", "heavy", "original", "sharp")
    }
})
