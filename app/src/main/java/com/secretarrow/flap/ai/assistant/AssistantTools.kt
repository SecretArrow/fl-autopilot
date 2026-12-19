package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.MinerDao
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.engine.NetworkMonitor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Tool-registry foundations for the app-wide AI assistant (Wave 3).
 *
 * Every capability the assistant exposes to the model is a [ToolExecutor]
 * with a machine-readable [ToolSpec] (name, parameter table, category,
 * read-only flag). Executors call REAL app dependencies — there is no
 * simulated success anywhere: invalid input maps to [ToolResult.Failure],
 * and every success summary is derived from actual repository/DAO data.
 *
 * WRITE-SAFETY CONTRACT: tools with `readOnly = false` are NEVER executed
 * inline by [AssistantEngine] — they are surfaced to the user as
 * [PendingToolCall] confirmations and only run after an explicit Confirm.
 */

/** One named parameter of a tool, as advertised to the model. */
data class ParamSpec(
    val name: String,
    val type: String,
    val required: Boolean,
    val description: String,
)

/** Full tool description advertised to the model (drives the JSON protocol). */
data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: List<ParamSpec>,
    val category: String,
    val readOnly: Boolean,
) {
    /** Compact one-line form used in the system prompt table. */
    fun signatureLine(): String {
        val params =
            parameters.joinToString(", ") { p ->
                "${p.name}:${p.type}${if (p.required) "" else "?"}"
            }
        return "$name($params) ${if (readOnly) "[ro]" else "[write]"} — $description"
    }
}

/** Result of one tool execution. Data is a compact JSON string when useful. */
sealed class ToolResult {
    data class Success(
        val summary: String,
        val dataJson: String? = null,
    ) : ToolResult()

    data class Failure(
        val reason: String,
    ) : ToolResult()
}

/** Snapshot of the session the tools run in. */
data class AssistantSessionContext(
    val walletAddress: String?,
    val serviceState: String,
    val currentRoute: String?,
    val atEpochMs: Long,
)

/** A single assistant tool. Implementations are @Singleton Hilt classes. */
interface ToolExecutor {
    val spec: ToolSpec

    suspend fun execute(
        params: Map<String, String>,
        context: AssistantSessionContext,
    ): ToolResult
}

/** JSON helper shared by all executors (tolerant, pretty-free). */
internal val AssistantJson: Json =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

/** Renders a [JsonObject] to a string, never throwing. */
internal fun JsonObject.toJsonString(): String = AssistantJson.encodeToString(JsonObject.serializer(), this)

/** Nullable-scalar put helper: JSON null when the value is null. */
internal fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(
    key: String,
    value: Any?,
) {
    when (value) {
        null -> put(key, JsonNull)
        is String -> put(key, value)
        is Boolean -> put(key, value)
        is Int -> put(key, value)
        is Long -> put(key, value)
        is Double -> put(key, value)
        is JsonElement -> put(key, value)
        else -> put(key, value.toString())
    }
}

/** Reads a boolean member of a JsonObject (false when absent). */
internal fun JsonObject.boolMember(key: String): Boolean = (this[key] as? JsonPrimitive)?.content == "true"

// ---------------------------------------------------------------------------
// Seams over hard-to-construct concrete singletons (testability)
// ---------------------------------------------------------------------------

/**
 * Seam over [com.secretarrow.flap.automation.SchedulerEngine] for the
 * assistant tools: the concrete engine needs the full DI graph; tools and
 * their tests depend on this small interface instead.
 */
interface AssistantScheduler {
    suspend fun runNow(taskId: TaskId): TaskOutcome

    suspend fun startAll()

    suspend fun stopAll()

    suspend fun resumeAutoPaused(taskId: TaskId)
}

/** Seam over the autopilot foreground-service controls + static state. */
interface AssistantServiceController {
    fun start()

    fun pause()

    fun resume()

    fun stop()

    /** Current service state as a stable string: RUNNING | PAUSED | STOPPED. */
    val state: String
}

// ---------------------------------------------------------------------------
// Read-only tools
// ---------------------------------------------------------------------------

/**
 * Navigates the app to a whitelisted route. The whitelist is exactly the
 * [NotifDeeplinks] set — the assistant can never invent an arbitrary route.
 * Marked readOnly (it mutates no persisted state) so the engine executes it
 * immediately; the returned [ToolResult.Success.dataJson] carries
 * `{"route": …}` which the ViewModel emits on its navigation event bus.
 */
