package ru.ruscrafting.events.paper.apocalypse

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.PluginCommandUtils
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.network.BackendTransfer
import ru.arc.paper.network.BackendTransferResult
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.paper.playerstate.PaperPlayerStateService
import ru.arc.paper.playerstate.PaperLocationSnapshot
import ru.arc.paper.teleport.ScopedTeleportAuthorizer
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.persistence.DurableRecordJournal
import ru.arc.redis.InMemoryRedis
import ru.ruscrafting.events.config.ArcEventsConfig
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.ArenaSettings
import ru.ruscrafting.events.config.EventBounds
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.config.NetworkSettings
import ru.ruscrafting.events.config.NodeMode
import ru.ruscrafting.events.config.PlayerStateMode
import ru.ruscrafting.events.domain.apocalypse.ApocalypseLayout
import ru.ruscrafting.events.domain.apocalypse.ApocalypsePoint
import ru.ruscrafting.events.domain.apocalypse.ApocalypseWorldLayout
import ru.ruscrafting.events.paper.ArcEventsGameplayBoundary
import ru.ruscrafting.events.paper.ArcEventsListener
import ru.ruscrafting.events.paper.EventWork
import ru.ruscrafting.events.paper.EventStateProtection
import ru.ruscrafting.events.network.QueueState
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

