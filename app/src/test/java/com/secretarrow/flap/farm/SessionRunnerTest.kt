package com.secretarrow.flap.farm

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.engine.FakeBalanceProvider
import com.secretarrow.flap.engine.FakeMeshApi
import com.secretarrow.flap.engine.FakeSessionDao
import com.secretarrow.flap.engine.FakeSpendLock
import com.secretarrow.flap.engine.FakeTransactionDao
import com.secretarrow.flap.engine.FakeVoucherDao
import com.secretarrow.flap.engine.MeshSessionResult
import com.secretarrow.flap.engine.MeshVoucherSummary
import com.secretarrow.flap.engine.RecoveryNetworkGate
import com.secretarrow.flap.engine.SpendingGuard
import com.secretarrow.flap.engine.computeSettings
import com.secretarrow.flap.engine.farm.ChannelMode
import com.secretarrow.flap.engine.farm.FarmCandidate
import com.secretarrow.flap.engine.farm.FarmMath
import com.secretarrow.flap.engine.farm.FarmPlanner
import com.secretarrow.flap.engine.farm.FarmSessionStatus
import com.secretarrow.flap.engine.farm.FarmStrategyTask
import com.secretarrow.flap.engine.farm.SessionRunner
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/*
 * New fakes for the farm task seams ONLY (network gate, log dao, notifier) —
 * the DAO/guard/mesh fakes are reused from engine/ComputeTestFakes.kt.
 */

/** Presettable network deferral gate. */
class FakeNetworkGate(
    var reason: String? = null,
) : RecoveryNetworkGate {
    override fun deferReason(): String? = reason
}

/** In-memory AutomationLogDao. */
class FakeAutomationLogDao : AutomationLogDao {
    val rows = MutableStateFlow<List<AutomationLogEntity>>(emptyList())

    override fun observeRecent(limit: Int): Flow<List<AutomationLogEntity>> = rows.map { list -> list.take(limit) }

    override suspend fun insert(entry: AutomationLogEntity): Long {
        val id = (rows.value.size + 1).toLong()
        rows.value = rows.value + entry.copy(id = id)
        return id
    }

    override suspend fun prune(cutoff: Long) {
        rows.value = rows.value.filter { it.atEpochMs >= cutoff }
    }

    override suspend fun errorsSince(since: Long): Int = rows.value.count { it.level == "ERROR" && it.atEpochMs >= since }

    override suspend fun oksSince(since: Long): Int = rows.value.count { it.level == "OK" && it.atEpochMs >= since }

    override fun observeForTask(
        taskId: String,
        limit: Int,
    ): Flow<List<AutomationLogEntity>> = rows.map { list -> list.filter { it.taskId == taskId }.sortedByDescending { it.atEpochMs }.take(limit) }
}

/** Recording notifier reused by name from engine tests (fresh copy here). */
class FarmRecordingNotifier : Notifier {
    val posts = mutableListOf<Triple<String, String, String>>()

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
        posts += Triple(category.name, title, text)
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

/**
 * [SessionRunner] + [FarmStrategyTask] coverage: the happy path (session row,
 * escrow transaction, allowance pass-through, settlement evidence), the
 * budget guard refusal, the failure matrix mappings (404/nonce/capacity/
 * transport/deadline), the DIRECT_OFFER honest stub, and the task-level
 * network/wallet/plan gates.
 */
class SessionRunnerTest {
    private val mesh = FakeMeshApi()
    private val balance = FakeBalanceProvider()
    private val sessionDao = FakeSessionDao()
    private val transactionDao = FakeTransactionDao()
    private val voucherDao = FakeVoucherDao()

    // Farm shots plan 3.2 FLOP (escrow 0.5 + fee ~2.6) — the shared
    // computeSettings() fixture caps dailySpendBudgetFlop at 2.0, which the
    // guard would rightly refuse, so the farm suite raises it.
    private val settings = FakeSettingsRepository(computeSettings { copy(dailySpendBudgetFlop = 10.0) })
    private val spendLock: SpendLock = FakeSpendLock()
    private lateinit var guard: SpendingGuard
    private lateinit var runner: SessionRunner

