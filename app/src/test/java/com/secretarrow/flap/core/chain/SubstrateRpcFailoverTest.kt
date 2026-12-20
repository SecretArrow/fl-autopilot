package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.net.FlHttp
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Multi-node failover: a dead primary endpoint must never stop the client. */
class SubstrateRpcFailoverTest {
    private fun ok(body: String = """{"result":"FLOP Testnet"}""") =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .build()

    @Test
    fun `genesis probe uses the standard chain_getBlockHash method`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(ok("""{"result":"0x${"00".repeat(32)}"}"""))
        try {
            val rpc = SubstrateRpc(http = FlHttp(), rpcUrl = server.url("/").toString())
            assertEquals("0x" + "00".repeat(32), rpc.genesisHash())
            // Live regression (2026-12-20): the testnet front answers -32601
            // for the legacy state_getBlockHash alias — the probe must lead
            // with the standard method every Substrate node serves.
            val body =
                server
                    .takeRequest()
                    .body
                    ?.utf8()
                    .orEmpty()
            assertTrue(body.contains("\"method\":\"chain_getBlockHash\""))
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `genesis probe falls back to the legacy alias when a proxy rejects the standard method`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""")
                .build(),
        )
        server.enqueue(ok("""{"result":"0x${"00".repeat(32)}"}"""))
        try {
            val rpc = SubstrateRpc(http = FlHttp(), rpcUrl = server.url("/").toString())
            assertEquals("0x" + "00".repeat(32), rpc.genesisHash())
            val first =
                server
                    .takeRequest()
                    .body
                    ?.utf8()
                    .orEmpty()
            val second =
                server
                    .takeRequest()
                    .body
                    ?.utf8()
                    .orEmpty()
            assertTrue(first.contains("\"method\":\"chain_getBlockHash\""))
            assertTrue(second.contains("\"method\":\"state_getBlockHash\""))
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `fails over to the secondary endpoint when the primary returns HTTP errors`() {
        val dead = MockWebServer()
        val alive = MockWebServer()
        dead.start()
        alive.start()
        dead.enqueue(
            MockResponse
                .Builder()
                .code(502)
                .body("bad gateway")
                .build(),
        )
        alive.enqueue(ok("""{"result":"0x${"00".repeat(32)}"}"""))
        try {
            val rpc =
                SubstrateRpc(
                    http = FlHttp(),
                    rpcUrl = dead.url("/").toString(),
                    failoverUrls = listOf(alive.url("/").toString()),
                )
            assertEquals("0x" + "00".repeat(32), rpc.genesisHash())
            // The winning endpoint is pinned for subsequent calls.
            alive.enqueue(ok("""{"result":"0x${"11".repeat(32)}"}"""))
            rpc.genesisHash()
            assertEquals(1, dead.requestCount)
            assertEquals(2, alive.requestCount)
        } finally {
            dead.close()
            alive.close()
        }
    }

    @Test
    fun `fails over when the primary endpoint is unreachable`() {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/").toString()
        dead.close() // nothing listens there anymore

        val alive = MockWebServer()
        alive.start()
        alive.enqueue(ok("""{"result":"0x${"00".repeat(32)}"}"""))
        try {
            val rpc =
                SubstrateRpc(
                    http = FlHttp(),
                    rpcUrl = deadUrl,
                    failoverUrls = listOf(alive.url("/").toString()),
                )
            assertEquals("0x" + "00".repeat(32), rpc.genesisHash())
        } finally {
            alive.close()
        }
    }

    @Test
    fun `reports endpoint failures and recoveries to the registry callbacks`() {
        val dead = MockWebServer()
        val alive = MockWebServer()
        dead.start()
        alive.start()
        dead.enqueue(
            MockResponse
                .Builder()
                .code(500)
                .body("boom")
                .build(),
        )
        alive.enqueue(ok("""{"result":"0x${"00".repeat(32)}"}"""))
        try {
            val failures = mutableListOf<String>()
            val recoveries = mutableListOf<String>()
            val rpc =
                SubstrateRpc(
                    http = FlHttp(),
                    rpcUrl = dead.url("/").toString(),
                    failoverUrls = listOf(alive.url("/").toString()),
                    onEndpointFailure = { url, _ -> failures += url },
                    onEndpointRecovered = { url, _ -> recoveries += url },
                )
            rpc.genesisHash()
            assertEquals(1, failures.size)
            assertEquals(1, recoveries.size)
            assertEquals(alive.url("/").toString(), recoveries.first())
        } finally {
            dead.close()
            alive.close()
        }
    }

    @Test
    fun `a JSON-RPC protocol error does NOT fail over - the node answered`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"Method not found"}}""")
                .build(),
        )
        try {
            val secondary = MockWebServer()
            secondary.start()
            val rpc =
                SubstrateRpc(
                    http = FlHttp(),
                    rpcUrl = server.url("/").toString(),
                    failoverUrls = listOf(secondary.url("/").toString()),
                )
            try {
                rpc.chainInfo()
                throw AssertionError("expected an IllegalStateException")
            } catch (_: IllegalStateException) {
                // protocol error — the endpoint answered, no failover
            }
            assertEquals(1, server.requestCount)
            assertEquals(0, secondary.requestCount)
            secondary.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun `throws honestly when every endpoint is down`() {
        val first = MockWebServer()
        val second = MockWebServer()
        first.start()
        second.start()
        val firstUrl = first.url("/").toString()
        val secondUrl = second.url("/").toString()
        first.close()
        second.close()
        val rpc = SubstrateRpc(http = FlHttp(), rpcUrl = firstUrl, failoverUrls = listOf(secondUrl))
        try {
            rpc.chainInfo()
            throw AssertionError("expected an IOException")
        } catch (_: java.io.IOException) {
            assertTrue(true)
        }
    }
}

