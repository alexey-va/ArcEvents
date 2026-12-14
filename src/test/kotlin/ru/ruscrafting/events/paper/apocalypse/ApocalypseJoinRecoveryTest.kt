package ru.ruscrafting.events.paper.apocalypse

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import ru.arc.paper.playerstate.PaperPlayerStateService
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.util.UUID

class ApocalypseJoinRecoveryTest : StringSpec({
    "only settled receipts are evicted and inspection reloads the durable origin and expedition" {
        MockBukkitTestRuntime.open().use { paper ->
            paper.addSimpleWorld("world")
            val root = Files.createTempDirectory("apocalypse-receipt-index-")
            val store = ApocalypseStorage(root)
            val states = PaperPlayerStateService()
            val records = listOf("Parked", "Active", "Returning", "Ticket", "Pending").map { name ->
                val player = paper.addPlayer(name)
                val origin = states.captureEnvelope(player, 1)
                player.inventory.setItem(0, ItemStack.of(Material.BREAD))
                val expedition = states.captureEnvelope(player, 2)
                val phase = when (name) {
                    "Active" -> ApocalypsePlayerPhase.ACTIVE
                    "Returning" -> ApocalypsePlayerPhase.RETURNING
                    else -> ApocalypsePlayerPhase.PARKED
                }
                val record = ApocalypsePlayerRecord(player.uniqueId.toString(), "spawn", phase, origin, expedition,
                    returnPending = name == "Ticket" || name == "Pending",
                    returnTicket = if (name == "Ticket") UUID.randomUUID().toString() else null)
                store.save(record)
            }
            val index = PreparedApocalypsePlayers(root)
            val ids = records.map { UUID.fromString(it.playerId) }
            index.records.keys shouldBe ids.toSet()
            index.records[ids.first()] shouldBe null
            records.drop(1).forEach { index.records[UUID.fromString(it.playerId)] shouldBe it }
            index.receipts shouldBe setOf(ids[3])
            index.storage.inspectionRecords(index.records).toSet() shouldBe records.toSet()
            index.storage.load(ids.first()) shouldBe records.first()
            Files.delete(root.resolve("data/apocalypse/players/${ids.first()}.json"))
            shouldThrow<IllegalArgumentException> { index.storage.inspectionRecords(index.records) }
        }
    }

    "an existing parked return can acquire a receipt without replacing inventory records" {
        val root = Files.createTempDirectory("apocalypse-legacy-return-")
        val store = ApocalypseStorage(root)
        val id = UUID.randomUUID()
        Files.writeString(root.resolve("data/apocalypse/players/$id.json"),
            """{"playerId":"$id","originServer":"spawn","phase":"PARKED","returnPending":true}""")
        val previous = requireNotNull(store.load(id))
        previous.returnTicket shouldBe null
        val next = previous.copy(returnTicket = UUID.randomUUID().toString())
        store.save(next) shouldBe next
        ApocalypseStorage(root).load(id) shouldBe next
    }

    "only an applied native craft generation can replace the expedition snapshot before origin recovery" {
        apocalypseJoinRecovery(ApocalypsePlayerPhase.ACTIVE, true, "new", "new") shouldBe ApocalypseJoinRecovery.SAVE_EXPEDITION
        apocalypseJoinRecovery(ApocalypsePlayerPhase.ACTIVE, true, "new", "old") shouldBe ApocalypseJoinRecovery.ORIGIN
        apocalypseJoinRecovery(ApocalypsePlayerPhase.RETURNING, true, "new", "new") shouldBe ApocalypseJoinRecovery.ORIGIN
        apocalypseJoinRecovery(ApocalypsePlayerPhase.ACTIVE, false, "new", "new") shouldBe ApocalypseJoinRecovery.QUARANTINE
    }
    "parked native receipt recovers origin while ordinary joins remain unrelated" {
        apocalypseJoinRecovery(ApocalypsePlayerPhase.PARKED, true, "new", "old") shouldBe ApocalypseJoinRecovery.ORIGIN
        apocalypseJoinRecovery(ApocalypsePlayerPhase.PARKED, true, "new", null) shouldBe ApocalypseJoinRecovery.NONE
        apocalypseJoinRecovery(ApocalypsePlayerPhase.PARKED, false, "new", null) shouldBe ApocalypseJoinRecovery.NONE
        apocalypseJoinRecovery(null, false, null, null) shouldBe ApocalypseJoinRecovery.NONE
    }
    "an orphan native inventory is retained for recovery instead of exported" {
        apocalypseJoinRecovery(ApocalypsePlayerPhase.PARKED, false, "new", "old") shouldBe ApocalypseJoinRecovery.QUARANTINE
        apocalypseJoinRecovery(null, false, null, "old") shouldBe ApocalypseJoinRecovery.QUARANTINE
        apocalypseJoinRecovery(null, false, null, null, inExpeditionWorld = true) shouldBe ApocalypseJoinRecovery.QUARANTINE
        apocalypseJoinRecovery(ApocalypsePlayerPhase.PARKED, true, null, null, inExpeditionWorld = true) shouldBe ApocalypseJoinRecovery.ORIGIN
    }
})
