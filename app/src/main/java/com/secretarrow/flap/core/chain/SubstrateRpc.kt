package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.crypto.Blake2b
import com.secretarrow.flap.core.crypto.Hex
import com.secretarrow.flap.core.crypto.Ss58
import com.secretarrow.flap.core.crypto.XxHash64
import com.secretarrow.flap.core.net.FlHttp
import java.math.BigInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * A node-level transport/HTTP failure the RPC failover layer reacts to: the
 * endpoint did NOT answer a usable JSON-RPC frame, so the next candidate node
 * is tried. JSON-RPC protocol errors (a method-level `error` object) and
 * caller-side validation problems (bad address, bad hex) are NOT transport
 * failures — the node answered, another node would answer the same.
 */
internal class RpcEndpointException(
    message: String,
) : java.io.IOException(message)

/**
 * Substrate JSON-RPC client for the FLOP testnet (port of core/src/rpc.rs).
 *
 * System.Account storage (validated against three live accounts, 2026-12-07):
 * - key = `twox128("System") ++ twox128("Account") ++ blake2_128(pubkey) ++ pubkey`
 *   (Twox128 prefix + **Blake2_128Concat** map hasher — NOT the 32-byte hashed key)
 * - value = 80 bytes fixed-width little-endian, NO compact encoding:
 *   `nonce u32 @0 | consumers u32 @4 | providers u32 @8 | sufficients u32 @12 |
 *    free u128 @16 | reserved u128 @32 | miscFrozen u128 @48 | feeFrozen u128 @64`
 *
 * MULTI-NODE FAILOVER: the client is constructed with an ordered candidate
 * list — [rpcUrl] first, then [failoverUrls]. A transport failure (connect /
 * read timeout, DNS, TLS, non-2xx HTTP, unparseable JSON) on one endpoint
 * transparently retries the SAME JSON-RPC call on the next candidate and
 * pins the winner for subsequent calls, so a single offline node never
 * degrades the app. [onEndpointFailure] / [onEndpointRecovered] report the
 * transitions to the [RpcNodeRegistry] for auto-selection.
 */
