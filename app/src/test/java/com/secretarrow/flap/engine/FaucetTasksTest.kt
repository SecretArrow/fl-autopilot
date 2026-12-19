package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.TaskConfig
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.TaskRuntime
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.SessionEntity
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.model.ClaimEligibility
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.MainDispatcherRule
import com.secretarrow.flap.testing.TEST_ADDRESS
import com.secretarrow.flap.testing.TEST_MNEMONIC_12
import com.secretarrow.flap.testing.testBalance
import com.secretarrow.flap.testing.testFaucetChainInfo
import com.secretarrow.flap.testing.testFaucetStatusSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

// ---------------------------------------------------------------------------
// Fakes
// ---------------------------------------------------------------------------

/** Presettable [FaucetRepository] double; every call is recorded. */
class FakeFaucetRepository : FaucetRepository {
    val statusFlow = MutableStateFlow<FaucetStatusSnapshot?>(null)
    var eligibility = ClaimEligibility(eligible = true, reason = "Ready to claim a starter grant", expectedKind = "starter")
    var claimRecord = grantedRecord()
    var chainInfo: FaucetChainInfo = testFaucetChainInfo()
    var reconcileResult = grantedRecord()

    val refreshStatusCalls = mutableListOf<Unit>()
    val chainInfoCalls = mutableListOf<Unit>()
    val eligibilityCalls = mutableListOf<String>()
    val claimCalls = mutableListOf<Pair<String, Boolean>>()
    val reconcileClaimCalls = mutableListOf<ClaimRecord>()

    override val status: StateFlow<FaucetStatusSnapshot?> = statusFlow

    override suspend fun refreshStatus(): FaucetStatusSnapshot {
        refreshStatusCalls += Unit
        return statusFlow.value ?: testFaucetStatusSnapshot().also { statusFlow.value = it }
    }

    override suspend fun claimEligibility(accountId: String): ClaimEligibility {
        eligibilityCalls += accountId
        return eligibility
    }

    override suspend fun claim(
        accountId: String,
        autoTriggered: Boolean,
    ): ClaimRecord {
        claimCalls += accountId to autoTriggered
        return claimRecord
    }

    override fun claimsFor(accountId: String): Flow<List<ClaimRecord>> = MutableStateFlow(emptyList<ClaimRecord>())

    override fun recentClaims(): Flow<List<ClaimRecord>> = MutableStateFlow(emptyList<ClaimRecord>())

    override suspend fun reconcile(): Int = 0

    override suspend fun faucetChainInfo(): FaucetChainInfo {
        chainInfoCalls += Unit
        return chainInfo
    }

    override suspend fun reconcileClaim(record: ClaimRecord): ClaimRecord {
        reconcileClaimCalls += record
        return reconcileResult
    }

    companion object {
        fun grantedRecord(
            id: Long = 1,
            amountFlop: Long = 10,
        ) = ClaimRecord(
            id = id,
            accountId = "wallet-1",
            address = com.secretarrow.flap.testing.TEST_ADDRESS,
            nonce = "n",
            signatureHex = "0x00",
            requestedAtEpochMs = 0,
            kind = ClaimOutcomeKind.Granted,
            amountFlop = amountFlop,
            txHash = "0xabc",
            transferStatus = "included",
        )
    }
}

/** MutableStateFlow-backed [TaskConfigStore]: states are directly assertable. */
class FakeTaskConfigStore : TaskConfigStore {
    val configsFlow = MutableStateFlow(Map<TaskId, TaskConfig>())
    val statesFlow = MutableStateFlow(Map<TaskId, TaskRuntime>())

    override val configs: Flow<Map<TaskId, TaskConfig>> = configsFlow

    override val states: Flow<Map<TaskId, TaskRuntime>> = statesFlow

    override suspend fun updateConfig(
        taskId: TaskId,
        transform: (TaskConfig) -> TaskConfig,
    ) {
        val current = configsFlow.value[taskId] ?: TaskConfig(taskId)
        configsFlow.value = configsFlow.value + (taskId to transform(current))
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
        val current = statesFlow.value[taskId] ?: TaskRuntime(taskId)
        statesFlow.value = statesFlow.value + (taskId to transform(current))
    }

