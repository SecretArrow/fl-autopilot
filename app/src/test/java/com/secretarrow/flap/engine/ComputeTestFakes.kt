package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.TaskConfig
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskRuntime
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.InferenceSession
import com.secretarrow.flap.automation.model.MinerEntry
import com.secretarrow.flap.automation.model.SessionOffer
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TransactionRecord
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.automation.model.VoucherRecord
import com.secretarrow.flap.core.data.db.MinerDao
import com.secretarrow.flap.core.data.db.MinerEntity
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.SessionEntity
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.VoucherEntity
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.notifications.NotifAction
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/*
 * In-memory fakes for the COMPUTE engine tests: the Room DAO surfaces
 * (MinerDao/SessionDao/TransactionDao/VoucherDao), a controllable
 * [MeshApi]/[BalanceProvider], a recording Notifier and a simple
 * TaskConfigStore — no Android framework, no network.
 */

/** Presettable live balance; throws when [error] is set (RPC unreachable). */
class FakeBalanceProvider : BalanceProvider {
    var balance: Double = 10.0
    var error: Exception? = null
    val calls = mutableListOf<String>()

    override suspend fun freeFlop(address: String): Double {
        calls += address
        error?.let { throw it }
        return balance
    }
}

/**
 * Scriptable [MeshApi]: miners/offers/live are preset lists (or throwers),
 * buySession returns a queued result per call and voucherSummary is
 * presettable per address.
 */
class FakeMeshApi : MeshApi {
    var minersResult: List<MinerEntry> = emptyList()
    var minersError: Exception? = null
    var offersResult: List<SessionOffer> = emptyList()
    var offersError: Exception? = null
    var liveResult: MeshLiveSnapshot =
        MeshLiveSnapshot(
            head = 100,
            feeMultiplier = 1.0,
            minEscrowFlop = 0.05,
            recommendedDailyGrantFlop = 0.425,
            updatedAtEpochMs = 0L,
        )
    var voucherSummaryResult: MeshVoucherSummary? = null
    var voucherSummaryError: Exception? = null

    /** Queued buy results (polled per call); the last one repeats. */
    val buyResults = ArrayDeque<MeshSessionResult>()
    val buyCalls = mutableListOf<Triple<String, String, Double>>()
    var lastBuyPrompt: String? = null
    var lastBuyMaxTokens: Int? = null
    var lastBuyModel: String? = null

    override suspend fun miners(): List<MinerEntry> {
        minersError?.let { throw it }
        return minersResult
    }

    override suspend fun offers(): List<SessionOffer> {
        offersError?.let { throw it }
        return offersResult
    }

    override suspend fun live(): MeshLiveSnapshot = liveResult

    override suspend fun buySession(
        address: String,
        offerId: String,
        maxFlop: Double,
        model: String,
        maxTokens: Int,
        prompt: String,
    ): MeshSessionResult {
        buyCalls += Triple(address, offerId, maxFlop)
        lastBuyPrompt = prompt
        lastBuyMaxTokens = maxTokens
        lastBuyModel = model
        return buyResults.removeFirstOrNull() ?: MeshSessionResult(code = 200, ok = true, body = "{}")
    }

    override suspend fun voucherSummary(address: String): MeshVoucherSummary? {
        voucherSummaryError?.let { throw it }
        return voucherSummaryResult
    }
}

/** In-memory MinerDao. */
class FakeMinerDao : MinerDao {
    val rows = MutableStateFlow<List<MinerEntity>>(emptyList())

    override fun observeAll(): Flow<List<MinerEntity>> = rows

    override suspend fun get(address: String): MinerEntity? = rows.value.firstOrNull { it.address == address }

    override suspend fun upsertAll(miners: List<MinerEntity>) {
        val byAddress = rows.value.associateBy { it.address } + miners.associateBy { it.address }
        rows.value = byAddress.values.sortedBy { it.name }
    }

