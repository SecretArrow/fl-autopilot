package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiPurpose
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.engine.NetworkMonitor
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The app-wide AI assistant engine: a tool-calling loop over [AiProvider]
 * and the multibound [ToolExecutor] set.
 *
 * TURN STRUCTURE ([chat]):
 *  1. build a dynamic system prompt (wallet presence, service state, network
 *     health, enabled tasks, tool table);
 *  2. loop: [AiProvider.completeWithTools];
 *     - [AiToolTurn.TextTurn] → final reply, turn ends;
 *     - [AiToolTurn.ToolCallsTurn] → for each call (capped at [MAX_TOOL_CALLS_PER_TURN]
 *       executed or pending per turn):
 *         * unknown tool / unparseable args → recorded FAIL, result fed back;
 *         * read-only tool → executed immediately, result fed back;
 *         * write tool → recorded PENDING as a [PendingToolCall], NOT executed;
 *       all results are appended as compact JSON user messages and the loop
 *       continues so the model can finish its reasoning;
 *     - [AiToolTurn.ErrorTurn] → honest error message, turn ends.
 *  3. the final [AssistantMessage] notes pending confirmations when any.
 *
 * [confirm] executes one pending write tool (by id) and continues the loop so
 * the model can produce a natural-language confirmation; [reject] records the
 * user's rejection and lets the model acknowledge it.
 */