    override suspend fun resetToRecommended() = Unit

    override val masterEnabled: Flow<Boolean> = MutableStateFlow(true)

    override suspend fun setMasterEnabled(enabled: Boolean) = Unit

    override suspend fun exportConfigJson(): String = "{}"

    override suspend fun importConfigJson(raw: String): Result<Int> = Result.success(0)
}

/** In-memory [AutomationLogDao]. */
class FakeAutomationLogDao : AutomationLogDao {
    val rows = mutableListOf<AutomationLogEntity>()

    override fun observeRecent(limit: Int): Flow<List<AutomationLogEntity>> =
        MutableStateFlow(rows.toList()).map { it.take(limit) }

    override suspend fun insert(entry: AutomationLogEntity): Long {
        rows += entry
        return rows.size.toLong()
    }

    override suspend fun prune(cutoff: Long) {
        rows.removeAll { it.atEpochMs < cutoff }
    }

    override suspend fun errorsSince(since: Long): Int = rows.count { it.level == "ERROR" && it.atEpochMs >= since }

    override suspend fun oksSince(since: Long): Int = rows.count { it.level == "OK" && it.atEpochMs >= since }
}

/** In-memory [TransactionDao]. */
class FakeTransactionDao : TransactionDao {
    val rows = MutableStateFlow<List<TransactionEntity>>(emptyList())
    private var nextId = 1L

    override fun observeRecent(limit: Int): Flow<List<TransactionEntity>> =
        rows.map { list -> list.sortedByDescending { it.submittedAtEpochMs }.take(limit) }

    override suspend fun get(id: Long): TransactionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun insert(tx: TransactionEntity): Long {
        val id = nextId++
        rows.value = rows.value + tx.copy(id = id)
        return id
    }

    override suspend fun upsert(tx: TransactionEntity) {
        rows.value = rows.value.filterNot { it.id == tx.id } + tx
    }

    override suspend fun spentSince(since: Long): Double =
        rows.value.filter { it.direction == "OUTBOUND" && it.submittedAtEpochMs >= since }.sumOf { it.amountFlop }

    override suspend fun receivedSince(since: Long): Double =
        rows.value.filter { it.direction == "INBOUND" && it.submittedAtEpochMs >= since }.sumOf { it.amountFlop }

    override suspend fun unfinalizedGrants(): List<TransactionEntity> =
        rows.value.filter { it.kind == "FAUCET_GRANT" && it.chainStatus != "Finalized" && it.finalizedAtEpochMs == null }
}

/** In-memory [SessionDao]; only what RefillCheckTask needs. */
class FakeSessionDao : SessionDao {
    val rows = MutableStateFlow<List<SessionEntity>>(emptyList())
    private var nextId = 1L

    override fun observeAll(): Flow<List<SessionEntity>> = rows

    override suspend fun active(): List<SessionEntity> = rows.value.filter { it.status == "PENDING" || it.status == "RUNNING" }

    override suspend fun get(id: Long): SessionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun insert(session: SessionEntity): Long {
        val id = nextId++
        rows.value = rows.value + session.copy(id = id)
        return id
    }

    override suspend fun upsert(session: SessionEntity) {
        rows.value = rows.value.filterNot { it.id == session.id } + session
    }

    override suspend fun countSince(since: Long): Int = rows.value.count { it.boughtAtEpochMs >= since }

    override suspend fun spendSince(since: Long): Double = rows.value.filter { it.boughtAtEpochMs >= since }.sumOf { it.escrowFlop }

    override suspend fun settledSpendSince(since: Long): Double =
        rows.value.filter { it.status == "SETTLED" && it.boughtAtEpochMs >= since }.sumOf { it.escrowFlop }

    override suspend fun settledFor(miner: String): Int = rows.value.count { it.minerAddress == miner && it.status == "SETTLED" }

