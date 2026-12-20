package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.testing.FakeSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [MinerSelector] coverage: hard offer filters, the cheapest+reliable score
 * ordering, the preferred-miner override (honored only when usable), and the
 * StateFlow publication consumed by the Miner Manager.
 */
class MinerSelectionTest {
    private val mesh = FakeMeshApi()
    private val minerDao = FakeMinerDao()
    private val sessionDao = FakeSessionDao()
    private val settings = FakeSettingsRepository(computeSettings())
    private lateinit var selector: MinerSelector

    private val cheapMiner = "5CheapMiner0000000000000000000000001"
    private val priceyMiner = "5PriceyMiner00000000000000000000002"

    @Before
    fun setUp() {
        selector = MinerSelector(mesh, minerDao, sessionDao, settings, Dispatchers.Unconfined)
    }

    /** Two healthy miners; the cheaper offer must win on the 0.4 price weight. */
    @Test
    fun `cheapest usable offer wins`() =
        runTest {
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 1.0),
                )
            val selection = selector.selectNow()
            assertNotNull(selection)
            assertEquals(cheapMiner, selection!!.minerAddress)
            assertEquals("offer-cheap", selection.offerId)
            assertEquals(0.1, selection.minEscrowFlop, 1e-9)
            assertTrue(selection.score > 0.5)
        }

    /** A fully settled history beats a failing one at equal price. */
    @Test
    fun `reliability history separates equal-priced miners`() =
        runTest {
            val reliableMiner = "5ReliableMiner000000000000000000003"
            val failingMiner = "5FailingMiner0000000000000000000004"
            mesh.offersResult =
                listOf(
                    offer("offer-reliable", reliableMiner, minEscrowFlop = 0.5),
                    offer("offer-failing", failingMiner, minEscrowFlop = 0.5),
                )
            sessionDao.rows.value =
                listOf(
                    sessionEntity(offerId = "s1", minerAddress = reliableMiner, status = SessionStatus.SETTLED, id = 1),
                    sessionEntity(offerId = "s2", minerAddress = reliableMiner, status = SessionStatus.SETTLED, id = 2),
                    sessionEntity(offerId = "s3", minerAddress = failingMiner, status = SessionStatus.EXPIRED, id = 3),
                )
            val selection = selector.selectNow()
            assertEquals(reliableMiner, selection!!.minerAddress)
        }

    /** All hard filters: non-routable, over-capacity, too-short and over-cap offers never win. */
    @Test
    fun `unusable offers are filtered out`() =
        runTest {
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1, routable = false),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 0.2, capacityFits = false),
                    offer("offer-short", cheapMiner, minEscrowFlop = 0.3, maxDurationSec = 30),
                    offer("offer-expensive", priceyMiner, minEscrowFlop = 5.0), // > cap 2.0
                    offer("offer-expired", cheapMiner, minEscrowFlop = 0.4, expiresAtEpochMs = 1),
                )
            val selection = selector.selectNow()
            assertNull(selection)
        }

    /** Expired offers are excluded even when cheaper than live ones. */
    @Test
    fun `expired offer loses to a live pricier one`() =
        runTest {
            mesh.offersResult =
                listOf(
                    offer("offer-expired", cheapMiner, minEscrowFlop = 0.05, expiresAtEpochMs = System.currentTimeMillis() - 1000),
                    offer("offer-live", priceyMiner, minEscrowFlop = 0.9),
                )
            val selection = selector.selectNow()
            assertEquals("offer-live", selection!!.offerId)
        }

    /** The preferred miner wins when it passes the filters. */
    @Test
    fun `preferred miner override is honored when usable`() =
        runTest {
            settings.flow.value = computeSettings { copy(preferredMinerAddress = priceyMiner) }
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 1.0),
                )
            val selection = selector.selectNow()
            assertEquals(priceyMiner, selection!!.minerAddress)
            assertTrue(selection.reasons.any { it.contains("preferred miner honored") })
        }

    /** Preference is never forced: an unusable preferred miner falls back to scoring. */
    @Test
    fun `preferred miner override falls back when unusable`() =
        runTest {
            settings.flow.value = computeSettings { copy(preferredMinerAddress = priceyMiner) }
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 9.0), // > cap 2.0 → filtered
                )
            val selection = selector.selectNow()
            assertEquals(cheapMiner, selection!!.minerAddress)
            assertTrue(selection.reasons.any { it.contains("no usable offer") })
        }

    /** The selection flow publishes the latest result for the Miner Manager. */
    @Test
    fun `selection is published on the StateFlow`() =
        runTest {
            mesh.offersResult = listOf(offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1))
            assertNull(selector.selected.value)
            selector.selectNow()
            assertEquals("offer-cheap", selector.selected.value!!.offerId)

            // Offers gone → the flow reflects "no selection" on the next pass.
            mesh.offersResult = emptyList()
            selector.selectNow()
            assertNull(selector.selected.value)
        }

    /** The POOL ranks EVERY usable miner from live offers — not just the winner. */
    @Test
    fun `the pool ranks every usable miner from live offers`() =
        runTest {
            val third = "5ThirdMiner0000000000000000000000005"
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 1.0),
                    offer("offer-third", third, minEscrowFlop = 0.3),
                )
            val pool = selector.selectPoolNow()
            assertEquals(3, pool.size)
            // Cheapest first, priciest last (0.4 price weight dominates
            // the neutral availability/reliability/capacity scores).
            assertEquals(listOf(cheapMiner, third, priceyMiner), pool.map { it.minerAddress })
            // selected is simply the pool's head.
            assertEquals(pool.first(), selector.selected.value)
        }

    /** One entry per miner: a miner with two offers keeps only its best. */
    @Test
    fun `one entry per miner keeps its best offer`() =
        runTest {
            mesh.offersResult =
                listOf(
                    offer("offer-a1", cheapMiner, minEscrowFlop = 0.9),
                    offer("offer-a2", cheapMiner, minEscrowFlop = 0.2),
                    offer("offer-b1", priceyMiner, minEscrowFlop = 1.0),
                )
            val pool = selector.selectPoolNow()
            assertEquals(2, pool.size)
            assertEquals("offer-a2", pool.first { it.minerAddress == cheapMiner }.offerId)
        }

    /** The pool flow publishes the full ranking for the Dashboard card. */
    @Test
    fun `the pool is published on its own StateFlow`() =
        runTest {
            mesh.offersResult =
                listOf(
                    offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1),
                    offer("offer-pricey", priceyMiner, minEscrowFlop = 1.0),
                )
            assertTrue(selector.pool.value.isEmpty())
            selector.selectPoolNow()
            assertEquals(2, selector.pool.value.size)

            // Offers gone → the pool empties on the next pass.
            mesh.offersResult = emptyList()
            selector.selectPoolNow()
            assertTrue(selector.pool.value.isEmpty())
        }

    /** Escrow cap from settings is respected as a hard filter boundary. */
    @Test
    fun `offer at exactly the escrow cap is usable`() =
        runTest {
            mesh.offersResult = listOf(offer("offer-edge", cheapMiner, minEscrowFlop = 2.0))
            val selection = selector.selectNow()
            assertNotNull(selection)
            assertEquals(2.0, selection!!.minEscrowFlop, 1e-9)
        }

    /** Miner rows enrich the selection with the advertised model. */
    @Test
    fun `model defaults to the miner's advertised model`() =
        runTest {
            minerDao.rows.value =
                listOf(
                    miner(cheapMiner, model = "qwen3-8b").let {
                        it.toEntity(firstSeen = 0, lastSeen = 0, settled = 0, failed = 0)
                    },
                )
            mesh.offersResult = listOf(offer("offer-cheap", cheapMiner, minEscrowFlop = 0.1))
            val selection = selector.selectNow()
            assertEquals("qwen3-8b", selection!!.model)
            minerDao.rows.value = emptyList()
        }
}
