package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.net.FlHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FLAP SMOOTHING of the multi-node health registry: ONE failed probe must
 * not flip a previously healthy node to offline (the dashboard dot would
 * blink red on any transient timeout). A node goes offline only after
 * OFFLINE_AFTER_PROBE_FAILURES consecutive failed probes — and any success
 * resets the counter, so "rpc off" now means really off, not a blip.
 *
 * The registry pins [RpcNodeRegistry]'s built-in endpoints to an empty list
 * so the candidate pool is ONLY the mock server — no real-network probes,
 * no cross-test interference, and `.single()` is exact.
 */
class RpcNodeRegistrySmoothingTest {
    private fun genesisResponse() =
        MockResponse
            .Builder()
            .code(200)
            .body("""{"jsonrpc":"2.0","id":1,"result":"${FlConstants.D10_GENESIS_HASH}"}""")
            .build()

    private fun healthyRegistry(server: MockWebServer) =
        RpcNodeRegistry(FlHttp(), clock = { 0L }, builtIn = emptyList()).apply {
            setCustomUrls(server.url("/").toString())
        }

    @Test
    fun `a first probe failure keeps a previously healthy node online as degraded`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(genesisResponse()) // initial healthy probe
        try {
            val registry = healthyRegistry(server)
            val before = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue(before.online)

            // Kill the server: the next probe fails ONCE → smoothed.
            server.close()
            val after = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue("one blip must not flip the node offline", after.online)
            assertTrue(after.detail.orEmpty().contains("transient"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a second consecutive probe failure marks the node offline`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(genesisResponse()) // healthy probe
        try {
            val registry = healthyRegistry(server)
            runBlocking(Dispatchers.IO) { registry.refresh() }

            server.close() // two consecutive failures from here
            val first = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue(first.online)

            val second = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertFalse("two consecutive failures = offline", second.online)
            assertFalse(second.detail.orEmpty().contains("transient"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a success resets the failure counter on the same endpoint`() {
        val server = MockWebServer()
        server.start()
        try {
            val registry = healthyRegistry(server)
            server.enqueue(genesisResponse()) // healthy
            runBlocking(Dispatchers.IO) { registry.refresh() }

            // Failure 1 → degraded but still online.
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(502)
                    .body("bad gateway")
                    .build(),
            )
            val degraded = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue(degraded.online)
            assertTrue(degraded.detail.orEmpty().contains("transient"))

            // Success resets the counter.
            server.enqueue(genesisResponse())
            val recovered = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue(recovered.online)
            assertEquals(null, recovered.detail)

            // The NEXT single failure is smoothed again (counter was reset).
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(502)
                    .body("bad gateway")
                    .build(),
            )
            val blipAgain = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue(blipAgain.online)
            assertTrue(blipAgain.detail.orEmpty().contains("transient"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a never-probed node that fails its first probe is offline immediately`() {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/").toString()
        dead.close() // never answered anything

        val registry = RpcNodeRegistry(FlHttp(), clock = { 0L }, builtIn = emptyList()).apply { setCustomUrls(deadUrl) }
        val health = runBlocking(Dispatchers.IO) { registry.refresh().single() }
        assertFalse("no evidence of health → no smoothing benefit", health.online)
    }

    /**
     * Live-regression guard (2026-12-20): the testnet RPC front started
     * answering -32601 "Method not found" for the legacy `state_getBlockHash`
     * alias, which took every node's health probe offline while the chain was
     * perfectly healthy. genesisHash() must lead with the standard
     * `chain_getBlockHash` AND fall back to the legacy alias when a proxy
     * rejects the standard one — either shape probes online.
     *
     * This mock serves ONLY the legacy alias (standard rejected first, legacy
     * answered second) — the inverse of the live front, so both directions of
     * the method-portability fix stay pinned.
     */
    @Test
    fun `a node that only serves the legacy hash alias still probes online`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""")
                .build(),
        )
        server.enqueue(genesisResponse())
        try {
            val registry = healthyRegistry(server)
            val health = runBlocking(Dispatchers.IO) { registry.refresh().single() }
            assertTrue("a -32601 on the standard method must fall back to the legacy alias", health.online)
            assertEquals(null, health.detail)
        } finally {
            server.close()
        }
    }
}