class ApocalypseColdStartTest : FunSpec({
    test("confirmed reset stages a fresh generation while keeping the active world and recovery data intact") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("WorldReset")
            val home = paper.addSimpleWorld("world")
            val old = paper.addSimpleWorld("arcevents_apocalypse_v2")
            val target = "arcevents_apocalypse_test_next"
            val admin = paper.addPlayer("ResetAdmin")
            admin.addAttachment(plugin, "arcevents.admin", true)
            val root = Files.createTempDirectory(plugin.dataFolder.toPath(), "worlds")
            val file = plugin.dataFolder.resolve("apocalypse.yml")
            file.writeText("# Operator settings\nworld: ${old.name}\nseed: 42\nmaximum-players: 12\ncustom: keep\n")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val settings = coldSettings(NodeMode.HOST)
                every { settings.arenas } returns emptyList()
                val journal = ApocalypseStorage(plugin.dataFolder.toPath())
                val origin = PaperPlayerStateService().captureEnvelope(admin, 1)
                val record = ApocalypsePlayerRecord(admin.uniqueId.toString(), "parkour", ApocalypsePlayerPhase.PARKED, origin, null)
                journal.save(record)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { error("The reset fence must reject new admissions") },
                    returnToOrigin = { _, _ -> false }, sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(old)
                    paper.awaitHostJoins(runtime)
                    paper.withWorldContainer(root) { worlds ->
                        val oldFolder = Files.createDirectory(worlds.resolve(old.name))
                        val marker = Files.writeString(oldFolder.resolve(".arcevents-template"), "${ApocalypseOriginalGenerator.TEMPLATE}:42")
                        val results = mutableListOf<String>()
                        admin.teleport(old.spawnLocation) shouldBe true
                        runtime.queueWorldReset(target, { true }, results::add)
                        paper.advanceUntil("occupied world reset check") { results.isNotEmpty() }
                        results.single() shouldContain "blockers=world_occupied"
                        results.clear()
                        admin.teleport(home.spawnLocation) shouldBe true
                        val occupiedTarget = Files.createDirectory(worlds.resolve(target))
                        runtime.queueWorldReset(target, { true }, results::add)
                        paper.advanceUntil("existing target directory") { results.isNotEmpty() }
                        results.single() shouldContain "blockers=target_directory"
                        ApocalypseSettings.load(file).world shouldBe old.name
                        Files.delete(occupiedTarget)
                        results.clear()
                        var checkedPermission = false
                        runtime.queueWorldReset(target, { checkedPermission = true; false }, results::add)
                        paper.advanceUntil("permission recheck after inspecting the reset") { checkedPermission }
                        results shouldBe emptyList()
                        runtime.planWorldReset(target, results::add)
                        paper.advanceUntil("read-only reset plan") { results.isNotEmpty() }
                        results.single() shouldContain "arc_ready=true"
                        ApocalypseSettings.load(file).world shouldBe old.name
                        results.clear()
                        runtime.queueWorldReset(target, { true }, results::add)
                        paper.advanceUntil("durable reset configuration") { results.isNotEmpty() }
                        results.single() shouldBe "ARCEVENTS_APOCALYPSE_RESET_QUEUED current=${old.name} target=$target"
                        ApocalypseSettings.load(file).let {
                            it.world shouldBe target
                            it.seed shouldBe 42L
                            it.maximumPlayers shouldBe 12
                        }
                        file.readText() shouldContain "custom: keep"
                        file.readText() shouldContain "# Operator settings"
                        Files.exists(worlds.resolve(target)) shouldBe false
                        Files.exists(root.resolve(target)) shouldBe false
                        Files.exists(marker) shouldBe true
                        paper.server.getWorld(old.name) shouldBe old
                        journal.load(admin.uniqueId) shouldBe record
                        runtime.ready shouldBe false
                        runtime.enter(admin)
                        admin.teleport(old.spawnLocation) shouldBe false
                        runtime.queueWorldReset("arcevents_apocalypse_other", { true }, results::add)
                        results.last() shouldContain "blockers=reset_already_queued"
                    }
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("staff may visit the expedition with their own inventory and a later login still reconciles real escrow") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ExpeditionVisit")
            val home = paper.addSimpleWorld("world")
            val expedition = paper.addSimpleWorld("arcevents_apocalypse_v2")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val visitor = paper.addPlayer("Visitor")
                visitor.addAttachment(plugin, "arcevents.admin", true)
                visitor.gameMode = GameMode.CREATIVE
                val veteran = paper.addPlayer("Veteran")
                veteran.addAttachment(plugin, "arcevents.admin", true)
                val ordinary = paper.addPlayer("Ordinary")
                val occupied = paper.addPlayer("InOtherEvent")
                occupied.addAttachment(plugin, "arcevents.admin", true)
                val journal = ApocalypseStorage(plugin.dataFolder.toPath())
                val session = UUID.randomUUID().toString()
                veteran.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
                val previousOrigin = PaperPlayerStateService().captureEnvelope(veteran, 1)
                val receipt = ApocalypsePlayerRecord(veteran.uniqueId.toString(), "parkour", ApocalypsePlayerPhase.PARKED,
                    previousOrigin, null, nativeSession = session)
                journal.save(receipt)
                veteran.inventory.setItem(0, ItemStack.of(Material.EMERALD, 9))
                val marker = NamespacedKey(plugin, "apocalypse_admin_visit")
                val native = NamespacedKey(plugin, "apocalypse_session")
                val arcadeTeleport = ScopedTeleportAuthorizer()
                val settings = coldSettings(NodeMode.HOST)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, InMemoryRedis(), mockk(),
                    occupied = { it == occupied.uniqueId }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, _ -> false }, sourceLayout = testLayout(), chunkTickets = mockk(),
                    internalTeleport = arcadeTeleport::isAuthorized).use { runtime ->
                    val prepared = PreparedApocalypsePlayers(plugin.dataFolder.toPath())
                    runtime.start(prepared)
                    runtime.useTestWorld(expedition)
                    paper.awaitHostJoins(runtime)
                    prepared.records[veteran.uniqueId] shouldBe receipt
                    ordinary.teleport(expedition.spawnLocation, TeleportCause.COMMAND) shouldBe false
                    occupied.teleport(expedition.spawnLocation, TeleportCause.COMMAND) shouldBe false
                    val captured = expedition.spawnLocation
                    arcadeTeleport.authorize(ordinary.uniqueId, captured) { ordinary.teleport(captured) } shouldBe false
                    arcadeTeleport.authorize(occupied.uniqueId, captured) {
                        occupied.persistentDataContainer.set(native, PersistentDataType.STRING, session)
                        occupied.teleport(captured) shouldBe false
                        occupied.persistentDataContainer.remove(native)
                        occupied.teleport(captured.clone().apply { yaw += 18f }) shouldBe false
                        occupied.persistentDataContainer.has(marker) shouldBe false
                        occupied.teleport(captured)
                    } shouldBe true
                    occupied.persistentDataContainer.get(marker, PersistentDataType.STRING) shouldBe expedition.uid.toString()
                    var veto = true
                    plugin.server.pluginManager.registerEvent(PlayerTeleportEvent::class.java, object : Listener {}, EventPriority.HIGHEST,
                        { _, event ->
                            val teleport = event as PlayerTeleportEvent
                            if (veto && teleport.player == visitor) teleport.isCancelled = true
                        }, plugin)
                    visitor.teleport(expedition.spawnLocation, TeleportCause.COMMAND) shouldBe false
                    visitor.persistentDataContainer.has(marker) shouldBe false
                    veto = false
                    visitor.teleport(expedition.spawnLocation, TeleportCause.COMMAND) shouldBe true
                    visitor.persistentDataContainer.get(marker, PersistentDataType.STRING) shouldBe expedition.uid.toString()
                    visitor.gameMode shouldBe GameMode.CREATIVE
                    runtime.isPlaying(visitor.uniqueId) shouldBe false
                    journal.load(visitor.uniqueId) shouldBe null
                    paper.callEvent(BlockBreakEvent(expedition.getBlockAt(0, 64, 0), visitor)).isCancelled shouldBe false
                    veteran.teleport(visitor, TeleportCause.COMMAND) shouldBe true
                    visitor.teleport(home.spawnLocation, TeleportCause.COMMAND) shouldBe true
                    visitor.persistentDataContainer.has(marker) shouldBe false
                    veteran.disconnect() shouldBe true
                    prepared.records.containsKey(veteran.uniqueId) shouldBe true
                    prepared.records[veteran.uniqueId] shouldBe null
                    veteran.recalculatePermissions()
                    veteran.reconnect() shouldBe true
                    runtime.isBusy(veteran.uniqueId) shouldBe false
                    paper.awaitHostJoins(runtime)
                    veteran.world shouldBe expedition
                    veteran.inventory.getItem(0) shouldBe ItemStack.of(Material.EMERALD, 9)
                    journal.load(veteran.uniqueId) shouldBe receipt
                    veteran.persistentDataContainer.set(native, PersistentDataType.STRING, session)
                    veteran.disconnect() shouldBe true
                    veteran.recalculatePermissions()
                    veteran.reconnect() shouldBe true
                    runtime.isBusy(veteran.uniqueId) shouldBe true
                    paper.advanceUntil("native expedition inventory restored despite the visit marker") { !runtime.isBusy(veteran.uniqueId) }
                    veteran.world shouldBe home
                    veteran.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 4)
                    veteran.persistentDataContainer.has(marker) shouldBe false
                    veteran.persistentDataContainer.has(native) shouldBe false
                    veteran.disconnect() shouldBe true
                    val archive = plugin.dataFolder.toPath().resolve("data/apocalypse/players/${veteran.uniqueId}.json")
                    Files.move(archive, archive.resolveSibling("missing-receipt"))
                    veteran.recalculatePermissions()
                    veteran.reconnect() shouldBe true
                    paper.awaitHostJoins(runtime)
                    runtime.isBusy(veteran.uniqueId) shouldBe true
                    veteran.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 4)
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("first admission prepares the starter kit and admin supplies never partially replace storage") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("StarterKit")
            val home = paper.addSimpleWorld("world")
            val expedition = paper.expeditionWorld()
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val player = paper.addPlayer("Medic")
                player.addAttachment(plugin, "arcevents.admin", true)
                player.teleport(home.spawnLocation) shouldBe true
                val inventory = player.inventory
                inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                inventory.setItemInOffHand(ItemStack.of(Material.SHIELD))
                inventory.setChestplate(ItemStack.of(Material.IRON_CHESTPLATE))
                val settings = coldSettings(NodeMode.HOST)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, _ -> false }, sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(expedition)
                    paper.awaitHostJoins(runtime)
                    runtime.enter(player, "spawn")
                    paper.advanceUntil("first kit issued") { runtime.isPlaying(player.uniqueId) }
                    val axe = requireNotNull(inventory.getItem(0))
                    axe.type shouldBe Material.IRON_AXE
                    (axe.itemMeta as org.bukkit.inventory.meta.Damageable).damage shouldBe 42
                    inventory.getItem(1) shouldBe ItemStack.of(Material.BREAD, 9)
                    val vaccine = requireNotNull(inventory.getItem(2))
                    vaccine.type shouldBe Material.HONEY_BOTTLE
                    vaccine.amount shouldBe 6
                    vaccine.itemMeta.persistentDataContainer.has(NamespacedKey(plugin, "apocalypse_medicine"), PersistentDataType.BYTE) shouldBe true
                    inventory.getItem(3) shouldBe ItemStack.of(Material.SPYGLASS)
                    inventory.boots?.type shouldBe Material.IRON_BOOTS
                    inventory.helmet?.type shouldBe Material.LEATHER_HELMET
                    (inventory.chestplate?.isEmpty != false) shouldBe true
                    inventory.itemInOffHand.isEmpty shouldBe true
                    runtime.grantAdminSupply(player, "medical") shouldBe false
                    inventory.getItem(2)?.amount shouldBe 6
                    player.addAttachment(plugin, "arcevents.play", true)
                    runtime.grantAdminSupply(player, "medical") shouldBe true
                    inventory.getItem(2)?.amount shouldBe 7
                    for (slot in inventory.storageContents.indices) inventory.setItem(slot, ItemStack.of(Material.STONE, 64))
                    val full = inventory.storageContents.map { it?.clone() }
                    runtime.grantAdminSupply(player, "medical") shouldBe false
                    inventory.storageContents.toList() shouldBe full
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("disconnect parks the common expedition before releasing an ordinary login and only explicit entry wakes it") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("SleepingExpedition")
            val home = paper.addSimpleWorld("world")
            val expedition = paper.expeditionWorld()
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val player = paper.addPlayer("Survivor")
                val id = player.uniqueId
                paper.addPlayer("Bystander")
                val store = ApocalypseStorage(plugin.dataFolder.toPath())
                val codec = PaperPlayerStateCodec()
                val states = PaperPlayerStateService()
                player.teleport(expedition.spawnLocation) shouldBe true
                player.inventory.setItem(0, ItemStack.of(Material.BREAD))
                val backpack = states.captureEnvelope(player, 1)
                store.save(ApocalypsePlayerRecord(id.toString(), "parkour", ApocalypsePlayerPhase.PARKED, null, backpack))
                player.teleport(home.spawnLocation) shouldBe true
                player.gameMode = GameMode.CREATIVE
                player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val settings = coldSettings(NodeMode.HOST)
                val released = mutableListOf<UUID>()
                val transfers = mutableListOf<String>()
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, server -> transfers.add(server) }, sourceLayout = testLayout(), chunkTickets = mockk(),
                    onInventoryReleased = { released += it.uniqueId }).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(expedition)
                    paper.awaitHostJoins(runtime)
                    runtime.enter(player, "spawn")
                    paper.advanceUntil("admitted to the common world") { runtime.isPlaying(id) }
                    val active = requireNotNull(store.load(id))
                    player.inventory.getItem(0)?.type shouldBe Material.BREAD
                    player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 7))
                    val position = player.location.clone().add(7.0, 0.0, 5.0)
                    player.teleport(position) shouldBe true
                    val write = CompletableFuture<Unit>()
                    work.delayNextWrite = write
                    // MockBukkit's disconnect() marks its player offline before it dispatches the event.
                    paper.callEvent(PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED))
                    runtime.isPlaying(id) shouldBe false
                    player.disconnect() shouldBe true
                    val paused = runtime.qaStatus().substringAfter(" tick=").substringBefore(' ')
                    paper.performTicks(40)
                    runtime.qaStatus() shouldContain " tick=$paused "
                    player.reconnect() shouldBe true
                    paper.performTicks(5)
                    runtime.isBusy(id) shouldBe true
                    released shouldBe emptyList()
                    store.load(id) shouldBe active
                    write.complete(Unit)
                    requireNotNull(store.load(id)).phase shouldBe ApocalypsePlayerPhase.RETURNING
                    paper.advanceUntil("original inventory released to the new activity") { !runtime.isBusy(id) }
                    released shouldBe listOf(id)
                    runtime.isPlaying(id) shouldBe false
                    player.world shouldBe home
                    player.gameMode shouldBe GameMode.CREATIVE
                    player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                    val parked = requireNotNull(store.load(id))
                    parked.phase shouldBe ApocalypsePlayerPhase.PARKED
                    parked.origin shouldBe active.origin
                    parked.returnPending shouldBe false
                    codec.decode(requireNotNull(parked.expedition)).storage[0] shouldBe ItemStack.of(Material.EMERALD, 7)
                    paper.performTicks(105)
                    transfers shouldBe emptyList()
                    runtime.qaStatus() shouldContain " tick=$paused "
                    runtime.enter(player)
                    paper.advanceUntil("explicit re-entry with the saved backpack") { runtime.isPlaying(id) }
                    player.location shouldBe position
                    player.inventory.getItem(0) shouldBe ItemStack.of(Material.EMERALD, 7)
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("relay travel and leave cancel outstanding admissions, while a quit leaves time for proxy handoff") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RelayCancellation")
            paper.addSimpleWorld("world")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val player = paper.addPlayer("Traveller")
                val id = player.uniqueId
                val redis = InMemoryRedis()
                redis.saveMapEntries("arc:events:apocalypse:host:v1", "parkour", System.currentTimeMillis().toString()).join()
                fun ticket() = redis.loadMapEntries("arc:events:apocalypse:arrivals:v1", id.toString()).join().single()
                val queue = CompletableFuture<QueueState?>()
                var transfers = 0
                val transfer = mockk<BackendTransfer> {
                    every { connect(any(), any()) } answers { transfers++; BackendTransferResult.SENT }
                }
                val settings = coldSettings(NodeMode.RELAY)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, redis, transfer,
                    occupied = { false }, queued = { queue }, returnToOrigin = { _, _ -> false }, chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    paper.server.pluginManager.registerEvents(EventStateProtection({ runtime.isBusy(it.uniqueId) }, runtime::allowsRecoveryCommand), plugin)
                    runtime.enter(player)
                    paper.callEvent(PlayerCommandPreprocessEvent(player, "/arcevents leave")).isCancelled shouldBe false
                    runtime.command(player, listOf("leave")) shouldBe true
                    queue.complete(null)
                    paper.performTicks(5)
                    transfers shouldBe 0
                    for (command in listOf("/home BirchHouse", "/spawn", "/arcevents leave")) {
                        runtime.enter(player)
                        paper.advanceUntil("source issued a ticket") { !runtime.isBusy(id) && ticket() != null }
                        paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe false
                        if (command.endsWith("leave")) runtime.command(player, listOf("leave")) shouldBe true
                        paper.advanceUntil("cancelled the exact source ticket") { ticket() == null }
                    }
                    paper.performTicks(110)
                    transfers shouldBe 3
                    runtime.enter(player)
                    paper.advanceUntil("last submitted ticket") { !runtime.isBusy(id) && ticket() != null }
                    player.disconnect() shouldBe true
                    paper.performTicks(110)
                    (ticket() != null) shouldBe true
                    paper.performTicks(500)
                    paper.advanceUntil("retired an unused ticket after quit") { ticket() == null }
                    transfers shouldBe 4
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("host travel during login and leave before inventory application prevent a late admission") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("HostCancellation")
            val home = paper.addSimpleWorld("world")
            val common = paper.expeditionWorld()
            val player = paper.addPlayer("Traveller")
            val id = player.uniqueId
            player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
            val store = ApocalypseStorage(plugin.dataFolder.toPath())
            val redis = InMemoryRedis()
            val key = "arc:events:apocalypse:arrivals:v1"
            fun issue() = redis.saveMapEntries(key, id.toString(),
                """{"playerId":"$id","host":"parkour","origin":"spawn","nonce":"${UUID.randomUUID()}","at":${System.currentTimeMillis()}}""").join()
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val settings = coldSettings(NodeMode.HOST)
                val transfers = mutableListOf<String>()
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, redis, mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, server -> transfers.add(server) }, sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    issue()
                    runtime.start()
                    runtime.useTestWorld(common)
                    paper.server.pluginManager.registerEvents(EventStateProtection({ runtime.isBusy(it.uniqueId) }, runtime::allowsRecoveryCommand), plugin)
                    for (command in listOf("/home BirchHouse", "/spawn", "/arcevents leave")) {
                        if (command != "/home BirchHouse") {
                            player.disconnect() shouldBe true
                            issue()
                            player.reconnect() shouldBe true
                        }
                        runtime.isBusy(id) shouldBe false
                        paper.callEvent(PlayerCommandPreprocessEvent(player, command)).isCancelled shouldBe false
                        if (command.endsWith("leave")) runtime.command(player, listOf("leave"))
                        paper.awaitHostJoins(runtime)
                        paper.performTicks(10)
                        redis.loadMapEntries(key, id.toString()).join().single() shouldBe null
                        runtime.isPlaying(id) shouldBe false
                        store.load(id) shouldBe null
                    }
                    for (writing in listOf(false, true)) {
                        val write = CompletableFuture<Unit>()
                        if (writing) work.delayNextWrite = write
                        runtime.enter(player, queueChecked = true)
                        if (writing) paper.advanceUntil("origin snapshot awaiting commit") { work.delayNextWrite == null }
                        runtime.isBusy(id) shouldBe true
                        paper.callEvent(PlayerCommandPreprocessEvent(player, "/arcevents leave")).isCancelled shouldBe false
                        runtime.command(player, listOf("leave")) shouldBe true
                        write.complete(Unit)
                        paper.advanceUntil("admission cancelled") { !runtime.isBusy(id) }
                        runtime.isPlaying(id) shouldBe false
                        player.world shouldBe home
                        player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                        store.load(id)?.phase shouldBe if (writing) ApocalypsePlayerPhase.PARKED else null
                    }
                    transfers shouldBe emptyList()
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("an empty campaign waits for its final checkpoint without restarting the idle timeout") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("IdleCampaign")
            paper.addSimpleWorld("world")
            val common = paper.expeditionWorld()
            val owner = UUID.randomUUID()
            val campaign = paper.expeditionWorld("arcevents_campaign_" + owner.toString().replace("-", ""))
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val settings = coldSettings(NodeMode.HOST)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, _ -> false }, sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(common)
                    val realm = runtime.javaClass.getDeclaredMethod("realm", UUID::class.java).also { it.isAccessible = true }
                    val child = realm.invoke(runtime, owner) as ApocalypseRuntime
                    child.useTestWorld(campaign)
                    val journal = mockk<DurableRecordJournal<Any>>()
                    every { journal.commit("world", any()) } answers { secondArg<Any>() }
                    child.javaClass.getDeclaredField("journal").also { it.isAccessible = true; it.set(child, journal) }
                    val write = CompletableFuture<Unit>()
                    work.delayNextWrite = write
                    try {
                        paper.performTicks(599)
                        work.delayNextWrite shouldBe write
                        paper.performTicks(11)
                        work.delayNextWrite shouldBe null
                        paper.server.getWorld(campaign.name) shouldBe campaign
                    } finally { write.complete(Unit) }
                    paper.performTicks(5)
                    paper.server.getWorld(campaign.name) shouldBe null
                    paper.server.getWorld(common.name) shouldBe common
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("campaign home and spawn run once with the restored inventory even during a pending exit") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CampaignTravel")
            val home = paper.addSimpleWorld("world")
            val common = paper.expeditionWorld()
            val player = paper.addPlayer("Traveller")
            val id = player.uniqueId
            val campaign = paper.expeditionWorld("arcevents_campaign_" + id.toString().replace("-", ""))
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val settings = coldSettings(NodeMode.HOST)
                val store = ApocalypseStorage(plugin.dataFolder.toPath())
                player.teleport(campaign.spawnLocation) shouldBe true
                player.inventory.setItem(0, ItemStack.of(Material.BREAD))
                val backpack = PaperPlayerStateService().captureEnvelope(player, 1)
                store.save(ApocalypsePlayerRecord(id.toString(), "spawn", ApocalypsePlayerPhase.PARKED, null, backpack, campaignOwner = id.toString()))
                player.teleport(home.spawnLocation) shouldBe true
                player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val transfers = mutableListOf<String>()
                val calls = mutableListOf<String>()
                val redis = InMemoryRedis()
                fun receipt() = redis.loadMapEntries("arc:events:apocalypse:returns:v1", id.toString()).join().single()
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, redis, mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) }, campaignsReady = { true },
                    returnToOrigin = { _, server -> transfers.add(server) }, sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(common)
                    val realm = runtime.javaClass.getDeclaredMethod("realm", UUID::class.java).also { it.isAccessible = true }
                    (realm.invoke(runtime, id) as ApocalypseRuntime).useTestWorld(campaign)
                    paper.server.pluginManager.registerEvents(EventStateProtection({ runtime.isBusy(it.uniqueId) }, runtime::allowsRecoveryCommand), plugin)
                    for (name in listOf("home", "spawn")) {
                        val command = PluginCommandUtils.createPluginCommand(name, plugin)
                        command.setExecutor { sender, _, label, args ->
                            sender shouldBe player
                            runtime.isBusy(id) shouldBe false
                            runtime.isPlaying(id) shouldBe false
                            player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                            calls += (listOf(label) + args).joinToString(" ")
                            true
                        }
                        paper.server.commandMap.register("campaigntravel", command) shouldBe true
                    }
                    paper.awaitHostJoins(runtime)
                    for (mode in listOf(GameMode.SURVIVAL, GameMode.CREATIVE)) for (command in listOf("home BirchHouse", "spawn")) {
                        player.gameMode = mode
                        runtime.enterDestination(player, ApocalypseDestination(), "spawn")
                        paper.advanceUntil("campaign admission") { runtime.isPlaying(id) }
                        player.gameMode = mode
                        val write = CompletableFuture<Unit>()
                        if (mode == GameMode.CREATIVE) runtime.leave(player)
                        work.delayNextWrite = write
                        if (mode == GameMode.CREATIVE) paper.advanceUntil("restoration awaiting durable receipt") { !runtime.isPlaying(id) }
                        paper.callEvent(PlayerCommandPreprocessEvent(player, "/$command")).isCancelled shouldBe true
                        calls shouldBe emptyList()
                        write.complete(Unit)
                        paper.advanceUntil("travel after inventory receipt") { calls.isNotEmpty() }
                        paper.performTicks(101)
                        calls shouldBe listOf(command)
                        calls.clear()
                        player.gameMode shouldBe mode
                        store.load(id)?.returnPending shouldBe false
                        transfers shouldBe emptyList()
                    }
                    fun strandedReturn() {
                        transfers.clear()
                        runtime.enterDestination(player, ApocalypseDestination(), "spawn")
                        paper.advanceUntil("campaign admission before return") { runtime.isPlaying(id) }
                        runtime.leave(player)
                        paper.advanceUntil("initial proxy dispatch") { transfers.isNotEmpty() }
                        store.load(id)?.returnPending shouldBe true
                        (receipt() != null) shouldBe true
                    }
                    for (command in listOf("home BirchHouse", "spawn")) {
                        strandedReturn()
                        paper.callEvent(PlayerCommandPreprocessEvent(player, "/$command")).isCancelled shouldBe true
                        paper.advanceUntil("travel superseded the outstanding return") { calls.isNotEmpty() && receipt() == null }
                        paper.performTicks(220)
                        transfers shouldBe listOf("spawn")
                        calls shouldBe listOf(command)
                        calls.clear()
                        store.load(id)?.returnPending shouldBe false
                    }
                    strandedReturn()
                    paper.advanceUntil("return attempts exhausted") { store.load(id)?.returnPending == false && receipt() == null }
                    paper.performTicks(110)
                    transfers shouldBe listOf("spawn", "spawn")
                    strandedReturn()
                    player.disconnect() shouldBe true
                    player.reconnect() shouldBe true
                    paper.awaitHostJoins(runtime)
                    paper.advanceUntil("old route retired without dispatch") { receipt() == null && !runtime.isBusy(id) }
                    paper.performTicks(220)
                    transfers shouldBe listOf("spawn")
                    store.load(id)?.returnPending shouldBe false
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("an active admin teleport restores the origin before moving to the requested player and skips the proxy return") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ExpeditionAdminExit")
            paper.addSimpleWorld("world")
            val expedition = paper.expeditionWorld()
            val destination = paper.addSimpleWorld("staff_destination")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val admin = paper.addPlayer("Staff")
                val permission = requireNotNull(admin.addAttachment(plugin, "arcevents.admin", true))
                val target = paper.addPlayer("Target")
                target.teleport(destination.spawnLocation.clone().add(9.0, 2.0, 3.0).apply { yaw = 34f; pitch = -12f }) shouldBe true
                val journal = ApocalypseStorage(plugin.dataFolder.toPath())
                admin.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val origin = PaperPlayerStateService().captureEnvelope(admin, 1)
                val session = UUID.randomUUID().toString()
                journal.save(ApocalypsePlayerRecord(admin.uniqueId.toString(), "spawn", ApocalypsePlayerPhase.ACTIVE,
                    origin, null, nativeSession = session))
                admin.teleport(expedition.spawnLocation) shouldBe true
                admin.inventory.setItem(0, ItemStack.of(Material.IRON_AXE))
                val native = NamespacedKey(plugin, "apocalypse_session")
                val visit = NamespacedKey(plugin, "apocalypse_admin_visit")
                admin.persistentDataContainer.set(native, PersistentDataType.STRING, session)
                admin.persistentDataContainer.set(visit, PersistentDataType.STRING, expedition.uid.toString())
                val settings = coldSettings(NodeMode.HOST)
                val transfers = mutableListOf<String>()
                val redis = InMemoryRedis()
                redis.saveMapEntries("arc:events:apocalypse:arrivals:v1", admin.uniqueId.toString(),
                    """{"playerId":"${admin.uniqueId}","host":"parkour","origin":"spawn","nonce":"${UUID.randomUUID()}","at":${System.currentTimeMillis()}}""").join()
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(relaxed = true), work, redis, mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, server -> transfers.add(server) },
                    sourceLayout = testLayout(), chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.useTestWorld(expedition)
                    admin.teleport(target, TeleportCause.COMMAND) shouldBe false
                    paper.advanceUntil("fresh ticket admitted after the interrupted inventory was restored") { runtime.isPlaying(admin.uniqueId) }
                    val admitted = requireNotNull(journal.load(admin.uniqueId))
                    (admitted.nativeSession == session) shouldBe false
                    admitted.originServer shouldBe "spawn"
                    admin.inventory.getItem(0)?.type shouldBe Material.IRON_AXE
                    admin.persistentDataContainer.has(visit) shouldBe false
                    permission.setPermission("arcevents.admin", false)
                    admin.teleport(target, TeleportCause.ENDER_PEARL) shouldBe false
                    runtime.isBusy(admin.uniqueId) shouldBe false
                    permission.setPermission("arcevents.admin", true)
                    val visitor = paper.addPlayer("Supervisor")
                    visitor.addAttachment(plugin, "arcevents.admin", true)
                    paper.awaitHostJoins(runtime)
                    visitor.hasPermission("arcevents.admin") shouldBe true
                    runtime.isBusy(visitor.uniqueId) shouldBe false
                    visitor.teleport(admin, TeleportCause.COMMAND) shouldBe true
                    visitor.location shouldBe admin.location
                    admin.teleport(target, TeleportCause.COMMAND) shouldBe false
                    runtime.isBusy(admin.uniqueId) shouldBe true
                    admin.inventory.getItem(0)?.type shouldBe Material.IRON_AXE
                    paper.advanceUntil("expedition parked and requested teleport completed") { admin.location == target.location }
                    admin.teleportCause shouldBe TeleportCause.COMMAND
                    admin.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                    admin.persistentDataContainer.has(native) shouldBe false
                    runtime.isPlaying(admin.uniqueId) shouldBe false
                    runtime.isBusy(admin.uniqueId) shouldBe false
                    val parked = requireNotNull(journal.load(admin.uniqueId))
                    parked.phase shouldBe ApocalypsePlayerPhase.PARKED
                    parked.origin shouldBe admitted.origin
                    PaperPlayerStateCodec().decode(requireNotNull(parked.expedition)).storage[0]?.type shouldBe Material.IRON_AXE
                    parked.returnPending shouldBe false
                    transfers shouldBe emptyList()
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("active administrators retain all native commands and staff routing while recovery stays locked") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ExpeditionCommands")
            paper.addSimpleWorld("world")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val admin = paper.addPlayer("Administrator")
                admin.addAttachment(plugin, "arcevents.admin", true)
                val ordinary = paper.addPlayer("Survivor")
                val settings = coldSettings(NodeMode.RELAY)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { CompletableFuture.completedFuture(null) },
                    returnToOrigin = { _, _ -> false }, chunkTickets = mockk()).use { runtime ->
                    @Suppress("UNCHECKED_CAST")
                    val active = ApocalypseRuntime::class.java.getDeclaredField("active").let {
                        it.isAccessible = true
                        it.get(runtime) as MutableSet<UUID>
                    }
                    @Suppress("UNCHECKED_CAST")
                    val busy = ApocalypseRuntime::class.java.getDeclaredField("busy").let {
                        it.isAccessible = true
                        it.get(runtime) as MutableSet<UUID>
                    }
                    active += listOf(admin.uniqueId, ordinary.uniqueId)
                    ApocalypseRuntime::class.java.getDeclaredField("world").also {
                        it.isAccessible = true
                        it.set(runtime, admin.world)
                    }
                    admin.inventory.setItem(0, ItemStack.of(Material.IRON_AXE))
                    runtime.giveGuide(admin, hold = true) shouldBe true
                    admin.inventory.itemInMainHand.type shouldBe Material.BOOK
                    admin.inventory.getItem(0)?.type shouldBe Material.IRON_AXE
                    runtime.giveGuide(admin, hold = true) shouldBe true
                    val guideKey = NamespacedKey(plugin, "apocalypse_guide")
                    admin.inventory.storageContents.count { it?.itemMeta?.persistentDataContainer
                        ?.has(guideKey, PersistentDataType.BYTE) == true } shouldBe 1
                    val commands = listOf("/heal", "/cmi:heal", "/cmi heal", "/cmi:cmi heal", "/feed",
                        "/god", "/gamemode creative", "/minecraft:give Administrator stone", "/fly Survivor")
                    commands.forEach { command ->
                        val allowed = PlayerCommandPreprocessEvent(admin, command)
                        runtime.onCommand(allowed)
                        allowed.isCancelled shouldBe false
                        val blocked = PlayerCommandPreprocessEvent(ordinary, command)
                        runtime.onCommand(blocked)
                        blocked.isCancelled shouldBe true
                    }
                    listOf("admin", "reload", "debug").forEach { command ->
                        runtime.command(admin, listOf(command)) shouldBe false
                        runtime.command(ordinary, listOf(command)) shouldBe true
                    }
                    listOf("/arcevents status", "/msg Administrator hello").forEach { command ->
                        val allowed = PlayerCommandPreprocessEvent(ordinary, command)
                        runtime.onCommand(allowed)
                        allowed.isCancelled shouldBe false
                    }
                    busy += admin.uniqueId
                    runtime.giveGuide(admin, hold = true) shouldBe false
                    val pending = PlayerCommandPreprocessEvent(admin, "/heal")
                    runtime.onCommand(pending)
                    pending.isCancelled shouldBe true
                    runtime.command(admin, listOf("reload")) shouldBe true
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    for (scenario in listOf("join", "unsafe lobby then retry", "outside bounds", "preserve", "retired world")) {
        test("a returning expedition with a legacy arcade origin respects arena protection on $scenario") {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.createSimplePlugin("LegacyReturn")
                val lobby = paper.addSimpleWorld("parkour1")
                val arena = paper.addSimpleWorld("arcevents_gungame_deadwood")
                arena.setSpawnLocation(5, 65, 5)
                val bounds = EventBounds(EventLocation(arena.name, 0.0, 60.0, 0.0), EventLocation(arena.name, 10.0, 70.0, 10.0))
                val settings = coldSettings(NodeMode.HOST)
                every { settings.playerStateMode } returns if (scenario == "preserve") PlayerStateMode.PRESERVE else PlayerStateMode.DISPOSABLE
                every { settings.retiredZombiesWorld } returns if (scenario == "retired world") arena.name else null
                every { settings.arenas } returns if (scenario == "retired world") emptyList() else listOf(ArenaSettings("deadwood", true, arena.name, "deadwood-v1",
                    null, null, bounds, emptyList(), emptyList()))
                every { settings.lobbyWorld } returns if (scenario == "unsafe lobby then retry") arena.name else lobby.name
                val player = paper.addPlayer("Returning")
                val original = if (scenario == "outside bounds") Location(arena, 11.0, 65.0, 5.0) else arena.spawnLocation
                player.teleport(original) shouldBe true
                player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val states = PaperPlayerStateService()
                val origin = states.captureEnvelope(player, 1)
                player.teleport(lobby.spawnLocation.clone().add(7.0, 0.0, 0.0)) shouldBe true
                player.inventory.setItem(0, ItemStack.of(Material.BREAD))
                val record = ApocalypsePlayerRecord(player.uniqueId.toString(), "parkour", ApocalypsePlayerPhase.RETURNING,
                    origin, states.captureEnvelope(player, 2))
                val journal = ApocalypseStorage(plugin.dataFolder.toPath())
                journal.save(record)
                val boundary = mockk<ArcEventsGameplayBoundary>(relaxed = true)
                every { boundary.withinProtectedArena(any()) } answers {
                    firstArg<Location>().let { bounds.contains(it.world.name, it.x, it.y, it.z) }
                }
                val guard = ArcEventsListener(boundary, mockk(), mockk())
                paper.server.pluginManager.registerEvent(PlayerTeleportEvent::class.java, object : Listener {}, EventPriority.HIGHEST,
                    { _, event -> guard.onTeleport(event as PlayerTeleportEvent) }, plugin)
                player.teleport(arena.spawnLocation) shouldBe false
                PaperArcRuntime.installScheduling(plugin)
                val work = ColdStartWork()
                try {
                    val released = mutableListOf<UUID>()
                    ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, InMemoryRedis(), mockk(),
                        occupied = { false }, queued = { error("Recovery must not queue") }, returnToOrigin = { _, _ -> false },
                        sourceLayout = CompletableFuture(), chunkTickets = mockk(), onInventoryReleased = { released += it.uniqueId }
                    ).use recovery@ { runtime ->
                        runtime.start()
                        paper.awaitHostJoins(runtime)
                        if (scenario == "unsafe lobby then retry" || scenario == "preserve") {
                            runtime.isBusy(player.uniqueId) shouldBe true
                            journal.load(player.uniqueId) shouldBe record
                            player.inventory.getItem(0)?.type shouldBe Material.BREAD
                            released shouldBe emptyList()
                            if (scenario == "preserve") return@recovery
                            every { settings.lobbyWorld } returns lobby.name
                            runtime.command(player, listOf("apocalypse", "recover")) shouldBe true
                        }
                        paper.advanceUntil("verified recovery releases the player") { !runtime.isBusy(player.uniqueId) }
                        player.location shouldBe if (scenario == "outside bounds") original else lobby.spawnLocation
                        player.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                        journal.load(player.uniqueId) shouldBe record.copy(phase = ApocalypsePlayerPhase.PARKED)
                        if (scenario != "unsafe lobby then retry") released shouldBe listOf(player.uniqueId)
                        player.teleport(arena.spawnLocation) shouldBe false
                    }
                } finally { work.close(); Tasks.reset() }
            }
        }
    }

    test("a cold host protects only expedition inventories and permits an exact origin return before the source exists") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ColdExpedition")
            paper.addSimpleWorld("world")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val ordinary = paper.addPlayer("ArcadePlayer")
                val survivor = paper.addPlayer("Survivor")
                val orphan = paper.addPlayer("Orphan")
                val root = plugin.dataFolder.toPath()
                val journal = ApocalypseStorage(root)
                val marker = NamespacedKey(plugin, "apocalypse_session")
                val session = UUID.randomUUID().toString()
                survivor.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val origin = PaperPlayerStateService().captureEnvelope(survivor, System.currentTimeMillis())
                journal.save(ApocalypsePlayerRecord(survivor.uniqueId.toString(), "parkour", ApocalypsePlayerPhase.ACTIVE,
                    origin, null, nativeSession = session))
                survivor.inventory.setItem(0, ItemStack.of(Material.IRON_AXE))
                survivor.persistentDataContainer.set(marker, PersistentDataType.STRING, session)
                orphan.persistentDataContainer.set(marker, PersistentDataType.STRING, UUID.randomUUID().toString())
                val source = CompletableFuture<ApocalypseLayout>()
                val settings = coldSettings(NodeMode.HOST)
                val redis = InMemoryRedis()
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, redis, mockk(),
                    occupied = { false }, queued = { error("Cold entry reached the queue") },
                    returnToOrigin = { _, _ -> error("Unexpected transfer") }, sourceLayout = source, chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    runtime.isBusy(survivor.uniqueId) shouldBe true
                    runtime.isBusy(orphan.uniqueId) shouldBe true
                    runtime.isBusy(ordinary.uniqueId) shouldBe false
                    paper.advanceUntil("host restores the original inventory without loading the expedition") { !runtime.isBusy(survivor.uniqueId) }
                    paper.awaitHostJoins(runtime)
                    runtime.ready shouldBe false
                    runtime.allowsRecoveryCommand(orphan, "/events leave") shouldBe true
                    runtime.allowsRecoveryCommand(orphan, "/arcevents:events apocalypse recover") shouldBe true
                    runtime.allowsRecoveryCommand(orphan, "/events menu") shouldBe false
                    runtime.allowsRecoveryCommand(orphan, "/other:events leave") shouldBe false
                    runtime.tryOpenMenu(survivor) shouldBe false
                    runtime.command(ordinary, listOf("fishing")) shouldBe false
                    runtime.enter(ordinary)
                    redis.loadMapEntries("arc:events:apocalypse:host:v1", "parkour").join().single() shouldBe "0"
                    runtime.isPlaying(survivor.uniqueId) shouldBe false
                    runtime.command(orphan, listOf("apocalypse", "recover")) shouldBe true
                    survivor.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                    val parked = requireNotNull(journal.load(survivor.uniqueId))
                    parked.phase shouldBe ApocalypsePlayerPhase.PARKED
                    parked.origin shouldBe origin
                    PaperPlayerStateCodec().decode(requireNotNull(parked.expedition)).storage[0]?.type shouldBe Material.IRON_AXE
                    runtime.isBusy(survivor.uniqueId) shouldBe false
                    paper.withWorldContainer(root) { worlds ->
                        source.complete(ApocalypseWorldLayout(68200133L))
                        paper.performTicks(2)
                        Files.exists(worlds.resolve("arcevents_apocalypse_v2")) shouldBe false
                    }
                    runtime.ready shouldBe false
                    runtime.isBusy(orphan.uniqueId) shouldBe true
                    paper.server.getWorld("arcevents_apocalypse_v2") shouldBe null
                    Files.exists(root.resolve("arcevents_apocalypse_v2")) shouldBe false
                }
                Files.exists(root.resolve("data/apocalypse/world-arcevents_apocalypse_v2/world.json")) shouldBe false
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("a guest reconnecting on the death screen parks the retained backpack at the last campaign position after respawn") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ColdCampaignGuest")
            val home = paper.addSimpleWorld("world")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val guest = paper.addPlayer("Guest")
                val owner = UUID.randomUUID()
                val worldName = "arcevents_campaign_" + owner.toString().replace("-", "")
                val lastPosition = PaperLocationSnapshot(UUID.randomUUID(), worldName, 75.5, 66.0, -32.5, 88f, 12f)
                val native = NamespacedKey(plugin, "apocalypse_session")
                val nonce = UUID.randomUUID().toString()
                val states = PaperPlayerStateService()
                val codec = PaperPlayerStateCodec()
                guest.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
                val origin = states.captureEnvelope(guest, 1)
                guest.inventory.setItem(0, ItemStack.of(Material.BREAD))
                val oldBackpack = codec.encode(states.capture(guest, 2).copy(location = lastPosition))
                val store = ApocalypseStorage(plugin.dataFolder.toPath())
                val record = ApocalypsePlayerRecord(guest.uniqueId.toString(), "parkour", ApocalypsePlayerPhase.ACTIVE, origin,
                    oldBackpack, nativeSession = nonce, campaignOwner = owner.toString())
                store.save(record)
                // Paper has brought the campaign's retained inventory to the default world after restart.
                guest.health = 0.0
                guest.inventory.setItem(0, ItemStack.of(Material.IRON_AXE))
                guest.persistentDataContainer.set(native, PersistentDataType.STRING, nonce)
                val settings = coldSettings(NodeMode.HOST)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, InMemoryRedis(), mockk(),
                    occupied = { false }, queued = { error("Recovery is not a fresh admission") },
                    returnToOrigin = { _, _ -> error("Unexpected backend transfer") },
                    sourceLayout = CompletableFuture(), chunkTickets = mockk(), campaignsReady = { false }).use { runtime ->
                    runtime.start()
                    paper.awaitHostJoins(runtime)
                    runtime.isBusy(guest.uniqueId) shouldBe true
                    store.load(guest.uniqueId) shouldBe record
                    guest.respawn()
                    paper.advanceUntil("one-use guest returned without waiting for campaign access") { !runtime.isBusy(guest.uniqueId) }
                    runtime.isPlaying(guest.uniqueId) shouldBe false
                    guest.world shouldBe home
                    guest.inventory.getItem(0) shouldBe ItemStack.of(Material.DIAMOND, 3)
                    guest.persistentDataContainer.has(native) shouldBe false
                    val parked = requireNotNull(store.load(guest.uniqueId))
                    parked.phase shouldBe ApocalypsePlayerPhase.PARKED
                    parked.campaignOwner shouldBe owner.toString()
                    val backpack = codec.decode(requireNotNull(parked.expedition))
                    backpack.storage[0] shouldBe ItemStack.of(Material.IRON_AXE)
                    backpack.location shouldBe lastPosition
                    paper.server.getWorld(worldName) shouldBe null

                    val rememberedBed = paper.addSimpleWorld(worldName).spawnLocation
                    paper.callEvent(PlayerRespawnEvent(guest, rememberedBed, true)).respawnLocation shouldBe home.spawnLocation
                    paper.callEvent(PlayerSetSpawnEvent(guest, PlayerSetSpawnEvent.Cause.BED, rememberedBed, false, false, null))
                        .isCancelled shouldBe true
                    paper.callEvent(PlayerSetSpawnEvent(guest, PlayerSetSpawnEvent.Cause.BED, home.spawnLocation, false, false, null))
                        .isCancelled shouldBe false
                }
            } finally { work.close(); Tasks.reset() }
        }
    }

    test("a relay acknowledges a returned player and retains an orphaned native inventory without a local expedition") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ColdRelay")
            paper.addSimpleWorld("world")
            PaperArcRuntime.installScheduling(plugin)
            val work = ColdStartWork()
            try {
                val ordinary = paper.addPlayer("Returned")
                val orphan = paper.addPlayer("Orphan")
                orphan.persistentDataContainer.set(NamespacedKey(plugin, "apocalypse_session"), PersistentDataType.STRING, UUID.randomUUID().toString())
                val redis = InMemoryRedis()
                val hostSettings = coldSettings(NodeMode.HOST)
                val host = ApocalypseNetwork(redis, { hostSettings }, mockk(), work)
                val nonce = host.prepareReturn(ordinary.uniqueId, "spawn").join()
                val settings = coldSettings(NodeMode.RELAY)
                ApocalypseRuntime(plugin, { settings }, coldLocale(), mockk(), work, redis, mockk(),
                    occupied = { false }, queued = mockk(), returnToOrigin = { _, _ -> false }, chunkTickets = mockk()).use { runtime ->
                    runtime.start()
                    paper.advanceUntil("the origin acknowledges the returned player") {
                        !host.returnPending(ordinary.uniqueId, "spawn", nonce).join()
                    }
                    runtime.ready shouldBe true
                    runtime.isBusy(ordinary.uniqueId) shouldBe false
                    host.returnPending(ordinary.uniqueId, "spawn", nonce).join() shouldBe false
                    runtime.command(orphan, listOf("apocalypse", "recover")) shouldBe true
                    runtime.isBusy(orphan.uniqueId) shouldBe true
                }
                Files.exists(plugin.dataFolder.toPath().resolve("data/apocalypse")) shouldBe false
            } finally { work.close(); Tasks.reset() }
        }
    }
})

