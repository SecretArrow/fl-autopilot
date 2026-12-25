package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SessionMonitorTask] coverage of the 2026-12-25 live-tuning:
 *
 *  - settlement evidence is a voucher-ledger delta ≥ 1e-6 FLOP (the SAME
 *    wei-scale rule SettlementCheckTask/VoucherSyncTask bank) — the old
 *    "delta ≥ 0.5 × escrow" rule was mathematically unreachable for
 *    G_n-limited vouchers (voucher ≈0.04–0.15 ≪ escrow 2.8 FLOP), so every
 *    session idled to expiry and the single-session buy gate halved the
 *    throughput;
 *  - the EXPIRE give-up timer is capped at 300 s, even when a listed offer
 *    advertises a multi-thousand-second duration.
 */
class SessionMonitorTaskTest {
    private val mesh = FakeMeshApi()
    private val sessionDao = FakeSessionDao()
    private val voucherDao = FakeVoucherDao()
    private lateinit var task: SessionMonitorTask

    @Before
    fun setUp() {
        task = SessionMonitorTask(mesh, sessionDao, voucherDao, Dispatchers.Unconfined)
    }

    private fun context(now: Long = 1_000_000L): TaskContext = TaskContext(walletAddress = TEST_ADDRESS, spendLock = FakeSpendLock(), now = { now })

    /**
     * The single active session row as its model. Fixtures seed a STABLE id:
     * the fake's upsert has Room semantics — an auto id of 0 would make every
     * monitor transition APPEND a row instead of replacing, so `single()`
     * would see two rows.
     */
    private fun activeSession() =
        sessionDao.rows.value
            .single()
            .toModel()

    @Test
    fun `a wei-scale voucher delta settles even when it is far below half the escrow`() =
        runTest {
            sessionDao.rows.value =
                listOf(
                    sessionEntity(
                        status = SessionStatus.RUNNING,
                        escrowFlop = 2.8,
                        boughtAtEpochMs = 900_000L,
                        id = 1L,
                    ),
                )
            // Baseline banked total 1.0, live total 1.00001 → delta 1e-5 —
            // comfortably above the 1e-6 evidence floor (1.000001 − 1.0 dips
            // a hair BELOW 1e-6 in double math) and still far under the old
            // rule's unreachable 0.5 × 2.8 = 1.4 FLOP.
            voucherDao.rows.value = listOf(confirmedVoucher(amountFlop = 1.0, seenAtEpochMs = 50_000L))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 1.00001, streams = null, head = 100, raw = "{}")

            val outcome = task.execute(context())

            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(SessionStatus.SETTLED, activeSession().status)
            assertEquals(1e-5, activeSession().voucherDeltaFlop ?: 0.0, 1e-9)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("settled"))
        }

    @Test
    fun `no voucher movement keeps the session running`() =
        runTest {
            sessionDao.rows.value =
                listOf(
                    sessionEntity(status = SessionStatus.PENDING, boughtAtEpochMs = 900_000L, id = 1L),
                )
            // The banked baseline EQUALS the live total — nothing moved.
            voucherDao.rows.value = listOf(confirmedVoucher(amountFlop = 1.0, seenAtEpochMs = 50_000L))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 1.0, streams = null, head = 100, raw = "{}")

            val outcome = task.execute(context())

            assertTrue(outcome is TaskOutcome.Ok)
            assertEquals(SessionStatus.RUNNING, activeSession().status)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("still running"))
        }

    @Test
    fun `the expire give-up timer is capped at 300 seconds`() =
        runTest {
            // Bought 300 s ago; the offer is no longer listed (the fake has no
            // offers) → the default EXPIRE applies and must be 300 s now.
            sessionDao.rows.value = listOf(sessionEntity(status = SessionStatus.RUNNING, boughtAtEpochMs = 0L, id = 1L))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 0.0, streams = null, head = 100, raw = "{}")

            val outcome = task.execute(context(now = 300_000L))

            assertEquals(SessionStatus.EXPIRED, activeSession().status)
            assertTrue((outcome as TaskOutcome.Ok).message.contains("expired"))
        }

    @Test
    fun `a long offer duration cannot hold the buy gate shut beyond the cap`() =
        runTest {
            // The live mailbox advertises 1200–5000 s durations; the monitor
            // must still expire at the 300 s cap so INFERENCE_RUN can buy again.
            sessionDao.rows.value = listOf(sessionEntity(offerId = "offer-long", status = SessionStatus.RUNNING, boughtAtEpochMs = 0L, id = 1L))
            mesh.offersResult = listOf(offer("offer-long", TEST_ADDRESS, minEscrowFlop = 0.1, maxDurationSec = 5000))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 0.0, streams = null, head = 100, raw = "{}")

            task.execute(context(now = 300_000L))

            assertEquals(SessionStatus.EXPIRED, activeSession().status)
        }

    @Test
    fun `a shorter offer duration still expires earlier, honestly`() =
        runTest {
            sessionDao.rows.value = listOf(sessionEntity(offerId = "offer-short", status = SessionStatus.RUNNING, boughtAtEpochMs = 0L, id = 1L))
            mesh.offersResult = listOf(offer("offer-short", TEST_ADDRESS, minEscrowFlop = 0.1, maxDurationSec = 60))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 0.0, streams = null, head = 100, raw = "{}")

            task.execute(context(now = 60_000L))

            assertEquals(SessionStatus.EXPIRED, activeSession().status)
        }

    @Test
    fun `a session younger than the cap stays running when nothing moved`() =
        runTest {
            sessionDao.rows.value = listOf(sessionEntity(status = SessionStatus.RUNNING, boughtAtEpochMs = 60_000L, id = 1L))
            mesh.voucherSummaryResult = MeshVoucherSummary(totalFlop = 0.0, streams = null, head = 100, raw = "{}")

            task.execute(context(now = 200_000L))

            assertEquals(SessionStatus.RUNNING, activeSession().status)
        }
}
