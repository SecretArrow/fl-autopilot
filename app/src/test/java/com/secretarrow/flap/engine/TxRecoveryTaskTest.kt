package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.automation.model.VoucherStatus
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.SessionEntity
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import com.secretarrow.flap.testing.testWalletAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [TxRecoveryTask] — the three read-only reconciliation lanes
 * and their honest outcome mapping — plus a [RecoveryCenter] smoke test.
 * Every chain port is faked; nothing here signs or submits.
 */
class TxRecoveryTaskTest {
    private val claimDao = FakeFaucetClaimDao()
    private val faucetRepository = FakeFaucetRepository()
    private val sessionDao = FakeSessionDao()
    private val transactionDao = FakeTransactionDao()
    private val voucherDao = FakeVoucherDao()
    private val walletRepository = FakeWalletRepository()
    private val balanceReader = FakeBalanceReader()
    private val voucherSummaryReader = FakeVoucherSummaryReader()
    private val networkGate = FakeRecoveryNetworkGate()
    private val notifier = FakeNotifier()

    private val nowMs = 10_000_000_000L
    private val context =
        TaskContext(walletAddress = TEST_ADDRESS, spendLock = InlineSpendLock(), now = { nowMs })

    private fun task() =
        TxRecoveryTask(
            claimDao = claimDao,
            faucetRepository = faucetRepository,
            sessionDao = sessionDao,
            transactionDao = transactionDao,
            voucherDao = voucherDao,
            walletRepository = walletRepository,
            balanceReader = balanceReader,
            voucherSummaryReader = voucherSummaryReader,
            networkGate = networkGate,
            notifier = notifier,
            ioDispatcher = Dispatchers.Unconfined,
        )

    private fun unreconciledClaim(
        id: Long = 1,
        ageMs: Long = 0,
        receipt: String? = null,
        txHash: String? = null,
    ) = FaucetClaimEntity(
        id = id,
        accountId = "wallet-1",
        address = TEST_ADDRESS,
        nonce = "nonce-$id",
        signatureHex = "0x00",
        requestedAtEpochMs = nowMs - ageMs,
        outcomeKind = ClaimOutcomeKind.Unknown.name,
        txHash = txHash,
        reconciled = false,
        receipt = receipt,
    )

    private fun activeSession(
        id: Long = 1,
        ageMs: Long = 0,
    ): Long {
        val entity =
            SessionEntity(
                id = id,
                offerId = "offer-$id",
                minerAddress = "5Miner",
                model = "qwen3-14b",
                promptChars = 200,
                maxTokens = 256,
                escrowFlop = 3.2,
                status = SessionStatus.RUNNING.name,
                boughtAtEpochMs = nowMs - ageMs,
                settledAtEpochMs = null,
                voucherDeltaFlop = null,
                verified = false,
                responsePreview = null,
            )
        sessionDao.rows.value = sessionDao.rows.value + entity
        return id
    }

    private fun walletWithBalance(nonce: Long) {
        walletRepository.accountsFlow.value =
            listOf(
                testWalletAccount().copy(
                    balance = AccountBalance(address = TEST_ADDRESS, freeFlop = "1.0", reservedFlop = "0", nonce = nonce),
                ),
            )
    }

    // ------------------------------------------------------------------
    // Gate behaviour
    // ------------------------------------------------------------------

    @Test
    fun `defers while offline`() =
        runTest {
            networkGate.reason = "rpc offline"
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals("rpc offline", (outcome as TaskOutcome.Skipped).reason)
        }

    @Test
    fun `skips without a wallet`() =
        runTest {
            val outcome = task().execute(TaskContext(null, InlineSpendLock(), { nowMs }))
            assertTrue(outcome is TaskOutcome.Skipped)
        }

    // ------------------------------------------------------------------
    // Lane 1: ambiguous faucet claims
    // ------------------------------------------------------------------

    @Test
    fun `receipt claim settles through the status lane`() =
        runTest {
            faucetRepository.reconcileResult = FakeFaucetRepository.grantedRecord()
            claimDao.rows.value = listOf(unreconciledClaim(receipt = "receipt-1"))
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(1, faucetRepository.reconcileClaimCalls.size)
            // The grant the Unknown attempt never recorded is written now.
            assertEquals(1, transactionDao.rows.value.count { it.kind == TxKind.FAUCET_GRANT.name })
            assertTrue(notifier.posted.any { it.title.startsWith("Recovered: faucet claim granted") })
            assertTrue(claimDao.rows.value.all { it.reconciled })
        }

