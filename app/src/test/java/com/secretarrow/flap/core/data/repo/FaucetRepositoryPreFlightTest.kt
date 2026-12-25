package com.secretarrow.flap.core.data.repo

import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.chain.FaucetClientV2
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.data.db.ActivityEventEntity
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.WalletAccountEntity
import com.secretarrow.flap.core.data.db.WalletDao
import com.secretarrow.flap.core.data.db.WalletSecretEntity
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.CoreVersion
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimState
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.engine.FakeFaucetClaimDao
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import com.secretarrow.flap.testing.TEST_MNEMONIC_12
import com.secretarrow.flap.testing.testBalance
import com.secretarrow.flap.testing.testCoreVersion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// ---------------------------------------------------------------------------
// Fakes (only the seams the claim pipeline touches)
// ---------------------------------------------------------------------------

/**
 * Bridge double over a REAL [FaucetClientV2] pointed at the mock server:
 * /limits and the claim POST go through the live HTTP parsing; chain identity
 * and signing are fixed and recorded (a POST attempt and a signature are the
 * things the pre-flight must prevent).
 */
private class RecordingBridge(
    private val client: FaucetClientV2,
) : FlCoreBridge {
    val claimSignedCalls = mutableListOf<Triple<String, String, String>>()
    val signCalls = mutableListOf<String>()

    override suspend fun version(): CoreVersion = testCoreVersion()

    override suspend fun generateMnemonic(words: Int): String = TEST_MNEMONIC_12

    override suspend fun verifyMnemonic(mnemonic: String): Boolean = true

    override suspend fun importWallet(mnemonic: String): String = TEST_ADDRESS

    override suspend fun balance(address: String): AccountBalance = testBalance()

    override suspend fun faucetChainInfo(): FaucetChainInfo =
        FaucetChainInfo(
            network = "testnet",
            chain = "FLOP Testnet",
            genesisHash = FlConstants.D10_GENESIS_HASH,
            ss58Format = 42,
            decimals = 18,
            tokenSymbol = "FLOP",
            rpc = "https://testnet.flop.network",
        )

    override suspend fun faucetStatusV2(): FaucetStatusSnapshot = client.status()

    override suspend fun faucetClaimSigned(
        address: String,
        nonce: String,
        signatureHex: String,
        asyncClaims: Boolean,
    ): FaucetClaimV2Result {
        claimSignedCalls += Triple(address, nonce, signatureHex)
        return client.claim(address, nonce, signatureHex, asyncClaims = asyncClaims)
    }

    override suspend fun faucetClaimStatus(receipt: String): FaucetClaimV2Result = client.claimStatus(receipt)

    override suspend fun sr25519SignMessage(
        mnemonic: String,
        message: String,
    ): String {
        signCalls += mnemonic
        return "0x" + "cd".repeat(64)
    }

    override suspend fun sr25519VerifySignature(
        signatureHex: String,
        message: String,
        publicKeyHex: String,
    ): Boolean = true
}

/** In-memory [WalletDao] — only get/updateClaimState carry real semantics. */
private class FakeWalletDao : WalletDao {
    val rows = MutableStateFlow<Map<String, WalletAccountEntity>>(emptyMap())
    val claimStateWrites = mutableListOf<Pair<String, String>>()

    fun seed(
        id: String,
        address: String,
        freeFlop: Double = 10.0,
    ) {
        val account =
            WalletAccountEntity(
                id = id,
                name = "Autopilot",
                address = address,
                publicKeyHex = "0x" + "11".repeat(32),
                mnemonicWordCount = 12,
                createdAt = 0,
                orderIndex = 0,
                balanceFreeFlop = freeFlop.toString(),
                balanceReservedFlop = "0",
                balanceNonce = 0,
                balanceUpdatedAt = 0,
            )
        rows.value = rows.value + (id to account)
    }

    override fun observeAll(): Flow<List<WalletAccountEntity>> = rows.map { it.values.sortedBy { account -> account.orderIndex } }