@Singleton
class NavigateTool
    @Inject
    constructor() : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "navigate",
                description = "Open a screen of the app for the user",
                parameters =
                    listOf(
                        ParamSpec(
                            name = "route",
                            type = "string",
                            required = true,
                            description = "One of: ${ALLOWED_ROUTES.joinToString(", ")}",
                        ),
                    ),
                category = "UI",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val route = params["route"]?.trim().orEmpty()
            if (route.isEmpty()) return ToolResult.Failure("missing required parameter: route")
            if (route !in ALLOWED_ROUTES) {
                return ToolResult.Failure("unknown route '$route'; allowed: ${ALLOWED_ROUTES.joinToString(", ")}")
            }
            return ToolResult.Success(
                summary = "Navigating to $route",
                dataJson = buildJsonObject { put("route", route) }.toJsonString(),
            )
        }

        companion object {
            /** The complete route whitelist (mirrors NotifDeeplinks). */
            val ALLOWED_ROUTES: Set<String> =
                setOf(
                    NotifDeeplinks.DASHBOARD,
                    NotifDeeplinks.SETTINGS,
                    NotifDeeplinks.PAUSE,
                    NotifDeeplinks.RESUME,
                    NotifDeeplinks.STOP,
                    NotifDeeplinks.TRANSACTIONS,
                    NotifDeeplinks.RECOVERY,
                    NotifDeeplinks.VOUCHERS,
                )
        }
    }

/** Active wallet + balance + network summary — one call for "how are we?". */
@Singleton
class WalletStatusTool
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val networkMonitor: NetworkMonitor,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "wallet_status",
                description = "Active wallet name, address, free/reserved balance and network reachability",
                parameters = emptyList(),
                category = "Wallet",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val account = walletRepository.activeAccount.first()
            val health = networkMonitor.health.value
            val data =
                buildJsonObject {
                    put("hasWallet", account != null)
                    if (account != null) {
                        put("name", account.name)
                        put("address", account.address)
                        put("balance", account.balance?.freeFlop ?: "unknown")
                        put("reserved", account.balance?.reservedFlop ?: "unknown")
                    }
                    put("rpcOnline", health.rpcOnline)
                    put("faucetOnline", health.faucetOnline)
                    put("flopmeshOnline", health.flopmeshOnline)
                }
            val summary =
                if (account == null) {
                    "No wallet yet — the user has not created or imported one; " +
                        "network rpc=${onOff(health.rpcOnline)} faucet=${onOff(health.faucetOnline)} flopmesh=${onOff(health.flopmeshOnline)}"
                } else {
                    val free = account.balance?.freeFlop ?: "unknown"
                    val reserved = account.balance?.reservedFlop ?: "unknown"
                    "Wallet '${account.name}' (${account.address.take(8)}…) free $free FLOP, reserved $reserved FLOP; " +
                        "network rpc=${onOff(health.rpcOnline)} faucet=${onOff(health.faucetOnline)} flopmesh=${onOff(health.flopmeshOnline)}"
                }
            return ToolResult.Success(summary = summary, dataJson = data.toJsonString())
        }

        private fun onOff(b: Boolean) = if (b) "online" else "offline"
    }

/** Full task list: config + runtime state joined, per task one row. */
@Singleton
class TaskListTool
    @Inject
    constructor(
        private val configStore: TaskConfigStore,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "task_list",
                description = "Every automation task with id, title, enabled, paused, interval and last outcome",
                parameters = emptyList(),
                category = "Automation",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val configs = configStore.configs.first()
            val states = configStore.states.first()
            val rows =
                TaskId.entries.map { id ->
                    val cfg = configs[id]
                    val st = states[id]
                    buildJsonObject {
                        put("id", id.name)
                        put("title", cfg?.taskId?.title ?: id.title)
                        put("enabled", cfg?.enabled ?: false)
                        put("paused", cfg?.paused ?: false)
                        put("intervalSeconds", cfg?.effectiveIntervalSeconds ?: id.defaultIntervalSeconds)
                        put("spending", id.spending)
                        putNullable("lastOutcome", st?.lastResult)
                        put("autoPaused", st?.autoPaused ?: false)
                    }
                }
            val enabled = rows.count { it.boolMember("enabled") }
            val summary = "${rows.size} tasks total, $enabled enabled"
            return ToolResult.Success(summary, buildJsonObject { put("tasks", buildJsonArray { rows.forEach { add(it) } }) }.toJsonString())
        }
    }