    override suspend fun prune(cutoff: Long) {
        rows.value = rows.value.filter { it.lastSeenEpochMs >= cutoff }
    }

    override suspend fun clear() {
        rows.value = emptyList()
    }
}

/** In-memory SessionDao with the exact query semantics the engines rely on. */
class FakeSessionDao : SessionDao {
    val rows = MutableStateFlow<List<SessionEntity>>(emptyList())
    private var nextId = 1L

    override fun observeAll(): Flow<List<SessionEntity>> = rows

    override suspend fun active(): List<SessionEntity> = rows.value.filter { it.status == "PENDING" || it.status == "RUNNING" }

    override suspend fun get(id: Long): SessionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun insert(session: SessionEntity): Long {
        val id = if (session.id == 0L) nextId++ else session.id
        rows.value = rows.value.filterNot { it.id == id } + session.copy(id = id)
        return id
    }

    override suspend fun upsert(session: SessionEntity) {
        insert(session)
    }

    override suspend fun countSince(since: Long): Int = rows.value.count { it.boughtAtEpochMs >= since }

    override suspend fun spendSince(since: Long): Double = rows.value.filter { it.boughtAtEpochMs >= since }.sumOf { it.escrowFlop }

    override suspend fun settledSpendSince(since: Long): Double = rows.value.filter { it.boughtAtEpochMs >= since && it.status == "SETTLED" }.sumOf { it.escrowFlop }

    override suspend fun settledFor(miner: String): Int = rows.value.count { it.minerAddress == miner && it.status == "SETTLED" }

    override suspend fun failedFor(miner: String): Int = rows.value.count { it.minerAddress == miner && (it.status == "FAILED" || it.status == "EXPIRED") }
}

/** In-memory TransactionDao. */
class FakeTransactionDao : TransactionDao {
    val rows = MutableStateFlow<List<TransactionEntity>>(emptyList())
    private var nextId = 1L

    override fun observeRecent(limit: Int): Flow<List<TransactionEntity>> = rows.map { list -> list.sortedByDescending { it.submittedAtEpochMs }.take(limit) }

    override suspend fun get(id: Long): TransactionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun insert(tx: TransactionEntity): Long {
        val id = if (tx.id == 0L) nextId++ else tx.id
        rows.value = rows.value.filterNot { it.id == id } + tx.copy(id = id)
        return id
    }

    override suspend fun upsert(tx: TransactionEntity) {
        insert(tx)
    }

    override suspend fun spentSince(since: Long): Double = rows.value.filter { it.direction == "OUTBOUND" && it.submittedAtEpochMs >= since }.sumOf { it.amountFlop }

    override suspend fun receivedSince(since: Long): Double = rows.value.filter { it.direction == "INBOUND" && it.submittedAtEpochMs >= since }.sumOf { it.amountFlop }

    override suspend fun unfinalizedGrants(): List<TransactionEntity> = rows.value.filter { it.kind == "FAUCET_GRANT" && it.chainStatus != "Finalized" && it.finalizedAtEpochMs == null }
}

/** In-memory VoucherDao. */
class FakeVoucherDao : VoucherDao {
    val rows = MutableStateFlow<List<VoucherEntity>>(emptyList())
    private var nextId = 1L

    override fun observeAll(): Flow<List<VoucherEntity>> = rows

    override fun observeFor(address: String): Flow<List<VoucherEntity>> = rows.map { list -> list.filter { it.address == address } }

    override suspend fun insert(voucher: VoucherEntity): Long {
        val id = if (voucher.id == 0L) nextId++ else voucher.id
        rows.value = rows.value.filterNot { it.id == id } + voucher.copy(id = id)
        return id
    }

    override suspend fun upsert(voucher: VoucherEntity) {
        insert(voucher)
    }

    override suspend fun confirmedTotal(): Double = rows.value.filter { it.status == "CONFIRMED" }.sumOf { it.amountFlop }