// MockBukkit supplies the loaded world; generator preparation is independent of the registered event and journal paths.
private fun MockBukkitTestRuntime.withWorldContainer(container: Path, test: (Path) -> Unit) {
    // MockBukkit leaves both server paths unimplemented. Use real directories for the active Paper layout.
    mockkObject(server) {
        every { server.worldContainer } returns container.toFile()
        val levelDirectory = Server::class.java.methods.singleOrNull { it.name == "getLevelDirectory" }
        val worlds = if (levelDirectory == null) container else {
            val level = container.resolve("world")
            every { levelDirectory.invoke(server) } returns level
            Files.createDirectories(level.resolve("dimensions/minecraft"))
        }
        test(worlds)
    }
}

private fun MockBukkitTestRuntime.expeditionWorld(worldName: String = "arcevents_apocalypse_v2") = object : org.mockbukkit.mockbukkit.world.WorldMock() {
    init { name = worldName }
    override fun getChunkAtAsync(x: Int, z: Int, generate: Boolean, urgent: Boolean): CompletableFuture<org.bukkit.Chunk> =
        CompletableFuture.completedFuture(getChunkAt(x, z))
}.also(server::addWorld)

private fun testLayout() = CompletableFuture.completedFuture(mockk<ApocalypseLayout>(relaxed = true) {
    every { spawn } returns ApocalypsePoint(0, 64, 0)
    every { sitesNear(any(), any()) } returns emptyList()
    every { markers(any()) } returns emptyList()
    every { markersInChunk(any(), any()) } returns emptyList()
})

