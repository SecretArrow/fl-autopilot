package com.secretarrow.flap.prompt

import com.secretarrow.flap.engine.prompt.AiTextVerifier
import com.secretarrow.flap.engine.prompt.ForgeRequest
import com.secretarrow.flap.engine.prompt.PromptForge
import com.secretarrow.flap.engine.prompt.PromptUniquenessLedger
import com.secretarrow.flap.engine.prompt.SimilarityVerdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The forgeUntilUnique AI-gate logic with a constructor-injected fake
 * [AiTextVerifier]: similar → regenerate, dissimilar → accept, null → gate
 * skipped, and the 3-rejection cap prevents an infinite loop. (The verifier
 * is a constructor dependency of [PromptForge] now — each test builds its own
 * forge with the verdict behaviour it needs.)
 */
class PromptAiVerifierTest {
    private fun ledger() = PromptUniquenessLedger(FakePromptDao(), Dispatchers.Unconfined)

    private fun forgeWith(verifier: AiTextVerifier): PromptForge = PromptForge(verifier)

    @Test
    fun `null verdicts skip the gate and accept`() =
        runTest {
            val forge = forgeWith(FakeAiTextVerifier().apply { default = null })
            val l = ledger()
            l.verifyAndRecord(forge.forgePrompt(ForgeRequest(seed = 100L)))
            val p = forge.forgeUntilUnique(ForgeRequest(seed = 5L), ledger = l)
            assertTrue(p.text.isNotEmpty())
        }

    @Test
    fun `dissimilar verdict accepts`() =
        runTest {
            val forge =
                forgeWith(FakeAiTextVerifier().apply { default = SimilarityVerdict(false, 5, "different work") })
            val l = ledger()
            l.verifyAndRecord(forge.forgePrompt(ForgeRequest(seed = 100L)))
            val p = forge.forgeUntilUnique(ForgeRequest(seed = 6L), ledger = l)
            assertTrue(p.text.isNotEmpty())
        }

    @Test
    fun `similar verdicts regenerate then accept a dissimilar candidate`() =
        runTest {
            // Two rejections, then a dissimilar verdict accepts — exercises the
            // regeneration path without tripping the Log.w "accept anyway"
            // branch (android.util.Log is not mocked in unit tests).
            val fake =
                FakeAiTextVerifier().apply {
                    queue += SimilarityVerdict(true, 99, "same work")
                    queue += SimilarityVerdict(true, 98, "same work again")
                    default = SimilarityVerdict(false, 10, "different work")
                }
            val forge = forgeWith(fake)
            val l = ledger()
            l.verifyAndRecord(forge.forgePrompt(ForgeRequest(seed = 100L)))
            val p = forge.forgeUntilUnique(ForgeRequest(seed = 7L), ledger = l)
            assertTrue(p.text.isNotEmpty())
            assertTrue(fake.calls.isNotEmpty())
        }

    @Test
    fun `verdict null after exceptions never blocks`() =
        runTest {
            val throwing =
                object : AiTextVerifier {
                    override suspend fun assessSimilarity(
                        a: String,
                        b: String,
                    ): SimilarityVerdict? = throw IllegalStateException("boom")
                }
            val forge = forgeWith(throwing)
            val l = ledger()
            l.verifyAndRecord(forge.forgePrompt(ForgeRequest(seed = 100L)))
            val p = forge.forgeUntilUnique(ForgeRequest(seed = 8L), ledger = l)
            assertTrue(p.text.isNotEmpty())
        }

    @Test
    fun `a null-verdict verifier runs the forge pure`() =
        runTest {
            val forge = forgeWith(FakeAiTextVerifier().apply { default = null })
            val p = forge.forgeUntilUnique(ForgeRequest(seed = 9L), ledger = ledger())
            assertTrue(p.text.length in 200..320)
        }
}
