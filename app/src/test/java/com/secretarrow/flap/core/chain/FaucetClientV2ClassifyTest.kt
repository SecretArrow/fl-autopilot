package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.core.net.HttpResponse
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FaucetClientV2.classify] outcome classes: only a JSON payload carrying a
 * definitive server refusal is final — WAF/CDN HTML block pages, empty bodies
 * and unrecognized reasons stay Unknown (retryable, never a wallet cooldown);
 * a JSON null error never fakes a refusal; `Retry-After` accepts delay-seconds,
 * ISO instants and RFC-1123 HTTP-dates; the POST uses the advertised claimPath.
 */
class FaucetClientV2ClassifyTest {
    private val client = FaucetClientV2(FlHttp(), faucetUrl = "https://faucet.example")

    private val txHash = "0x" + "ab".repeat(32)

    @Test
    fun `a well-formed success payload is Granted`() {
        val result =
            client.classify(
                HttpResponse(code = 200, body = """{"success":true,"amount":10,"txHash":"$txHash"}"""),
            )

        assertEquals(ClaimOutcomeKind.Granted, result.kind)
        assertEquals(10L, result.amountFlop)
        assertEquals(txHash, result.txHash)
    }

    @Test
    fun `a JSON null error in a 2xx payload is not classified Refused`() {
        val result =
            client.classify(
                HttpResponse(code = 200, body = """{"success":true,"amount":10,"txHash":"$txHash","error":null}"""),
            )

        assertEquals("a JSON null is an absent field, not an error", ClaimOutcomeKind.Granted, result.kind)
    }

    @Test
    fun `an incomplete 2xx payload with a JSON null error stays Unknown`() {
        val result = client.classify(HttpResponse(code = 200, body = """{"ok":true,"error":null}"""))

        assertEquals(ClaimOutcomeKind.Unknown, result.kind)
    }

    @Test
    fun `a definitive server refusal is Refused`() {
        val result =
            client.classify(
                HttpResponse(code = 429, body = """{"error":"faucet is busy","reason":"faucet_busy"}"""),
            )

        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals("faucet_busy", result.reason)
    }

    @Test
    fun `a plain 4xx client error is Refused - it can never succeed on retry`() {
        val result =
            client.classify(
                HttpResponse(code = 400, body = """{"error":"invalid signature"}"""),
            )

        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals("invalid signature", result.message)
    }

    @Test
    fun `a non-JSON WAF block page is summarized as Refused with its Ray ID`() {
        val result =
            client.classify(
                HttpResponse(
                    code = 403,
                    body = "<html>Request blocked.</html> Ray ID: 8f4a2b1c9e7d6f3a</html>",
                    headers = mapOf("content-type" to "text/html"),
                ),
            )

        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals("Gateway returned an HTML error page (Ray ID 8f4a2b1c9e7d6f3a)", result.message)
        assertEquals("8f4a2b1c9e7d6f3a", result.rayId)
    }

    @Test
    fun `a Cloudflare 429 HTML page keeps its rate-limit summary`() {
        val result =
            client.classify(
                HttpResponse(
                    code = 429,
                    body = "<html>Error 1015 You are being rate limited</html>",
                    headers = mapOf("cf-ray" to "9c8d7e6f5a4b3c2d1e0f"),
                ),
            )

        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals("Cloudflare rate limit (1015) (Ray ID 9c8d7e6f5a4b3c2d1e0f)", result.message)
    }

    @Test
    fun `a 5xx without a definitive reason stays Unknown - never a hard Refused`() {
        val result = client.classify(HttpResponse(code = 502, body = """{"error":"gateway hiccup"}"""))

        assertEquals(ClaimOutcomeKind.Unknown, result.kind)
    }

    @Test
    fun `an empty-body 500 stays Unknown`() {
        val result = client.classify(HttpResponse(code = 500, body = ""))

        assertEquals(ClaimOutcomeKind.Unknown, result.kind)
    }

    @Test
    fun `a captcha gate is RequiresWeb`() {
        val result =
            client.classify(
                HttpResponse(code = 403, body = """{"error":"captcha required","reason":"captcha_required"}"""),
            )

        assertEquals(ClaimOutcomeKind.RequiresWeb, result.kind)
    }

