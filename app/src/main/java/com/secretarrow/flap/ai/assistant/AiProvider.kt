package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletion
import com.secretarrow.flap.ai.AiPurpose

/**
 * One tool invocation requested by the model in a tool-calling turn.
 *
 * @param id stable id of the call inside its turn ("call-0", "call-1", …).
 * @param name tool name — must match a [ToolSpec.name] in the registry.
 * @param argsJson raw JSON object string with the call arguments
 *   (values are strings; executors parse them defensively).
 */
data class ToolCall(
    val id: String,
    val name: String,
    val argsJson: String,
)

/**
 * One turn of a tool-calling completion. The assistant engine feeds the
 * non-text variants back into the conversation and keeps looping until the
 * model produces a [Text] turn (or an error / the tool budget is exhausted).
 */
sealed interface AiToolTurn {
    /** The model answered with plain text — the final reply of the turn. */
    data class Text(val content: String) : AiToolTurn

    /** The model wants to invoke one or more tools. */
    data class ToolCalls(val calls: List<ToolCall>) : AiToolTurn

    /** The provider failed (no key, every attempt errored, …). */
    data class Error(val message: String) : AiToolTurn
}

/**
 * Thin, assistant-owned contract over the AI platform wave
 * (`com.secretarrow.flap.ai.ChatCompletionService`). The assistant engine
 * depends ONLY on this interface, so the platform wave can keep evolving
 * (or be replaced in tests by a scripted fake) without touching the engine.
 *
 * The production adapter lives in [AiProviderAdapter] — the single file the
 * integration wave needs to touch if the platform API drifts.
 */
interface AiProvider {
    /**
     * Runs one plain chat completion (no tools).
     *
     * @throws com.secretarrow.flap.ai.NoAiKeyAvailable when no API key is stored.
     * @throws com.secretarrow.flap.ai.FreeModeNoModelAvailable free mode on, no free model.
     * @throws com.secretarrow.flap.ai.AiCompletionException every attempt failed.
     */
    suspend fun complete(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        overrideModelId: String? = null,
        temperature: Double? = null,
        maxTokens: Long? = null,
    ): AiCompletion

    /** True when at least one usable API key is stored (assistant usable). */
    suspend fun isConfigured(): Boolean

    /**
     * Runs one tool-calling completion. Implementations may use native
     * OpenRouter/OpenAI function calling when available, or a JSON-protocol
     * prompt fallback (see [AiProviderAdapter] for which path is used).
     *
     * @param tools the registry's tool declarations, rendered into the request.
     * @return the parsed turn: text, tool calls, or a typed error.
     */
    suspend fun completeWithTools(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        tools: List<ToolSpec>,
    ): AiToolTurn
}
