package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.net.FlHttp
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Substrate RPC tests: live-validated storage fixtures + wire behavior over a mock server. */
class SubstrateRpcTest {
    private val faucetPub =
        com.secretarrow.flap.core.crypto.Hex
            .decode("18098fdc62cf4e1b65ec830307180bad84e10561e853183f9d48c24c088da625")

    /** Live System.Account storage key for the faucet signer (block ~981k). */
    private val storageKeyFixture =
        "26aa394eea5630e07c48ae0c9558cef7" +
            "b99d880ec681799c0cf30e8886371da9" +
            "1c8b50ff941008b0d046b07c7ab62379" +
            "18098fdc62cf4e1b65ec830307180bad84e10561e853183f9d48c24c088da625"

    /** Live System.Account value: nonce=119948, providers=1, free=0x00003EC9F4BA739BB8A2F14B8D. */
    private val storageValueFixture =
        "8cd401000000000001000000000000008d4bf1a2b89b73baf4c93e0000000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000000000000000000000"

    @Test
    fun `builds the live-validated storage key`() {
        val rpc = SubstrateRpc(FlHttp())
        val key = rpc.systemAccountStorageKey(faucetPub)
        assertEquals(80, key.size)
        assertEquals(
            storageKeyFixture,
            com.secretarrow.flap.core.crypto.Hex
                .encode(key),
        )
    }

    @Test
    fun `decodes the live-validated 80-byte storage value`() {
        val rpc = SubstrateRpc(FlHttp())
        val data =
            rpc.decodeAccountValue(
                com.secretarrow.flap.core.crypto.Hex
                    .decode(storageValueFixture),
            )
        assertEquals(119948, data.nonce)
        assertEquals(0, data.consumers)
        assertEquals(1, data.providers)
        assertEquals(0, data.sufficients)
        assertEquals("75907110.919971", planckToFlopString(data.free))
        assertEquals(0, data.reserved.signum())
        assertEquals(0, data.miscFrozen.signum())
        assertEquals(0, data.feeFrozen.signum())
    }

    @Test
    fun `rejects short storage values`() {
        val rpc = SubstrateRpc(FlHttp())
        assertThrows(IllegalArgumentException::class.java) {
            rpc.decodeAccountValue(ByteArray(79))
        }
        assertThrows(IllegalArgumentException::class.java) {
            rpc.decodeAccountValue(ByteArray(0))
        }
    }

    @Test
    fun `getBalance maps the full RPC path end to end`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"jsonrpc":"2.0","id":1,"result":"0x$storageValueFixture"}""")
                .build(),
        )
        try {
            val rpc = SubstrateRpc(FlHttp(), server.url("/").toString())
            val info = rpc.getBalance("5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw")
            assertEquals("75907110.919971", info.freeFlop)
            assertEquals("0", info.reservedFlop)
            assertEquals(119948, info.nonce)
            assertEquals("75907110919971123336661901", info.freePlanck)
            // The request body is a JSON-RPC 2.0 envelope with a 0x storage key.
            val recorded = server.takeRequest()
            val body = recorded.body?.utf8().orEmpty()
            assertTrue(body.contains("\"method\":\"state_getStorage\""))
            assertTrue(body.contains(storageKeyFixture))
        } finally {
            server.close()
        }
    }

    @Test
    fun `chainInfo handles scalar and array system_properties`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"result":"FLOP Testnet"}""")
                .build(),
        )
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"result":{"ss58Format":42,"tokenSymbol":["FLOP"],"tokenDecimals":[18]}}""")
                .build(),
        )
        try {
            val rpc = SubstrateRpc(FlHttp(), server.url("/").toString())
            val info = rpc.chainInfo()
            assertEquals("FLOP Testnet", info.chain)
            assertEquals(42, info.ss58Format)
            assertEquals("FLOP", info.tokenSymbol)
            assertEquals(18, info.tokenDecimals)
        } finally {
            server.close()
        }
    }

    @Test
    fun `RPC errors and absent storage surface correctly`() {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"error":{"code":1,"message":"boom"}}""")
                .build(),
        )
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"result":null}""")
                .build(),
        )
        try {
            val rpc = SubstrateRpc(FlHttp(), server.url("/").toString())
            val error =
                assertThrows(IllegalStateException::class.java) {
                    rpc.chainInfo()
                }
            assertTrue(error.message.orEmpty().contains("RPC system_chain failed"))
            // Absent storage (null result) reads as a zero balance.
            val zero = rpc.getBalance("5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY")
            assertEquals("0", zero.freeFlop)
            assertEquals(0, zero.nonce)
        } finally {
            server.close()
        }
    }
}