    override suspend fun unconfirmedTotal(): Double =
        rows.value
            .filter { it.status == "PENDING" || it.status == "ESTIMATED" || it.status == "ELIGIBLE" }
            .sumOf { it.amountFlop }

    override suspend fun lastConfirmedTotal(address: String): Double? =
        rows.value
            .filter { it.address == address && it.status == "CONFIRMED" }
            .maxByOrNull { it.seenAtEpochMs }
            ?.amountFlop
}

/** Recording Notifier — captures every post for assertions. */
class RecordingNotifier : Notifier {
    data class Posted(
        val category: NotifCategory,
        val id: Int,
        val title: String,
        val text: String,
    )

    val posts = mutableListOf<Posted>()

    override fun ensureChannels() = Unit

    override fun areNotificationsEnabled(): Boolean = true

    override fun post(
        category: NotifCategory,
        id: Int,
        title: String,
        text: String,
        deeplink: String,
        ongoing: Boolean,
        actions: List<NotifAction>,
        progress: Pair<Int, Int>?,
    ) {
        posts += Posted(category, id, title, text)
    }

    override fun postService(
        title: String,
        text: String,
        paused: Boolean,
        actions: List<NotifAction>,
    ) = Unit

    override fun cancel(id: Int) = Unit

    override fun cancelAll() = Unit
}

/** No-op mutex spend lock (tests run single-threaded). */
class FakeSpendLock : SpendLock {
    override suspend fun <T> withLock(operation: suspend () -> T): T = operation()
}

/** In-memory TaskConfigStore: defaults, with mutable per-task overrides. */
class FakeTaskConfigStore : TaskConfigStore {
    val overrides = MutableStateFlow<Map<TaskId, TaskConfig>>(emptyMap())
    val stateUpdates = mutableListOf<Pair<TaskId, TaskRuntime>>()
    val runtime = MutableStateFlow<Map<TaskId, TaskRuntime>>(emptyMap())

    /** Alias over [overrides] for tests asserting on the config flow directly. */
    val configsFlow: MutableStateFlow<Map<TaskId, TaskConfig>> get() = overrides

    /** Alias over [runtime] for tests asserting on the runtime flow directly. */
    val statesFlow: MutableStateFlow<Map<TaskId, TaskRuntime>> get() = runtime

    override val configs: Flow<Map<TaskId, TaskConfig>> =
        overrides.map { over ->
            TaskId.entries.associateWith { task -> over[task] ?: AutomationDefaults_config(task) }
        }

    override val states: Flow<Map<TaskId, TaskRuntime>> = runtime

    override suspend fun updateConfig(
        taskId: TaskId,
        transform: (TaskConfig) -> TaskConfig,
    ) {
        val current = overrides.value[taskId] ?: AutomationDefaults_config(taskId)
        overrides.value = overrides.value + (taskId to transform(current))
    }

    override suspend fun setEnabled(
        taskId: TaskId,
        enabled: Boolean,
    ) = updateConfig(taskId) { it.copy(enabled = enabled) }

    override suspend fun setPaused(
        taskId: TaskId,
        paused: Boolean,
    ) = updateConfig(taskId) { it.copy(paused = paused) }

    override suspend fun updateState(
        taskId: TaskId,
        transform: (TaskRuntime) -> TaskRuntime,
    ) {
        val next = transform(runtime.value[taskId] ?: TaskRuntime(taskId))
        runtime.value = runtime.value + (taskId to next)
        stateUpdates += taskId to next
    }

    override suspend fun resetToRecommended() {
        overrides.value = emptyMap()
    }

    override val masterEnabled: Flow<Boolean> = MutableStateFlow(true)

    override suspend fun setMasterEnabled(enabled: Boolean) = Unit

    override suspend fun exportConfigJson(): String = "{}"

    override suspend fun importConfigJson(raw: String): Result<Int> = Result.success(0)

