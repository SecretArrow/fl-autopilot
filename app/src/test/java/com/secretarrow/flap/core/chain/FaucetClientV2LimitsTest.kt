package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.net.FlHttp
import java.time.Instant
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [FaucetClientV2.status] against the LIVE /limits fixture (captured from
 * https://faucet.flop.network on 2026-12-08): pools, per-client caps, the
 * shared daily cap and the newer protocol fields (claimPath, signer,
 * rolloverRequiresSpend, indexerReady) must all survive parsing. String and
 * number values are mixed in the payload — the tolerant accessors handle both.
 */
class FaucetClientV2LimitsTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    /** Live GET /limits response (2026-12-08, shared daily budget open). */
    private val liveLimits =
        """
        {"network":"testnet","claimService":{"genesisHash":"0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800","indexerReady":true,"rpc":"wss://testnet.flop.network"},"faucet":{"status":"open","signer":"5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw","funded":true,"balanceFlop":"74439013","minBalanceFlop":"5000","dailyCap":{"limitFlop":"55000000","usedFlop":"1219567","remainingFlop":"53780433","window":"rolling_24h","nextFreeAt":null},"pendingGrants":112,"anonymous":{"grantFlop":25,"addressCooldownSeconds":86400},"linked":{"baseFlop":500,"perGrantCapFlop":2000,"rolling7DayCapFlop":2000,"identityCooldownSeconds":86400},"agent":{"pools":{"ordinaryStarter":{"limitFlop":"4900000","usedFlop":"662596","remainingFlop":"4237404","nextFreeAt":null},"refill":{"limitFlop":"50000000","usedFlop":"556900","remainingFlop":"49443100","nextFreeAt":null},"chatStarter":{"limitFlop":"100000","usedFlop":"71","remainingFlop":"99929","nextFreeAt":null}},"minimumRefillSpendFlop":"0.5","chatStarter":{"sitekey":"0x4AAAAAAGa3ZHHfKvVDoq-H","available":true},"grantFlop":1,"claimPath":"/v1/testnet/agent-claims","refillFlop":10,"rolling24HourCapFlop":10,"rewardGuidance":"Spend Testnet FLOP on inference from an independent miner.","cooldownSeconds":86400,"rolloverRequiresSpend":true},"perClient":{"ipGrantsPerDay":3,"ipRangeGrantsPerDay":20,"ipCooldownSeconds":86400}},"sponsor":{"miner":{"status":"automatic_full"}}}
        """.trimIndent()

    /** Same protocol shape with a drained shared budget that advertises its next window. */
    private val drainedLimits =
        """
        {"network":"testnet","claimService":{"indexerReady":false},"faucet":{"status":"open","funded":true,"balanceFlop":"74439013","minBalanceFlop":"5000","dailyCap":{"limitFlop":"55000000","usedFlop":"55000000","remainingFlop":"0","window":"rolling_24h","nextFreeAt":"2026-12-09T04:00:00Z"},"pendingGrants":0,"agent":{"pools":{},"minimumRefillSpendFlop":0.5,"grantFlop":1,"cooldownSeconds":86400}},"perClient":{"ipGrantsPerDay":3}}
        """.trimIndent()

    /** Live-shaped payload whose FLOP amounts ship as FRACTIONAL strings. */
    private val fractionalLimits =
        """
        {"network":"testnet","faucet":{"status":"open","funded":true,"balanceFlop":"74439013.5","minBalanceFlop":"5000.0","dailyCap":{"limitFlop":"55000000.0","usedFlop":"1075421.25","remainingFlop":"53924578.75","window":"rolling_24h","nextFreeAt":null},"pendingGrants":104,"agent":{"pools":{"ordinaryStarter":{"limitFlop":"4900000.0","usedFlop":"780000.0","remainingFlop":"4120000.0","nextFreeAt":null}},"minimumRefillSpendFlop":"0.5","grantFlop":1,"claimPath":"/v1/testnet/agent-claims","cooldownSeconds":86400}},"perClient":{"ipGrantsPerDay":3}}
        """.trimIndent()

    /** A payload whose faucet object omits the dailyCap block entirely. */
    private val noDailyCapLimits =
        """
        {"network":"testnet","faucet":{"status":"open","funded":true,"balanceFlop":"74439013","agent":{"grantFlop":1,"cooldownSeconds":86400}}}
        """.trimIndent()

    /** The LIVE 2026-12-25 busy read: signing held, queue not accepting, perClient VANISHED. */
    private val busyLiveLimits =
        """
        {"network":"testnet","faucet":{"status":"open","funded":true,"balanceFlop":"104002252","minBalanceFlop":"5000","pendingGrants":935,
          "agent":{"grantFlop":5,"claimPath":"/v1/testnet/agent-claims","refillFlop":10,"rolling24HourCapFlop":100,
            "minimumRefillSpendFlop":"0.425","cooldownSeconds":86400,
            "queue":{"waiting":261,"capacity":2800,"accepting":false}}},
         "signingHeld":true}
        """.trimIndent()

    @Test
    fun `parses the live limits fixture with the newer protocol fields`() {
        val client = clientWith(liveLimits)

        val s = client.status()

        // Core status fields (string-or-number tolerant).
        assertEquals("open", s.status)
        assertTrue(s.funded)
        assertEquals(74_439_013L, s.balanceFlop)
        assertEquals(5_000L, s.minBalanceFlop)
        assertEquals(55_000_000L, s.dailyCapLimitFlop)
        assertEquals(1_219_567L, s.dailyCapUsedFlop)
        assertEquals(53_780_433L, s.dailyCapRemainingFlop)
        assertEquals(1L, s.grantFlop)
        assertEquals(10L, s.refillFlop)
        assertEquals(10L, s.rolling24hCapFlop)
        assertEquals(0.5, s.minimumRefillSpendFlop, 0.0)
        assertEquals(86_400L, s.cooldownSeconds)
        assertTrue(s.chatStarterAvailable)
        assertEquals("0x4AAAAAAGa3ZHHfKvVDoq-H", s.chatStarterSitekey)

        // The additive protocol fields the eligibility engine relies on.
        assertEquals("/v1/testnet/agent-claims", s.claimPath)
        assertEquals("5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw", s.faucetSigner)
        assertEquals(true, s.rolloverRequiresSpend)
        assertEquals(true, s.indexerReady)
        assertNull("the shared budget is open — no next window", s.dailyCapNextFreeAtEpochMs)

        // Pools (values from the live fixture).
        assertEquals(4_900_000L, s.ordinaryStarterPool?.limitFlop)
        assertEquals(4_237_404L, s.ordinaryStarterPool?.remainingFlop)
        assertEquals(49_443_100L, s.refillPool?.remainingFlop)
        assertEquals(99_929L, s.chatStarterPool?.remainingFlop)
        assertNull(s.ordinaryStarterPool?.nextFreeAtEpochMs)

        // Per-client caps.
        assertEquals(3, s.perClient?.ipGrantsPerDay)
        assertEquals(20, s.perClient?.ipRangeGrantsPerDay)
        assertEquals(86_400L, s.perClient?.ipCooldownSeconds)
    }

    @Test
    fun `parses the drained daily cap window and stays tolerant of missing blocks`() {
        val client = clientWith(drainedLimits)

        val s = client.status()

        assertEquals(0L, s.dailyCapRemainingFlop)
        assertNotNull(s.dailyCapNextFreeAtEpochMs)
        assertEquals(Instant.parse("2026-12-09T04:00:00Z").toEpochMilli(), s.dailyCapNextFreeAtEpochMs)
        assertEquals(false, s.indexerReady)
        // A JSON number minimumRefillSpendFlop parses the same as its string form.
        assertEquals(0.5, s.minimumRefillSpendFlop, 0.0)
        // Blocks the payload omits degrade to null instead of failing.
        assertNull(s.claimPath)
        assertNull(s.faucetSigner)
        assertNull(s.ordinaryStarterPool)
        assertNull(s.refillPool)
        assertNull(s.chatStarterPool)
    }

    @Test
    fun `fractional flop amounts floor to whole units instead of parsing to zero`() {
        val client = clientWith(fractionalLimits)

        val s = client.status()

        // A decimal point must never parse to 0 and falsely read as an
        // exhausted budget — fractional strings floor to whole FLOP units.
        assertEquals(74_439_013L, s.balanceFlop)
        assertEquals(55_000_000L, s.dailyCapLimitFlop)
        assertEquals(1_075_421L, s.dailyCapUsedFlop)
        assertEquals(53_924_578L, s.dailyCapRemainingFlop)
        assertEquals(4_900_000L, s.ordinaryStarterPool?.limitFlop)
        assertEquals(4_120_000L, s.ordinaryStarterPool?.remainingFlop)
        assertEquals(1L, s.grantFlop)
        assertEquals(0.5, s.minimumRefillSpendFlop, 0.0)
        assertEquals("/v1/testnet/agent-claims", s.claimPath)
    }

    @Test
    fun `an omitted dailyCap block stays unknown instead of reporting an exhausted budget`() {
        val client = clientWith(noDailyCapLimits)

        val s = client.status()

        assertEquals("open", s.status)
        assertEquals(74_439_013L, s.balanceFlop)
        // No dailyCap block → no advertised limit: the eligibility engine
        // treats this as unknown and never blocks on it.
        assertEquals(0L, s.dailyCapLimitFlop)
        assertEquals(0L, s.dailyCapRemainingFlop)
        assertNull(s.dailyCapNextFreeAtEpochMs)
    }

    @Test
    fun `the live Dec-25 busy shape parses and tolerates the vanished perClient block`() {
        val client = clientWith(busyLiveLimits)

        val s = client.status()

        // The flags that gate every claim POST (live 2026-12-25: the faucet
        // held signing and the queue refused new work — both predicted every
        // pre-origin shed).
        assertEquals(true, s.signingHeld)
        assertEquals(false, s.queueAccepting)
        assertEquals(261, s.queueWaiting)
        assertEquals(2800, s.queueCapacity)
        assertEquals(935, s.pendingGrants)
        assertEquals(5L, s.grantFlop)
        assertEquals(10L, s.refillFlop)
        assertEquals(100L, s.rolling24hCapFlop)
        assertEquals(0.425, s.minimumRefillSpendFlop, 0.0)
        // The perClient block VANISHED between two live reads — the parse
        // must degrade to null, never fail (parsePerClient → null).
        assertNull("perClient vanished from this live read", s.perClient)
    }

    @Test
    fun `the claim message stays the exact SDK contract`() {
        val client = FaucetClientV2(FlHttp(), faucetUrl = "https://faucet.example")

        assertEquals(
            listOf("flop-faucet-agent/v1", FlConstants.D10_GENESIS_HASH, "5Test", "42").joinToString("|"),
            client.claimMessage(address = "5Test", nonce = "42"),
        )
        assertEquals("/v1/testnet/agent-claims", FaucetClientV2.AGENT_CLAIM_PATH)
    }

    /** A client pointed at the mock endpoint, primed to answer [body] once. */
    private fun clientWith(body: String): FaucetClientV2 {
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body(body)
                .build(),
        )
        return FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())
    }
}