@Singleton
class AssistantEngine
    @Inject
    constructor(
        private val provider: AiProvider,
        private val tools: Set<@JvmSuppressWildcards ToolExecutor>,
        private val walletRepository: WalletRepository,
        private val networkMonitor: NetworkMonitor,
        private val configStore: TaskConfigStore,
    ) {
    private val toolByName: Map<String, ToolExecutor> by lazy { tools.associateBy { it.spec.name } }

    /** One chat message, with the tool activity that happened alongside it. */
    data class AssistantMessage(
        val role: String,
        val content: String,
        val toolCalls: List<ExecutedTool> = emptyList(),
    )

    /** One executed (or pending/rejected) tool invocation attached to a message. */
    data class ExecutedTool(
        val name: String,
        val argsSummary: String,
        val resultSummary: String,
        /** OK | FAIL | PENDING | REJECTED. */
        val status: String,
    )

    /** A write tool awaiting explicit user confirmation. */
    data class PendingToolCall(
        val id: String,
        val name: String,
        val argsJson: String,
        /** Human-readable preview shown on the confirmation card. */
        val preview: String,
    )

    /** One full assistant turn: reply + optional route event + bookkeeping. */
    data class AssistantTurn(
        val reply: AssistantMessage,
        val route: String?,
        val pendingConfirmations: List<PendingToolCall>,
        val executed: List<ExecutedTool>,
    )

    /**
     * Runs one assistant turn for [userText]. [history] is previous turns
     * (capped internally to the last [HISTORY_WINDOW] messages).
     */
    suspend fun chat(
        history: List<AssistantMessage>,
        userText: String,
        context: AssistantSessionContext,
    ): AssistantTurn {
        val executed = mutableListOf<ExecutedTool>()
        val pendings = linkedMapOf<String, PendingToolCall>()
        var route: String? = null

        val conversation =
            buildList {
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_SYSTEM,
                        content = systemPrompt(context),
                    ),
                )
                history.takeLast(HISTORY_WINDOW).forEach { m ->
                    add(AiChatMessage(role = m.role, content = m.content))
                }
                add(AiChatMessage(role = AiProviderAdapter.ROLE_USER, content = userText))
            }.toMutableList()

        var loopCount = 0
        while (true) {
            loopCount++
            if (loopCount > MAX_LOOP_ITERATIONS) {
                return turn(
                    AssistantMessage(
                        role = AiProviderAdapter.ROLE_ASSISTANT,
                        content = "I stopped after $MAX_TOOL_CALLS_PER_TURN tool calls to avoid running in circles. " +
                            pendingsNote(pendings.values.toList()),
                        toolCalls = executed.toList(),
                    ),
                    route,
                    pendings.values.toList(),
                    executed,
                )
            }
            when (val turnResult = provider.completeWithTools(AiPurpose.AUTOMATION, conversation, orderedToolSpecs())) {
                is AiToolTurn.TextTurn -> {
                    val content =
                        if (pendings.isNotEmpty()) {
                            turnResult.content.trim() + "\n\n" + pendingsNote(pendings.values.toList())
                        } else {
                            turnResult.content.trim()
                        }
                    return turn(
                        AssistantMessage(
                            role = AiProviderAdapter.ROLE_ASSISTANT,
                            content = content,
                            toolCalls = executed.toList(),
                        ),
                        route,
                        pendings.values.toList(),
                        executed,
                    )
                }
                is AiToolTurn.ErrorTurn -> {
                    return turn(
                        AssistantMessage(
                            role = AiProviderAdapter.ROLE_ASSISTANT,
                            content = "AI request failed: ${turnResult.message}",
                            toolCalls = executed.toList(),
                        ),
                        route,
                        pendings.values.toList(),
                        executed,
                    )
                }
                is AiToolTurn.ToolCallsTurn -> {
                    var capped = false
                    for (call in turnResult.calls) {
                        if (executed.size + pendings.size >= MAX_TOOL_CALLS_PER_TURN) {
                            capped = true
                            break
                        }
                        val outcome = handleCall(call, context, executed, pendings)
                        if (outcome.route != null) route = outcome.route
                        conversation += outcome.feedMessage
                    }
                    if (capped) {
                        conversation += toolResultMessage(
                            name = "system",
                            payload = """{"status":"LIMIT","message":"tool-call cap of $MAX_TOOL_CALLS_PER_TURN reached for this turn; answer the user in plain text now"}""",
                        )
                    }
                    // loop again with the tool results appended
                }
            }
        }
    }

    /** Executes a pending write tool after user confirmation. */
    suspend fun confirm(
        pending: PendingToolCall,
        history: List<AssistantMessage>,
        context: AssistantSessionContext,
    ): AssistantTurn {
        val executor = toolByName[pending.name]
        val executed = mutableListOf<ExecutedTool>()
        val args = parseArgs(pending.argsJson) ?: emptyMap()
        val result: ToolResult =
            if (executor == null) {
                ToolResult.Failure("tool '${pending.name}' is no longer available")
            } else {
                runCatching { executor.execute(args, context) }
                    .getOrElse { e ->
                        ToolResult.Failure("tool crashed: ${e.message ?: e.javaClass.simpleName}")
                    }
            }
        val record =
            when (result) {
                is ToolResult.Success -> ExecutedTool(pending.name, pending.argsJson, result.summary, STATUS_OK)
                is ToolResult.Failure -> ExecutedTool(pending.name, pending.argsJson, result.reason, STATUS_FAIL)
            }
        executed += record

        val conversation =
            buildList {
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_SYSTEM,
                        content = systemPrompt(context),
                    ),
                )
                history.takeLast(HISTORY_WINDOW).forEach { m ->
                    add(AiChatMessage(role = m.role, content = m.content))
                }
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_USER,
                        content = "I confirmed the pending action '${pending.preview}'. Execute it now and tell me the result.",
                    ),
                )
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_ASSISTANT,
                        content = """{"tool":"${pending.name}","args":${pending.argsJson}}""",
                    ),
                )
                add(toolResultMessage(pending.name, result.toJsonPayload()))
            }.toMutableList()

        return continueLoop(conversation, executed, emptyList(), context)
    }

    /** Records a user rejection of a pending write tool. */
    suspend fun reject(
        pending: PendingToolCall,
        history: List<AssistantMessage>,
        context: AssistantSessionContext,
    ): AssistantTurn {
        val executed =
            listOf(
                ExecutedTool(
                    name = pending.name,
                    argsSummary = pending.argsJson,
                    resultSummary = "user rejected this action — nothing was changed",
                    status = STATUS_REJECTED,
                ),
            )
        val conversation =
            buildList {
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_SYSTEM,
                        content = systemPrompt(context),
                    ),
                )
                history.takeLast(HISTORY_WINDOW).forEach { m ->
                    add(AiChatMessage(role = m.role, content = m.content))
                }
                add(
                    AiChatMessage(
                        role = AiProviderAdapter.ROLE_USER,
                        content = "I rejected the pending action '${pending.preview}'. Acknowledge it briefly and do not run it.",
                    ),
                )
            }.toMutableList()
        return continueLoop(conversation, executed, emptyList(), context)
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /** Shared post-execution loop used by [confirm] and [reject]. */
    private suspend fun continueLoop(
        conversation: MutableList<AiChatMessage>,
        executed: List<ExecutedTool>,
        initialPendings: List<PendingToolCall>,
        context: AssistantSessionContext,
    ): AssistantTurn {
        val pendings = linkedMapOf<String, PendingToolCall>()
        pendings.putAll(initialPendings.associateBy { it.id })
        var loopCount = 0
        while (true) {
            loopCount++
            if (loopCount > MAX_LOOP_ITERATIONS) {
                return turn(
                    AssistantMessage(
                        role = AiProviderAdapter.ROLE_ASSISTANT,
                        content = "Done. ${pendingsNote(pendings.values.toList())}",
                        toolCalls = executed,
                    ),
                    null,
                    pendings.values.toList(),
                    executed,
                )
            }
            when (val turnResult = provider.completeWithTools(AiPurpose.AUTOMATION, conversation, orderedToolSpecs())) {
                is AiToolTurn.TextTurn ->
                    return turn(
                        AssistantMessage(
                            role = AiProviderAdapter.ROLE_ASSISTANT,
                            content = turnResult.content.trim(),
                            toolCalls = executed,
                        ),
                        null,
                        pendings.values.toList(),
                        executed,
                    )
                is AiToolTurn.ErrorTurn ->
                    return turn(
                        AssistantMessage(
                            role = AiProviderAdapter.ROLE_ASSISTANT,
                            content = "AI request failed: ${turnResult.message}",
                            toolCalls = executed,
                        ),
                        null,
                        pendings.values.toList(),
                        executed,
                    )
                is AiToolTurn.ToolCallsTurn -> {
                    val moreExecuted = mutableListOf<ExecutedTool>()
                    var capped = false
                    for (call in turnResult.calls) {
                        if (executed.size + moreExecuted.size + pendings.size >= MAX_TOOL_CALLS_PER_TURN) {
                            capped = true
                            break
                        }
                        val outcome = handleCall(call, context, moreExecuted, pendings)
                        conversation += outcome.feedMessage
                    }
                    if (capped) {
                        conversation += toolResultMessage(
                            name = "system",
                            payload = """{"status":"LIMIT","message":"tool-call cap of $MAX_TOOL_CALLS_PER_TURN reached; answer in plain text now"}""",
                        )
                    }
                    // NOTE: further write tools proposed here become NEW pendings.
                    return turn(
                        AssistantMessage(
                            role = AiProviderAdapter.ROLE_ASSISTANT,
                            content = "Executed your confirmation." + if (pendings.isNotEmpty()) "\n\n${pendingsNote(pendings.values.toList())}" else "",
                            toolCalls = executed + moreExecuted,
                        ),
                        null,
                        pendings.values.toList(),
                        executed + moreExecuted,
                    )
                }
            }
        }
    }

    /** Outcome of handling one model tool call. */
    private class CallOutcome(val feedMessage: AiChatMessage, val route: String?)

    /** Executes/defers one call, records it and produces the feedback message. */
    private suspend fun handleCall(
        call: ToolCall,
        context: AssistantSessionContext,
        executed: MutableList<ExecutedTool>,
        pendings: LinkedHashMap<String, PendingToolCall>,
    ): CallOutcome {
        val executor = toolByName[call.name]
        if (executor == null) {
            val reason = "unknown tool '${call.name}'"
            executed += ExecutedTool(call.name, call.argsJson, reason, STATUS_FAIL)
            return CallOutcome(toolResultMessage(call.name, failurePayload(reason)), null)
        }
        val args =
            parseArgs(call.argsJson)
                ?: run {
                    val reason = "invalid args JSON: ${call.argsJson.take(120)}"
                    executed += ExecutedTool(call.name, call.argsJson, reason, STATUS_FAIL)
                    return CallOutcome(toolResultMessage(call.name, failurePayload(reason)), null)
                }
        if (executor.spec.readOnly) {
            val result =
                runCatching { executor.execute(args, context) }
                    .getOrElse { e -> ToolResult.Failure("tool crashed: ${e.message ?: e.javaClass.simpleName}") }
            when (result) {
                is ToolResult.Success -> {
                    executed += ExecutedTool(call.name, call.argsJson, result.summary, STATUS_OK)
                    var route: String? = null
                    if (call.name == "navigate" && result.dataJson != null) {
                        route = runCatching { AssistantJson.parseToJsonElement(result.dataJson).jsonObject["route"] }.getOrNull()?.toString()?.trim('"')
                    }
                    return CallOutcome(toolResultMessage(call.name, result.toJsonPayload()), route)
                }
                is ToolResult.Failure -> {
                    executed += ExecutedTool(call.name, call.argsJson, result.reason, STATUS_FAIL)
                    return CallOutcome(toolResultMessage(call.name, failurePayload(result.reason)), null)
                }
            }
        }
        // Write tool → pending confirmation.
        val id = "pending-${pendingIds.incrementAndGet()}"
        val pending = PendingToolCall(id = id, name = call.name, argsJson = call.argsJson, preview = previewOf(executor, args))
        pendings[id] = pending
        executed += ExecutedTool(call.name, call.argsJson, "awaiting user confirmation", STATUS_PENDING)
        return CallOutcome(
            toolResultMessage(
                call.name,
                """{"status":"PENDING","message":"write tool — queued for user confirmation"}""",
            ),
            null,
        )
    }

    /** Builds the dynamic system prompt from live app state. */
    internal suspend fun systemPrompt(context: AssistantSessionContext): String {
        val configs = configStore.configs.first()
        val enabledTasks = configs.count { it.value.enabled }
        val health = networkMonitor.health.value
        val net =
            buildString {
                append("rpc=${if (health.rpcOnline) "online" else "offline"}")
                append(", faucet=${if (health.faucetOnline) "online" else "offline"}")
                append(", flopmesh=${if (health.flopmeshOnline) "online" else "offline"}")
            }
        val toolTable = tools.sortedBy { it.spec.name }.joinToString("\n") { it.spec.signatureLine() }
        return buildString {
            appendLine("You are the FLOP AutoPilot assistant inside an Android app that runs an automated FLOP testnet wallet.")
            appendLine("Current state: wallet=${context.walletAddress?.take(8) ?: "none"}; service=${context.serviceState}; network ($net); $enabledTasks/${configs.size} automation tasks enabled; screen=${context.currentRoute ?: "unknown"}.")
            appendLine("Be concise and factual. Use tools for anything about wallet, automation, sessions, miners, vouchers, network or settings instead of guessing.")
            appendLine("[write] tools are only executed after the user confirms them — propose them when useful, never claim they ran.")
            appendLine("TOOLS:")
            append(toolTable)
        }
    }

    private fun previewOf(
        executor: ToolExecutor,
        args: Map<String, String>,
    ): String {
        val argsText =
            args.entries.joinToString(", ") { (k, v) ->
                if (v.length > 40) "$k=${v.take(37)}…" else "$k=$v"
            }
        return "${executor.spec.name}($argsText)"
    }

    private fun orderedToolSpecs(): List<ToolSpec> = tools.sortedBy { it.spec.name }.map { it.spec }

    private fun pendingsNote(pendings: List<PendingToolCall>): String =
        if (pendings.isEmpty()) {
            ""
        } else {
            "Pending confirmation: " + pendings.joinToString("; ") { it.preview } + ". Nothing will change until you confirm."
        }

    private fun turn(
        reply: AssistantMessage,
        route: String?,
        pendings: List<PendingToolCall>,
        executed: List<ExecutedTool>,
    ) = AssistantTurn(reply = reply, route = route, pendingConfirmations = pendings, executed = executed)

    private fun toolResultMessage(
        name: String,
        payload: String,
    ): AiChatMessage =
        AiChatMessage(
            role = AiProviderAdapter.ROLE_USER,
            content = "TOOL RESULT for $name: $payload",
        )

    private fun failurePayload(reason: String): String {
        val escaped = reason.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"status":"FAIL","message":"$escaped"}"""
    }

    private fun ToolResult.toJsonPayload(): String =
        when (this) {
            is ToolResult.Success ->
                buildString {
                    append("""{"status":"OK","summary":""")
                    append(quote(summary))
                    append("\"")
                    if (dataJson != null) append(",\"data\":$dataJson")
                    append("}")
                }
            is ToolResult.Failure -> """{"status":"FAIL","message":${quote(reason)}}"""
        }

    private fun quote(text: String): String {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return "\"$escaped\""
    }

    companion object {
        const val HISTORY_WINDOW = 20
        const val MAX_TOOL_CALLS_PER_TURN = 8
        const val MAX_LOOP_ITERATIONS = 8
        const val STATUS_OK = "OK"
        const val STATUS_FAIL = "FAIL"
        const val STATUS_PENDING = "PENDING"
        const val STATUS_REJECTED = "REJECTED"
        private val pendingIds = AtomicLong(0)
        private val argsJson = Json { ignoreUnknownKeys = true }

        /** Parses a tool args JSON object into a flat string map. */
        fun parseArgs(argsJsonText: String): Map<String, String>? =
            runCatching {
                val obj: JsonObject = argsJson.parseToJsonElement(argsJsonText).jsonObject
                obj.entries.associate { (k, v) ->
                    val value =
                        when (v) {
                            is JsonPrimitive -> v.content
                            else -> v.toString()
                        }
                    k to value
                }
            }.getOrNull()
    }
}
