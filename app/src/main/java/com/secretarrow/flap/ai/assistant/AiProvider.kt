package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletion
import com.secretarrow.flap.ai.AiPurpose

/**
 * Port interface of the assistant's LLM access. The engine depends on this
 * seam, not on [com.secretarrow.flap.ai.ChatCompletionService] directly, so
 * tests script the model with a fake and production swaps the adapter.
 */
interface AiProvider {
    /** True when at least one usable OpenRouter key is stored. */
    suspend fun isConfigured(): Boolean

    /**
     * Plain completion (no tools) — reserved for future direct uses; the
     * engine's tool loop always goes through [completeWithTools].
     */
    suspend fun complete(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        overrideModelId: String? = null,
        temperature: Double? = null,
        maxTokens: Long? = null,
    ): AiCompletion

    /**
     * Tool-aware completion: advertises [tools] to the model via a compact
     * JSON protocol (see [AiProviderAdapter]) and returns either a plain
     * text answer or a list of parsed tool calls.
     */
    suspend fun completeWithTools(
        purpose: AiPurpose,
        messages: List<AiChatMessage>,
        tools: List<ToolSpec>,
    ): AiToolTurn
}

/** One turn of a tool-aware completion. */
sealed class AiToolTurn {
    /** The model answered in plain text — the turn is finished. */
    data class TextTurn(
        val content: String,
    ) : AiToolTurn()

    /** The model wants tools executed; [calls] is non-empty. */
    data class ToolCallsTurn(
        val calls: List<ToolCall>,
    ) : AiToolTurn()

    /** The provider failed honestly (no key, network, unparseable output). */
    data class ErrorTurn(
        val message: String,
    ) : AiToolTurn()
}

/** One parsed tool call: name + raw JSON args. */
data class ToolCall(
    val name: String,
    val argsJson: String,
)
