package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.net.FlHttp
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 0.16.1+ asynchronous claim protocol (@flop-labs/sdk 0.17.0
 * `claimTestnetAgentFunds` / `postFunding`), mirrored by [FaucetClientV2]:
 *
 * - a claim POST on an `asyncClaims` faucet carries `async: true`;
 * - `HTTP 202 {status:"pending", success:false, receipt}` is followed on
 *   `GET {claimPath}/status` with `Authorization: Bearer <receipt>` (never a
 *   server-supplied URL, never a second transfer);
 * - a 503 `queue:"busy"` on the status lane retries within the deadline;
 * - a still-pending receipt past the deadline is Unknown `grant_pending` and
 *   KEEPS the receipt for reconciliation;
 * - with a receipt held, every answer except a definitive `transfer_failed`
 *   (HTTP 502) stays `grant_pending` Unknown;
 * - one pre-origin `faucet_busy` + `queue:"busy"` shed (HTTP 503) is retried
 *   in-request with the SAME signed bytes after Retry-After.
 */
class FaucetClientV2AsyncTest {
    private val txHash = "0x" + "ab".repeat(32)
    private val receipt = "0x" + "11".repeat(16)
    private val grantedBody = """{"success":true,"amount":10,"txHash":"$txHash","status":"included"}"""

    private fun pending(retryAfter: Int = 1) =
        MockResponse
            .Builder()
            .code(202)
            .addHeader("Retry-After", retryAfter)
            .body("""{"status":"pending","success":false,"receipt":"$receipt"}""")
            .build()

    private fun granted() =
        MockResponse
            .Builder()
            .code(200)
            .body(grantedBody)
            .build()