/** Flips one task's enabled flag and re-reads the store to verify. */
@Singleton
class TaskToggleTool
    @Inject
    constructor(
        private val configStore: TaskConfigStore,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "task_toggle",
                description = "Enable or disable one automation task",
                parameters =
                    listOf(
                        ParamSpec("taskId", "string", true, "TaskId enum value, e.g. FAUCET_CLAIM"),
                        ParamSpec("enabled", "boolean", true, "true to enable, false to disable"),
                    ),
                category = "Automation",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val id = parseTaskId(params["taskId"]) ?: return invalidTaskId(params["taskId"])
            val enabled =
                when (params["enabled"]?.trim()?.lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> return ToolResult.Failure("invalid 'enabled' value '${params["enabled"]}': expected true|false")
                }
            configStore.setEnabled(id, enabled)
            // Verify by re-reading the store — never trust the write blindly.
            val updated = configStore.configs.first()[id]
            return if (updated?.enabled == enabled) {
                ToolResult.Success("Task ${id.name} (${id.title}) is now ${if (enabled) "ENABLED" else "DISABLED"}")
            } else {
                ToolResult.Failure("Task ${id.name} toggle did not persist (store still shows enabled=${updated?.enabled})")
            }
        }

        private fun invalidTaskId(raw: String?): ToolResult = ToolResult.Failure("unknown taskId '${raw ?: ""}'; use one of: ${TaskId.entries.joinToString(", ") { it.name }}")
    }

/** Changes one task's interval with floorSeconds validation. */
@Singleton
class TaskConfigTool
    @Inject
    constructor(
        private val configStore: TaskConfigStore,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "task_config",
                description = "Change one task's run interval in seconds (clamped by a per-task floor)",
                parameters =
                    listOf(
                        ParamSpec("taskId", "string", true, "TaskId enum value"),
                        ParamSpec("intervalSeconds", "integer", true, "New interval in seconds"),
                    ),
                category = "Automation",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val id = parseTaskId(params["taskId"]) ?: return invalidTaskId(params["taskId"])
            val interval =
                params["intervalSeconds"]?.trim()?.toLongOrNull()
                    ?: return ToolResult.Failure("invalid intervalSeconds '${params["intervalSeconds"]}': expected an integer")
            if (interval < id.floorSeconds) {
                return ToolResult.Failure(
                    "interval $interval s is below the ${id.floorSeconds} s floor for ${id.name}; the minimum effective interval is ${id.floorSeconds} s",
                )
            }
            if (interval > MAX_INTERVAL_SECONDS) {
                return ToolResult.Failure("interval $interval s is above the ${MAX_INTERVAL_SECONDS} s maximum")
            }
            configStore.updateConfig(id) { it.copy(intervalSeconds = interval) }
            val updated = configStore.configs.first()[id]
            val effective = updated?.effectiveIntervalSeconds
            return if (effective == interval) {
                ToolResult.Success("Task ${id.name} interval set to $interval s (floor ${id.floorSeconds} s)")
            } else {
                ToolResult.Failure("Task ${id.name} interval update did not persist (effective=$effective)")
            }
        }

        private fun invalidTaskId(raw: String?): ToolResult = ToolResult.Failure("unknown taskId '${raw ?: ""}'; use one of: ${TaskId.entries.joinToString(", ") { it.name }}")

        companion object {
            const val MAX_INTERVAL_SECONDS: Long = 365L * 24 * 3600
        }
    }

