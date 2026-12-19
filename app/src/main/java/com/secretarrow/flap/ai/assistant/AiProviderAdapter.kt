package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletion
import com.secretarrow.flap.ai.AiCompletionException
import com.secretarrow.flap.ai.AiKeyManager
import com.secretarrow.flap.ai.AiPurpose
import com.secretarrow.flap.ai.ChatCompletionService
import com.secretarrow.flap.ai.FreeModeNoModelAvailable
import com.secretarrow.flap.ai.NoAiKeyAvailable
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * [AiProvider] over the real AI stack: [ChatCompletionService] for
 * completions, [AiKeyManager] for the isConfigured() check.
 *
 * OpenRouter has no native function-calling surface in this app's client, so
 * tools are advertised through a compact JSON protocol embedded in the system
 * message:
 *
 *  - a tool table: `name | params(name:type:required,…) | [ro]/[write] | description`;
 *  - the calling convention: reply ONLY with `{"tool":"<name>","args":{…}}`
 *    (or `{"tools":[…]}` for several) to call tools, plain text otherwise.
 *
 * Parsing is defensive (runCatching JsonObject; a single object, an array of
 * objects, or a bare array are all accepted). A malformed reply triggers a
 * corrective re-prompt loop (up to [MAX_CORRECTION_ATTEMPTS]); when that
 * also fails the turn is an honest [AiToolTurn.ErrorTurn].
 */
