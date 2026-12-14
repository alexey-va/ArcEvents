package ru.ruscrafting.events.paper.apocalypse

import com.google.gson.Gson
import ru.arc.paper.playerstate.PaperPlayerStateEnvelope
import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.persistence.AtomicFileStore
import ru.arc.persistence.DurableRecordJournal
import ru.ruscrafting.events.domain.apocalypse.ApocalypseObjectivesState
import ru.ruscrafting.events.domain.apocalypse.CampaignProgress
import ru.ruscrafting.events.paper.EventWork
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

/** Origin and expedition are separate inventories. RETURNING is replayed before another admission. */
enum class ApocalypsePlayerPhase { ACTIVE, RETURNING, PARKED }

data class ApocalypsePlayerRecord(
    val playerId: String,
    val originServer: String,
    val phase: ApocalypsePlayerPhase,
    val origin: PaperPlayerStateEnvelope?,
    val expedition: PaperPlayerStateEnvelope?,
    val returnPending: Boolean = false,
    val nativeSession: String? = null,
    val returnTicket: String? = null,
    val campaignOwner: String? = null,
) {
    internal fun requiredOffline(): Boolean = phase != ApocalypsePlayerPhase.PARKED || returnPending

    fun validated() {
        UUID.fromString(playerId)
        nativeSession?.let(UUID::fromString)
        campaignOwner?.let { require(UUID.fromString(it).toString() == it) }
        returnTicket?.let {
            require(phase == ApocalypsePlayerPhase.PARKED && returnPending && UUID.fromString(it).toString() == it)
        }
        ru.arc.network.BackendServerId.of(originServer)
        require(phase == ApocalypsePlayerPhase.PARKED || origin != null)
        val codec = PaperPlayerStateCodec()
        if (origin != null) require(codec.validateEnvelope(origin).toString() == playerId)
        if (expedition != null) require(codec.validateEnvelope(expedition).toString() == playerId)
    }
}

internal const val CHECKPOINT_MAX_BYTES = 32L * 1024 * 1024
internal fun checkpointDirectory(world: String) = Path.of("data/apocalypse/world-$world")

/** The existing core journal owns atomic replacement, bounds, fsync and readback. Worker-only. */
class ApocalypseStorage(private val root: Path) {
    private val gson = Gson()
    private val players = DurableRecordJournal(root, Path.of("data/apocalypse/players"), 8L * 1024 * 1024,
        { value: ApocalypsePlayerRecord -> gson.toJson(value).toByteArray(Charsets.UTF_8) },
        { bytes -> gson.fromJson(bytes.toString(Charsets.UTF_8), ApocalypsePlayerRecord::class.java) },
        ApocalypsePlayerRecord::validated)

    private data class SharedProgress(val format: Int, val seed: Long, val objectives: ApocalypseObjectivesState?)

    /** Read only the shared fields. No player envelopes, native worlds or new journal directories. */
    internal fun loadProgress(world: String, seed: Long): CampaignProgress? = AtomicFileStore(
        root, checkpointDirectory(world).resolve("world.json"), CHECKPOINT_MAX_BYTES,
        { _: SharedProgress -> error("Read-only checkpoint projection") },
        { bytes -> gson.fromJson(bytes.toString(Charsets.UTF_8), SharedProgress::class.java) },
        { require(it.format == 1 && it.seed == seed) },
    ).loadOrNull()?.objectives?.validated()?.campaignProgress()

    /** Null marks a durable, settled receipt. A join always reads the full record before admission. */
    internal fun loadPlayerIndex(): MutableMap<UUID, ApocalypsePlayerRecord?> = players.loadAll().associateTo(linkedMapOf()) {
        val id = UUID.fromString(it.value.playerId)
        require(it.recordId == id.toString()) { "Apocalypse player journal identity mismatch" }
        id to it.value.takeIf(ApocalypsePlayerRecord::requiredOffline)
    }

    /** A reset must still inspect every archived origin, including its world and compass references. */
    internal fun inspectionRecords(snapshot: Map<UUID, ApocalypsePlayerRecord?>): List<ApocalypsePlayerRecord> =
        snapshot.map { (id, cached) ->
            cached ?: requireNotNull(load(id)).also {
                require(!it.requiredOffline()) { "Archived player receipt changed" }
            }
        }

    fun save(record: ApocalypsePlayerRecord) = players.commit(record.playerId, record)
    fun load(playerId: UUID): ApocalypsePlayerRecord? = players.loadOrNull(playerId.toString())?.also {
        require(it.playerId == playerId.toString()) { "Apocalypse player journal identity mismatch" }
    }

    fun saveExpedition(playerId: UUID, campaignOwner: UUID?, envelope: PaperPlayerStateEnvelope) {
        require(PaperPlayerStateCodec().validateEnvelope(envelope) == playerId)
        expeditionJournal(campaignOwner).commit(playerId.toString(), envelope)
    }

    fun loadExpedition(playerId: UUID, campaignOwner: UUID?): PaperPlayerStateEnvelope? =
        expeditionJournal(campaignOwner).loadOrNull(playerId.toString())?.also {
            require(PaperPlayerStateCodec().validateEnvelope(it) == playerId)
        }

    private fun expeditionJournal(campaignOwner: UUID?) = DurableRecordJournal(
        root, Path.of("data/apocalypse/expeditions", campaignOwner?.toString() ?: "common"), 8L * 1024 * 1024,
        { value: PaperPlayerStateEnvelope -> gson.toJson(value).toByteArray(Charsets.UTF_8) },
        { bytes -> gson.fromJson(bytes.toString(Charsets.UTF_8), PaperPlayerStateEnvelope::class.java) },
        { value -> PaperPlayerStateCodec().validateEnvelope(value) },
    )
}

/** Prepared once on the host's storage worker, before any inventory can be acquired. */
internal class PreparedApocalypsePlayers(root: Path) {
    val storage = ApocalypseStorage(root)
    val records = storage.loadPlayerIndex()
    val receipts = records.entries.mapNotNullTo(linkedSetOf()) { (id, record) -> id.takeIf { record?.returnTicket != null } }
}

/** Retries the same immutable journal replacement. Native effects wait on one completion. */
internal class ApocalypseCheckpointWrites(
    private val work: EventWork,
    private val retryLater: (() -> Unit) -> Unit,
    private val healthChanged: (Throwable?) -> Unit,
) {
    var failed = false
        private set
    private var logical: CompletableFuture<Unit>? = null
    private var writing = CompletableFuture.completedFuture(Unit)
    private var closed = false

    fun commit(write: () -> Unit): CompletableFuture<Unit> {
        check(!closed && logical == null)
        val completion = CompletableFuture<Unit>()
        logical = completion
        fun attempt() {
            if (closed || logical !== completion) return
            writing = work.compute(write)
            writing.whenComplete { _, failure -> work.onMain {
                if (closed || logical !== completion) return@onMain
                if (failure != null) {
                    if (!failed) healthChanged(failure)
                    failed = true
                    retryLater(::attempt)
                } else {
                    if (failed) healthChanged(null)
                    failed = false
                    logical = null
                    completion.complete(Unit)
                }
            } }
        }
        attempt()
        return completion
    }

    /** Shutdown waits only for admitted I/O. A scheduled retry will never need a stopped main thread. */
    fun stop(): CompletableFuture<Unit> {
        closed = true
        logical?.completeExceptionally(CancellationException("Apocalypse checkpoint stopped"))
        logical = null
        return writing
    }
}