private fun ApocalypseRuntime.useTestWorld(world: World) {
    javaClass.getDeclaredField("openingWorld").also { it.isAccessible = true; it.setBoolean(this, false) }
    javaClass.getDeclaredField("world").also { it.isAccessible = true; it.set(this, world) }
}

private fun MockBukkitTestRuntime.awaitHostJoins(runtime: ApocalypseRuntime) {
    // InMemoryRedis completes arrival reads on a worker; advancing a fixed number of native ticks can outrun it.
    val pending = runtime.javaClass.getDeclaredField("joining").also { it.isAccessible = true }.get(runtime) as Set<*>
    advanceUntil("the host reconciles joining players") { pending.isEmpty() }
}

private fun coldSettings(mode: NodeMode) = mockk<ArcEventsConfig> {
    every { nodeMode } returns mode
    every { playerStateMode } returns PlayerStateMode.PRESERVE
    every { serverId } returns if (mode == NodeMode.HOST) "parkour" else "spawn"
    every { hostServer } returns "parkour"
    every { network } returns NetworkSettings(true, setOf("parkour", "spawn"), 300, 45, 5, 20, true, true)
}

private fun coldLocale() = mockk<ArcEventsLocale> {
    every { render(any(), any(), any()) } answers { Component.text(firstArg<String>()) }
    every { lore(any(), any(), any()) } returns emptyList()
}

private class ColdStartWork : EventWork, AutoCloseable {
    private val main = LifecycleTaskScope()
    var delayNextWrite: CompletableFuture<Unit>? = null
    override fun <T> onMain(action: () -> T) = main.callSync(action)
    override fun <T> compute(action: () -> T): CompletableFuture<T> {
        val delay = delayNextWrite
        delayNextWrite = null
        return if (delay != null) delay.thenApply { action() }
        else runCatching(action).fold(CompletableFuture<T>::completedFuture, CompletableFuture<T>::failedFuture)
    }
    override fun capture(isCurrent: () -> Boolean, step: () -> Boolean): CompletableFuture<Unit> = error("Unexpected native capture")
    override fun isCurrent() = true
    override fun close() = main.close()
}

private fun MockBukkitTestRuntime.advanceUntil(operation: String, done: () -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (!done()) {
        check(System.nanoTime() < deadline) { "Timed out waiting for $operation" }
        performTicks(1)
        Thread.sleep(1)
    }
}
