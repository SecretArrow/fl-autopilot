package com.secretarrow.flap.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.secretarrow.flap.automation.AutomationJson
import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.EndpointHealth
import com.secretarrow.flap.automation.model.NetworkHealth
import com.secretarrow.flap.core.ChainClients
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.chain.RpcNodeRegistry
import com.secretarrow.flap.core.chain.SubstrateRpc
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.NetworkHealthDao
import com.secretarrow.flap.core.data.db.NetworkHealthEntity
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * Probes the endpoints the app depends on — the FLOP RPC nodes (ALL
 * candidates of the [RpcNodeRegistry], probed in parallel with auto-selection
 * of the fastest healthy node), the faucet and the flopmesh indexer — and
 * persists a [NetworkHealth] snapshot.
 *
 * DUPLICATE-PAYMENT PREVENTION (indirect but essential): the genesis hash is
 * verified against [FlConstants.D10_GENESIS_HASH] on every probe. A mismatch
 * marks the RPC offline with "genesis mismatch — wrong network?", which makes
 * [NetworkMonitor.deferReason] non-null and keeps every engine that consults
 * the monitor from signing ANYTHING against the wrong network — the class of
 * failure where a payment "reappears" and gets re-submitted.
 *
 * MULTI-NODE AUTO-SELECT: the faucet probe also feeds the faucet-advertised
 * RPC endpoint into the registry, and the RPC probe refreshes the health of
 * every candidate so the next client build starts from the best node.
 *
 * Engines consult [NetworkMonitor] themselves at the top of `execute()`
 * (returning `Skipped("network offline")`); the SchedulerEngine does NOT gate
 * on it centrally — other waves' tasks may adopt the pattern later.
 */