    @Test
    fun `an async claim sends async true and follows the 202 receipt to a granted 200`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending())
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            assertEquals(10L, result.amountFlop)
            assertEquals(txHash, result.txHash)
            assertEquals("included", result.transferStatus)

            val post = server.takeRequest()
            assertEquals("/v1/testnet/agent-claims", post.url.encodedPath)
            assertEquals("POST", post.method)
            assertTrue("the async flag mirrors /chain", post.body!!.utf8().contains("\"async\":true"))

            val status = server.takeRequest()
            assertEquals("the receipt polls the status lane", "/v1/testnet/agent-claims/status", status.url.encodedPath)
            assertEquals("GET", status.method)
            assertEquals("Bearer $receipt", status.headers["Authorization"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `a non-async claim never carries the async flag`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = false)

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            val post = server.takeRequest()
            assertFalse(Json.parseToJsonElement(post.body!!.utf8()).jsonObject.containsKey("async"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a receipt still pending past the deadline is grant_pending Unknown that keeps the receipt`() {
        val server = MockWebServer()
        server.start()
        // 202 → poll → 202 → poll → 202 … the 1.5 s deadline ends the loop.
        repeat(4) { server.enqueue(pending(retryAfter = 1)) }
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString(), claimDeadlineMs = 1_500)

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Unknown, result.kind)
            assertEquals("grant_pending", result.reason)
            assertEquals(receipt, result.receipt)
            assertTrue(result.message.orEmpty().contains("pending", ignoreCase = true))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a 503 queue-busy on the status lane retries within the deadline`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending())
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("Retry-After", 1)
                .body("""{"error":"queue is busy","queue":"busy"}""")
                .build(),
        )
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            server.takeRequest() // POST
            server.takeRequest() // status → 503 busy
            assertEquals("the busy status retried the status lane", "/v1/testnet/agent-claims/status", server.takeRequest().url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `a receipt-held error other than a definitive transfer failure stays grant_pending`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending())
        server.enqueue(
            MockResponse
                .Builder()
                .code(500)
                .body("""{"error":"internal error"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Unknown, result.kind)
            assertEquals("grant_pending", result.reason)
            assertEquals("the receipt survives for reconciliation", receipt, result.receipt)
        } finally {
            server.close()
        }
    }

    @Test
    fun `a receipt-held 502 transfer_failed is the one definitive refusal`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending())
        server.enqueue(
            MockResponse
                .Builder()
                .code(502)
                .body("""{"error":"transfer failed","reason":"transfer_failed"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Refused, result.kind)
            assertEquals("transfer_failed", result.reason)
        } finally {
            server.close()
        }
    }

    @Test
    fun `one pre-origin faucet_busy shed is retried once with the same signed bytes`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("Retry-After", 1)
                .body("""{"error":"faucet is busy","reason":"faucet_busy","queue":"busy"}""")
                .build(),
        )
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            val first = server.takeRequest()
            val second = server.takeRequest()
            assertEquals("the busy retry re-submits the SAME payload", first.body!!.utf8(), second.body!!.utf8())
            assertEquals("/v1/testnet/agent-claims", second.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `a busy shed without Retry-After is never retried in-request`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .body("""{"error":"faucet is busy","reason":"faucet_busy","queue":"busy"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Refused, result.kind)
            assertEquals("faucet_busy", result.reason)
            assertEquals(true, result.queueBusy)
            assertEquals("exactly one POST", 1, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `a malformed 202 pending receipt is Unknown without a receipt`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(202)
                .addHeader("Retry-After", 1)
                .body("""{"status":"pending","success":false,"receipt":"not-a-receipt"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            assertEquals(ClaimOutcomeKind.Unknown, result.kind)
            assertNull(result.receipt)
        } finally {
            server.close()
        }
    }

    @Test
    fun `claimStatus follows a held receipt on the read-only status lane`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending())
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claimStatus(receipt)

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            assertEquals(10L, result.amountFlop)
            val status = server.takeRequest()
            assertEquals("/v1/testnet/agent-claims/status", status.url.encodedPath)
            assertEquals("GET", status.method)
            assertEquals("Bearer $receipt", status.headers["Authorization"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `claimStatus rejects a malformed receipt without any request`() {
        val server = MockWebServer()
        server.start()
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claimStatus("0xdeadbeef")

            assertEquals(ClaimOutcomeKind.Unknown, result.kind)
            assertEquals(0, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `chainInfo parses the asyncClaims flag`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body(
                    """
                    {"network":"testnet","chain":"FLOP Testnet",
                     "genesisHash":"0x918abd58fb16306b30ef3886514cfaebffecb4de43e82b6f8ec4795c43cfd800",
                     "asyncClaims":true,"ss58Format":42,"decimals":18,
                     "tokenSymbol":"FLOP","rpc":"wss://testnet.flop.network"}
                    """.trimIndent(),
                ).build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val info = wired.chainInfo()

            assertEquals(true, info.asyncClaims)
            assertTrue(wired.isTestnetFaucet(info))
        } finally {
            server.close()
        }
    }

    @Test
    fun `limits parses the claim queue and signingHeld blocks`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body(
                    """
                    {"network":"testnet","claimService":{"indexerReady":true},
                     "faucet":{"status":"open","funded":true,"balanceFlop":"71554443","minBalanceFlop":"5000",
                       "dailyCap":{"limitFlop":"55000000","usedFlop":"2246884","remainingFlop":"52753116","nextFreeAt":null},
                       "pendingGrants":191,
                       "agent":{"grantFlop":1,"claimPath":"/v1/testnet/agent-claims","refillFlop":10,"rolling24HourCapFlop":10,
                         "minimumRefillSpendFlop":"0.5","cooldownSeconds":86400,"rolloverRequiresSpend":true,
                         "queue":{"waiting":48,"capacity":2800,"accepting":true},
                         "pools":{"ordinaryStarter":{"limitFlop":"4900000","usedFlop":"683126","remainingFlop":"4216874","nextFreeAt":null}}},
                       "perClient":{"ipGrantsPerDay":3,"ipRangeGrantsPerDay":20,"ipCooldownSeconds":86400}},
                     "signingHeld":false}
                    """.trimIndent(),
                ).build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val snapshot = wired.status()

            assertEquals(48, snapshot.queueWaiting)
            assertEquals(2800, snapshot.queueCapacity)
            assertEquals(true, snapshot.queueAccepting)
            assertEquals(false, snapshot.signingHeld)
            assertEquals("the live grant size is 1 FLOP", 1L, snapshot.grantFlop)
            assertEquals(10L, snapshot.refillFlop)
            assertEquals(191, snapshot.pendingGrants)
            assertEquals("/v1/testnet/agent-claims", snapshot.claimPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `the receipt poll honors the server Retry-After delay`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(pending(retryAfter = 1))
        server.enqueue(granted())
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())
            val started = System.nanoTime()

            wired.claim("5Test", "42", "0x" + "aa".repeat(64), asyncClaims = true)

            val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("expected ≥1 s between the POST and the first status poll, got $waitedMs ms", waitedMs >= 900)
        } finally {
            server.close()
        }
    }
}