    private val miner = "5MinerA000000000000000000000000000000000000000000"

    private fun candidate(
        rate: Long = 14_423,
        free: Long = 20_000,
        cap: Long = 20_000,
        offerId: String = "offer-farm-1",
    ): FarmCandidate =
        FarmCandidate(
            miner = miner,
            endpoint = "https://miner.example",
            offerId = offerId,
            rate = rate,
            free = free,
            need = FarmMath.needBlocks(FarmMath.GN_PER_SESSION, rate),
            dur = 3600,
            fits = true,
            cap = cap,
        )

    @Before
    fun setUp() {
        guard = SpendingGuard(balance, sessionDao, transactionDao, settings, Dispatchers.Unconfined)
        runner = SessionRunner(mesh, guard, spendLock, sessionDao, transactionDao, voucherDao, Dispatchers.Unconfined)
        balance.balance = 10.0
    }

    @Test
    fun `happy path records session and escrow transaction`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}"))
            mesh.voucherSummaryResult = null // no delta visible yet → TURNS_DONE

            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt text")

            // One gateway call carrying the 4 × 256 token budget.
            assertEquals(1, mesh.buyCalls.size)
            assertEquals(4 * 256, mesh.lastBuyMaxTokens)
            assertEquals("qwen/qwen3-14b", mesh.lastBuyModel)
            assertEquals(0.5, mesh.buyCalls.single().third, 1e-9)

            assertEquals(FarmSessionStatus.TURNS_DONE, result.status)
            assertNotNull(result.sessionId)
            assertEquals(FarmMath.GN_PER_SESSION, result.gnTotal)