/** RUN NOW via the scheduler seam — honest Ok/Error/Skipped mapping. */
@Singleton
class TaskRunNowTool
    @Inject
    constructor(
        private val scheduler: AssistantScheduler,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "task_run_now",
                description = "Trigger one automation task immediately (bypasses the interval gate, still respects enable/pause flags)",
                parameters =
                    listOf(ParamSpec("taskId", "string", true, "TaskId enum value")),
                category = "Automation",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val id = parseTaskId(params["taskId"]) ?: return invalidTaskId(params["taskId"])
            return when (val outcome = scheduler.runNow(id)) {
                is TaskOutcome.Ok -> ToolResult.Success("Task ${id.name} ran: ${outcome.message}" + if (outcome.spentFlop > 0) " (spent ${outcome.spentFlop} FLOP)" else "")
                is TaskOutcome.Error ->
                    ToolResult.Failure(
                        "Task ${id.name} FAILED${if (outcome.terminal) " (terminal)" else ""}: ${outcome.message}",
                    )
                is TaskOutcome.Skipped -> ToolResult.Success("Task ${id.name} skipped: ${outcome.reason}")
            }
        }

        private fun invalidTaskId(raw: String?): ToolResult = ToolResult.Failure("unknown taskId '${raw ?: ""}'; use one of: ${TaskId.entries.joinToString(", ") { it.name }}")
    }

/** Master automation switch via the scheduler seam. */
@Singleton
class MasterSwitchTool
    @Inject
    constructor(
        private val scheduler: AssistantScheduler,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "master_switch",
                description = "Turn the whole automation master switch on (start all) or off (stop all)",
                parameters = listOf(ParamSpec("enabled", "boolean", true, "true = start all, false = stop all")),
                category = "Automation",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult =
            when (params["enabled"]?.trim()?.lowercase()) {
                "true" -> {
                    scheduler.startAll()
                    ToolResult.Success("Automation master switch turned ON — all enabled AUTO tasks scheduled")
                }
                "false" -> {
                    scheduler.stopAll()
                    ToolResult.Success("Automation master switch turned OFF — no AUTO task will execute")
                }
                else -> ToolResult.Failure("invalid 'enabled' value '${params["enabled"]}': expected true|false")
            }
    }

/** Foreground-service control through the seam. */
@Singleton
class ServiceControlTool
    @Inject
    constructor(
        private val controller: AssistantServiceController,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "service_control",
                description = "Start, pause, resume or stop the autopilot foreground service",
                parameters = listOf(ParamSpec("action", "string", true, "start | pause | resume | stop")),
                category = "Automation",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult =
            when (val action = params["action"]?.trim()?.lowercase().orEmpty()) {
                "start" -> {
                    controller.start()
                    ToolResult.Success("Autopilot service start requested (state now ${controller.state})")
                }
                "pause" -> {
                    controller.pause()
                    ToolResult.Success("Autopilot service pause requested (state now ${controller.state})")
                }
                "resume" -> {
                    controller.resume()
                    ToolResult.Success("Autopilot service resume requested (state now ${controller.state})")
                }
                "stop" -> {
                    controller.stop()
                    ToolResult.Success("Autopilot service stop requested (state now ${controller.state})")
                }
                else -> ToolResult.Failure("invalid action '$action'; expected start|pause|resume|stop")
            }
    }

/** Recent automation log entries. */
@Singleton
class LogsTool
    @Inject
    constructor(
        private val logDao: AutomationLogDao,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "logs",
                description = "Most recent automation log entries (newest first)",
                parameters = listOf(ParamSpec("limit", "integer", false, "How many entries (default 20, max 100)")),
                category = "Diagnostics",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val rawLimit = params["limit"]?.trim()
            val limit =
                if (rawLimit.isNullOrEmpty()) {
                    DEFAULT_LIMIT
                } else {
                    rawLimit.toIntOrNull()
                        ?: return ToolResult.Failure("invalid limit '$rawLimit': expected an integer")
                }
            if (limit < 1 || limit > MAX_LIMIT) return ToolResult.Failure("limit must be between 1 and $MAX_LIMIT")
            val entries = logDao.observeRecent(limit).first()
            if (entries.isEmpty()) return ToolResult.Success("No automation log entries yet", """{"entries":[]}""")
            val rows =
                entries.map { e ->
                    buildJsonObject {
                        put("taskId", e.taskId ?: "-")
                        put("level", e.level)
                        put("message", e.message)
                        put("atEpochMs", e.atEpochMs)
                    }
                }
            val errors = entries.count { it.level == "ERROR" }
            val summary = "${entries.size} recent entries, $errors errors (newest: ${entries.first().level} ${entries.first().taskId ?: "-"}: ${entries.first().message.take(80)})"
            return ToolResult.Success(summary, buildJsonObject { put("entries", buildJsonArray { rows.forEach { add(it) } }) }.toJsonString())
        }

        companion object {
            const val DEFAULT_LIMIT = 20
            const val MAX_LIMIT = 100
        }
    }

