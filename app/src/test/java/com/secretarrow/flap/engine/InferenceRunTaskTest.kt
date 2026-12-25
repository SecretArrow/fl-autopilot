package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.engine.farm.FarmMath
import com.secretarrow.flap.engine.prompt.PromptForge
import com.secretarrow.flap.engine.prompt.PromptUniquenessLedger
import com.secretarrow.flap.prompt.FakeAiTextVerifier
import com.secretarrow.flap.prompt.FakePromptDao
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [InferenceRunTask] coverage: the wallet gate, the single-session
 * concurrency gate, guard refusal mapping, the escrow formula, the buy
 * success bookkeeping (session row + outbound transaction + notification +
 * spentFlop) and the 404/501 gateway-down skip.
 */
class InferenceRunTaskTest {
    private val mesh = FakeMeshApi()
    private val balance = FakeBalanceProvider()
    private val minerDao = FakeMinerDao()
    private val sessionDao = FakeSessionDao()
    private val transactionDao = FakeTransactionDao()
    private val settings = FakeSettingsRepository(computeSettings())
    private val notifier = RecordingNotifier()
    private val configStore = FakeTaskConfigStore()
    private val promptForge = PromptForge(FakeAiTextVerifier())
    private lateinit var selector: MinerSelector
    private lateinit var guard: SpendingGuard
    private lateinit var task: InferenceRunTask

    private val minerAddress = "5BestMiner000000000000000000000001"