    @Test
    fun `fresh receipt-less claim is left to the status verify task`() =
        runTest {
            claimDao.rows.value = listOf(unreconciledClaim(ageMs = 1000))
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals(0, faucetRepository.reconcileClaimCalls.size)
            assertTrue(claimDao.rows.value.none { it.reconciled })
        }

    @Test
    fun `stale receipt-less claim with grant row is recovered as landed`() =
        runTest {
            claimDao.rows.value =
                listOf(
                    unreconciledClaim(
                        ageMs = TxRecoveryTask.STALE_CLAIM_MS + 1000,
                        txHash = "0xgrant",
                    ),
                )
            transactionDao.rows.value =
                listOf(
                    TransactionEntity(
                        id = 1,
                        kind = TxKind.FAUCET_GRANT.name,
                        direction = "INBOUND",
                        address = TEST_ADDRESS,
                        counterparty = null,
                        amountFlop = 10.0,
                        feeFlop = null,
                        txHash = "0xgrant",
                        chainStatus = "Finalized",
                        submittedAtEpochMs = nowMs - 1000,
                        finalizedAtEpochMs = nowMs - 500,
                        note = null,
                    ),
                )
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            assertTrue(claimDao.rows.value.all { it.reconciled })
            assertTrue(notifier.posted.any { it.title == "Recovered: faucet grant confirmed" })
        }

    @Test
    fun `stale receipt-less claim without grant row expires with manual-intervention notification`() =
        runTest {
            claimDao.rows.value =
                listOf(unreconciledClaim(ageMs = TxRecoveryTask.STALE_CLAIM_MS + 1000))
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            assertTrue(claimDao.rows.value.all { it.reconciled })
            val expired = notifier.posted.first { it.title.contains("expired unresolved") }
            assertTrue(expired.title.startsWith(NOTIF_FAIL_PREFIX))
            assertEquals(NotifDeeplinks.RECOVERY, expired.deeplink)
            assertEquals(NotifCategory.TRANSACTIONS, expired.category)
        }

    // ------------------------------------------------------------------
    // Lane 2: stuck sessions
    // ------------------------------------------------------------------

    @Test
    fun `stuck session with voucher delta settles honestly`() =
        runTest {
            activeSession(id = 7, ageMs = TxRecoveryTask.STUCK_SESSION_MS + 1000)
            voucherSummaryReader.total = 0.1501
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            val session = sessionDao.rows.value.first { it.id == 7L }
            assertEquals(SessionStatus.SETTLED.name, session.status)
            assertEquals(0.1501, session.voucherDeltaFlop!!, 1e-9)
            assertTrue(session.verified)
            val voucher = voucherDao.rows.value.single()
            assertEquals(VoucherStatus.CONFIRMED.name, voucher.status)
            assertEquals(7L, voucher.sessionId)
            assertEquals(0.1501, voucher.amountFlop, 1e-9)
            assertTrue(notifier.posted.any { it.title == "Recovered: session settled" })
        }

    @Test
    fun `stuck session without delta fails honestly - never a fake settled`() =
        runTest {
            activeSession(id = 8, ageMs = TxRecoveryTask.STUCK_SESSION_MS + 1000)
            voucherSummaryReader.total = 0.0
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            val session = sessionDao.rows.value.first { it.id == 8L }
            assertEquals(SessionStatus.FAILED.name, session.status)
            assertEquals(false, session.verified)
            assertTrue(voucherDao.rows.value.isEmpty())
            val failed = notifier.posted.first { it.title.contains("failed without settlement") }
            assertTrue(failed.title.startsWith(NOTIF_FAIL_PREFIX))
        }

    @Test
    fun `fresh session is never touched`() =
        runTest {
            activeSession(id = 9, ageMs = 60_000)
            voucherSummaryReader.total = 5.0
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals(
                SessionStatus.RUNNING.name,
                sessionDao.rows.value
                    .first { it.id == 9L }
                    .status,
            )
        }