/** Active sessions + escrow spend + counts via the real SessionDao queries. */
@Singleton
class SessionsTool
    @Inject
    constructor(
        private val sessionDao: SessionDao,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "sessions",
                description = "Inference session status: active (pending/running) sessions, escrow in flight, 24h counts and spend",
                parameters = emptyList(),
                category = "Compute",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val active = sessionDao.active()
            val since = context.atEpochMs - MILLIS_PER_DAY
            val escrow = active.sumOf { it.escrowFlop }
            val spend24h = sessionDao.spendSince(since)
            val settled24h = sessionDao.settledSpendSince(since)
            val count24h = sessionDao.countSince(since)
            val data =
                buildJsonObject {
                    put("activeCount", active.size)
                    put("activeEscrowFlop", escrow)
                    put("sessions24h", count24h)
                    put("spend24hFlop", spend24h)
                    put("settledSpend24hFlop", settled24h)
                    put(
                        "active",
                        buildJsonArray {
                            active.forEach { s ->
                                add(
                                    buildJsonObject {
                                        put("id", s.id)
                                        put("miner", s.minerAddress)
                                        put("model", s.model)
                                        put("escrowFlop", s.escrowFlop)
                                        put("status", s.status)
                                    },
                                )
                            }
                        },
                    )
                }
            val summary =
                if (active.isEmpty()) {
                    "No active sessions; $count24h session(s) in the last 24 h, $spend24h FLOP escrowed ($settled24h FLOP settled)"
                } else {
                    "Active: ${active.joinToString(", ") { "#${it.id} ${it.status} ${it.escrowFlop} FLOP" }}; " +
                        "$count24h session(s) in 24 h, $spend24h FLOP escrowed ($settled24h FLOP settled)"
                }
            return ToolResult.Success(summary, data.toJsonString())
        }

        companion object {
            const val MILLIS_PER_DAY = 24L * 3600 * 1000
        }
    }

/** Recent transactions + 24h in/out totals. */
@Singleton
class TransactionsTool
    @Inject
    constructor(
        private val transactionDao: TransactionDao,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "transactions",
                description = "Recent transactions plus 24h spent/received totals",
                parameters = listOf(ParamSpec("limit", "integer", false, "How many entries (default 20, max 100)")),
                category = "Wallet",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val rawLimit = params["limit"]?.trim()
            val limit =
                if (rawLimit.isNullOrEmpty()) {
                    LogsTool.DEFAULT_LIMIT
                } else {
                    rawLimit.toIntOrNull()
                        ?: return ToolResult.Failure("invalid limit '$rawLimit': expected an integer")
                }
            if (limit < 1 || limit > LogsTool.MAX_LIMIT) return ToolResult.Failure("limit must be between 1 and ${LogsTool.MAX_LIMIT}")
            val recent = transactionDao.observeRecent(limit).first()
            val since = context.atEpochMs - SessionsTool.MILLIS_PER_DAY
            val spent = transactionDao.spentSince(since)
            val received = transactionDao.receivedSince(since)
            val data =
                buildJsonObject {
                    put("spent24hFlop", spent)
                    put("received24hFlop", received)
                    put("count", recent.size)
                    put(
                        "recent",
                        buildJsonArray {
                            recent.forEach { t ->
                                add(
                                    buildJsonObject {
                                        put("kind", t.kind)
                                        put("direction", t.direction)
                                        put("amountFlop", t.amountFlop)
                                        put("chainStatus", t.chainStatus ?: "unknown")
                                        put("atEpochMs", t.submittedAtEpochMs)
                                    },
                                )
                            }
                        },
                    )
                }
            val summary =
                "Last 24 h: spent $spent FLOP, received $received FLOP; ${recent.size} recent transaction(s)" +
                    if (recent.isNotEmpty()) {
                        " (newest: ${recent.first().kind} ${recent.first().direction} ${recent.first().amountFlop} FLOP, ${recent.first().chainStatus ?: "unknown"})"
                    } else {
                        ""
                    }
            return ToolResult.Success(summary, data.toJsonString())
        }
    }