    override suspend fun failedFor(miner: String): Int =
        rows.value.count { it.minerAddress == miner && (it.status == "FAILED" || it.status == "EXPIRED") }
}

/** In-memory [FaucetClaimDao]; only the queries the engines use. */
class FakeFaucetClaimDao : FaucetClaimDao {
    val rows = MutableStateFlow<List<FaucetClaimEntity>>(emptyList())
    private var nextId = 1L

    override suspend fun insert(claim: FaucetClaimEntity): Long {
        val id = nextId++
        rows.value = rows.value + claim.copy(id = id)
        return id
    }

    override suspend fun get(id: Long): FaucetClaimEntity? = rows.value.firstOrNull { it.id == id }

    override fun observeForAccount(accountId: String): Flow<List<FaucetClaimEntity>> =
        rows.map { list -> list.filter { it.accountId == accountId }.sortedByDescending { it.requestedAtEpochMs } }

    override fun observeAll(): Flow<List<FaucetClaimEntity>> =
        rows.map { list -> list.sortedByDescending { it.requestedAtEpochMs } }

    override suspend fun latestUnreconciled(accountId: String): FaucetClaimEntity? =
        rows.value.filter { it.accountId == accountId && it.outcomeKind == "Unknown" && !it.reconciled }
            .maxByOrNull { it.requestedAtEpochMs }

    override suspend fun allUnreconciled(): List<FaucetClaimEntity> =
        rows.value.filter { it.outcomeKind == "Unknown" && !it.reconciled }.sortedBy { it.requestedAtEpochMs }

    override suspend fun markReconciled(id: Long) {
        rows.value = rows.value.map { if (it.id == id) it.copy(reconciled = true) else it }
    }

    override suspend fun update(claim: FaucetClaimEntity) {
        rows.value = rows.value.map { if (it.id == claim.id) claim else it }
    }

    override suspend fun countForAccount(accountId: String): Int = rows.value.count { it.accountId == accountId }

    override suspend fun grantedCountForAccount(accountId: String): Int =
        rows.value.count { it.accountId == accountId && it.outcomeKind == "Granted" }

    override suspend fun grantedFlopTotal(accountId: String): Long =
        rows.value.filter { it.accountId == accountId && it.outcomeKind == "Granted" }.sumOf { it.amountFlop ?: 0L }

    override suspend fun latestForAccount(accountId: String): FaucetClaimEntity? =
        rows.value.filter { it.accountId == accountId }.maxByOrNull { it.requestedAtEpochMs }

    override suspend fun deleteForAccount(accountId: String) {
        rows.value = rows.value.filterNot { it.accountId == accountId }
    }
}

/** Recording [Notifier]: system-posting decisions are not under test here. */
class FakeNotifier : Notifier {
    data class Posted(
        val category: NotifCategory,
        val id: Int,
        val title: String,
        val text: String,
        val deeplink: String,
    )

    val posted = mutableListOf<Posted>()

    override fun ensureChannels() = Unit

    override fun areNotificationsEnabled(): Boolean = true

    override fun post(
        category: NotifCategory,
        id: Int,
        title: String,
        text: String,
        deeplink: String,
        ongoing: Boolean,
        actions: List<com.secretarrow.flap.core.notifications.NotifAction>,
        progress: Pair<Int, Int>?,
    ) {
        posted += Posted(category, id, title, text, deeplink)
    }

    override fun postService(
        title: String,
        text: String,
        paused: Boolean,
        actions: List<com.secretarrow.flap.core.notifications.NotifAction>,
    ) = Unit

    override fun cancel(id: Int) = Unit

    override fun cancelAll() = Unit
}

/** Straight-through [SpendLock] (no cross-task concurrency in these tests). */
class InlineSpendLock : SpendLock {
    override suspend fun <T> withLock(operation: suspend () -> T): T = operation()
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

class FaucetTasksTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var walletRepository: FakeWalletRepository
    private lateinit var faucetRepository: FakeFaucetRepository
    private lateinit var settingsRepository: FakeSettingsRepository
    private lateinit var configStore: FakeTaskConfigStore
    private lateinit var transactionDao: FakeTransactionDao
    private lateinit var sessionDao: FakeSessionDao
    private lateinit var claimDao: FakeFaucetClaimDao
    private lateinit var notifier: FakeNotifier
    private lateinit var spendLock: InlineSpendLock
    private lateinit var context: TaskContext

