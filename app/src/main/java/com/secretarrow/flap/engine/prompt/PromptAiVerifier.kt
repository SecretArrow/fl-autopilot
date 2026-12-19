package com.secretarrow.flap.engine.prompt

import com.secretarrow.flap.ai.AiChatMessage
import com.secretarrow.flap.ai.AiCompletionException
import com.secretarrow.flap.ai.AiPurpose
import com.secretarrow.flap.ai.ChatCompletionService
import com.secretarrow.flap.ai.NoAiKeyAvailable
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The AI half of the uniqueness gate: asks the configured OpenRouter model
 * (ANALYSIS purpose) whether a freshly forged prompt is semantically the
 * same work as a recently sent one.
 *
 * HONEST LAYERING (see [PromptUniquenessLedger]):
 *  - the SHA-256 hash ledger is the DETERMINISTIC exact-text guarantee;
 *  - this class is a BEST-EFFORT semantic heuristic on top — it can be
 *    wrong, and it can be unavailable.
 *
 * Failure posture: ANY failure — AI not configured ([NoAiKeyAvailable]),
 * completion error ([AiCompletionException]), 30s timeout, malformed JSON —
 * returns null. A null verdict never blocks sending the prompt.
 */
@Singleton
class PromptAiVerifier
    @Inject
    constructor(
        private val chat: ChatCompletionService,
    ) {
        /**
         * Compares two prompt texts semantically.
         *
         * Short-circuits: when both texts are equal the answer is trivially
         * similar=1 (the hash ledger already catches this case; this avoids a
         * pointless AI round-trip).
         *
         * @return the parsed verdict, or null on any failure/timeout/not-configured.
         */
        suspend fun assessSimilarity(
            a: String,
            b: String,
        ): SimilarityVerdict? {
            if (a == b) return SimilarityVerdict(similar = true, score = 100, reason = "identical text")
            val reply =
                withTimeoutOrNull(TIMEOUT_MS) {
                    runCatching {
                        chat
                            .complete(
                                purpose = AiPurpose.ANALYSIS,
                                messages =
                                    listOf(
                                        AiChatMessage(
                                            role = "user",
                                            content = comparisonPrompt(a, b),
                                        ),
                                    ),
                                temperature = 0.0,
                                maxTokens = 64,
                            ).content
                    }.getOrNull()
                } ?: return null
            return parseVerdict(reply)
        }

        /** The ANALYSIS-purpose comparison prompt; demands raw JSON only. */
        internal fun comparisonPrompt(
            a: String,
            b: String,
        ): String =
            "Compare the following two prompts given to a language model and decide whether they " +
                "ask for the same piece of work (same task on the same topic), or different work. " +
                "Reply ONLY with JSON, no prose, in exactly this shape: " +
                """{"similar": true|false, "score": 0-100, "reason": "one short sentence"} . """ +
                "score is your similarity confidence 0-100; similar must be true only when a model " +
                "could answer both prompts with essentially the same response.\n\n" +
                "PROMPT A:\n$a\n\nPROMPT B:\n$b"

        /**
         * Defensive JSON parse: accepts a bare object or one embedded in
         * prose; validates ranges; returns null on anything unexpected.
         */
        internal fun parseVerdict(reply: String?): SimilarityVerdict? {
            if (reply.isNullOrBlank()) return null
            val start = reply.indexOf('{')
            val end = reply.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val body = reply.substring(start, end + 1)

            val similar = jsonBool(body, KEY_SIMILAR) ?: return null
            val score = jsonInt(body, KEY_SCORE) ?: return null
            if (score < 0 || score > 100) return null
            val reason = jsonString(body, KEY_REASON) ?: return null
            return SimilarityVerdict(similar = similar, score = score, reason = reason)
        }

        // Minimal hand-rolled JSON field readers (avoids pulling a JSON parser
        // dependency into this class; the object shape is fixed and tiny).
        private fun jsonBool(
            body: String,
            key: String,
        ): Boolean? {
            val idx = body.indexOf("\"$key\"")
            if (idx < 0) return null
            val rest = body.substring(idx).dropWhile { it != ':' }.drop(1)
            return when {
                rest.trimStart().startsWith("true") -> true
                rest.trimStart().startsWith("false") -> false
                else -> null
            }
        }

        private fun jsonInt(
            body: String,
            key: String,
        ): Int? {
            val raw = jsonRawValue(body, key) ?: return null
            return raw.trim().toIntOrNull()
        }

        private fun jsonString(
            body: String,
            key: String,
        ): String? {
            val raw = jsonRawValue(body, key) ?: return null
            val trimmed = raw.trim()
            if (!trimmed.startsWith("\"")) return null
            val endQuote = trimmed.indexOf('"', 1)
            if (endQuote <= 0) return null
            return trimmed.substring(1, endQuote)
        }

        private fun jsonRawValue(
            body: String,
            key: String,
        ): String? {
            val idx = body.indexOf("\"$key\"")
            if (idx < 0) return null
            val rest = body.substring(idx).dropWhile { it != ':' }.drop(1)
            val comma = rest.indexOf(',')
            return if (comma >= 0) rest.substring(0, comma) else rest
        }

        private companion object {
            const val TIMEOUT_MS = 30_000L

            const val KEY_SIMILAR = "similar"

            const val KEY_SCORE = "score"

            const val KEY_REASON = "reason"
        }
    }