@Singleton
class AiProviderAdapter
    @Inject
    constructor(
        private val chatService: ChatCompletionService,
        private val keyManager: AiKeyManager,
    ) : AiProvider {
        private val json = Json { ignoreUnknownKeys = true }

        override suspend fun isConfigured(): Boolean =
            try {
                keyManager.keys.first().any { it.enabled }
            } catch (_: Exception) {
                false
            }

        override suspend fun complete(
            purpose: AiPurpose,
            messages: List<AiChatMessage>,
            overrideModelId: String?,
            temperature: Double?,
            maxTokens: Long?,
        ): AiCompletion = chatService.complete(purpose, messages, overrideModelId, temperature, maxTokens)

        override suspend fun completeWithTools(
            purpose: AiPurpose,
            messages: List<AiChatMessage>,
            tools: List<ToolSpec>,
        ): AiToolTurn {
            if (tools.isEmpty()) {
                // No registry — plain completion.
                return runPlain(purpose, messages)
            }

            var conversation = messages.toMutableList()
            var attempts = 0
            while (attempts <= MAX_CORRECTION_ATTEMPTS) {
                attempts++
                val withProtocol =
                    buildList {
                        add(systemMessage(tools))
                        addAll(conversation)
                    }
                val completion =
                    try {
                        withTimeoutOrNull(COMPLETION_TIMEOUT_MS) {
                            chatService.complete(
                                purpose = purpose,
                                messages = withProtocol,
                                temperature = PROTOCOL_TEMPERATURE,
                                maxTokens = PROTOCOL_MAX_TOKENS,
                            )
                        }
                    } catch (e: NoAiKeyAvailable) {
                        return AiToolTurn.ErrorTurn("No AI key available: ${e.message}")
                    } catch (e: FreeModeNoModelAvailable) {
                        return AiToolTurn.ErrorTurn("No model available: ${e.message}")
                    } catch (e: AiCompletionException) {
                        return AiToolTurn.ErrorTurn(e.message ?: "AI completion failed")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return AiToolTurn.ErrorTurn("AI completion failed: ${e.message ?: e.javaClass.simpleName}")
                    }
                        ?: return AiToolTurn.ErrorTurn("AI completion timed out after ${COMPLETION_TIMEOUT_MS / 1000} s")

                val content = completion.content.trim()
                val calls = parseToolCalls(content)
                if (calls != null) {
                    return if (calls.isEmpty()) {
                        // Valid protocol reply with an empty list — treat as text.
                        AiToolTurn.TextTurn(content)
                    } else {
                        AiToolTurn.ToolCallsTurn(calls)
                    }
                }
                // Content is not a tool call and not JSON at all → plain answer.
                if (!looksLikeJson(content)) return AiToolTurn.TextTurn(content)

                // Malformed JSON (or wrong shape): corrective re-prompt.
                if (attempts > MAX_CORRECTION_ATTEMPTS) break
                conversation =
                    (
                        conversation + AiChatMessage(role = ROLE_ASSISTANT, content = content) +
                            AiChatMessage(role = ROLE_USER, content = CORRECTION_PROMPT)
                    ).toMutableList()
            }
            return AiToolTurn.ErrorTurn("The model could not produce a valid tool-call format after $MAX_CORRECTION_ATTEMPTS correction attempts")
        }

        /** Plain completion path (no tools advertised). */
        private suspend fun runPlain(
            purpose: AiPurpose,
            messages: List<AiChatMessage>,
        ): AiToolTurn =
            try {
                val completion =
                    withTimeoutOrNull(COMPLETION_TIMEOUT_MS) {
                        chatService.complete(purpose = purpose, messages = messages, temperature = PROTOCOL_TEMPERATURE, maxTokens = PROTOCOL_MAX_TOKENS)
                    }
                        ?: return AiToolTurn.ErrorTurn("AI completion timed out after ${COMPLETION_TIMEOUT_MS / 1000} s")
                AiToolTurn.TextTurn(completion.content.trim())
            } catch (e: NoAiKeyAvailable) {
                AiToolTurn.ErrorTurn("No AI key available: ${e.message}")
            } catch (e: FreeModeNoModelAvailable) {
                AiToolTurn.ErrorTurn("No model available: ${e.message}")
            } catch (e: AiCompletionException) {
                AiToolTurn.ErrorTurn(e.message ?: "AI completion failed")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AiToolTurn.ErrorTurn("AI completion failed: ${e.message ?: e.javaClass.simpleName}")
            }

        /** Builds the system message with the tool table + JSON protocol. */
        internal fun systemMessage(tools: List<ToolSpec>): AiChatMessage {
            val table =
                tools.joinToString("\n") { t ->
                    val params =
                        t.parameters.joinToString(", ") { p ->
                            "${p.name}:${p.type}${if (p.required) "" else "?"}=${p.description}"
                        }
                    "${t.name}($params) ${if (t.readOnly) "[ro]" else "[write]"} — ${t.description}"
                }
            val text =
                """
                You are the FLOP AutoPilot assistant, operating inside an Android app that automates a FLOP testnet wallet.
                You can call tools. AVAILABLE TOOLS (name(params) [ro]=read-only/[write]=mutating — description):
                $table

                TOOL-CALL PROTOCOL — follow it exactly:
                - To call ONE tool, reply ONLY with: {"tool":"<name>","args":{"param":"value"}}
                - To call SEVERAL tools, reply ONLY with: {"tools":[{"tool":"<name>","args":{...}}, ...]}
                - To answer the user without tools, reply in plain text (no JSON).
                - All args values are strings. Omit optional parameters you do not need.
                - [write] tools require explicit user confirmation before they run; propose them freely.
                - Never invent tool names or parameters that are not in the list above.
                """.trimIndent()
            return AiChatMessage(role = ROLE_SYSTEM, content = text)
        }

        /**
         * Parses a reply into tool calls. Returns null when the text is not JSON
         * (→ plain answer) or the JSON has an unexpected shape (→ corrective
         * re-prompt). An empty `tools` array yields an empty call list.
         */
        internal fun parseToolCalls(content: String): List<ToolCall>? {
            val trimmed = content.trim()
            if (!looksLikeJson(trimmed)) return null
            val element: JsonElement =
                runCatching { json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
            val objects: List<JsonObject> =
                when (element) {
                    is JsonObject -> listOf(element)
                    is JsonArray -> element.filterIsInstance<JsonObject>().ifEmpty { return null }
                    else -> return null
                }
            val calls = mutableListOf<ToolCall>()
            for (obj in objects) {
                // Single-object form: {"tool": ...} or {"tools": [...]}
                val toolsArray = (obj["tools"] as? JsonArray)
                if (toolsArray != null) {
                    for (item in toolsArray) {
                        val call = parseSingleCall(item as? JsonObject ?: return null) ?: return null
                        calls += call
                    }
                    continue
                }
                val single = parseSingleCall(obj) ?: return null
                calls += single
            }
            return calls
        }

        /** `{"tool":"name","args":{...}}` → [ToolCall]; null when malformed. */
        private fun parseSingleCall(obj: JsonObject): ToolCall? {
            val name = (obj["tool"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (name.isBlank()) return null
            val args: JsonElement =
                obj["args"] ?: JsonObject(emptyMap())
            if (args !is JsonObject) return null
            return ToolCall(name = name, argsJson = args.toString())
        }

        private fun looksLikeJson(text: String): Boolean = text.startsWith("{") || text.startsWith("[")

        companion object {
            const val ROLE_SYSTEM = "system"
            const val ROLE_USER = "user"
            const val ROLE_ASSISTANT = "assistant"
            const val COMPLETION_TIMEOUT_MS = 60_000L
            const val PROTOCOL_TEMPERATURE = 0.2
            const val PROTOCOL_MAX_TOKENS = 1024L
            const val MAX_CORRECTION_ATTEMPTS = 3
            const val CORRECTION_PROMPT =
                "Invalid tool-call format. Reply with the JSON protocol ({\"tool\":\"<name>\",\"args\":{...}} or " +
                    "{\"tools\":[...]}) or plain text."
        }
    }
