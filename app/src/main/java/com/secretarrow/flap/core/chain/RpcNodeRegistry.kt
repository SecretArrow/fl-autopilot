package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.net.FlHttp
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Multi-RPC auto-selection: keeps an ordered candidate pool of FLOP testnet
 * RPC endpoints, health-probes them in parallel and always hands callers a
 * "best first, healthy next, unknown last" list so a single offline node
 * never stops the app.
 *
 * Candidate sources (deduplicated, in order):
 *  1. user-configured custom endpoints (Settings → Network, supports several,
 *     separated by comma / newline / whitespace);
 *  2. the verified built-in endpoint(s);
 *  3. endpoints DISCOVERED at runtime — the faucet advertises its RPC on
 *     `GET /chain` (`rpc` field, often a wss:// URL that also serves HTTP).
 *
 * Health evidence comes from three signals:
 *  - `refresh()` — a parallel `system_chain` + genesis verification probe of
 *    every candidate (lowest-latency healthy node wins auto-selection);
 *  - `reportFailure(url)` — a live call just failed on this endpoint;
 *  - `reportSuccess(url, latency)` — a live call just succeeded.
 *
 * GENESIS BINDING: an endpoint is only ever considered healthy when it
 * reports the D10 testnet genesis hash ([FlConstants.D10_GENESIS_HASH]) — the
 * same wrong-network defence as the network check task.
 */
@Singleton
class RpcNodeRegistry
    @Inject
    constructor(
        private val http: FlHttp,
        private val clock: () -> Long,
        /** Verified built-ins injected so tests can pin the pool hermetically. */
        @com.secretarrow.flap.di.BuiltInRpcEndpoints private val builtIn: List<String> = BUILT_IN,
    ) {
        /** Health snapshot of one candidate endpoint. */
        data class NodeHealth(
            val url: String,
            val online: Boolean,
            val latencyMs: Long? = null,
            val lastCheckedEpochMs: Long = 0,
            val detail: String? = null,
        )

        @Volatile
        private var customUrls: List<String> = emptyList()

        @Volatile
        private var discoveredUrls: List<String> = emptyList()

        /** Last known health per endpoint (absent = never probed). */
        private val healthMap = ConcurrentHashMap<String, NodeHealth>()

        /** Consecutive PROBE failures per endpoint — a single blip must not flap the dashboard. */
        private val probeFailures = ConcurrentHashMap<String, Int>()

        /** The auto-selected endpoint (lowest-latency healthy node of the last refresh). */
        @Volatile
        private var bestUrl: String? = null

        // ------------------------------------------------------------------
        // Candidate pool
        // ------------------------------------------------------------------

        /** Replaces the user-configured custom endpoints (parsed, trimmed, deduped). */
        fun setCustomUrls(raw: String?) {
            customUrls = parseEndpoints(raw)
        }

        /** Adopts an endpoint discovered at runtime (e.g. the faucet /chain `rpc` field). */
        fun adoptDiscoveredRpc(rawUrl: String?) {
            val url = normalizeEndpoint(rawUrl) ?: return
            if (url in candidates()) return
            discoveredUrls = (discoveredUrls + url).distinct()
        }

        /** The current candidate list: custom first, built-ins, discovered last. */
        fun candidates(): List<String> =
            (customUrls + builtIn + discoveredUrls)
                .mapNotNull(::normalizeEndpoint)
                .distinct()

        // ------------------------------------------------------------------
        // Selection
        // ------------------------------------------------------------------

        /**
         * Ordered URL list for a failover client: the auto-selected best
         * endpoint first, then remaining healthy nodes by latency, then
         * never-probed candidates, offline nodes last.
         */
        fun orderedForFailover(): List<String> {
            val all = candidates()
            if (all.isEmpty()) return emptyList()
            val byLatency =
                all
                    .mapNotNull { url -> healthMap[url]?.let { url to it } }
                    .filter { it.second.online && it.second.latencyMs != null }
                    .sortedBy { it.second.latencyMs!! }
                    .map { it.first }
            val unknown = all.filter { url -> healthMap[url] == null }
            val offline = all.filter { url -> healthMap[url]?.online == false }
            val ordered = (byLatency + unknown + offline).distinct()
            val pinned = bestUrl?.takeIf { it in ordered } ?: return ordered
            return (listOf(pinned) + ordered.filterNot { it == pinned }).distinct()
        }

        /** The endpoint a new client should start from (best-known or first candidate). */
        fun current(): String = orderedForFailover().firstOrNull() ?: FlConstants.FLOP_RPC

        /** Read-only health snapshot (for diagnostics / tests). */
        fun snapshot(): List<NodeHealth> = candidates().map { healthMap[it] ?: NodeHealth(url = it, online = false, lastCheckedEpochMs = 0) }

        // ------------------------------------------------------------------
        // Runtime signals
        // ------------------------------------------------------------------

        /** A live call failed on [url] — mark it offline until the next refresh. */
        fun reportFailure(
            url: String,
            error: String,
        ) {
            val normalized = normalizeEndpoint(url) ?: return
            val previous = healthMap[normalized]
            if (previous?.online == false) return
            healthMap[normalized] = NodeHealth(url = normalized, online = false, lastCheckedEpochMs = clock(), detail = error)
        }

        /** A live call succeeded on [url] with [latencyMs] — keep it online. */
        fun reportSuccess(
            url: String,
            latencyMs: Long,
        ) {
            val normalized = normalizeEndpoint(url) ?: return
            probeFailures[normalized] = 0
            healthMap[normalized] = NodeHealth(url = normalized, online = true, latencyMs = latencyMs, lastCheckedEpochMs = clock())
        }

        /**
         * Probes EVERY candidate in parallel (system_chain + genesis hash
         * verification + latency), updates the health map and auto-selects
         * the fastest healthy node. Returns the fresh snapshot.
         *
         * FLAP SMOOTHING: one failed probe no longer flips a previously
         * healthy node to offline — the dashboard dot would blink red for a
         * full 10 s interval on any transient timeout. A node goes offline
         * only after [OFFLINE_AFTER_PROBE_FAILURES] consecutive failed
         * probes; the first failure keeps it online with a "transient"
         * detail so the UI can show "degraded, retrying" instead.
         */
        suspend fun refresh(): List<NodeHealth> =
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                val urls = candidates()
                if (urls.isEmpty()) return@withContext emptyList()
                coroutineScope {
                    urls
                        .map { url -> async { url to probe(url) } }
                        .awaitAll()
                }.forEach { (url, health) ->
                    healthMap[url] = health
                }
                bestUrl =
                    healthMap.values
                        .filter { it.online }
                        .minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
                        ?.url
                snapshot()
            }

        /** One candidate probe: system_chain + genesis verification + latency. */
        private fun probe(url: String): NodeHealth {
            val started = System.nanoTime()
            return try {
                val rpc = SubstrateRpc(http, url)
                val genesis = rpc.genesisHash()
                val latencyMs = (System.nanoTime() - started) / 1_000_000L
                val genesisOk = genesis.equals(FlConstants.D10_GENESIS_HASH, ignoreCase = true)
                if (genesisOk) probeFailures[url] = 0
                NodeHealth(
                    url = url,
                    online = genesisOk,
                    latencyMs = if (genesisOk) latencyMs else null,
                    lastCheckedEpochMs = clock(),
                    detail = if (genesisOk) null else "genesis mismatch — wrong network?",
                )
            } catch (e: Exception) {
                // A probe must NEVER kill the whole refresh(): transport
                // failures (IOException), HTTP/JSON errors
                // (RpcEndpointException) AND JSON-RPC protocol answers
                // (IllegalStateException — e.g. a proxy answering "method not
                // found") all mean the same thing here: this node is not
                // usable right now. Count it, smooth it, carry on with the
                // other nodes.
                val failures = (probeFailures[url] ?: 0) + 1
                probeFailures[url] = failures
                val wasOnline = healthMap[url]?.online == true
                val smoothed = wasOnline && failures < OFFLINE_AFTER_PROBE_FAILURES
                NodeHealth(
                    url = url,
                    online = smoothed,
                    latencyMs = healthMap[url]?.latencyMs?.takeIf { smoothed },
                    lastCheckedEpochMs = clock(),
                    detail =
                        if (smoothed) {
                            "transient failure $failures/$OFFLINE_AFTER_PROBE_FAILURES — retrying in seconds"
                        } else {
                            e.message ?: "unreachable"
                        },
                )
            }
        }

        companion object {
            /** Verified built-in FLOP testnet RPC endpoints. */
            val BUILT_IN: List<String> = listOf(FlConstants.FLOP_RPC)

            /** Consecutive failed probes before a previously healthy node is called offline. */
            const val OFFLINE_AFTER_PROBE_FAILURES = 2

            /**
             * Parses user endpoint input (comma / semicolon / newline /
             * whitespace separated) into normalized URLs.
             */
            fun parseEndpoints(raw: String?): List<String> =
                raw
                    ?.split(',', ';', '\n', '\r', ' ', '\t')
                    ?.mapNotNull(::normalizeEndpoint)
                    ?.distinct()
                    .orEmpty()

            /** Normalizes one endpoint: trims, converts wss→https, ws→http. */
            fun normalizeEndpoint(raw: String?): String? {
                val trimmed = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
                return when {
                    trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.removePrefix("wss://").removePrefix("WSS://")
                    trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.removePrefix("ws://").removePrefix("WS://")
                    trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                    else -> "https://$trimmed"
                }
            }

            /** Extracts the advertised RPC URL from a faucet `GET /chain` payload. */
            fun rpcFromFaucetChainJson(body: String): String? =
                runCatching {
                    Json
                        .parseToJsonElement(body)
                        .jsonObject["rpc"]
                        ?.toString()
                        ?.trim('"')
                }.getOrNull()
        }
    }