@Singleton
class NetworkCheckTask
    @Inject
    constructor(
        private val clients: ChainClients,
        private val rpcNodes: RpcNodeRegistry,
        private val settingsRepository: SettingsRepository,
        private val networkHealthDao: NetworkHealthDao,
        private val logDao: AutomationLogDao,
        private val monitor: NetworkMonitor,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.NETWORK_CHECK

        /**
         * Last logged health SHAPE ("rpc+faucet+mesh" style signature). At the
         * 10 s cadence a healthy network would otherwise add ~360 near-duplicate
         * rows per hour (only the latency digits differ) and drown the activity
         * feed. A row is written when the shape CHANGES — an endpoint going
         * offline or recovering is the event the user needs to see; the live
         * latencies stay visible on the Dashboard's NetworkStrip at all times.
         */
        @Volatile
        private var lastLoggedShape: String? = null

        /** Compact health signature: which endpoints are online + degradation. */
        private fun shapeOf(health: NetworkHealth): String =
            health.endpoints.joinToString(",") { ep ->
                "${ep.endpoint}:${if (ep.online) (if (ep.detail?.startsWith("transient") == true) "degraded" else "on") else "off"}"
            }

        override suspend fun execute(context: TaskContext): TaskOutcome =
            withContext(ioDispatcher) {
                val nowMs = context.now()
                try {
                    val health = probe(nowMs)
                    persist(health, nowMs)
                    monitor.update(health)
                    val shape = shapeOf(health)
                    if (shape != lastLoggedShape) {
                        lastLoggedShape = shape
                        logDao.insert(
                            AutomationLogEntity(
                                taskId = taskId.name,
                                level = if (health.allOnline) "OK" else "WARN",
                                message = describe(health),
                                atEpochMs = nowMs,
                            ),
                        )
                    }
                    if (!health.rpcOnline && !health.faucetOnline && !health.flopmeshOnline) {
                        TaskOutcome.Error("all endpoints unreachable: ${health.endpoints.joinToString { it.detail ?: it.endpoint }}")
                    } else {
                        // STABLE message (no latencies/head): the scheduler's
                        // consecutive-repeat suppression keeps steady-state runs
                        // out of the activity feed, so the digits stay on the
                        // Dashboard NetworkStrip where they belong.
                        TaskOutcome.Ok(summaryOf(health), mutated = true)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TaskOutcome.Error("network check failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }

        /** Probes all endpoint groups; a failing probe degrades, never aborts. */
        internal suspend fun probe(nowMs: Long): NetworkHealth {
            // RPC: refresh every candidate (parallel probes + genesis verify +
            // latency), auto-select the best node, then read chain + head from it.
            val rpc = probeEndpoint("rpc") { probeRpcNodes() }
            val faucet = probeEndpoint("faucet") { probeFaucet() }
            val mesh = probeEndpoint("flopmesh") { probeFlopmesh() }
            val rpcResult = rpc.result
            val meshResult = mesh.result
            return NetworkHealth(
                rpcOnline = rpc.online,
                faucetOnline = faucet.online,
                flopmeshOnline = mesh.online,
                headBlock = (meshResult?.second ?: rpcResult?.second)?.takeIf { it > 0 },
                chainName = (rpcResult?.third)?.chain,
                genesisHash = rpc.genesis,
                checkedAtEpochMs = nowMs,
                endpoints = listOf(rpc.health, faucet.health, mesh.health),
            )
        }

        /** One probe outcome split into its persisted health row and evidence. */
        private data class Probe(
            val health: EndpointHealth,
            val online: Boolean,
            val genesis: String? = null,
            val result: Triple<Long, Long?, SubstrateChainSnapshot?>? = null,
        )

        private suspend fun probeEndpoint(
            name: String,
            block: suspend () -> Probe,
        ): Probe =
            try {
                block()
            } catch (e: Exception) {
                Probe(
                    health =
                        EndpointHealth(
                            endpoint = name,
                            online = false,
                            latencyMs = null,
                            lastCheckedEpochMs = 0,
                            detail = e.message ?: e.javaClass.simpleName,
                        ),
                    online = false,
                )
            }

        private data class SubstrateChainSnapshot(
            val chain: String,
            val genesis: String,
        )

        /**
         * MULTI-NODE RPC probe: refreshes the health of EVERY candidate in
         * parallel (genesis-verified), auto-selects the fastest healthy node
         * and reads chain identity + head from it. The task stays online as
         * long as at least one node answers with the right genesis.
         */
        private suspend fun probeRpcNodes(): Probe {
            // Feed user-configured custom endpoints into the registry first so
            // they are part of this probe (and every later auto-selection).
            val custom =
                runCatching { settingsRepository.settings.first().customRpcUrl }.getOrNull()
            rpcNodes.setCustomUrls(custom)
            val nodes = rpcNodes.refresh()
            val online = nodes.filter { it.online }
            val best =
                online.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
                    ?: return Probe(
                        health =
                            EndpointHealth(
                                endpoint = "rpc",
                                online = false,
                                latencyMs = null,
                                lastCheckedEpochMs = 0,
                                detail = "no RPC node online (${nodes.size} candidates probed)",
                            ),
                        online = false,
                    )
            val bestRpc = SubstrateRpc(http = clients.http, rpcUrl = best.url)
            val chainInfo = bestRpc.chainInfo()
            val head = runCatching { bestRpc.headBlock() }.getOrNull()
            return Probe(
                health =
                    EndpointHealth(
                        endpoint = "rpc",
                        online = true,
                        latencyMs = best.latencyMs,
                        lastCheckedEpochMs = 0,
                        detail = "auto-selected ${best.url} (${online.size}/${nodes.size} nodes online)",
                    ),
                online = true,
                genesis = FlConstants.D10_GENESIS_HASH,
                result = Triple(best.latencyMs ?: 0, head, SubstrateChainSnapshot(chainInfo.chain, FlConstants.D10_GENESIS_HASH)),
            )
        }

        /** Faucet probe: GET {FAUCET_URL}/chain — HTTP 200 = online; also adopts
         * the faucet-advertised RPC endpoint into the multi-node registry. */
        private fun probeFaucet(): Probe {
            val start = System.nanoTime()
            val body = clients.http.getText("${FlConstants.FAUCET_URL}/chain")
            RpcNodeRegistry.rpcFromFaucetChainJson(body)?.let { rpcNodes.adoptDiscoveredRpc(it) }
            val latencyMs = (System.nanoTime() - start) / NANOS_PER_MS
            return Probe(
                health = EndpointHealth(endpoint = "faucet", online = true, latencyMs = latencyMs, lastCheckedEpochMs = 0),
                online = true,
            )
        }

        /** Flopmesh probe: GET {FLOPMESH_URL}/live — parse the head number. */
        private fun probeFlopmesh(): Probe {
            val start = System.nanoTime()
            val live = clients.flopmesh.live()
            val latencyMs = (System.nanoTime() - start) / NANOS_PER_MS
            return Probe(
                health =
                    EndpointHealth(
                        endpoint = "flopmesh",
                        online = true,
                        latencyMs = latencyMs,
                        lastCheckedEpochMs = 0,
                        detail = "head ${live.head}",
                    ),
                online = true,
                result = Triple(latencyMs, live.head, null),
            )
        }

        private suspend fun persist(
            health: NetworkHealth,
            nowMs: Long,
        ) {
            networkHealthDao.insert(
                NetworkHealthEntity(
                    json = AutomationJson.json.encodeToString(health),
                    checkedAtEpochMs = nowMs,
                ),
            )
            networkHealthDao.prune(cutoff = nowMs - HISTORY_RETENTION_MS)
        }

        /** Human summary: "rpc 120ms · faucet 85ms · mesh 200ms · head 12345". */
        internal fun describe(health: NetworkHealth): String {
            val parts =
                health.endpoints.map { ep ->
                    val latency = ep.latencyMs?.let { "${it}ms" } ?: "unreachable"
                    "${ep.endpoint} $latency"
                }
            val head = health.headBlock?.let { " · head $it" } ?: ""
            return "${parts.joinToString(" · ")}$head"
        }

        /**
         * Latency-free, STABLE outcome summary ("all endpoints online" /
         * "degraded — online: faucet, flopmesh") — identical while the health
         * shape is unchanged, so the scheduler's log suppression can drop the
         * repeats. Full evidence (latencies, head, node) stays on the strip.
         */
        private fun summaryOf(health: NetworkHealth): String {
            val online = health.endpoints.filter { it.online }.map { it.endpoint }
            return when {
                health.allOnline -> "all endpoints online"
                online.isEmpty() -> "no endpoints online"
                else -> "degraded — online: ${online.joinToString(", ")}"
            }
        }

        private companion object {
            const val NANOS_PER_MS = 1_000_000L
            const val HISTORY_RETENTION_MS = 100 * 5 * 60 * 1000L
        }
    }

/**
 * Live network health singleton. Hydrated from [NetworkHealthDao.latest()] at
 * init, updated by every [NetworkCheckTask] run, and kept fresh between polls
 * by a [ConnectivityManager.NetworkCallback] (registered once in init with
 * [Context.registerDefaultNetworkCallback]; the manifest holds
 * ACCESS_NETWORK_STATE). The callback is never unregistered: this object is a
 * process-lifetime @Singleton, so unregistering would only happen at process
 * death — documented here instead of pretending a @PreDestroy exists.
 *
 * Engines consult [deferReason] themselves at the top of `execute()` and map a
 * non-null reason to `Skipped(reason)`; the scheduler does NOT centrally gate
 * on this monitor.
 */
@Singleton
class NetworkMonitor
    @Inject
    constructor(
        @ApplicationContext context: Context,
        networkHealthDao: NetworkHealthDao,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : RecoveryNetworkGate {
        private val healthFlow = MutableStateFlow(NetworkHealth())
        private val systemOnlineFlow = MutableStateFlow(true)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** Latest known ecosystem health (all-offline until the first poll). */
        val health: StateFlow<NetworkHealth> = healthFlow.asStateFlow()

        /** True when ANY of rpc/faucet/flopmesh was reachable on the last poll. */
        val isOnline: StateFlow<Boolean> =
            combine(healthFlow, systemOnlineFlow) { health, system ->
                system && (health.rpcOnline || health.faucetOnline || health.flopmeshOnline)
            }.stateIn(scope, SharingStarted.Eagerly, true)

        /** Non-null when an engine should defer: "network offline". */
        override fun deferReason(): String? = if (isOnline.value) null else DEFER_OFFLINE

        init {
            // Hydrate the last persisted snapshot so a fresh process starts with
            // real data instead of an all-offline placeholder.
            kotlinx.coroutines.runBlocking {
                withContext(ioDispatcher) {
                    networkHealthDao
                        .latest()
                        ?.json
                        ?.let { raw ->
                            runCatching { AutomationJson.json.decodeFromString<NetworkHealth>(raw) }
                                .getOrNull()
                        }?.let { healthFlow.value = it }
                }
            }
            // Live reachability signal between polls. ACCESS_NETWORK_STATE is a
            // normal permission declared in the manifest.
            try {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                manager?.registerDefaultNetworkCallback(
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            systemOnlineFlow.value = true
                        }

                        override fun onLost(network: Network) {
                            systemOnlineFlow.value = false
                        }

                        override fun onCapabilitiesChanged(
                            network: Network,
                            networkCapabilities: NetworkCapabilities,
                        ) {
                            systemOnlineFlow.value =
                                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        }
                    },
                )
            } catch (_: Exception) {
                // No ConnectivityManager service (rare OEM shadows): poll-only mode.
            }
        }

        /** Called by [NetworkCheckTask] after every probe. */
        fun update(health: NetworkHealth) {
            healthFlow.value = health
        }

        private companion object {
            const val DEFER_OFFLINE = "network offline"
        }
    }