            // Session row + outbound escrow transaction recorded once.
            assertEquals(1, sessionDao.rows.value.size)
            assertEquals(
                "RUNNING",
                sessionDao.rows.value
                    .single()
                    .status,
            )
            assertEquals(1, transactionDao.rows.value.size)
            assertEquals(
                "SESSION_ESCROW",
                transactionDao.rows.value
                    .single()
                    .kind,
            )
            assertEquals(
                "OUTBOUND",
                transactionDao.rows.value
                    .single()
                    .direction,
            )
        }

    @Test
    fun `voucher delta banks settlement`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}"))
            mesh.voucherSummaryResult =
                MeshVoucherSummary(totalFlop = 0.1501, streams = 1, head = 100, raw = "{}")

            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")

            assertEquals(FarmSessionStatus.SETTLED, result.status)
            assertEquals(0.1501, result.voucherFlop, 1e-9)
            assertEquals(
                "SETTLED",
                sessionDao.rows.value
                    .single()
                    .status,
            )
            assertEquals(
                0.1501,
                sessionDao.rows.value
                    .single()
                    .voucherDeltaFlop ?: 0.0,
                1e-9,
            )
            assertEquals(1, voucherDao.rows.value.size)
        }

    @Test
    fun `guard refusal refuses below the 3,2 shot budget`() =
        runTest {
            balance.balance = 0.2 // far below 3.2 planned + reserve
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")

            assertEquals(FarmSessionStatus.SKIPPED, result.status)
            assertTrue(result.message.contains("spending guard refused"))
            assertTrue(mesh.buyCalls.isEmpty())
            assertTrue(sessionDao.rows.value.isEmpty())
            assertTrue(transactionDao.rows.value.isEmpty())
        }

    @Test
    fun `gateway 404 maps to skipped`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 404, ok = false, body = "not found"))
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")
            assertEquals(FarmSessionStatus.SKIPPED, result.status)
            assertTrue(result.message.contains("gateway unavailable"))
            assertTrue(sessionDao.rows.value.isEmpty())
        }

    @Test
    fun `offer nonce used maps to skipped`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 409, ok = false, body = "OfferNonceUsed"))
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")
            assertEquals(FarmSessionStatus.SKIPPED, result.status)
            assertTrue(result.message.contains("nonce"))
        }

    @Test
    fun `capacity fully reserved maps to skipped`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 409, ok = false, body = "MinerCapacityFullyReserved"))
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")
            assertEquals(FarmSessionStatus.SKIPPED, result.status)
            assertTrue(result.message.contains("fully reserved"))
        }

    @Test
    fun `transport error maps to failed`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = -1, ok = false, body = "network error"))
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")
            assertEquals(FarmSessionStatus.FAILED, result.status)
            assertTrue(result.message.contains("transport error"))
            assertTrue(sessionDao.rows.value.isEmpty())
        }

    @Test
    fun `deadline exceeded maps to failed with the no-double-spend salvage note`() =
        runTest {
            mesh.buyResults.add(MeshSessionResult(code = 408, ok = false, body = "deadline exceeded"))
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.MESH_GATEWAY, "prompt")
            assertEquals(FarmSessionStatus.FAILED, result.status)
            assertTrue(result.message.contains("double-spend"))
            assertTrue(sessionDao.rows.value.isEmpty())
        }

    @Test
    fun `direct offer returns the honest not-implemented error`() =
        runTest {
            val result = runner.runOneSession(TEST_ADDRESS, candidate(cap = 0), ChannelMode.DIRECT_OFFER, "prompt")
            assertEquals(FarmSessionStatus.FAILED, result.status)
            assertTrue(result.message.contains("StandingOffer SCALE codec"))
            assertTrue(mesh.buyCalls.isEmpty())
        }

    // ------------------------------------------------------------------
    // FarmStrategyTask (network gate, wallet gate, plan gates, recording)
    // ------------------------------------------------------------------

    @Test
    fun `task defers when the network gate says offline`() =
        runTest {
            val task = farmTask(FakeNetworkGate(reason = "network offline"))
            val outcome = task.execute(ctx())
            assertTrue(outcome is com.secretarrow.flap.automation.TaskOutcome.Skipped)
            assertTrue((outcome as com.secretarrow.flap.automation.TaskOutcome.Skipped).reason.contains("offline"))
        }

    @Test
    fun `task skips without a wallet`() =
        runTest {
            val task = farmTask(FakeNetworkGate())
            val outcome = task.execute(ctx(wallet = null))
            assertTrue(outcome is com.secretarrow.flap.automation.TaskOutcome.Skipped)
            assertTrue((outcome as com.secretarrow.flap.automation.TaskOutcome.Skipped).reason.contains("no wallet"))
        }

    private fun farmTask(gate: FakeNetworkGate): FarmStrategyTask {
        val logDao = FakeAutomationLogDao()
        val notifier = FarmRecordingNotifier()
        val planner =
            FarmPlanner(
                mailbox = FakeMailboxClient(),
                oracle = FakeCapacityOracle(),
                balanceProvider = balance,
                walletRepository = FakeFarmWalletRepository(),
                io = Dispatchers.Unconfined,
            )
        val runner = SessionRunner(mesh, guard, spendLock, sessionDao, transactionDao, voucherDao, Dispatchers.Unconfined)
        return FarmStrategyTask(
            planner,
            runner,
            com.secretarrow.flap.engine.prompt
                .PromptForge(
                    com.secretarrow.flap.prompt
                        .FakeAiTextVerifier(),
                ),
            gate,
            logDao,
            notifier,
            Dispatchers.Unconfined,
        )
    }

    private fun ctx(wallet: String? = TEST_ADDRESS): com.secretarrow.flap.automation.TaskContext =
        com.secretarrow.flap.automation
            .TaskContext(walletAddress = wallet, spendLock = FakeSpendLock(), now = { 1_000_000L })
}
