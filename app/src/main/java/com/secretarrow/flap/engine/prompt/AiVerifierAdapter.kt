package com.secretarrow.flap.engine.prompt

import javax.inject.Inject
import javax.inject.Singleton

/**
 * [AiTextVerifier] implementation delegating to [PromptAiVerifier] (a thin
 * adapter: it exists so [PromptForge.forgeUntilUnique] depends on the small
 * [AiTextVerifier] interface, which tests fake, instead of the concrete
 * ChatCompletionService-backed verifier).
 */
@Singleton
class AiVerifierAdapter
    @Inject
    constructor(
        private val verifier: PromptAiVerifier,
    ) : AiTextVerifier {
        override suspend fun assessSimilarity(
            a: String,
            b: String,
        ): SimilarityVerdict? = verifier.assessSimilarity(a, b)
    }