    @Before
    fun setUp() {
        walletRepository = FakeWalletRepository()
        faucetRepository = FakeFaucetRepository()
        settingsRepository = FakeSettingsRepository()
        configStore = FakeTaskConfigStore()
        transactionDao = FakeTransactionDao()
        sessionDao = FakeSessionDao()
        claimDao = FakeFaucetClaimDao()
        notifier = FakeNotifier()
        spendLock = InlineSpendLock()
        context = TaskContext(walletAddress = com.secretarrow.flap.testing.TEST_ADDRESS, spendLock = spendLock, now = { 1_000L })
    }

    /** Registers the single permanent wallet with the given free balance. */
    private suspend fun withWallet(freeFlop: Double) {
        walletRepository.importWallet("Autopilot", com.secretarrow.flap.testing.TEST_MNEMONIC_12)
        val account = walletRepository.activeAccount.first() ?: error("wallet missing")
        walletRepository.accountsFlow.value =
            listOf(
                account.copy(
                    balance =
                        com.secretarrow.flap.core.data.model.AccountBalance(
                            address = account.address,
                            freeFlop = freeFlop.toString(),
                            reservedFlop = "0",
                            nonce = 0,
                        ),
                ),
            )
    }

    private fun claimExecutor() =
        FaucetClaimExecutorImpl(
            walletRepository = walletRepository,
            faucetRepository = faucetRepository,
            transactionDao = transactionDao,
            notifier = notifier,
        )

    private fun claimTask() = FaucetClaimTask(walletRepository, claimExecutor(), configStore)

    private fun balanceTask() = BalanceCheckTask(walletRepository, settingsRepository, notifier)

    private fun statusVerifyTask() = FaucetStatusVerifyTask(claimDao, faucetRepository, transactionDao, notifier)

    private fun refillTask() =
        RefillCheckTask(walletRepository, faucetRepository, settingsRepository, claimDao, sessionDao, claimExecutor(), notifier)

    // ------------------------------------------------------------------
    // FaucetClaimTask
    // ------------------------------------------------------------------

    @Test
    fun faucetClaim_noWallet_skips() =
        runTest {
            val outcome = claimTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("no wallet", (outcome as TaskOutcome.Skipped).reason)
        }

    @Test
    fun faucetClaim_notEligible_skipsAndPinsNextRun() =
        runTest {
            withWallet(10.0)
            faucetRepository.eligibility =
                ClaimEligibility(
                    eligible = false,
                    reason = "Per-wallet 24h cooldown active",
                    nextEligibleAtEpochMs = 5_000L,
                    expectedKind = "refill",
                )
            val outcome = claimTask().execute(context)
            assertTrue("expected Skipped, got $outcome", outcome is TaskOutcome.Skipped)
            assertEquals("Per-wallet 24h cooldown active", (outcome as TaskOutcome.Skipped).reason)
            // Nothing was claimed while ineligible (anti-abuse gate).
            assertTrue(faucetRepository.claimCalls.isEmpty())
            // The next run is pinned to the blocker's own window.
            assertEquals(5_000L, configStore.statesFlow.value[TaskId.FAUCET_CLAIM]?.nextRunAtEpochMs)
        }

