package com.secretarrow.flap.engine.prompt

/**
 * Optional semantic-similarity gate for freshly forged prompts.
 *
 * Implementations compare two prompt texts and return whether they look like
 * the same work (an AI heuristic) — or `null` when they cannot answer
 * (not configured, timeout, parse failure). A `null` verdict NEVER blocks
 * sending: the hash ledger alone already guarantees exact-text uniqueness;
 * this gate is a best-effort extra.
 */
interface AiTextVerifier {
    /**
     * @return a [SimilarityVerdict], or null when the verdict is unavailable
     *   (AI off, no key, timeout, malformed reply). Null means "no opinion",
     *   never "similar".
     */
    suspend fun assessSimilarity(
        a: String,
        b: String,
    ): SimilarityVerdict?
}

/** One AI similarity judgment. */
data class SimilarityVerdict(
    /** True when the AI judges the two prompts semantically near-identical. */
    val similar: Boolean,
    /** 0–100 AI-claimed similarity confidence. */
    val score: Int,
    /** One-line AI justification (display/debug only). */
    val reason: String,
)
