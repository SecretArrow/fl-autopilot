package com.secretarrow.flap.prompt

import com.secretarrow.flap.engine.prompt.ForgePurpose
import com.secretarrow.flap.engine.prompt.ForgeRequest
import com.secretarrow.flap.engine.prompt.PromptForge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PromptForge] coverage: 500-iteration uniqueness sweep (distinct texts,
 * lengths within 200–320, unique nonces), same-seed determinism, structural
 * signature format, and the farm prompt (sane token estimate, per-turn focus
 * variation, per-sessionSeed determinism).
 */
class PromptForgeTest {
    private val forge = PromptForge(FakeAiTextVerifier())

    @Test
    fun `500 iterations - all texts distinct, lengths in range, nonces unique`() {
        val texts = HashSet<String>()
        val nonces = HashSet<String>()
        repeat(500) {
            val f = PromptForge(FakeAiTextVerifier())
            val p = f.forgePrompt(ForgeRequest(targetChars = 260))
            assertTrue("length ${p.text.length} out of 200..320: ${p.text.take(60)}", p.text.length in 200..320)
            assertTrue(texts.add(p.text))
            assertTrue(nonces.add(p.nonce))
            assertTrue(p.nonce.startsWith("fp-"))
            assertTrue(p.text.endsWith(p.nonce))
            assertTrue(p.estimatedTokens > 0)
        }
    }

    @Test
    fun `structural signature has the compact layer tuple format`() {
        repeat(20) {
            val sig = forge.forgePrompt(ForgeRequest()).structuralSignature
            val parts = sig.split('|')
            assertEquals(7, parts.size)
            assertTrue(parts[0].startsWith("A"))
            assertTrue(parts[1].startsWith("B"))
            assertTrue(parts[2].startsWith("C"))
            assertTrue(parts[3].startsWith("D"))
            assertTrue(parts[4].startsWith("E"))
            assertTrue(parts[5].startsWith("F"))
            assertTrue(parts[6].startsWith("v"))
            assertTrue(parts[6].contains(','))
        }
    }

    @Test
    fun `same seed produces the same prompt`() {
        repeat(20) {
            // A FRESH forge per draw: the shared instance's 64-signature
            // anti-repeat ring would (by design) regenerate a repeated
            // structural draw, breaking raw determinism of the draw stream.
            val f = PromptForge(FakeAiTextVerifier())
            val a = f.forgePrompt(ForgeRequest(seed = 42L + it))
            val b = f.forgePrompt(ForgeRequest(seed = 42L + it))
            assertEquals(a.text, b.text)
            assertEquals(a.structuralSignature, b.structuralSignature)
            assertEquals(a.nonce, b.nonce)
        }
    }

    @Test
    fun `different seeds usually produce different prompts`() {
        val a = forge.forgePrompt(ForgeRequest(seed = 1L))
        val b = forge.forgePrompt(ForgeRequest(seed = 2L))
        assertNotEquals(a.text, b.text)
    }

    @Test
    fun `farm prompt - deterministic per sessionSeed, sane token estimate`() {
        val t1 = forge.forgeFarmPrompt(turnIndex = 1, sessionSeed = 77L)
        val t1again = forge.forgeFarmPrompt(turnIndex = 1, sessionSeed = 77L)
        assertEquals(t1.text, t1again.text)
        assertEquals(t1.estimatedTokens, t1again.estimatedTokens)

        // ~40k token target → chars/5.34 in a plausible band (say 25k..60k).
        assertTrue(t1.estimatedTokens in 25_000..60_000)
        assertTrue(t1.text.contains("ENGINEERING WORK ORDER"))
        assertTrue(t1.text.contains("DELIVERABLES ACROSS THE BRIEF"))
        // Honest estimate: consistent with the calibration constant.
        assertEquals((t1.text.length / 5.34).toInt(), forge.estimateTokens(t1.text))
    }

    @Test
    fun `farm prompt - turnIndex changes only the focus directive`() {
        val base1 = forge.forgeFarmPrompt(turnIndex = 1, sessionSeed = 9L)
        val base2 = forge.forgeFarmPrompt(turnIndex = 2, sessionSeed = 9L)
        val base3 = forge.forgeFarmPrompt(turnIndex = 3, sessionSeed = 9L)
        val base4 = forge.forgeFarmPrompt(turnIndex = 4, sessionSeed = 9L)

        // Strip the trailing focus line → identical brief body.
        fun body(p: com.secretarrow.flap.engine.prompt.ForgedPrompt) =
            p.text
                .substringBefore("Turn 1 focus:")
                .substringBefore("Turn 2 focus:")
                .substringBefore("Turn 3 focus:")
                .substringBefore("Turn 4 focus:")
        assertEquals(body(base1), body(base2))
        assertEquals(body(base2), body(base3))
        assertEquals(body(base3), body(base4))

        // Each turn carries its own directive.
        assertTrue(base1.text.contains("Turn 1 focus:"))
        assertTrue(base2.text.contains("Turn 2 focus:"))
        assertTrue(base3.text.contains("Turn 3 focus:"))
        assertTrue(base4.text.contains("Turn 4 focus:"))
    }

    @Test
    fun `estimateTokens is a chars-based estimate`() =
        runTest {
            assertEquals(0, forge.estimateTokens("abc")) // 3/5.34 → 0
            assertEquals(187, forge.estimateTokens("x".repeat(1000)))
        }

    @Test
    fun `forgeUntilUnique without AI returns a valid prompt`() =
        runTest {
            val ledger =
                com.secretarrow.flap.engine.prompt
                    .PromptUniquenessLedger(FakePromptDao(), Dispatchers.Unconfined)
            val p = forge.forgeUntilUnique(ForgeRequest(targetChars = 260, purpose = ForgePurpose.SINGLE_SESSION), ledger = ledger)
            assertTrue(p.text.length in 200..320)
        }
}
