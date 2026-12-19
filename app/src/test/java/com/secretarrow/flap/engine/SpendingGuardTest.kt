package com.secretarrow.flap.engine

import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SpendingGuard] rule coverage: every rule refuses in isolation, the
 * combined happy path approves, and the RPC-failure path refuses
 * conservatively. All DAOs/balances are in-memory fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpendingGuardTest {
    private val balance = FakeBalanceProvider()
    private val sessionDao = FakeSessionDao()
    private val transactionDao = FakeTransactionDao()
    private val settings = FakeSettingsRepository(computeSettings())
    private lateinit var guard: SpendingGuard

    @Before
    fun setUp() {
        guard = SpendingGuard(balance, sessionDao, transactionDao, settings, Dispatchers.Unconfined)
    }

    private suspend fun approve(planned: Double = 0.5) =
        guard.checkApproval(
            walletAddress = TEST_ADDRESS,
            plannedFlop = planned,
            // Daily headroom 10 > any planned value in these tests so the
            // per-operation cap rule is the one under test.
            caps = SpendCaps(minReserveFlop = 1.0, taskDailyBudgetFlop = 10.0, maxSingleFlop = 2.0),
        )

    @Test
    fun `refuses when no wallet exists`() =
        runTest {
            val decision = guard.checkApproval(null, 0.5, SpendCaps())
            assertFalse(decision.approved)
            assertEquals("no wallet", decision.reason)
        }

    @Test
    fun `refuses when planned amount is not positive`() =
        runTest {
            val decision = guard.checkApproval(TEST_ADDRESS, 0.0, SpendCaps())
            assertFalse(decision.approved)
            val negative = guard.checkApproval(TEST_ADDRESS, -1.0, SpendCaps())
            assertFalse(negative.approved)
        }

    @Test
    fun `refuses conservatively when the balance RPC is unreachable`() =
        runTest {
            balance.error = java.io.IOException("node down")
            val decision = approve()
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("could not verify balance"))
        }

    @Test
    fun `refuses when the reserve floor would be breached`() =
        runTest {
            balance.balance = 1.2 // 1.2 - 0.5 = 0.7 < reserve 1.0
            val decision = approve()
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("insufficient balance"))
            assertEquals(0.2, decision.maxSpendFlop, 1e-9)
        }

    @Test
    fun `uses the stricter of task reserve and app low-balance threshold`() =
        runTest {
            // App threshold 1.0 but task reserve 2.0 → effective reserve 2.0.
            balance.balance = 2.3
            val decision =
                guard.checkApproval(
                    TEST_ADDRESS,
                    0.5,
                    SpendCaps(minReserveFlop = 2.0, taskDailyBudgetFlop = 0.0, maxSingleFlop = 2.0),
                )
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("reserve 2.0"))
        }

    @Test
    fun `refuses when the global daily budget is exceeded`() =
        runTest {
            // Daily cap 2.0 with 1.6 already spent elsewhere today.
            transactionDao.rows.value = listOf(escrowTransaction(1.6, submittedAtEpochMs = System.currentTimeMillis() - 1000))
            val decision = approve(0.5) // 1.6 + 0.5 > 2.0
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("daily budget exceeded"))
        }

    @Test
    fun `refuses when the task daily budget is exceeded`() =
        runTest {
            // Task cap 1.0 with 0.8 of sessions bought today (tight caps,
            // unlike the shared approve() helper raised for the cap test).
            sessionDao.rows.value =
                listOf(sessionEntity(escrowFlop = 0.8, boughtAtEpochMs = System.currentTimeMillis() - 1000))
            val decision =
                guard.checkApproval(
                    walletAddress = TEST_ADDRESS,
                    plannedFlop = 0.5,
                    caps = SpendCaps(minReserveFlop = 1.0, taskDailyBudgetFlop = 1.0, maxSingleFlop = 10.0),
                ) // 0.8 + 0.5 > 1.0
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("task daily budget exceeded"))
        }

    @Test
    fun `zero task budget means no task cap`() =
        runTest {
            sessionDao.rows.value =
                listOf(sessionEntity(escrowFlop = 5.0, boughtAtEpochMs = System.currentTimeMillis() - 1000))
            val decision =
                guard.checkApproval(
                    TEST_ADDRESS,
                    0.5,
                    SpendCaps(minReserveFlop = 1.0, taskDailyBudgetFlop = 0.0, maxSingleFlop = 2.0),
                )
            assertTrue(decision.approved)
        }

    @Test
    fun `refuses when the single-operation cap is exceeded`() =
        runTest {
            settings.flow.value = computeSettings { copy(dailySpendBudgetFlop = 10.0) }
            val decision = approve(2.5) // > maxSingleFlop 2.0
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("single-operation cap"))
            assertEquals(2.0, decision.maxSpendFlop, 1e-9)
        }

    @Test
    fun `approves a healthy spend and reports the amount`() =
        runTest {
            balance.balance = 10.0
            val decision = approve(0.5)
            assertTrue(decision.approved)
            assertEquals(0.5, decision.maxSpendFlop, 1e-9)
            assertTrue(decision.reason.contains("approved"))
        }

    @Test
    fun `rule order — reserve is reported before budgets`() =
        runTest {
            // Breaches reserve AND budgets: the first failure (reserve) wins.
            balance.balance = 0.6
            transactionDao.rows.value = listOf(escrowTransaction(1.9, submittedAtEpochMs = System.currentTimeMillis()))
            val decision = approve(0.5)
            assertFalse(decision.approved)
            assertTrue(decision.reason.contains("insufficient balance"))
        }

    @Test
    fun `newOpId is unique and prefixed`() {
        val a = guard.newOpId("session")
        val b = guard.newOpId("session")
        assertTrue(a.startsWith("session-"))
        assertNotEquals(a, b)
    }
}