    @Test
    fun faucetClaim_eligible_claimsWithAutoTriggeredAndRecordsGrant() =
        runTest {
            withWallet(10.0)
            faucetRepository.eligibility =
                ClaimEligibility(eligible = true, reason = "Ready to claim a starter grant", expectedKind = "starter")
            faucetRepository.claimRecord = FakeFaucetRepository.grantedRecord(id = 7, amountFlop = 10)
            val outcome = claimTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            val ok = outcome as TaskOutcome.Ok
            assertEquals("granted 10 FLOP", ok.message)
            assertTrue(ok.mutated)
            // Claim pipeline called with autoTriggered = true.
            assertEquals(listOf("wallet-imported" to true), faucetRepository.claimCalls)
            // FAUCET_GRANT transaction row recorded.
            val row = transactionDao.rows.value.single()
            assertEquals("FAUCET_GRANT", row.kind)
            assertEquals("INBOUND", row.direction)
            assertEquals(10.0, row.amountFlop, 0.0)
            assertEquals("0xabc", row.txHash)
            assertEquals("included", row.chainStatus)
            // Grant notification posted on the FAUCET channel.
            val n = notifier.posted.single { it.category == NotifCategory.FAUCET }
            assertEquals("Faucet claim granted", n.title)
            assertEquals("10 FLOP received", n.text)
            assertEquals("flap://faucet", n.deeplink)
        }

