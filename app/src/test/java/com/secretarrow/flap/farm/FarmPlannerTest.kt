package com.secretarrow.flap.farm

import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.engine.FakeBalanceProvider
import com.secretarrow.flap.engine.farm.CapacityOracle
import com.secretarrow.flap.engine.farm.FarmMath
import com.secretarrow.flap.engine.farm.FarmPlanner
import com.secretarrow.flap.engine.farm.MinersCapacitySnapshot
import com.secretarrow.flap.engine.mailbox.MailboxClient
import com.secretarrow.flap.engine.mailbox.MailboxOffer
import com.secretarrow.flap.testing.TEST_ADDRESS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/*
 * New fakes for the farm seams ONLY (MailboxClient, CapacityOracle) — the
 * DAO/guard fakes are reused from engine/ComputeTestFakes.kt via imports.
 */

/** Scriptable [MailboxClient] double. */
class FakeMailboxClient : MailboxClient {
    var offers: List<MailboxOffer> = emptyList()
    var offersError: Exception? = null
    var fetchCalls = mutableListOf<String>()
    var endpoints: Map<String, String> = emptyMap()

    override suspend fun fetchOffers(modelHash: String): List<MailboxOffer> {
        fetchCalls += modelHash
        offersError?.let { throw it }
        return offers
    }

    override suspend fun minerEndpoints(): Map<String, String> = endpoints
}

/** Scriptable [CapacityOracle] double: per-miner snapshots (null = skip). */
class FakeCapacityOracle : CapacityOracle {
    val snapshots = mutableMapOf<String, MinersCapacitySnapshot>()
    val asked = mutableListOf<String>()

    override suspend fun snapshot(miner: String): MinersCapacitySnapshot? {
        asked += miner
        return snapshots[miner]
    }
}

/** Minimal [WalletRepository] stand-in — the planner only holds the seam. */
class FakeFarmWalletRepository : WalletRepository {
    override val accounts = kotlinx.coroutines.flow.MutableStateFlow<List<com.secretarrow.flap.core.data.model.WalletAccount>>(emptyList())
    override val activeAccount = kotlinx.coroutines.flow.MutableStateFlow<com.secretarrow.flap.core.data.model.WalletAccount?>(null)

    override suspend fun createWallet(
        name: String,
        words: Int,
    ): com.secretarrow.flap.core.data.model.WalletAccount = error("not needed")

    override suspend fun importWallet(
        name: String,
        mnemonic: String,
    ): com.secretarrow.flap.core.data.model.WalletAccount = error("not needed")

    override suspend fun setActive(id: String) = Unit

    override suspend fun delete(id: String) = Unit

    override suspend fun rename(
        id: String,
        name: String,
    ) = Unit

    override suspend fun walletCount(): Int = 0

    override suspend fun revealMnemonic(id: String): String = error("not needed")

    override suspend fun refreshBalance(id: String): com.secretarrow.flap.core.data.model.WalletAccount = error("not needed")

    override suspend fun getAccount(id: String): com.secretarrow.flap.core.data.model.WalletAccount? = null
}

/**
 * [FarmPlanner] coverage: mailbox gate filters (minEscrow ≤ 0.5,
 * maxDuration ≥ 1200), fit filter + `need` ascending order, shots math, and
 * the honest empty-plan failure modes.
 */
class FarmPlannerTest {
    private val mailbox = FakeMailboxClient()
    private val oracle = FakeCapacityOracle()
    private val balance = FakeBalanceProvider()
    private lateinit var planner: FarmPlanner

    private val minerA = "5MinerA000000000000000000000000000000000000000000"
    private val minerB = "5MinerB000000000000000000000000000000000000000000"
    private val minerC = "5MinerC000000000000000000000000000000000000000000"

    @Before
    fun setUp() {
        planner =
            FarmPlanner(
                mailbox = mailbox,
                oracle = oracle,
                balanceProvider = balance,
                walletRepository = FakeFarmWalletRepository(),
                io = Dispatchers.Unconfined,
            )
        balance.balance = 10.0
        // Live-verified snapshot shape: cap 14.423-ish, one reserved channel.
        oracle.snapshots[minerA] = MinersCapacitySnapshot(cap = 20_000, rate = 14_423, free = 20_000, blockNow = 1_000_000)
        oracle.snapshots[minerB] = MinersCapacitySnapshot(cap = 30_000, rate = 14_423, free = 25_000, blockNow = 1_000_000)
        oracle.snapshots[minerC] = MinersCapacitySnapshot(cap = 10_000, rate = 14_423, free = 9_000, blockNow = 1_000_000)
    }

    private fun offer(
        miner: String,
        minEscrowFlop: Double = 0.48,
        maxDurationSec: Int = 3600,
    ): MailboxOffer =
        MailboxOffer(
            miner = miner,
            minEscrowFlop = minEscrowFlop,
            maxDurationSec = maxDurationSec,
            expiryBlock = 2_000_000,
            nonce = "nonce-$miner",
            minerSignature = "sig-$miner",
        )