    @Test
    fun `unreachable voucher indexer defers every session decision`() =
        runTest {
            activeSession(id = 10, ageMs = TxRecoveryTask.STUCK_SESSION_MS + 1000)
            voucherSummaryReader.total = null
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals(
                SessionStatus.RUNNING.name,
                sessionDao.rows.value
                    .first { it.id == 10L }
                    .status,
            )
        }

    // ------------------------------------------------------------------
    // Lane 3: unfinalized faucet grants
    // ------------------------------------------------------------------

    @Test
    fun `unfinalized grant finalizes when the chain nonce moved past the snapshot`() =
        runTest {
            walletWithBalance(nonce = 41)
            balanceReader.nonces[TEST_ADDRESS] = 42
            transactionDao.rows.value =
                listOf(
                    TransactionEntity(
                        id = 2,
                        kind = TxKind.FAUCET_GRANT.name,
                        direction = "INBOUND",
                        address = TEST_ADDRESS,
                        counterparty = null,
                        amountFlop = 10.0,
                        feeFlop = null,
                        txHash = "0xg2",
                        chainStatus = "Included",
                        submittedAtEpochMs = nowMs - 2000,
                        finalizedAtEpochMs = null,
                        note = null,
                    ),
                )
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(
                "Finalized",
                transactionDao.rows.value
                    .first { it.id == 2L }
                    .chainStatus,
            )
            assertTrue(notifier.posted.any { it.title == "Recovered: faucet grant finalized" })
        }

    @Test
    fun `unfinalized grant without cached nonce evidence is skipped`() =
        runTest {
            walletRepository.accountsFlow.value = listOf(testWalletAccount())
            balanceReader.nonces[TEST_ADDRESS] = 99
            transactionDao.rows.value =
                listOf(
                    TransactionEntity(
                        id = 3,
                        kind = TxKind.FAUCET_GRANT.name,
                        direction = "INBOUND",
                        address = TEST_ADDRESS,
                        counterparty = null,
                        amountFlop = 10.0,
                        feeFlop = null,
                        txHash = "0xg3",
                        chainStatus = "Included",
                        submittedAtEpochMs = nowMs - 2000,
                        finalizedAtEpochMs = null,
                        note = null,
                    ),
                )
            val outcome = task().execute(context)
            assertTrue(outcome is TaskOutcome.Skipped)
            assertEquals(
                "Included",
                transactionDao.rows.value
                    .first { it.id == 3L }
                    .chainStatus,
            )
        }

    // ------------------------------------------------------------------
    // RecoveryCenter smoke test
    // ------------------------------------------------------------------

    @Test
    fun `recovery center surfaces pending items and runs recovery`() =
        runTest {
            walletRepository.accountsFlow.value = listOf(testWalletAccount())
            claimDao.rows.value = listOf(unreconciledClaim(ageMs = TxRecoveryTask.STALE_CLAIM_MS + 1000))
            activeSession(id = 11, ageMs = TxRecoveryTask.STUCK_SESSION_MS + 1000)
            val center =
                RecoveryCenter(
                    txRecoveryTask = task(),
                    claimDao = claimDao,
                    sessionDao = sessionDao,
                    transactionDao = transactionDao,
                    logDao = FakeAutomationLogDao(),
                    walletRepository = walletRepository,
                    spendLock = InlineSpendLock(),
                )
            center.refresh()
            assertTrue(center.pendingItems.value.isNotEmpty())
            val outcome = center.runRecoveryNow()
            assertTrue(outcome is TaskOutcome.Ok)
            assertTrue(center.lastRecovery.value is TaskOutcome.Ok)
        }
}

/** In-memory [BalanceReader]; nonce evidence is preset per address. */
class FakeBalanceReader : BalanceReader {
    val nonces = mutableMapOf<String, Long>()

    override suspend fun balanceFlop(address: String): Double = 1.0

    override suspend fun nextNonce(address: String): Long = nonces[address] ?: 0L
}

/** Presettable [VoucherSummaryReader]; null = indexer unreachable. */
class FakeVoucherSummaryReader : VoucherSummaryReader {
    var total: Double? = 0.0

    override suspend fun voucherTotal(address: String): Double? = total
}

/** Fake [RecoveryNetworkGate]; a non-null reason defers every engine. */
class FakeRecoveryNetworkGate : RecoveryNetworkGate {
    var reason: String? = null

    override fun deferReason(): String? = reason
}
