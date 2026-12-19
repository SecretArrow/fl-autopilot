package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletion
import com.secretarrow.flap.ai.AiKeyManager
import com.secretarrow.flap.ai.AiPurpose
import com.secretarrow.flap.ai.ChatCompletionService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Production [AiProvider] over the AI platform wave's
 * [ChatCompletionService] and [AiKeyManager].
 *
 * **Which tool-calling path this adapter uses:** the platform wave's
 * [com.secretarrow.flap.ai.OpenRouterClient] does not expose raw native
 * tool-call plumbing (no `tools` array / `tool_calls` response field), so
 * [completeWithTools] uses the JSON-PROTOCOL path: a system message teaches
 * the model the tool table and requires it to answer with a JSON array of
 * `{"tool": "...", "args": {...}}` objects; the response is parsed
 * defensively ([parseToolResponse]) and mapped to [AiToolTurn.ToolCalls].
 * Anything that does not parse as tool calls is returned verbatim as
 * [AiToolTurn.Text]. Both paths are real — every call goes through the real
 * [ChatCompletionService] pipeline (model resolution, key rotation, free
 * mode, usage recording); nothing is simulated.
 *
 * If the platform wave later exposes native function calling, only this file
 * changes: swap the instruction for a native request and map `tool_calls`
 * here.
 */
@Singleton
class AiProviderAdapter
    @Inject
    constructor(
        private val chat: ChatCompletionService,
        private val keyManager: AiKeyManager,
    ) : AiProvider {
    override suspend fun complete(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        overrideModelId: String?,
        temperature: Double?,
        maxTokens: Long?,
    ): AiCompletion = chat.complete(purpose, messages, overrideModelId, temperature, maxTokens)

    override suspend fun isConfigured(): Boolean =
        try {
            keyManager.nextAvailableKey() != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    override suspend fun completeWithTools(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        tools: List<ToolSpec>,
    ): AiToolTurn {
        if (tools.isEmpty()) {
            return try {
                AiToolTurn.Text(chat.complete(purpose, messages).content)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AiToolTurn.Error(e.message ?: "AI completion failed")
            }
        }
        val conversation = listOf(AiChatMessage(role = "system", content = toolProtocol(tools))) + messages
        return try {
            parseToolResponse(chat.complete(purpose, conversation).content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AiToolTurn.Error(e.message ?: "AI completion failed")
        }
    }

    /** The JSON output contract appended as a system message. */
    internal fun toolProtocol(tools: List<ToolSpec>): String =
        buildString {
            append("TOOL SYSTEM. You can invoke app tools to read or change real state.\n")
            append("Available tools:\n")
            tools.forEach { spec ->
                append("- ")
                append(spec.name)
                append(" [")
                append(if (spec.readOnly) "read" else "write")
                append("]: ")
                append(spec.description)
                if (spec.parameters.isNotEmpty()) {
                    append(" params: ")
                    append(
                        spec.parameters.joinToString("; ") { p ->
                            "${p.name}:${p.type}${if (p.required) " (required)" else ""} — ${p.description}"
                        },
                    )
                }
                append('\n')
            }
            append(
                "To call tools reply with ONLY a JSON array (no prose, no markdown fences), " +
                    "e.g. [{\"tool\":\"task_list\",\"args\":{}}]. All argument values must be strings. " +
                    "You may batch several calls. Write tools ([write]) are executed only after the user confirms.\n" +
                    "When you have all the information you need, reply with the final answer as plain text WITHOUT JSON.",
            )
        }

    /**
     * Defensive parse of a model reply: a JSON array of
     * `{"tool":…,"args":{…}}` objects (or one such object) becomes
     * [AiToolTurn.ToolCalls]; anything else is [AiToolTurn.Text] verbatim.
     */
    internal fun parseToolResponse(content: String): AiToolTurn {
        val cleaned =
            content
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        val element = runCatching { json.parseToJsonElement(cleaned) }.getOrNull() ?: return AiToolTurn.Text(content)
        val callObjects: List<JsonObject> =
            when {
                element is JsonArray -> element.filterIsInstance<JsonObject>()
                element is JsonObject && element.containsKey("tool") -> listOf(element)
                else -> emptyList()
            }
        if (callObjects.isEmpty()) return AiToolTurn.Text(content)
        val calls =
            callObjects.mapIndexedNotNull { index, obj ->
                val name = obj["tool"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val args = obj["args"] as? JsonObject
                if (name == null) {
                    null
                } else {
                    ToolCall(id = "call-$index", name = name, argsJson = args?.toString() ?: "{}")
                }
            }
        return if (calls.isEmpty()) AiToolTurn.Text(content) else AiToolTurn.ToolCalls(calls)
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