    @Test
    fun `empty plan without a wallet address`() =
        runTest {
            val plan = planner.refresh(null)
            assertEquals(0, plan.shots)
            assertEquals(0.0, plan.balanceFlop, 1e-9)
            assertTrue(plan.candidates.isEmpty())
        }

    @Test
    fun `zero plan when the balance read fails`() =
        runTest {
            balance.error = java.io.IOException("rpc down")
            val plan = planner.refresh(TEST_ADDRESS)
            assertEquals(0, plan.shots)
            assertTrue(plan.candidates.isEmpty())
        }

    @Test
    fun `shots are floor of balance over 3,2 and candidates follow need order`() =
        runTest {
            mailbox.offers = listOf(offer(minerA), offer(minerB))
            mailbox.endpoints = mapOf(minerA to "https://a.flopmesh.com", minerB to "https://b.flopmesh.com")

            val plan = planner.refresh(TEST_ADDRESS)

            assertEquals(3, plan.shots) // floor(10 / 3.2)
            assertEquals(10.0, plan.balanceFlop, 1e-9)
            assertEquals(9.3, plan.estimatedCostFlop, 1e-9) // 3 × 3.1
            assertEquals(3 * FarmMath.GN_PER_SESSION * FarmMath.GN_TO_FLOP, plan.estimatedVoucherFlop, 1e-9) // 3 × 0.15006248
            // Same rate → same need → order preserved, both fitting.
            assertEquals(listOf(minerA, minerB), plan.fittingCandidates.map { it.miner })
            assertTrue(plan.fittingCandidates.all { it.fits })
            assertEquals("https://a.flopmesh.com", plan.fittingCandidates.first().endpoint)
        }

    @Test
    fun `mailbox gates drop expensive escrow and short duration offers`() =
        runTest {
            mailbox.offers =
                listOf(
                    offer(minerA, minEscrowFlop = 0.6), // > 0.5 → gated out
                    offer(minerB, maxDurationSec = 900), // < 1200 → gated out
                    offer(minerC), // passes the gates; free 9.000 < rate → fits=false
                )

            val plan = planner.refresh(TEST_ADDRESS)

            assertEquals(1, plan.candidates.size)
            assertEquals(minerC, plan.candidates.single().miner)
            // Capacity fit rule: free 9.000 < rate 14.423 → not fitting.
            assertTrue(
                plan.candidates
                    .single()
                    .fits
                    .not(),
            )
            assertTrue(plan.fittingCandidates.isEmpty())
        }

    @Test
    fun `miners without a capacity snapshot are skipped honestly`() =
        runTest {
            oracle.snapshots.remove(minerA)
            oracle.snapshots.remove(minerB)
            mailbox.offers = listOf(offer(minerA), offer(minerC))

            val plan = planner.refresh(TEST_ADDRESS)

            assertEquals(listOf(minerC), plan.candidates.map { it.miner })
            assertTrue(oracle.asked.containsAll(listOf(minerA, minerC)))
        }

    @Test
    fun `fitting candidates sort by need ascending before non-fitting`() =
        runTest {
            // minerB: rate 20.000 → need 376; minerA: rate 14.423 → need 521.
            oracle.snapshots[minerB] = oracle.snapshots[minerB]!!.copy(rate = 20_000, free = 25_000)
            oracle.snapshots[minerA] = oracle.snapshots[minerA]!!.copy(rate = 14_423, free = 20_000)
            // minerC stays non-fitting (free < rate).
            mailbox.offers = listOf(offer(minerC), offer(minerA), offer(minerB))

            val plan = planner.refresh(TEST_ADDRESS)

            val fits = plan.fittingCandidates.map { it.miner }
            assertEquals(listOf(minerB, minerA), fits) // need 376 before 521
            // Non-fitting candidates trail the fitting ones.
            assertEquals(minerC, plan.candidates.last().miner)
            assertTrue(
                plan.candidates.indexOfFirst { it.miner == minerB } <
                    plan.candidates.indexOfFirst { it.miner == minerC },
            )
        }

    @Test
    fun `mailbox fetch failure yields a shots-only plan`() =
        runTest {
            mailbox.offersError = java.io.IOException("mailbox down")
            val plan = planner.refresh(TEST_ADDRESS)

            assertEquals(3, plan.shots) // balance still affords shots
            assertTrue(plan.candidates.isEmpty())
            assertTrue(plan.fittingCandidates.isEmpty())
        }

    @Test
    fun `plan is published to the state flow`() =
        runTest {
            mailbox.offers = listOf(offer(minerA))
            planner.refresh(TEST_ADDRESS)
            assertEquals(
                planner.plan.value.fittingCandidates
                    .map { it.miner },
                listOf(minerA),
            )
            assertEquals(3, planner.plan.value.shots)
        }
}