/** Registry behaviour: candidate ordering, health signals and parsing. */
class RpcNodeRegistryTest {
    private val registry = RpcNodeRegistry(FlHttp(), clock = { 1_000L })

    @Test
    fun `parses custom endpoints from comma, semicolon and newline input`() {
        assertEquals(
            listOf("https://a.example", "https://b.example", "https://c.example"),
            RpcNodeRegistry.parseEndpoints("https://a.example, https://b.example;\nhttps://c.example"),
        )
    }

    @Test
    fun `converts wss and ws endpoints to http(s) RPC URLs`() {
        assertEquals("https://testnet.flop.network", RpcNodeRegistry.normalizeEndpoint("wss://testnet.flop.network"))
        assertEquals("http://127.0.0.1:9944", RpcNodeRegistry.normalizeEndpoint("ws://127.0.0.1:9944"))
        assertEquals("https://rpc.example", RpcNodeRegistry.normalizeEndpoint("rpc.example"))
        assertEquals(null, RpcNodeRegistry.normalizeEndpoint("   "))
    }

    private val builtin = RpcNodeRegistry.normalizeEndpoint(FlConstants.FLOP_RPC)

    @Test
    fun `candidates are custom first, built-ins next, discovered last, deduplicated`() {
        registry.setCustomUrls("https://custom.example, " + FlConstants.FLOP_RPC)
        registry.adoptDiscoveredRpc("wss://discovered.example")
        registry.adoptDiscoveredRpc(FlConstants.FLOP_RPC) // dedup against built-in
        assertEquals(
            listOf("https://custom.example", builtin, "https://discovered.example"),
            registry.candidates(),
        )
    }

    @Test
    fun `healthy low-latency nodes sort before unknown and offline nodes`() {
        registry.setCustomUrls("https://slow.example, https://fast.example, https://dead.example")
        registry.reportSuccess("https://slow.example", 900)
        registry.reportSuccess("https://fast.example", 100)
        registry.reportFailure("https://dead.example", "connect timeout")
        assertEquals(
            listOf("https://fast.example", "https://slow.example", builtin, "https://dead.example"),
            registry.orderedForFailover(),
        )
    }

    @Test
    fun `current returns the best-known endpoint for a new client`() {
        registry.setCustomUrls("https://a.example, https://b.example")
        registry.reportSuccess("https://a.example", 500)
        registry.reportSuccess("https://b.example", 50)
        assertEquals("https://b.example", registry.current())
    }

    @Test
    fun `runtime failure marks a node offline until it recovers`() {
        registry.setCustomUrls("https://only.example")
        registry.reportSuccess("https://only.example", 10)
        assertTrue(registry.snapshot().first { it.url == "https://only.example" }.online)
        registry.reportFailure("https://only.example", "read timeout")
        assertTrue(!registry.snapshot().first { it.url == "https://only.example" }.online)
        registry.reportSuccess("https://only.example", 12)
        assertTrue(registry.snapshot().first { it.url == "https://only.example" }.online)
    }

    @Test
    fun `extracts the advertised rpc url from a faucet chain payload`() {
        assertEquals(
            "wss://testnet.flop.network",
            RpcNodeRegistry.rpcFromFaucetChainJson("""{"network":"testnet","rpc":"wss://testnet.flop.network"}"""),
        )
        assertEquals(null, RpcNodeRegistry.rpcFromFaucetChainJson("""{"network":"testnet"}"""))
    }
}