/** Voucher totals (confirmed vs unconfirmed). */
@Singleton
class VouchersTool
    @Inject
    constructor(
        private val voucherDao: VoucherDao,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "vouchers",
                description = "Voucher ledger totals: confirmed on-chain vs pending/estimated/eligible",
                parameters = emptyList(),
                category = "Vouchers",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val confirmed = voucherDao.confirmedTotal()
            val unconfirmed = voucherDao.unconfirmedTotal()
            val summary = "Vouchers: $confirmed FLOP confirmed on-chain, $unconfirmed FLOP not yet confirmed"
            return ToolResult.Success(
                summary,
                buildJsonObject {
                    put("confirmedFlop", confirmed)
                    put("unconfirmedFlop", unconfirmed)
                }.toJsonString(),
            )
        }
    }

/** Endpoint-level network health. */
@Singleton
class NetworkHealthTool
    @Inject
    constructor(
        private val networkMonitor: NetworkMonitor,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "network_health",
                description = "Reachability and latency of the RPC node, faucet and flopmesh indexer",
                parameters = emptyList(),
                category = "Diagnostics",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val health = networkMonitor.health.value
            val data =
                buildJsonObject {
                    put("rpcOnline", health.rpcOnline)
                    put("faucetOnline", health.faucetOnline)
                    put("flopmeshOnline", health.flopmeshOnline)
                    putNullable("headBlock", health.headBlock)
                    put(
                        "endpoints",
                        buildJsonArray {
                            health.endpoints.forEach { e ->
                                add(
                                    buildJsonObject {
                                        put("endpoint", e.endpoint)
                                        put("online", e.online)
                                        putNullable("latencyMs", e.latencyMs)
                                    },
                                )
                            }
                        },
                    )
                }
            val offline = health.endpoints.filter { !it.online }.map { it.endpoint }
            val summary =
                "RPC ${onOff(health.rpcOnline)}, faucet ${onOff(health.faucetOnline)}, flopmesh ${onOff(health.flopmeshOnline)}" +
                    (if (health.headBlock != null) ", head block #${health.headBlock}" else "") +
                    if (offline.isNotEmpty()) "; OFFLINE: ${offline.joinToString(", ")}" else ""
            return ToolResult.Success(summary, data.toJsonString())
        }

        private fun onOff(b: Boolean) = if (b) "online" else "offline"
    }

/** Miner fleet overview from the miner table. */
@Singleton
class MinersTool
    @Inject
    constructor(
        private val minerDao: MinerDao,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "miners",
                description = "Known miners: count, ready count, queue depth and the top names",
                parameters = emptyList(),
                category = "Compute",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val miners = minerDao.observeAll().first()
            if (miners.isEmpty()) return ToolResult.Success("No miners discovered yet (run MINER_DISCOVERY)", """{"count":0}""")
            val ready = miners.count { it.ready }
            val top = miners.take(TOP_N).joinToString(", ") { "${it.name}(${if (it.ready) "ready" else "busy"}, w${it.waiting}/i${it.inProgress})" }
            val summary = "$ready of ${miners.size} miners ready; top: $top"
            val data =
                buildJsonObject {
                    put("count", miners.size)
                    put("ready", ready)
                    put(
                        "miners",
                        buildJsonArray {
                            miners.forEach { m ->
                                add(
                                    buildJsonObject {
                                        put("name", m.name)
                                        put("address", m.address)
                                        put("ready", m.ready)
                                        put("waiting", m.waiting)
                                        put("inProgress", m.inProgress)
                                        putNullable("latencyMs", m.latencyMs)
                                    },
                                )
                            }
                        },
                    )
                }
            return ToolResult.Success(summary, data.toJsonString())
        }

        companion object {
            const val TOP_N = 3
        }
    }