    @Test
    fun `an agent_daily_cap refusal keeps its next-eligible window for the scheduler`() {
        val result =
            client.classify(
                HttpResponse(
                    code = 429,
                    body = """{"error":"agent cap reached","reason":"agent_daily_cap","details":{"nextEligibleAt":"2026-12-09T04:00:00Z"}}""",
                ),
            )

        // A definitive wallet-level refusal (SDK semantics): the same nonce
        // would be refused again, but the server-mandated window survives
        // for the follow-up scheduler.
        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals(Instant.parse("2026-12-09T04:00:00Z").toEpochMilli(), result.nextEligibleAtEpochMs)
    }

    @Test
    fun `an RFC-1123 HTTP-date Retry-After parses to a non-negative delay`() {
        val inTwoMinutes =
            DateTimeFormatter.RFC_1123_DATE_TIME
                .withLocale(Locale.US)
                .format(ZonedDateTime.ofInstant(Instant.now().plusSeconds(120), ZoneOffset.UTC))
        val result =
            client.classify(
                HttpResponse(code = 429, body = """{"error":"slow down"}""", headers = mapOf("retry-after" to inTwoMinutes)),
            )

        val delay = requireNotNull(result.retryAfterSeconds)
        assertTrue("expected about 120 s, got $delay s", delay in 0..180)
    }

    @Test
    fun `a past HTTP-date Retry-After saturates at zero`() {
        val result =
            client.classify(
                HttpResponse(
                    code = 429,
                    body = """{"error":"slow down"}""",
                    headers = mapOf("retry-after" to "Sat, 01 Jan 2000 00:00:00 GMT"),
                ),
            )

        assertEquals(0L, result.retryAfterSeconds)
    }

    @Test
    fun `delay-seconds and ISO instant Retry-After still parse`() {
        val seconds = client.classify(HttpResponse(code = 429, body = "{}", headers = mapOf("retry-after" to "90")))
        assertEquals(90L, seconds.retryAfterSeconds)

        val iso =
            client.classify(
                HttpResponse(
                    code = 429,
                    body = "{}",
                    headers = mapOf("retry-after" to Instant.now().plusSeconds(90).toString()),
                ),
            )
        val delay = requireNotNull(iso.retryAfterSeconds)
        assertTrue("expected about 90 s, got $delay s", delay in 85..95)
    }

    @Test
    fun `a missing or unparsable Retry-After yields null`() {
        val missing = client.classify(HttpResponse(code = 429, body = "{}"))
        val garbage = client.classify(HttpResponse(code = 429, body = "{}", headers = mapOf("retry-after" to "not-a-date")))

        assertNull(missing.retryAfterSeconds)
        assertNull(garbage.retryAfterSeconds)
    }

    @Test
    fun `the body retryAfterSeconds is honored when the header is missing`() {
        // The live 2026-12-25 503 always carried BOTH; a future release may
        // drop the header — the body field is equally protocol-stable.
        val result =
            client.classify(
                HttpResponse(code = 503, body = """{"reason":"faucet_busy","queue":"busy","retryAfterSeconds":26}"""),
            )

        assertEquals(ClaimOutcomeKind.Refused, result.kind)
        assertEquals(26L, result.retryAfterSeconds)
    }

    @Test
    fun `the Retry-After header wins over the body field`() {
        val result =
            client.classify(
                HttpResponse(
                    code = 503,
                    body = """{"reason":"faucet_busy","queue":"busy","retryAfterSeconds":22}""",
                    headers = mapOf("retry-after" to "40"),
                ),
            )

        assertEquals(40L, result.retryAfterSeconds)
    }

    @Test
    fun `the claim POST uses the advertised claimPath when provided`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"success":true,"amount":1,"txHash":"$txHash"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim(address = "5Test", nonce = "42", signatureHex = "0x" + "aa".repeat(64), claimPath = "/v2/testnet/agent-claims")

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            assertEquals("the server-advertised route wins", "/v2/testnet/agent-claims", server.takeRequest().url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `the claim POST falls back to the official constant without an advertised path`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"success":true,"amount":1,"txHash":"$txHash"}""")
                .build(),
        )
        try {
            val wired = FaucetClientV2(FlHttp(), faucetUrl = server.url("/").toString())

            val result = wired.claim(address = "5Test", nonce = "42", signatureHex = "0x" + "aa".repeat(64))

            assertEquals(ClaimOutcomeKind.Granted, result.kind)
            assertEquals(FaucetClientV2.AGENT_CLAIM_PATH, server.takeRequest().url.encodedPath)
        } finally {
            server.close()
        }
    }
}
