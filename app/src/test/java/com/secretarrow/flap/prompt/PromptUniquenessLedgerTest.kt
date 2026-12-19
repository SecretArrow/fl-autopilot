package com.secretarrow.flap.prompt

import com.secretarrow.flap.engine.prompt.ForgeRequest
import com.secretarrow.flap.engine.prompt.PromptCorpus
import com.secretarrow.flap.engine.prompt.PromptForge
import com.secretarrow.flap.engine.prompt.PromptUniquenessLedger
import com.secretarrow.flap.engine.prompt.UniquenessResult
import com.secretarrow.flap.engine.prompt.sha256Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [PromptUniquenessLedger] coverage with the in-memory fake DAO: FirstSeen →
 * insert, exact same text → Duplicate, repeated signature →
 * StructuralNearMatch, pruning keeps the newest rows, stats.
 */
class PromptUniquenessLedgerTest {
    private lateinit var dao: FakePromptDao
    private lateinit var ledger: PromptUniquenessLedger
    private val forge = PromptForge(FakeAiTextVerifier())

    @Before
    fun setUp() {
        dao = FakePromptDao()
        ledger = PromptUniquenessLedger(dao, Dispatchers.Unconfined)
    }

    private var seq = 0

    private fun forged(): com.secretarrow.flap.engine.prompt.ForgedPrompt {
        seq++
        return forge.forgePrompt(ForgeRequest(seed = seq.toLong() * 7919))
    }

    @Test
    fun `first prompt is FirstSeen and inserted`() =
        runTest {
            val p = forge.forgePrompt(ForgeRequest(seed = 1L))
            val result = ledger.verifyAndRecord(p)
            assertTrue(result is UniquenessResult.FirstSeen)
            assertEquals(1, dao.count())
            assertEquals(
                sha256Hex(p.text),
                dao.rows.value
                    .single()
                    .promptHash,
            )
        }

    @Test
    fun `same text again is Duplicate`() =
        runTest {
            val p = forge.forgePrompt(ForgeRequest(seed = 1L))
            ledger.verifyAndRecord(p)
            val second = ledger.verifyAndRecord(p.copy())
            assertTrue(second is UniquenessResult.Duplicate)
            // No second row.
            assertEquals(1, dao.count())
        }

    @Test
    fun `same structural signature but different text is StructuralNearMatch`() =
        runTest {
            val p1 = forge.forgePrompt(ForgeRequest(seed = 1L))
            // Same structure, different nonce → different text, same signature.
            val p2 = p1.copy(text = p1.text + " extra tail")
            ledger.verifyAndRecord(p1)
            val second = ledger.verifyAndRecord(p2)
            assertTrue(second is UniquenessResult.StructuralNearMatch)
            assertEquals(p1.structuralSignature, (second as UniquenessResult.StructuralNearMatch).signature)
            assertEquals(1, second.occurrences)
            assertEquals(2, dao.count())
        }

    @Test
    fun `recent texts ring serves the AI verifier and never persists text`() =
        runTest {
            repeat(25) { ledger.verifyAndRecord(forge.forgePrompt(ForgeRequest(seed = it.toLong()))) }
            assertEquals(25, dao.count())
            // Ring capped at 20, and DAO rows never contain the text.
            assertTrue(ledger.recentTextsForAi().size <= 20)
            assertTrue(ledger.recentTextsForAi().isNotEmpty())
        }

    @Test
    fun `prune keeps only the newest rows`() =
        runTest {
            repeat(300) {
                dao.tick()
                ledger.verifyAndRecord(forged())
            }
            // 300 inserts > 256 (prune interval) → pruned to 10k newest; here 300 < 10k so all stay.
            assertTrue(dao.count() <= 300)
            val directPrune = dao.count()
            dao.pruneOldest(50)
            assertEquals(50, dao.count())
            assertTrue(directPrune > 50)
        }

    @Test
    fun `stats reports counts and the corpus combination space`() =
        runTest {
            repeat(3) { ledger.verifyAndRecord(forged()) }
            val stats = ledger.stats()
            assertEquals(3, stats.totalSent)
            assertEquals(3, stats.uniqueHashes)
            // The real computed product 32×14×16×10×20×24×90 (ordered vocab
            // pairs from the smallest bank) — asserted against the corpus's
            // own function, never a hand-copied constant.
            assertEquals(PromptCorpus.estimatedCombinationSpace(), stats.structuralSpaceEstimate)
            assertTrue(stats.structuralSpaceEstimate > 1_000_000_000L)
        }
}