    override fun observe(id: String): Flow<WalletAccountEntity?> = rows.map { it[id] }

    override suspend fun get(id: String): WalletAccountEntity? = rows.value[id]

    override suspend fun getByAddress(address: String): WalletAccountEntity? = rows.value.values.firstOrNull { it.address == address }

    override suspend fun getAll(): List<WalletAccountEntity> = rows.value.values.toList()

    override suspend fun count(): Int = rows.value.size

    override fun observeCount(): Flow<Int> = rows.map { it.size }

    override suspend fun nextOrderIndex(): Int = rows.value.size

    override suspend fun upsert(account: WalletAccountEntity) {
        rows.value = rows.value + (account.id to account)
    }

    override suspend fun insertAccounts(accounts: List<WalletAccountEntity>) {
        rows.value = rows.value + accounts.associateBy { it.id }
    }

    override suspend fun upsertSecrets(secrets: List<WalletSecretEntity>) = Unit

    override suspend fun rename(
        id: String,
        name: String,
    ) {
        rows.value[id]?.let { upsert(it.copy(name = name)) }
    }

    override suspend fun delete(id: String) {
        rows.value = rows.value - id
    }

    override suspend fun deleteSecret(id: String) = Unit

    override suspend fun getSecret(id: String): WalletSecretEntity? = null

    override suspend fun updateDidBlob(
        id: String,
        didBlob: ByteArray,
    ) = Unit

    override suspend fun updateSeedBlob(
        id: String,
        seedBlob: ByteArray,
    ) = Unit

    override suspend fun updateBalance(
        id: String,
        freeFlop: String,
        reservedFlop: String,
        nonce: Long,
        updatedAt: Long,
    ) {
        rows.value[id]?.let { upsert(it.copy(balanceFreeFlop = freeFlop, balanceReservedFlop = reservedFlop, balanceNonce = nonce, balanceUpdatedAt = updatedAt)) }
    }

    override suspend fun updateClaimState(
        id: String,
        claimStateJson: String,
    ) {
        claimStateWrites += id to claimStateJson
        rows.value[id]?.let { upsert(it.copy(claimStateJson = claimStateJson)) }
    }

    override suspend fun insertWalletWithSecret(
        account: WalletAccountEntity,
        secret: WalletSecretEntity,
    ) {
        insertAccounts(listOf(account))
        upsertSecrets(listOf(secret))
    }
}

/** In-memory [ActivityRepository] — records events, nothing else. */
private class FakeActivityRepository : ActivityRepository {
    val events = mutableListOf<Triple<String, String, String>>()

    override val recent: Flow<List<ActivityEventEntity>> = MutableStateFlow(emptyList())

    override fun forAccount(accountId: String): Flow<List<ActivityEventEntity>> = MutableStateFlow(emptyList())

    override suspend fun record(
        accountId: String,
        address: String,
        kind: String,
        detail: String,
        freeFlop: String?,
        nonce: Long?,
    ) {
        events += Triple(accountId, kind, detail)
    }

    override suspend fun faucetClaimCount(accountId: String): Int = events.count { it.first == accountId && it.second == "FAUCET_CLAIM" }

    override suspend fun clear(accountId: String) {
        events.removeAll { it.first == accountId }
    }
}

/** Recording [FaucetRetryScheduler]. */
private class RecordingRetryScheduler : FaucetRetryScheduler {
    val readyChecks = mutableListOf<Long?>()