/** Composite diagnosis: errors, auto-pauses, offline endpoints, low balance. */
@Singleton
class DiagnosisTool
    @Inject
    constructor(
        private val logDao: AutomationLogDao,
        private val configStore: TaskConfigStore,
        private val networkMonitor: NetworkMonitor,
        private val settingsRepository: SettingsRepository,
        private val walletRepository: WalletRepository,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "diagnosis",
                description = "Composite health check: errors in 24h, auto-paused tasks, offline endpoints, low balance — with suggested follow-up tools",
                parameters = emptyList(),
                category = "Diagnostics",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val since = context.atEpochMs - SessionsTool.MILLIS_PER_DAY
            val errors = logDao.errorsSince(since)
            val oks = logDao.oksSince(since)
            val states = configStore.states.first()
            val autoPaused = states.filterValues { it.autoPaused }.keys.map { it.name }
            val health = networkMonitor.health.value
            val offline = health.endpoints.filter { !it.online }.map { it.endpoint }
            val settings = settingsRepository.settings.first()
            val account = walletRepository.activeAccount.first()
            val freeFlop = account?.balance?.freeFlop?.toDoubleOrNull()
            val lowBalance = freeFlop != null && freeFlop < settings.lowBalanceThresholdFlop

            val problems = mutableListOf<String>()
            val suggested = mutableListOf<String>()
            if (errors > 0) {
                problems += "$errors automation error(s) in the last 24 h"
                suggested += "logs"
            }
            if (autoPaused.isNotEmpty()) {
                problems += "auto-paused tasks: ${autoPaused.joinToString(", ")}"
                suggested += "task_list"
            }
            if (offline.isNotEmpty()) {
                problems += "offline endpoints: ${offline.joinToString(", ")}"
                suggested += "network_health"
            }
            if (lowBalance) {
                problems += "wallet balance $freeFlop FLOP is below the low-balance threshold ${settings.lowBalanceThresholdFlop} FLOP"
                suggested += "wallet_status"
            }

            val data =
                buildJsonObject {
                    put("errors24h", errors)
                    put("oks24h", oks)
                    put("autoPausedTasks", buildJsonArray { autoPaused.forEach { add(it) } })
                    put("offlineEndpoints", buildJsonArray { offline.forEach { add(it) } })
                    put("lowBalance", lowBalance)
                    putNullable("freeBalanceFlop", freeFlop)
                    put("lowBalanceThresholdFlop", settings.lowBalanceThresholdFlop)
                    put("suggestedTools", buildJsonArray { suggested.forEach { add(it) } })
                    put("problems", buildJsonArray { problems.forEach { add(it) } })
                }
            val summary =
                if (problems.isEmpty()) {
                    "All healthy: $oks successful runs and $errors errors in 24 h, no auto-paused tasks, all endpoints online" +
                        (if (freeFlop != null) ", balance $freeFlop FLOP above the ${settings.lowBalanceThresholdFlop} FLOP threshold" else "")
                } else {
                    "${problems.size} issue(s): ${problems.joinToString("; ")} — suggested tools: ${suggested.distinct().joinToString(", ")}"
                }
            return ToolResult.Success(summary, data.toJsonString())
        }
    }

/** Renders the current AppSettings. */
@Singleton
class AppSettingsTool
    @Inject
    constructor(
        private val settingsRepository: SettingsRepository,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "app_settings",
                description = "Current automation/app settings (read-only view)",
                parameters = emptyList(),
                category = "Settings",
                readOnly = true,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val s = settingsRepository.settings.first()
            val data = settingsJson(s)
            val summary =
                "Budget ${s.dailySpendBudgetFlop} FLOP/day, low-balance threshold ${s.lowBalanceThresholdFlop} FLOP, " +
                    "max ${s.maxDailyRefills} refills/day, session escrow cap ${s.maxSessionEscrowFlop} FLOP, " +
                    "inference ${s.inferenceModel ?: "auto model"} @ up to ${s.inferenceMaxTokens} tokens" +
                    (s.preferredMinerAddress?.let { ", preferred miner ${it.take(10)}…" } ?: "")
            return ToolResult.Success(summary, data.toJsonString())
        }

        companion object {
            /** Shared settings renderer (used by the write tool to echo new values). */
            fun settingsJson(s: AppSettings): JsonObject =
                buildJsonObject {
                    put("dailySpendBudgetFlop", s.dailySpendBudgetFlop)
                    put("lowBalanceThresholdFlop", s.lowBalanceThresholdFlop)
                    put("maxDailyRefills", s.maxDailyRefills)
                    putNullable("preferredMinerAddress", s.preferredMinerAddress)
                    put("maxSessionEscrowFlop", s.maxSessionEscrowFlop)
                    putNullable("inferenceModel", s.inferenceModel)
                    put("inferenceMaxTokens", s.inferenceMaxTokens)
                    put("refillTargetFlop", s.refillTargetFlop)
                }
        }
    }