    private fun AutomationDefaults_config(task: TaskId): TaskConfig =
        com.secretarrow.flap.automation.AutomationDefaults
            .config(task)
}

/** Settings fake with COMPUTE-relevant defaults already applied. */
fun computeSettings(block: AppSettings.() -> AppSettings = { this }): AppSettings =
    AppSettings(
        dailySpendBudgetFlop = 2.0,
        lowBalanceThresholdFlop = 1.0,
        preferredMinerAddress = null,
        maxSessionEscrowFlop = 2.0,
        inferenceModel = null,
        inferenceMaxTokens = 8192,
        inferencePromptMode = "unique",
    ).block()

/** Miner fixture. */
fun miner(
    address: String,
    ready: Boolean = true,
    latencyMs: Long? = 300,
    model: String? = "flop-default",
    minEscrowFlop: Double? = null,
    capacityFreeSlots: Int? = 4,
    waiting: Int = 0,
    inProgress: Int = 0,
): MinerEntry =
    MinerEntry(
        name = "miner-$address",
        operator = null,
        address = address,
        endpoint = null,
        model = model,
        modelHash = null,
        ready = ready,
        gasPaused = false,
        waiting = waiting,
        inProgress = inProgress,
        capacityFreeSlots = capacityFreeSlots,
        latencyMs = latencyMs,
        minEscrowFlop = minEscrowFlop,
        recommendedEscrowFlop = null,
        maxTurns = null,
        maxDurationSeconds = 900,
    )

/** Offer fixture. */
fun offer(
    id: String,
    minerAddress: String,
    minEscrowFlop: Double,
    maxDurationSec: Int = 900,
    routable: Boolean = true,
    capacityFits: Boolean = true,
    expiresAtEpochMs: Long? = null,
): SessionOffer =
    SessionOffer(
        id = id,
        minerAddress = minerAddress,
        minEscrowFlop = minEscrowFlop,
        maxDurationSec = maxDurationSec,
        routable = routable,
        capacityFits = capacityFits,
        expiresAtEpochMs = expiresAtEpochMs,
    )

/** Session fixture (entity, for direct DAO seeding). */
fun sessionEntity(
    offerId: String = "offer-1",
    minerAddress: String = TEST_ADDRESS,
    escrowFlop: Double = 0.5,
    status: SessionStatus = SessionStatus.RUNNING,
    boughtAtEpochMs: Long = 0,
    id: Long = 0,
): SessionEntity =
    InferenceSession(
        id = id,
        offerId = offerId,
        minerAddress = minerAddress,
        model = "flop-default",
        promptChars = 300,
        maxTokens = 8192,
        escrowFlop = escrowFlop,
        status = status,
        boughtAtEpochMs = boughtAtEpochMs,
    ).let { it.toEntity() }

/** Outbound session-escrow transaction fixture. */
fun escrowTransaction(
    amountFlop: Double,
    submittedAtEpochMs: Long = 0,
    note: String = "offer offer-1",
): TransactionEntity =
    TransactionRecord(
        kind = TxKind.SESSION_ESCROW,
        direction = Direction.OUTBOUND,
        address = TEST_ADDRESS,
        counterparty = null,
        amountFlop = amountFlop,
        chainStatus = "Submitted",
        submittedAtEpochMs = submittedAtEpochMs,
        note = note,
    ).let { it.toEntity() }

/** Confirmed voucher fixture. */
fun confirmedVoucher(
    amountFlop: Double,
    seenAtEpochMs: Long = 0,
    address: String = TEST_ADDRESS,
): VoucherEntity =
    VoucherRecord(
        address = address,
        status = com.secretarrow.flap.automation.model.VoucherStatus.CONFIRMED,
        amountFlop = amountFlop,
        seenAtEpochMs = seenAtEpochMs,
        confirmedAtEpochMs = seenAtEpochMs,
    ).let { it.toEntity() }