    override fun scheduleReadyCheck(atEpochMs: Long?) {
        readyChecks += atEpochMs
    }
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

/**
 * [FaucetRepositoryImpl] live-tuned faucet resilience (2026-12-25 live
 * research, research/faucet-live-test.md):
 *
 *  - **Pre-flight** — the claim pipeline forces a FRESH GET /limits before
 *    every POST; `signingHeld == true` or `queue.accepting == false` refuses
 *    locally with NO POST, NO signature and no eligibility loss (the next
 *    tick re-checks). Live evidence: 4/4 claim POSTs were shed pre-origin and
 *    the flags predicted every one.
 *  - **Busy backoff** — after the SDK's one same-bytes `retryBusy`, a 503
 *    `faucet_busy` refusal pins `nextEligibleAtEpochMs` at
 *    now + max(2×Retry-After, 5 min), DOUBLING per consecutive busy outcome
 *    (cap 60 min); any non-busy outcome resets the factor.
 */
class FaucetRepositoryPreFlightTest {
    private lateinit var server: MockWebServer
    private lateinit var bridge: RecordingBridge
    private lateinit var walletRepository: FakeWalletRepository
    private lateinit var walletDao: FakeWalletDao
    private lateinit var claimDao: FakeFaucetClaimDao
    private lateinit var activityRepository: FakeActivityRepository
    private lateinit var retryScheduler: RecordingRetryScheduler
    private lateinit var repository: FaucetRepositoryImpl

    /** A /limits payload that leaves the wallet eligible (queue open, no signing hold). */
    private val openLimits =
        """
        {"network":"testnet","faucet":{"status":"open","funded":true,"pendingGrants":0,
          "agent":{"grantFlop":5,"refillFlop":10,"rolling24HourCapFlop":100,"cooldownSeconds":86400,
            "minimumRefillSpendFlop":"0.425","claimPath":"/v1/testnet/agent-claims",
            "queue":{"waiting":0,"capacity":2800,"accepting":true}}},
         "signingHeld":false}
        """.trimIndent()