/** Writes one whitelisted AppSettings field with strict validation. */
@Singleton
class AppSettingsWriteTool
    @Inject
    constructor(
        private val settingsRepository: SettingsRepository,
    ) : ToolExecutor {
        override val spec =
            ToolSpec(
                name = "app_settings_write",
                description = "Change one automation setting. Writable fields: $WRITABLE_FIELDS",
                parameters =
                    listOf(
                        ParamSpec("field", "string", true, "One of: $WRITABLE_FIELDS"),
                        ParamSpec("value", "string", true, "New value (number, 'null' to clear a nullable string, or a miner address)"),
                    ),
                category = "Settings",
                readOnly = false,
            )

        override suspend fun execute(
            params: Map<String, String>,
            context: AssistantSessionContext,
        ): ToolResult {
            val field = params["field"]?.trim().orEmpty()
            if (field.isEmpty()) return ToolResult.Failure("missing required parameter: field")
            val rawValue = params["value"]?.trim().orEmpty()
            if (rawValue.isEmpty()) return ToolResult.Failure("missing required parameter: value")
            when (field) {
                "lowBalanceThresholdFlop", "dailySpendBudgetFlop", "maxSessionEscrowFlop" -> {
                    val v = rawValue.toDoubleOrNull() ?: return ToolResult.Failure("'$field' expects a number, got '$rawValue'")
                    if (v < 0) return ToolResult.Failure("'$field' must be >= 0, got $v")
                    settingsRepository.update { it.run { copyByField(field, v) } }
                }
                "maxDailyRefills" -> {
                    val v = rawValue.toIntOrNull() ?: return ToolResult.Failure("'maxDailyRefills' expects an integer, got '$rawValue'")
                    if (v < 0 || v > MAX_DAILY_REFILLS_LIMIT) return ToolResult.Failure("'maxDailyRefills' must be 0..$MAX_DAILY_REFILLS_LIMIT, got $v")
                    settingsRepository.update { it.copy(maxDailyRefills = v) }
                }
                "inferenceModel" -> {
                    settingsRepository.update { it.copy(inferenceModel = rawValue.takeIf { v -> v != "null" }) }
                }
                "preferredMinerAddress" -> {
                    if (rawValue != "null" && !rawValue.startsWith("5")) {
                        return ToolResult.Failure("'preferredMinerAddress' must be an SS58 address starting with '5', or 'null' to clear it")
                    }
                    settingsRepository.update { it.copy(preferredMinerAddress = rawValue.takeIf { v -> v != "null" }) }
                }
                "inferenceMaxTokens" -> {
                    val v = rawValue.toIntOrNull() ?: return ToolResult.Failure("'inferenceMaxTokens' expects an integer, got '$rawValue'")
                    if (v < MIN_INFERENCE_TOKENS || v > MAX_INFERENCE_TOKENS) {
                        return ToolResult.Failure("'inferenceMaxTokens' must be $MIN_INFERENCE_TOKENS..$MAX_INFERENCE_TOKENS, got $v")
                    }
                    settingsRepository.update { it.copy(inferenceMaxTokens = v) }
                }
                else -> return ToolResult.Failure("unknown field '$field'; writable fields: $WRITABLE_FIELDS")
            }
            val updated = settingsRepository.settings.first()
            val rendered = AppSettingsTool.settingsJson(updated)
            return ToolResult.Success(
                "$field updated; new value: ${rendered[field]?.toString()?.trim('"')}",
                rendered.toJsonString(),
            )
        }

        private fun AppSettings.copyByField(
            field: String,
            v: Double,
        ): AppSettings =
            when (field) {
                "lowBalanceThresholdFlop" -> copy(lowBalanceThresholdFlop = v)
                "dailySpendBudgetFlop" -> copy(dailySpendBudgetFlop = v)
                "maxSessionEscrowFlop" -> copy(maxSessionEscrowFlop = v)
                else -> this
            }

        companion object {
            const val WRITABLE_FIELDS =
                "lowBalanceThresholdFlop, maxDailyRefills, inferenceModel, inferenceMaxTokens, " +
                    "preferredMinerAddress, dailySpendBudgetFlop, maxSessionEscrowFlop"
            const val MIN_INFERENCE_TOKENS = 256
            const val MAX_INFERENCE_TOKENS = 8192
            const val MAX_DAILY_REFILLS_LIMIT = 100
        }
    }

// ---------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------

/** Parses a TaskId name case-insensitively (null when unknown). */
internal fun parseTaskId(raw: String?): TaskId? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return TaskId.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
}