    @Test
    fun faucetClaim_unknownOutcome_isPendingNotError() =
        runTest {
            withWallet(10.0)
            faucetRepository.claimRecord =
                FakeFaucetRepository.grantedRecord().copy(
                    kind = ClaimOutcomeKind.Unknown,
                    amountFlop = null,
                    receipt = "0xreceipt",
                )
            val outcome = claimTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("pending"))
            // No grant row, no notification for an ambiguous outcome.
            assertTrue(transactionDao.rows.value.isEmpty())
        }

    @Test
    fun faucetClaim_refusedCooldown_skipsWithReason() =
        runTest {
            withWallet(10.0)
            faucetRepository.claimRecord =
                FakeFaucetRepository.grantedRecord().copy(
                    kind = ClaimOutcomeKind.Refused,
                    reason = "agent_daily_cap",
                )
            val outcome = claimTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("agent_daily_cap", (outcome as TaskOutcome.Skipped).reason)
        }

    @Test
    fun faucetClaim_requiresWeb_skips() =
        runTest {
            withWallet(10.0)
            faucetRepository.claimRecord =
                FakeFaucetRepository.grantedRecord().copy(
                    kind = ClaimOutcomeKind.RequiresWeb,
                    reason = "captcha",
                )
            val outcome = claimTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("web faucet required — open the web faucet", (outcome as TaskOutcome.Skipped).reason)
        }

    // ------------------------------------------------------------------
    // RefillCheckTask
    // ------------------------------------------------------------------

    @Test
    fun refill_balanceAboveThreshold_skips() =
        runTest {
            withWallet(5.0) // default lowBalanceThresholdFlop = 1.0
            val outcome = refillTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("balance above threshold", (outcome as TaskOutcome.Skipped).reason)
            assertTrue(faucetRepository.claimCalls.isEmpty())
        }

    @Test
    fun refill_spendRequirementUnmet_skipsWithReason() =
        runTest {
            withWallet(0.5) // below the 1.0 threshold
            faucetRepository.statusFlow.value = testFaucetStatusSnapshot().copy(minimumRefillSpendFlop = 0.5)
            // A previous granted claim exists; nothing settled since.
            claimDao.rows.value =
                listOf(
                    FaucetClaimEntity(
                        id = 1,
                        accountId = "wallet-imported",
                        address = com.secretarrow.flap.testing.TEST_ADDRESS,
                        nonce = "n",
                        signatureHex = "0x",
                        requestedAtEpochMs = 500L,
                        outcomeKind = "Granted",
                        amountFlop = 10,
                    ),
                )
            val outcome = refillTask().execute(context)
            assertTrue("expected Skipped, got $outcome", outcome is TaskOutcome.Skipped)
            val reason = (outcome as TaskOutcome.Skipped).reason
            assertTrue(reason, reason.startsWith("refill requires 0.5 FLOP settled compute spend first"))
            assertTrue(faucetRepository.claimCalls.isEmpty())
        }

    @Test
    fun refill_allGatesPass_delegatesToClaimExecutor() =
        runTest {
            withWallet(0.5)
            faucetRepository.statusFlow.value = testFaucetStatusSnapshot().copy(minimumRefillSpendFlop = 0.5)
            claimDao.rows.value =
                listOf(
                    FaucetClaimEntity(
                        id = 1,
                        accountId = "wallet-imported",
                        address = com.secretarrow.flap.testing.TEST_ADDRESS,
                        nonce = "n",
                        signatureHex = "0x",
                        requestedAtEpochMs = 500L,
                        outcomeKind = "Granted",
                        amountFlop = 10,
                    ),
                )
            // 0.6 FLOP of SETTLED compute since the last grant (≥ 0.5 required).
            sessionDao.rows.value =
                listOf(
                    SessionEntity(
                        offerId = "o1",
                        minerAddress = "5miner",
                        model = "m",
                        promptChars = 10,
                        maxTokens = 100,
                        escrowFlop = 0.6,
                        status = "SETTLED",
                        boughtAtEpochMs = 600L,
                        settledAtEpochMs = 700L,
                        voucherDeltaFlop = null,
                        verified = true,
                        responsePreview = null,
                    ),
                )
            val outcome = refillTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("refill granted"))
            // Delegated to the shared claim path with autoTriggered = true.
            assertEquals(listOf("wallet-imported" to true), faucetRepository.claimCalls)
            // Refill notifications on WALLET_BALANCE: started + complete.
            assertTrue(
                notifier.posted.any { it.category == NotifCategory.WALLET_BALANCE && it.title == "Automatic refill started" },
            )
            assertTrue(
                notifier.posted.any { it.category == NotifCategory.WALLET_BALANCE && it.title == "Refill complete" },
            )
        }

    @Test
    fun refill_dailyCapReached_skips() =
        runTest {
            withWallet(0.5)
            // Two granted claims since day start (context.now() = 1000ms → day 0).
            claimDao.rows.value =
                (1..2).map { i ->
                    FaucetClaimEntity(
                        id = i.toLong(),
                        accountId = "wallet-imported",
                        address = com.secretarrow.flap.testing.TEST_ADDRESS,
                        nonce = "n$i",
                        signatureHex = "0x",
                        requestedAtEpochMs = 900L,
                        outcomeKind = "Granted",
                        amountFlop = 10,
                    )
                }
            val outcome = refillTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("daily refill cap reached"))
            assertTrue(faucetRepository.claimCalls.isEmpty())
        }

    // ------------------------------------------------------------------
    // BalanceCheckTask
    // ------------------------------------------------------------------

    @Test
    fun balanceCheck_refreshCalledAndReportsFreeReservedNonce() =
        runTest {
            withWallet(10.0)
            walletRepository.nextBalance = com.secretarrow.flap.testing.testBalance(free = "7.5", reserved = "0.25")
            val outcome = balanceTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            val ok = outcome as TaskOutcome.Ok
            assertTrue(ok.message, ok.message.contains("7.5 free"))
            assertTrue(ok.message, ok.message.contains("nonce"))
            assertTrue(ok.mutated)
        }

    @Test
    fun balanceCheck_lowBalance_postsFailNotification() =
        runTest {
            withWallet(10.0)
            settingsRepository.flow.value =
                settingsRepository.flow.value.copy(lowBalanceThresholdFlop = 1.0)
            walletRepository.nextBalance = com.secretarrow.flap.testing.testBalance(free = "0.4")
            val outcome = balanceTask().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            val n = notifier.posted.single { it.category == NotifCategory.WALLET_BALANCE }
            assertTrue(n.title, n.title.startsWith(NOTIF_FAIL_PREFIX))
            assertTrue(n.title, n.title.contains("Low balance"))
            assertEquals("flap://wallet", n.deeplink)
        }

    @Test
    fun balanceCheck_noWallet_skipsWithoutThrowing() =
        runTest {
            val outcome = balanceTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("no wallet", (outcome as TaskOutcome.Skipped).reason)
        }

    // ------------------------------------------------------------------
    // FaucetStatusVerifyTask
    // ------------------------------------------------------------------

    @Test
    fun statusVerify_noPendingClaims_skips() =
        runTest {
            val outcome = statusVerifyTask().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("no pending claims", (outcome as TaskOutcome.Skipped).reason)
            assertTrue(faucetRepository.reconcileClaimCalls.isEmpty())
        }

    @Test
    fun statusVerify_pendingReceipt_callsStatusLaneAndRecordsGrantOnSuccess() =
        runTest {
            claimDao.rows.value =
                listOf(
                    FaucetClaimEntity(
                        id = 3,
                        accountId = "wallet-imported",
                        address = com.secretarrow.flap.testing.TEST_ADDRESS,
                        nonce = "n",
                        signatureHex = "0x",
                        requestedAtEpochMs = 900L,
                        outcomeKind = "Unknown",
                        receipt = "0xreceipt",
                    ),
                )
            faucetRepository.reconcileResult = FakeFaucetRepository.grantedRecord(id = 3, amountFlop = 10)
            val outcome = statusVerifyTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("reconciled: granted 10 FLOP"))
            // The status lane was called with the pending record.
            assertEquals(listOf(3L), faucetRepository.reconcileClaimCalls.map { it.id })
            // The grant surfaced only now: exactly one FAUCET_GRANT row.
            val row = transactionDao.rows.value.single()
            assertEquals("FAUCET_GRANT", row.kind)
            assertEquals(10.0, row.amountFlop, 0.0)
            assertTrue(notifier.posted.any { it.category == NotifCategory.FAUCET && it.title == "Faucet claim granted" })
        }

    @Test
    fun statusVerify_stillUnknown_reportsPendingNotError() =
        runTest {
            claimDao.rows.value =
                listOf(
                    FaucetClaimEntity(
                        id = 3,
                        accountId = "wallet-imported",
                        address = com.secretarrow.flap.testing.TEST_ADDRESS,
                        nonce = "n",
                        signatureHex = "0x",
                        requestedAtEpochMs = 900L,
                        outcomeKind = "Unknown",
                        receipt = "0xreceipt",
                    ),
                )
            faucetRepository.reconcileResult =
                FakeFaucetRepository.grantedRecord(id = 3).copy(
                    kind = ClaimOutcomeKind.Unknown,
                    amountFlop = null,
                    receipt = "0xreceipt",
                )
            val outcome = statusVerifyTask().execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("still pending"))
            assertTrue(transactionDao.rows.value.isEmpty())
        }

    // ------------------------------------------------------------------
    // FaucetCheckTask
    // ------------------------------------------------------------------

    @Test
    fun faucetCheck_chainIdentityMismatch_isTerminalError() =
        runTest {
            faucetRepository.chainInfo = testFaucetChainInfo().copy(genesisHash = "0xdeadbeef")
            val outcome = FaucetCheckTask(faucetRepository).execute(context)
            assertTrue("expected Error, got $outcome", outcome is TaskOutcome.Error)
            val error = outcome as TaskOutcome.Error
            assertTrue(error.terminal)
            assertTrue(error.message, error.message.contains("identity mismatch"))
            assertTrue(faucetRepository.refreshStatusCalls.isEmpty())
        }

    @Test
    fun faucetCheck_success_reportsPoolsAndCooldown() =
        runTest {
            // Real D10 genesis so the identity gate passes (FaucetCheckTask
            // compares against FlConstants.D10_GENESIS_HASH).
            faucetRepository.chainInfo =
                testFaucetChainInfo().copy(genesisHash = com.secretarrow.flap.core.chain.FlConstants.D10_GENESIS_HASH)
            faucetRepository.statusFlow.value = testFaucetStatusSnapshot().copy(cooldownSeconds = 86_400)
            val outcome = FaucetCheckTask(faucetRepository).execute(context)
            assertTrue("expected Ok, got $outcome", outcome is TaskOutcome.Ok)
            val ok = outcome as TaskOutcome.Ok
            assertTrue(ok.message, ok.message.startsWith("faucet status refreshed"))
            assertTrue(ok.message, ok.message.contains("cooldown 86400s"))
            assertEquals(1, faucetRepository.refreshStatusCalls.size)
        }
}