class SubstrateRpc(
    private val http: FlHttp,
    private val rpcUrl: String = FlConstants.FLOP_RPC,
    private val failoverUrls: List<String> = emptyList(),
    private val onEndpointFailure: ((url: String, error: String) -> Unit)? = null,
    private val onEndpointRecovered: ((url: String, latencyMs: Long) -> Unit)? = null,
) {
    /** The endpoint that answered the last successful call (starts as [rpcUrl]). */
    @Volatile
    private var activeUrl: String = rpcUrl

    /** On-chain balance of one address (decimal strings to avoid float loss). */
    data class AccountInfo(
        val address: String,
        val freeFlop: String,
        val reservedFlop: String,
        val freePlanck: String,
        val nonce: Long,
    )

    /** Fixed-width System.Account value (little-endian, no compact encoding). */
    data class AccountData(
        val nonce: Long,
        val consumers: Long,
        val providers: Long,
        val sufficients: Long,
        val free: BigInteger,
        val reserved: BigInteger,
        val miscFrozen: BigInteger,
        val feeFrozen: BigInteger,
    )

    /** Chain metadata reported by system_chain + system_properties. */
    data class ChainInfo(
        val chain: String,
        val ss58Format: Long,
        val tokenSymbol: String,
        val tokenDecimals: Long,
    )

    /** blake2b with a 16-byte digest (Substrate `Blake2_128` hasher). */
    private fun blake2128(data: ByteArray): ByteArray = Blake2b.digest(data, 16)

    /** System.Account storage key for a 32-byte public key (Blake2_128Concat). */
    fun systemAccountStorageKey(publicKey: ByteArray): ByteArray {
        require(publicKey.size == 32) { "public key must be 32 bytes" }
        val key = ByteArray(80)
        XxHash64.twox128("System".toByteArray(Charsets.UTF_8)).copyInto(key, 0)
        XxHash64.twox128("Account".toByteArray(Charsets.UTF_8)).copyInto(key, 16)
        blake2128(publicKey).copyInto(key, 32)
        publicKey.copyInto(key, 48)
        return key
    }

    /** Decodes an 80-byte fixed-width System.Account value (little-endian). */
    fun decodeAccountValue(bytes: ByteArray): AccountData {
        require(bytes.size >= 80) {
            "System.Account value must be at least 80 bytes, got ${bytes.size}"
        }
        return AccountData(
            nonce = leU32(bytes, 0),
            consumers = leU32(bytes, 4),
            providers = leU32(bytes, 8),
            sufficients = leU32(bytes, 12),
            free = leU128(bytes, 16),
            reserved = leU128(bytes, 32),
            miscFrozen = leU128(bytes, 48),
            feeFrozen = leU128(bytes, 64),
        )
    }

    /**
     * Reads System.Account via state_getStorage (Blake2_128Concat key,
     * fixed-width decode). An account with no on-chain state reads as zero.
     */
    fun getBalance(address: String): AccountInfo {
        val (_, publicKey) = Ss58.decode(address)
        val key = systemAccountStorageKey(publicKey)
        val result = rpcCall("state_getStorage", buildParams(listOf("0x" + Hex.encode(key))))
        val data =
            when {
                result is kotlinx.serialization.json.JsonNull ->
                    AccountData(0, 0, 0, 0, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO)
                else ->
                    when (val primitive = (result as? kotlinx.serialization.json.JsonPrimitive)) {
                        null -> error("storage result was not a hex string")
                        else -> {
                            val hexValue = primitive.content.removePrefix("0x")
                            val bytes =
                                try {
                                    Hex.decode(hexValue)
                                } catch (e: IllegalArgumentException) {
                                    error("invalid storage value hex: ${e.message}")
                                }
                            decodeAccountValue(bytes)
                        }
                    }
            }
        return AccountInfo(
            address = address,
            freeFlop = planckToFlopString(data.free),
            reservedFlop = planckToFlopString(data.reserved),
            freePlanck = data.free.toString(),
            nonce = data.nonce,
        )
    }

    /** Runtime version — gates the CheckMetadataHash signing mode (spec >= 1014056). */
    data class RuntimeInfo(
        val specVersion: Int,
        val transactionVersion: Int,
    )

    /** Chain metadata (name, ss58 format, symbol, decimals). */
    fun chainInfo(): ChainInfo {
        val chain =
            (rpcCall("system_chain", emptyParams()) as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: "unknown"
        val props = rpcCall("system_properties", emptyParams()) as? JsonObject
        return ChainInfo(
            chain = chain,
            ss58Format = props.firstLong("ss58Format") ?: FlConstants.FLOP_SS58_FORMAT.toLong(),
            tokenSymbol = props.firstString("tokenSymbol") ?: FlConstants.TOKEN_SYMBOL,
            tokenDecimals = props.firstLong("tokenDecimals") ?: FlConstants.FLOP_DECIMALS.toLong(),
        )
    }

    /**
     * state_getRuntimeVersion → (specVersion, transactionVersion). The signing
     * mode of every extrinsic depends on the spec version: runtime >= 1014056
     * requires the CheckMetadataHash signed extension (mode byte 0x00 in the
     * extra and an empty 0x00 additionalSigned at the payload end).
     */
    fun runtimeInfo(): RuntimeInfo {
        val result = rpcCall("state_getRuntimeVersion", emptyParams())
        val obj = result as? JsonObject ?: error("runtime version result was not an object")
        val spec = obj.firstLong("specVersion")?.toInt() ?: error("specVersion missing")
        val txv = obj.firstLong("transactionVersion")?.toInt() ?: 0
        return RuntimeInfo(specVersion = spec, transactionVersion = txv)
    }

    /**
     * The chain genesis hash: `chain_getBlockHash(0)`. Doubles as the network
     * identity check — must equal [FlConstants.D10_GENESIS_HASH] on the FLOP
     * testnet before anything is signed against this RPC endpoint.
     *
     * METHOD PORTABILITY (live regression, 2026-12-20): the testnet RPC front
     * started rejecting the legacy `state_getBlockHash` alias with -32601
     * "Method not found", which took EVERY health probe — and with it the
     * whole dashboard — offline while the node was perfectly healthy. The
     * standard `chain_getBlockHash` answers on every Substrate node and is
     * tried FIRST; the legacy alias is kept as a fallback for custom
     * endpoints behind older proxies that whitelist only the state_ form.
     */
    fun genesisHash(): String {
        val result =
            try {
                rpcCall("chain_getBlockHash", buildParams(listOf("0")))
            } catch (_: IllegalStateException) {
                // JSON-RPC protocol answer (e.g. a proxy's "method not
                // found") — the node answered, so retry once through the
                // legacy alias before declaring this endpoint unusable.
                rpcCall("state_getBlockHash", buildParams(listOf("0")))
            }
        return (result as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?: error("block hash result was not a string")
    }

    /** The latest finalized head block number (0 when the chain reports none). */
    fun headBlock(): Long {
        val hash = rpcCall("chain_getFinalizedHead", emptyParams())
        val hashStr = (hash as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return 0
        val header = rpcCall("chain_getHeader", buildParams(listOf(hashStr)))
        return (header as? JsonObject)?.firstLong("number") ?: 0
    }

    /**
     * The account's next transaction index (system_accountNextIndex) — the
     * authoritative nonce for signing, resilient to pending extrinsics.
     */
    fun nextIndex(address: String): Long {
        val result = rpcCall("system_accountNextIndex", buildParams(listOf(address)))
        return (result as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
            ?: error("accountNextIndex result was not a number")
    }

    /**
     * Submits one signed extrinsic (author_submitExtrinsic) and returns its
     * hash. The hex must be the compact length-prefixed form (see
     * [TransferEngine.extrinsicSubmitHex]) — required since runtime 1014057.
     */
    fun submitExtrinsic(extrinsicHex: String): String {
        val result = rpcCall("author_submitExtrinsic", buildParams(listOf(extrinsicHex)))
        return (result as? kotlinx.serialization.json.JsonPrimitive)?.content
            ?: error("submitExtrinsic result was not a string")
    }

    /**
     * Reads one raw storage item via `state_getStorage` and returns its hex
     * payload (without the 0x prefix removed — full hex including 0x); null
     * when the item is absent. Generic escape hatch for pallet map reads
     * (e.g. the farm capacity oracle); decoding is the caller's job.
     */
    fun getStorage(storageKeyHex: String): String? {
        val result = rpcCall("state_getStorage", buildParams(listOf(storageKeyHex)))
        return when {
            result is kotlinx.serialization.json.JsonNull -> null
            result is kotlinx.serialization.json.JsonPrimitive -> result.content
            else -> error("storage result was not a hex string")
        }
    }

    /**
     * POSTs one JSON-RPC method against the active endpoint (the HTTP layer
     * retries once on transport errors), transparently failing over to the
     * next candidate node when the endpoint itself is unreachable/unhealthy.
     */
    private fun rpcCall(
        method: String,
        params: List<kotlinx.serialization.json.JsonElement>,
    ): kotlinx.serialization.json.JsonElement {
        val candidates = (listOf(activeUrl) + failoverUrls).distinct()
        var lastError: RpcEndpointException? = null
        for (url in candidates) {
            try {
                val started = System.nanoTime()
                val result = rpcCallOn(url, method, params)
                onEndpointRecovered?.invoke(url, (System.nanoTime() - started) / 1_000_000L)
                activeUrl = url
                return result
            } catch (e: java.io.IOException) {
                // RpcEndpointException (HTTP/JSON level) AND raw transport
                // failures (DNS/TLS/timeout after FlHttp's own retry) fail
                // over to the next candidate node.
                lastError = RpcEndpointException(e.message ?: "rpc endpoint transport failure")
                onEndpointFailure?.invoke(url, e.message ?: "rpc endpoint failed")
            }
        }
        throw lastError ?: RpcEndpointException("no RPC endpoint answered $method")
    }

    /** One JSON-RPC POST against a specific endpoint; transport/HTTP failures are typed. */
    private fun rpcCallOn(
        url: String,
        method: String,
        params: List<kotlinx.serialization.json.JsonElement>,
    ): kotlinx.serialization.json.JsonElement {
        val body =
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", method)
                putJsonArray("params") { params.forEach { add(it) } }
            }
        val response = http.postJson(url, Json.encodeToString(JsonObject.serializer(), body))
        if (!response.isSuccessful) {
            throw RpcEndpointException("RPC $method on $url returned HTTP ${response.code}: ${response.body.take(60)}")
        }
        val json =
            try {
                Json.parseToJsonElement(response.body) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: throw RpcEndpointException(
                "RPC $method on $url returned invalid JSON (HTTP ${response.code}, body: ${response.body.take(60)})",
            )
        val error = json["error"]
        if (error != null && error !is kotlinx.serialization.json.JsonNull) {
            error("RPC $method failed: $error")
        }
        return json["result"] ?: kotlinx.serialization.json.JsonNull
    }

    internal companion object {
        fun leU32(
            bytes: ByteArray,
            offset: Int,
        ): Long =
            (bytes[offset].toLong() and 0xFF) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFF) shl 24)

        fun leU128(
            bytes: ByteArray,
            offset: Int,
        ): BigInteger {
            val le = bytes.copyOfRange(offset, offset + 16)
            return BigInteger(1, le.reversedArray())
        }

        fun buildParams(elements: List<String>): List<kotlinx.serialization.json.JsonElement> = elements.map { kotlinx.serialization.json.JsonPrimitive(it) }

        fun emptyParams(): List<kotlinx.serialization.json.JsonElement> = emptyList()
    }
}