    /** The LIVE 2026-12-25 busy shape: signing held, queue not accepting, perClient absent. */
    private val busyLimits =
        """
        {"network":"testnet","faucet":{"status":"open","funded":true,"pendingGrants":935,
          "agent":{"grantFlop":5,"refillFlop":10,"rolling24HourCapFlop":100,"cooldownSeconds":86400,
            "minimumRefillSpendFlop":"0.425","claimPath":"/v1/testnet/agent-claims",
            "queue":{"waiting":261,"capacity":2800,"accepting":false}}},
         "signingHeld":true}
        """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        bridge = RecordingBridge(FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString().trimEnd('/')))
        walletRepository = FakeWalletRepository()
        walletDao = FakeWalletDao()
        claimDao = FakeFaucetClaimDao()
        activityRepository = FakeActivityRepository()
        retryScheduler = RecordingRetryScheduler()
        repository =
            FaucetRepositoryImpl(bridge, walletRepository, walletDao, claimDao, activityRepository, retryScheduler)
    }

    @After
    fun tearDown() {
        server.close()
    }

    /** Imports the single permanent wallet and seeds its DAO row (starter-eligible). */
    private suspend fun withEligibleWallet(): String {
        val account = walletRepository.importWallet("Autopilot", TEST_MNEMONIC_12)
        walletDao.seed(account.id, account.address)
        return account.id
    }

    private fun enqueueLimits(body: String) =
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body(body)
                .build(),
        )

    /** The live 2026-12-25 503 body (prose verbatim — parsing must ignore it). */
    private fun enqueueBusy(retryAfter: Long) {
        val body =
            """{"success":false,"reason":"faucet_busy","action":"retry_later",""" +
                """"retryAfterSeconds":$retryAfter,"queue":"busy","error":"Claim capacity full. This attempt was not forwarded."}"""
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("Retry-After", retryAfter)
                .body(body)
                .build(),
        )
    }

    // ------------------------------------------------------------------
    // Pre-flight: the busy flags must prevent the POST entirely
    // ------------------------------------------------------------------

    @Test
    fun `signingHeld refuses locally without any POST or signature`() =
        runTest {
            val accountId = withEligibleWallet()
            enqueueLimits(busyLimits)

            val record = repository.claim(accountId, autoTriggered = true)

            // Exactly one request hit the server — the pre-flight GET /limits.
            assertEquals(1, server.requestCount)
            val limits = server.takeRequest()
            assertEquals("GET", limits.method)
            assertEquals("/limits", limits.url.encodedPath)
            assertTrue(bridge.claimSignedCalls.isEmpty())
            assertTrue(bridge.signCalls.isEmpty())
            // The refusal is the honest local one, and eligibility is kept
            // (no wallet cooldown — the next tick re-checks /limits).
            assertEquals("Refused", record.kind.name)
            assertTrue(record.message!!.contains("holding new grants"))
            assertEquals("local_ineligible", record.reason)
        }

    @Test
    fun `queue not accepting refuses locally without any POST`() =
        runTest {
            val accountId = withEligibleWallet()
            enqueueLimits(
                """
                {"network":"testnet","faucet":{"status":"open","funded":true,
                  "agent":{"grantFlop":5,"cooldownSeconds":86400,
                    "queue":{"waiting":1352,"capacity":2800,"accepting":false}}},
                 "signingHeld":false}
                """.trimIndent(),
            )

            val record = repository.claim(accountId, autoTriggered = true)

            assertEquals(1, server.requestCount)
            assertTrue(bridge.claimSignedCalls.isEmpty())
            assertTrue(record.message!!.contains("claim queue is full"))
        }

    @Test
    fun `a fresh open snapshot turning busy prevents the wasted POST`() =
        runTest {
            val accountId = withEligibleWallet()
            // Prime the cache with an OPEN snapshot, then the faucet turns busy.
            // Enqueue FIRST — the mock server serves FIFO, and refreshStatus()
            // suspends until its response exists (enqueue-after-call deadlocks).
            enqueueLimits(openLimits)
            enqueueLimits(busyLimits)
            repository.refreshStatus()

            val record = repository.claim(accountId, autoTriggered = true)

            // The stale "open" snapshot must NOT cause a wasted POST: the
            // pre-flight re-read /limits (2 GETs total, 0 POSTs).
            assertEquals(2, server.requestCount)
            assertTrue(bridge.claimSignedCalls.isEmpty())
            assertTrue(record.message!!.contains("holding new grants"))
        }

    // ------------------------------------------------------------------
    // Busy backoff: pin, double, cap, reset
    // ------------------------------------------------------------------

    /** Decodes the wallet's last persisted claim state. */
    private fun lastClaimState(): FaucetClaimState {
        val raw = walletDao.claimStateWrites.last().second
        return Json { ignoreUnknownKeys = true }.decodeFromString(FaucetClaimState.serializer(), raw)
    }

    /** The newest claim row (FakeFaucetClaimDao.observeAll is newest-first; rows.value is not). */
    private fun newestClaimRow(): FaucetClaimEntity = claimDao.rows.value.maxByOrNull { it.requestedAtEpochMs }!!

    @Test
    fun `a busy refusal pins the next attempt at max of 2x retry-after and 5 minutes`() =
        runTest {
            val accountId = withEligibleWallet()
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1) // the SDK retryBusy re-POSTs after 1 s…
            enqueueBusy(retryAfter = 1) // …and is shed again

            val record = repository.claim(accountId, autoTriggered = true)

            assertEquals("faucet_busy", record.reason)
            // One /limits read + the POST + its one same-bytes retryBusy POST.
            assertEquals(3, server.requestCount)
            server.takeRequest() // /limits
            val post1 = server.takeRequest()
            val post2 = server.takeRequest()
            assertEquals("the retryBusy re-POSTs the SAME signed bytes", post1.body!!.utf8(), post2.body!!.utf8())
            // First consecutive busy outcome: max(2 × 1 s, 5 min) = 5 min.
            assertEquals(300_000L, lastClaimState().nextEligibleAtEpochMs!! - record.requestedAtEpochMs)
        }

    @Test
    fun `a large retry-after binds the pin at twice its value`() =
        runTest {
            val accountId = withEligibleWallet()
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1)
            enqueueBusy(retryAfter = 200) // the FINAL answer carries the big Retry-After

            repository.claim(accountId, autoTriggered = true)

            // max(2 × 200 s, 5 min) = 400 s.
            assertEquals(400_000L, lastClaimState().nextEligibleAtEpochMs!! - newestClaimRow().requestedAtEpochMs)
        }

    @Test
    fun `consecutive busy outcomes double the backoff`() =
        runTest {
            val accountId = withEligibleWallet()
            // One earlier busy refusal in the trailing run (1 minute ago).
            claimDao.rows.value =
                listOf(busyRow(accountId, requestedAtEpochMs = System.currentTimeMillis() - 60_000))
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1)
            enqueueBusy(retryAfter = 1)

            repository.claim(accountId, autoTriggered = true)

            // Second consecutive busy outcome: 2 × 5 min = 10 min.
            assertEquals(600_000L, lastClaimState().nextEligibleAtEpochMs!! - newestClaimRow().requestedAtEpochMs)
        }

    @Test
    fun `the busy backoff caps at 60 minutes`() =
        runTest {
            val accountId = withEligibleWallet()
            // Five earlier consecutive busy refusals — this claim is the 6th.
            val now = System.currentTimeMillis()
            claimDao.rows.value = (1..5).map { i -> busyRow(accountId, requestedAtEpochMs = now - i * 60_000) }
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1)
            enqueueBusy(retryAfter = 1)

            repository.claim(accountId, autoTriggered = true)

            // 2^5 × 5 min = 160 min saturates at the 60 min cap.
            assertEquals(3_600_000L, lastClaimState().nextEligibleAtEpochMs!! - newestClaimRow().requestedAtEpochMs)
        }

    @Test
    fun `a non-busy outcome resets the doubling factor`() =
        runTest {
            val accountId = withEligibleWallet()
            // A trailing run of busy refusals… broken by a granted claim.
            val now = System.currentTimeMillis()
            claimDao.rows.value =
                listOf(
                    busyRow(accountId, requestedAtEpochMs = now - 3 * 60_000),
                    busyRow(accountId, requestedAtEpochMs = now - 2 * 60_000),
                    grantedRow(accountId, requestedAtEpochMs = now - 60_000),
                )
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1)
            enqueueBusy(retryAfter = 1)

            repository.claim(accountId, autoTriggered = true)

            // The granted claim broke the run → back to the base 5 min pin.
            assertEquals(300_000L, lastClaimState().nextEligibleAtEpochMs!! - newestClaimRow().requestedAtEpochMs)
        }

    @Test
    fun `the busy pin also drives the scheduled ready-check`() =
        runTest {
            val accountId = withEligibleWallet()
            enqueueLimits(openLimits)
            enqueueBusy(retryAfter = 1)
            enqueueBusy(retryAfter = 1)

            val record = repository.claim(accountId, autoTriggered = true)

            // scheduleFollowUp takes the LATEST window — the 5-min busy pin,
            // not the raw 1 s Retry-After.
            val scheduled = retryScheduler.readyChecks.lastOrNull { it != null }
            assertNotNull(scheduled)
            assertTrue(scheduled!! >= record.requestedAtEpochMs + 300_000)
        }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun busyRow(
        accountId: String,
        requestedAtEpochMs: Long,
    ) = FaucetClaimEntity(
        accountId = accountId,
        address = TEST_ADDRESS,
        nonce = "n",
        signatureHex = "0x00",
        requestedAtEpochMs = requestedAtEpochMs,
        outcomeKind = "Refused",
        reason = "faucet_busy",
        retryAfterSeconds = 22,
        reconciled = true,
    )

    private fun grantedRow(
        accountId: String,
        requestedAtEpochMs: Long,
    ) = FaucetClaimEntity(
        accountId = accountId,
        address = TEST_ADDRESS,
        nonce = "n",
        signatureHex = "0x00",
        requestedAtEpochMs = requestedAtEpochMs,
        outcomeKind = "Granted",
        amountFlop = 10,
        reconciled = true,
    )
}