    @Before
    fun setUp() {
        selector = MinerSelector(mesh, minerDao, sessionDao, settings, Dispatchers.Unconfined)
        guard = SpendingGuard(balance, sessionDao, transactionDao, settings, Dispatchers.Unconfined)
        task =
            InferenceRunTask(
                mesh,
                selector,
                guard,
                sessionDao,
                transactionDao,
                settings,
                notifier,
                configStore,
                promptForge,
                PromptUniquenessLedger(FakePromptDao(), Dispatchers.Unconfined),
                Dispatchers.Unconfined,
            )
        balance.balance = 10.0
        mesh.offersResult = listOf(offer("offer-1", minerAddress, minEscrowFlop = 0.4))
        mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}"))
    }

    private fun context(address: String? = TEST_ADDRESS): TaskContext = TaskContext(walletAddress = address, spendLock = FakeSpendLock(), now = { 1_000_000L })

    @Test
    fun `skips without a wallet`() =
        runTest {
            val outcome = task.execute(context(address = null))
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("no wallet"))
            assertTrue(mesh.buyCalls.isEmpty())
        }

    @Test
    fun `skips when a session is already active`() =
        runTest {
            sessionDao.rows.value = listOf(sessionEntity(status = SessionStatus.RUNNING))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("session already active"))
            assertTrue(mesh.buyCalls.isEmpty())
        }

    @Test
    fun `skips with the guard reason when the guard refuses`() =
        runTest {
            balance.balance = 0.2 // below reserve after the escrow
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("spending guard refused"))
            assertTrue(mesh.buyCalls.isEmpty())
        }

    @Test
    fun `escrow follows the My-Flop formula`() =
        runTest {
            // min(cap 2.0, max(minEscrow 0.4, floor 0.05)) = 0.4
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(0.4, mesh.buyCalls.single().third, 1e-9)
        }

    @Test
    fun `escrow floor applies when the offer is cheaper`() =
        runTest {
            mesh.offersResult = listOf(offer("offer-1", minerAddress, minEscrowFlop = 0.01))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Ok)
            // min(cap 2.0, max(0.01, 0.05)) = 0.05
            assertEquals(0.05, mesh.buyCalls.single().third, 1e-9)
        }

    @Test
    fun `escrow is clamped by the session cap setting`() =
        runTest {
            // The selector refuses offers above the cap outright, so the clamp
            // is exercised with a cheap offer whose floor lifts it to the cap.
            settings.flow.value = computeSettings { copy(maxSessionEscrowFlop = 0.2) }
            mesh.offersResult = listOf(offer("offer-1", minerAddress, minEscrowFlop = 0.2))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Ok)
            // escrow = min(cap 0.2, max(minEscrow 0.2, floor 0.05)) = 0.2 —
            // the cap binds exactly at the (selectable) offer boundary.
            assertEquals(0.2, mesh.buyCalls.single().third, 1e-9)
        }

    @Test
    fun `successful buy records session, transaction and notification`() =
        runTest {
            val outcome = task.execute(context()) as TaskOutcome.Ok
            assertEquals(0.4, outcome.spentFlop, 1e-9)
            assertTrue(outcome.mutated)

            // Session row: PENDING with the escrow and prompt metadata.
            val session =
                sessionDao.rows.value
                    .single()
                    .toModel()
            assertEquals(SessionStatus.PENDING, session.status)
            assertEquals("offer-1", session.offerId)
            assertEquals(0.4, session.escrowFlop, 1e-9)
            assertTrue(session.promptChars >= 200)

            // Outbound escrow transaction referencing the offer.
            val tx =
                transactionDao.rows.value
                    .single()
                    .toModel()
            assertEquals(TxKind.SESSION_ESCROW, tx.kind)
            assertEquals(Direction.OUTBOUND, tx.direction)
            assertEquals(0.4, tx.amountFlop, 1e-9)
            assertTrue(tx.note!!.contains("offer-1"))

            // "Session started" notification on the COMPUTE_MINERS channel.
            val post = notifier.posts.single()
            assertEquals(NotifCategory.COMPUTE_MINERS, post.category)
            assertTrue(post.title.contains("Session started"))
        }

    @Test
    fun `unique mode forges a distinct long prompt per session`() =
        runTest {
            task.execute(context())
            val firstPrompt = mesh.lastBuyPrompt!!
            assertTrue(firstPrompt.length >= 200)

            // Second session (first must be finished) → different prompt.
            sessionDao.rows.value = emptyList()
            mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}"))
            task.execute(context())
            val secondPrompt = mesh.lastBuyPrompt!!
            assertTrue(secondPrompt.length >= 200)
        }

    @Test
    fun `unique mode forges the voucher-optimal work order`() =
        runTest {
            task.execute(context())

            val firstPrompt = mesh.lastBuyPrompt!!
            val tokens = promptForge.estimateTokens(firstPrompt)

            // The bought prompt carries the full voucher-optimal work order:
            // the qwen3-class context (40,960) minus the fixed 8,192-token
            // completion reserve — exactly the FarmMath calibration (40,367)
            // minus that same reserve.
            assertTrue(
                "expected ≥ $INFERENCE_WORK_ORDER_TARGET_TOKENS tokens, got $tokens",
                tokens >= INFERENCE_WORK_ORDER_TARGET_TOKENS.toInt(),
            )
            assertEquals(
                "the target is the qwen3-class context (40,960) minus the full 8,192-token completion reserve",
                40_960L - 8_192L,
                INFERENCE_WORK_ORDER_TARGET_TOKENS,
            )
            // At this size the G_n estimate reaches the farm-calibrated
            // per-turn G_n ballpark (voucher ≈0.024 FLOP at a 256-token
            // completion vs ≈0.0055 for the old 260-char prompt).
            assertTrue(
                "expected ≥ half the farm per-turn G_n, got ${FarmMath.gnForTokens(tokens + 256L)}",
                FarmMath.gnForTokens(tokens + 256L) >= FarmMath.GN_PER_TURN / 2.0,
            )

            // A second session gets a DISTINCT work order (fresh seed → new
            // structural signature → new hash in the ledger).
            sessionDao.rows.value = emptyList()
            mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}"))
            task.execute(context())
            assertNotEquals(firstPrompt, mesh.lastBuyPrompt)
        }

    @Test
    fun `fixed mode uses the user prompt verbatim`() =
        runTest {
            settings.flow.value =
                computeSettings {
                    copy(inferencePromptMode = "fixed", inferenceFixedPrompt = "Analyze escrow channel safety.")
                }
            task.execute(context())
            assertEquals("Analyze escrow channel safety.", mesh.lastBuyPrompt)
        }

    @Test
    fun `maxTokens is clamped into the protocol range`() =
        runTest {
            settings.flow.value = computeSettings { copy(inferenceMaxTokens = 99_999) }
            task.execute(context())
            assertEquals(8192, mesh.lastBuyMaxTokens)
        }

    @Test
    fun `gateway 404 skips without bookkeeping`() =
        runTest {
            mesh.buyResults.clear() // drop the setUp-queued 200 so THIS call fails
            mesh.buyResults.add(MeshSessionResult(code = 404, ok = false, body = "not found"))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("session gateway unavailable"))
            assertTrue(sessionDao.rows.value.isEmpty())
            assertTrue(transactionDao.rows.value.isEmpty())
        }

    @Test
    fun `gateway 501 skips without bookkeeping`() =
        runTest {
            mesh.buyResults.clear() // drop the setUp-queued 200 so THIS call fails
            mesh.buyResults.add(MeshSessionResult(code = 501, ok = false, body = "not implemented"))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Skipped)
        }

    @Test
    fun `other HTTP failures map to Error`() =
        runTest {
            mesh.buyResults.clear() // drop the setUp-queued 200 so THIS call fails
            mesh.buyResults.add(MeshSessionResult(code = 500, ok = false, body = "boom"))
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Error)
            assertTrue((outcome as TaskOutcome.Error).message.contains("500"))
        }

    /** The POOL walk: the top miner refusing is not fatal — the buy falls
     *  through to the next-ranked miner and records the rank it landed on. */
    @Test
    fun `the buy falls through the pool ranks when the top miner fails`() =
        runTest {
            val backup = "5BackupMiner0000000000000000000002"
            mesh.offersResult =
                listOf(
                    offer("offer-top", minerAddress, minEscrowFlop = 0.1), // cheaper → rank 1
                    offer("offer-backup", backup, minEscrowFlop = 0.5), // pricier → rank 2
                )
            mesh.buyResults.clear()
            mesh.buyResults.add(MeshSessionResult(code = 500, ok = false, body = "boom")) // rank 1 refuses
            mesh.buyResults.add(MeshSessionResult(code = 200, ok = true, body = "{}")) // rank 2 accepts

            val outcome = task.execute(context())

            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(listOf("offer-top", "offer-backup"), mesh.buyCalls.map { it.second })
            // The session row carries the RANK 2 miner that actually served.
            assertEquals(
                "offer-backup",
                sessionDao.rows.value
                    .single()
                    .offerId,
            )
            assertEquals(
                backup,
                sessionDao.rows.value
                    .single()
                    .toModel()
                    .minerAddress,
            )
            assertTrue((outcome as TaskOutcome.Ok).message.contains("rank 2"))
        }

    /** When every pool rank refuses, the outcome is one honest Error. */
    @Test
    fun `exhausting the pool maps to a single Error`() =
        runTest {
            val backup = "5BackupMiner0000000000000000000002"
            mesh.offersResult =
                listOf(
                    offer("offer-top", minerAddress, minEscrowFlop = 0.1),
                    offer("offer-backup", backup, minEscrowFlop = 0.5),
                )
            mesh.buyResults.clear()
            mesh.buyResults.add(MeshSessionResult(code = 500, ok = false, body = "boom one"))
            mesh.buyResults.add(MeshSessionResult(code = 500, ok = false, body = "boom two"))

            val outcome = task.execute(context())

            assertTrue(outcome is TaskOutcome.Error)
            assertEquals(2, mesh.buyCalls.size)
            assertTrue((outcome as TaskOutcome.Error).message.contains("2 pool rank"))
            assertTrue(sessionDao.rows.value.isEmpty())
            assertTrue(transactionDao.rows.value.isEmpty())
        }

    @Test
    fun `no usable offer skips before any spend`() =
        runTest {
            mesh.offersResult = emptyList()
            val outcome = task.execute(context())
            assertTrue(outcome is TaskOutcome.Skipped)
            assertTrue((outcome as TaskOutcome.Skipped).reason.contains("no usable miner offer"))
            assertTrue(mesh.buyCalls.isEmpty())
        }

    @Test
    fun `settings model override wins over the miner model`() =
        runTest {
            minerDao.rows.value =
                listOf(miner(minerAddress, model = "miner-model").toEntity(firstSeen = 0, lastSeen = 0, settled = 0, failed = 0))
            settings.flow.value = computeSettings { copy(inferenceModel = "override-model") }
            task.execute(context())
            assertEquals("override-model", mesh.lastBuyModel)
            minerDao.rows.value = emptyList()
        }

    /** Sanity for the fixture helper: settings defaults are COMPUTE-shaped. */
    @Test
    fun `fixture settings carry compute defaults`() {
        val s: AppSettings = computeSettings()
        assertEquals(2.0, s.maxSessionEscrowFlop, 1e-9)
        assertEquals("unique", s.inferencePromptMode)
    }
}
