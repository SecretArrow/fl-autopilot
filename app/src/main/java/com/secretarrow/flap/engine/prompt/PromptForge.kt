package com.secretarrow.flap.engine.prompt

import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/**
 * What the forged prompt is for — recorded in the ledger per row so farm
 * sessions (which deliberately reuse one base brief across 4 turns) can be
 * told apart from single-shot inference prompts.
 */
enum class ForgePurpose {
    /** One-shot inference session prompt (the default). */
    SINGLE_SESSION,

    /** One turn of a multi-turn farm session (40k-token work-order brief). */
    FARM_TURN,
}

/** Parameters of one forge request. */
data class ForgeRequest(
    /** Target prompt length in characters (the forge pads with expanders to reach it). */
    val targetChars: Int = 260,
    val purpose: ForgePurpose = ForgePurpose.SINGLE_SESSION,
    /** null → a fresh cryptographically secure random seed per call. */
    val seed: Long? = null,
)

/** One forged prompt, ready to send. */
data class ForgedPrompt(
    val text: String,
    /** Compact layer tuple, e.g. "A12|B3|C7|D2|E11|F5|v3,v9". */
    val structuralSignature: String,
    /** Chars-based token estimate — see [PromptForge.estimateTokens] (an estimate, not a count). */
    val estimatedTokens: Int,
    /** The nonce line's identifier ("fp-…"), unique per prompt even for identical structural draws. */
    val nonce: String,
)

/**
 * The PromptForge engine: assembles a REAL technical prompt per call by
 * drawing one option from each layer of [PromptCorpus] (32 domains × 14
 * tasks × 16 constraints × 10 personas × 20 modifiers × 24 skeletons × 56
 * ordered vocab pairs ≈ 1.9 × 10^9 structural combinations) plus a unique
 * nonce line.
 *
 * Randomness: a [SecureRandom] (seeded once, per call re-seeded draws come
 * from its stream) whenever [ForgeRequest.seed] is null — production paths
 * never pass a seed; a seeded [Random] is used when reproducibility is
 * requested (tests, deterministic farm sessions).
 *
 * Anti-repetition: the last 64 structural signatures are kept in memory; a
 * draw that repeats one is regenerated (up to 8 times) before being
 * accepted. Exact-text uniqueness is the ledger's job (SHA-256), not the
 * forge's.
 */
@Singleton
class PromptForge
    @Inject
    constructor(
        /** AI semantic gate (null-safe no-op when AI is unconfigured). */
        private val aiVerifier: AiTextVerifier,
    ) {
        private val secureRandom = SecureRandom()

        /** Ring of the last [SIGNATURE_HISTORY] structural signatures drawn. */
        private val recentSignatures = ArrayDeque<String>()

        /**
         * Forges a prompt, verifies it against the [PromptUniquenessLedger]
         * and (when attached) the AI semantic gate, and regenerates on a
         * verdict of "duplicate".
         *
         * Loop budget: at most [request]'s [ForgeRequest]-level attempts
         * (default 12) for hash/structural regeneration, and at most 3 AI
         * rejections before the prompt is accepted anyway with a warning
         * logged (an unverifiable prompt must never block sending — the hash
         * ledger already guarantees exact-text uniqueness).
         *
         * Acceptance: [UniquenessResult.FirstSeen] or
         * [UniquenessResult.StructuralNearMatch] both accept (near-match
         * means the same structure but different text — the nonce guarantees
         * a different hash); only [UniquenessResult.Duplicate] regenerates.
         *
         * The AI gate compares the candidate against the ledger's recent
         * texts (in-memory ring, last 20); a null verdict (timeout / not
         * configured / unparseable) SKIPS the gate entirely.
         */
        suspend fun forgeUntilUnique(
            request: ForgeRequest,
            maxAttempts: Int = 12,
            ledger: PromptUniquenessLedger,
        ): ForgedPrompt {
            var aiRejections = 0
            repeat(maxAttempts) {
                val candidate = forgePrompt(request)
                when (ledger.verifyAndRecord(candidate)) {
                    is UniquenessResult.Duplicate -> return@repeat // regenerate
                    else -> {
                        // Hash layer accepted. Optional AI semantic layer.
                        val recent = ledger.recentTextsForAi().filter { it != candidate.text }
                        var rejectedByAi = false
                        for (other in recent) {
                            val verdict =
                                runCatching { aiVerifier.assessSimilarity(candidate.text, other) }.getOrNull()
                            if (verdict == null) continue // gate skipped
                            if (verdict.similar) {
                                aiRejections++
                                if (aiRejections < MAX_AI_REJECTIONS) {
                                    rejectedByAi = true
                                    break // regenerate
                                }
                                // 3rd rejection: accept anyway, warn, move on.
                                android.util.Log.w(
                                    TAG,
                                    "AI verifier rejected $aiRejections candidates; accepting the " +
                                        "latest (hash-unique) prompt to avoid an infinite loop",
                                )
                                rejectedByAi = false
                                break
                            }
                        }
                        if (!rejectedByAi) return candidate
                    }
                }
            }
            // Exhausted attempts: forge one last ungated prompt (the nonce
            // still guarantees a unique hash with overwhelming probability).
            return forgePrompt(request)
        }

        /**
         * Forges one prompt:
         *
         * 1. draws domain, task, constraint, persona, modifier, skeleton and
         *    an ordered pair of distinct vocabulary terms (all uniform random);
         * 2. regenerates up to 8× when the structural signature repeats one of
         *    the last 64 (in-memory anti-repetition);
         * 3. assembles a coherent 200–320 char technical prompt, padding with
         *    expanders (max 3) when below the target;
         * 4. appends the nonce line `reference: fp-<base36 epoch>-<8 rand chars>`
         *    (~41 bits of entropy) so even identical structural draws never
         *    produce identical text.
         *
         * NOTE: with a fixed seed the nonce is ALSO deterministic (the whole
         * draw stream is), which is what "same seed → same prompt" tests rely
         * on. Without a seed every nonce is unique by construction.
         */
        fun forgePrompt(request: ForgeRequest): ForgedPrompt {
            val random =
                request.seed?.let { Random(it) } ?: secureRandom.asKotlinRandom()
            var attempt = 0
            while (true) {
                val picked = pickLayers(random)
                val signature = buildSignature(picked)
                // Seeded requests bypass the anti-repeat ring entirely: their
                // contract is raw determinism (same seed → same prompt), which
                // the ring would defeat by regenerating a repeated draw.
                if (request.seed != null || signature !in recentSignatures || attempt >= MAX_SIGNATURE_RETRIES) {
                    if (recentSignatures.size >= SIGNATURE_HISTORY) {
                        recentSignatures.removeFirst()
                    }
                    if (request.seed == null) {
                        recentSignatures.addLast(signature)
                    }
                    val text = assemble(picked, request.targetChars, random)
                    return ForgedPrompt(
                        text = text,
                        structuralSignature = signature,
                        estimatedTokens = estimateTokens(text),
                        nonce = picked.nonce,
                    )
                }
                attempt++
            }
        }

        /**
         * Forges the multi-turn farm work-order brief (~40k target tokens).
         *
         * Deterministic per [sessionSeed]: the SAME seed produces the SAME
         * brief (that is how the playbook uses it — one 40k prompt reused for
         * all 4 turns of a session, with a per-turn focus directive appended;
         * see [turnFocusDirective]). [turnIndex] is 1-based (1..4).
         *
         * Structure: title → 8–12 domain deep-dives (task instruction with
         * two vocab terms woven in + one constraint each) → a deliverables
         * section → the per-turn focus directive. Estimated size is
         * `targetTokens × 5.34` chars (calibration: 215,759 chars ≈ 40,367
         * Qwen tokens, the live-verified playbook prompt).
         *
         * HONEST TOKEN ACCOUNTING: [estimatedTokens] is a chars-based
         * ESTIMATE (`length / 5.34`), not a tokenizer count — see
         * [estimateTokens]. It is close for the Qwen tokenizer on English
         * technical prose but never exact.
         */
        fun forgeFarmPrompt(
            targetTokens: Long = DEFAULT_FARM_TARGET_TOKENS,
            turnIndex: Int,
            sessionSeed: Long,
        ): ForgedPrompt {
            val random = Random(sessionSeed)
            val sectionCount = 8 + random.nextInt(5) // 8..12 deep-dives
            val targetChars = (targetTokens * CHARS_PER_TOKEN.toDouble()).toInt()

            val sections = StringBuilder()
            sections
                .append("ENGINEERING WORK ORDER — MULTI-TURN TECHNICAL BRIEF\n")
                .append("Session reference: ")
                .append(farmNonce(random))
                .append("\n\n")
                .append(
                    "You are working through this brief as a multi-turn engagement. Each turn has " +
                        "a focus directive at the end; answer it fully before anything else, using " +
                        "the deep-dives below as the work orders.\n\n",
                )

            val usedDomains = mutableSetOf<Int>()
            var chars = sections.length
            var section = 0
            while (section < sectionCount || chars < targetChars) {
                // Pick the next unused domain (or any domain once all 32 are used).
                var domainIndex = random.nextInt(PromptCorpus.domains.size)
                var guard = 0
                while (domainIndex in usedDomains && usedDomains.size < PromptCorpus.domains.size && guard < 64) {
                    domainIndex = random.nextInt(PromptCorpus.domains.size)
                    guard++
                }
                usedDomains += domainIndex
                val domain = PromptCorpus.domains[domainIndex]
                val task =
                    PromptCorpus.taskInstructions[random.nextInt(PromptCorpus.taskInstructions.size)]
                        .replace("{d2}", PromptCorpus.domains[random.nextInt(PromptCorpus.domains.size)].name)
                val vocab = domain.vocabulary.shuffled(random)
                val v1 = vocab[0]
                val v2 = vocab[1 % vocab.size]
                val constraint = PromptCorpus.constraints[random.nextInt(PromptCorpus.constraints.size)]
                val modifier = PromptCorpus.modifiers[random.nextInt(PromptCorpus.modifiers.size)]

                val body =
                    buildString {
                        append("WORK ORDER ")
                        append(section + 1)
                        append(": ")
                        append(
                            task
                                .replace("{d}", domain.name)
                                .replace("{v1}", v1)
                                .replace("{v2}", v2),
                        )
                        append(" — scope: ")
                        append(modifier)
                        append(". ")
                        append(constraint)
                        append('\n')
                    }
                sections.append(body)
                chars += body.length
                section++
                // Hard safety valve: enough headroom for the 215k-char target
                // (each work order is ~300 chars → ~800 orders) while still
                // bounding a pathological targetChars.
                if (section >= MAX_FARM_SECTIONS) break
            }

            // Deliverables section from the corpus.
            sections.append("\nDELIVERABLES ACROSS THE BRIEF\n")
            PromptCorpus.deliverables
                .shuffled(random)
                .take(3)
                .forEach { sections.append(it).append('\n') }

            // Per-turn focus directive (varies by turnIndex, 1..4).
            sections.append('\n').append(turnFocusDirective(turnIndex)).append('\n')

            val text = sections.toString()
            return ForgedPrompt(
                text = text,
                structuralSignature = "farm|$sessionSeed",
                estimatedTokens = estimateTokens(text),
                nonce = "farm-$sessionSeed-t$turnIndex",
            )
        }

        /** The turn-specific directive appended to the farm brief (turns are 1-based). */
        fun turnFocusDirective(turnIndex: Int): String = PromptCorpus.turnFocus[(turnIndex - 1).coerceIn(0, PromptCorpus.turnFocus.size - 1)]

        /**
         * Chars-based token ESTIMATE: `length / 5.34`. Calibrated against the
         * live-verified playbook prompt (215,759 chars ≈ 40,367 Qwen tokens).
         * This is an estimate, not a tokenizer run — good enough for budget
         * accounting, never for billing.
         */
        fun estimateTokens(text: String): Int = (text.length / CHARS_PER_TOKEN).toInt()

        // ------------------------------------------------------------------
        // internals
        // ------------------------------------------------------------------

        private data class LayerPick(
            val domainIndex: Int,
            val domain: PromptCorpus.Domain,
            val secondDomainIndex: Int,
            val taskIndex: Int,
            val constraintIndex: Int,
            val personaIndex: Int,
            val modifierIndex: Int,
            val skeletonIndex: Int,
            val v1Index: Int,
            val v2Index: Int,
            val nonce: String,
        )

        private fun pickLayers(random: Random): LayerPick {
            val domainIndex = random.nextInt(PromptCorpus.domains.size)
            var secondDomainIndex = random.nextInt(PromptCorpus.domains.size)
            if (secondDomainIndex == domainIndex) {
                secondDomainIndex = (secondDomainIndex + 1 + random.nextInt(PromptCorpus.domains.size - 1)) %
                    PromptCorpus.domains.size
            }
            val vocab = PromptCorpus.domains[domainIndex].vocabulary
            val v1Index = random.nextInt(vocab.size)
            var v2Index = random.nextInt(vocab.size)
            if (v2Index == v1Index) {
                v2Index = (v2Index + 1 + random.nextInt(vocab.size - 1)) % vocab.size
            }
            return LayerPick(
                domainIndex = domainIndex,
                domain = PromptCorpus.domains[domainIndex],
                secondDomainIndex = secondDomainIndex,
                taskIndex = random.nextInt(PromptCorpus.taskInstructions.size),
                constraintIndex = random.nextInt(PromptCorpus.constraints.size),
                personaIndex = random.nextInt(PromptCorpus.personas.size),
                modifierIndex = random.nextInt(PromptCorpus.modifiers.size),
                skeletonIndex = random.nextInt(PromptCorpus.skeletonFragments.size),
                v1Index = v1Index,
                v2Index = v2Index,
                nonce = nonceLine(random),
            )
        }

        /** Builds the final prompt text from one layer pick. */
        private fun assemble(
            pick: LayerPick,
            targetChars: Int,
            random: Random,
        ): String {
            val task =
                PromptCorpus.taskInstructions[pick.taskIndex]
                    .replace("{d}", pick.domain.name)
                    .replace("{d2}", PromptCorpus.domains[pick.secondDomainIndex].name)
                    .replace("{v1}", pick.domain.vocabulary[pick.v1Index])
                    .replace("{v2}", pick.domain.vocabulary[pick.v2Index])

            val parts =
                listOf(
                    PromptCorpus.skeletonFragments[pick.skeletonIndex],
                    task + ", " + PromptCorpus.modifiers[pick.modifierIndex] + ".",
                    PromptCorpus.personas[pick.personaIndex],
                    PromptCorpus.constraints[pick.constraintIndex],
                )

            var text = parts.joinToString(" ")
            // Pad with expanders when under the target. The band floor is
            // MIN_PROMPT_CHARS: a draw whose base layers are too short keeps
            // appending (cycling the shuffled expanders) until it clears the
            // floor; the 3-expander cap only governs padding toward the TARGET.
            val expanders = PromptCorpus.expanders.shuffled(random)
            var used = 0
            while ((text.length < targetChars && used < MAX_EXPANDERS) ||
                (text.length + pick.nonce.length + 1 < MIN_PROMPT_CHARS)
            ) {
                text += " " + expanders[used % expanders.size]
                used++
            }
            // Band normalization: trim whole parts (never mid-word) when the
            // assembled text + nonce overshoots MAX_PROMPT_CHARS, then re-pad
            // with the SHORTEST expanders when it fell under MIN_PROMPT_CHARS.
            var partsList = parts.toMutableList()
            while (text.length + pick.nonce.length + 1 > MAX_PROMPT_CHARS && partsList.size > 1) {
                partsList.removeAt(partsList.size - 1)
                text = partsList.joinToString(" ")
            }
            var padIdx = 0
            val shortExpanders = expanders.sortedBy { it.length }
            while (text.length + pick.nonce.length + 1 < MIN_PROMPT_CHARS) {
                text += " " + shortExpanders[padIdx % shortExpanders.size]
                padIdx++
            }
            return "$text ${pick.nonce}"
        }

        /** "A12|B3|C7|D2|E11|F5|v3,v9" — the compact structural tuple. */
        private fun buildSignature(pick: LayerPick): String =
            "A${pick.domainIndex}|B${pick.taskIndex}|C${pick.constraintIndex}|D${pick.personaIndex}" +
                "|E${pick.modifierIndex}|F${pick.skeletonIndex}|v${pick.v1Index},v${pick.v2Index}"

        /**
         * `reference: fp-<base36 epoch>-<8 rand chars>`. The epoch is drawn
         * from the SAME random stream as the suffix, so a seeded request is
         * fully deterministic (same seed → same nonce); an unseeded request
         * uses SecureRandom-grade entropy for both parts.
         */
        private fun nonceLine(random: Random): String {
            val epoch = random.nextLong().coerceAtLeast(0)
            val suffix =
                (1..NONCE_SUFFIX_CHARS)
                    .map { NONCE_ALPHABET[random.nextInt(NONCE_ALPHABET.length)] }
                    .joinToString("")
            return "fp-${epoch.toString(36)}-$suffix"
        }

        /** Farm session nonce (deterministic from the session seed's draw stream). */
        private fun farmNonce(random: Random): String {
            val suffix =
                (1..NONCE_SUFFIX_CHARS)
                    .map { NONCE_ALPHABET[random.nextInt(NONCE_ALPHABET.length)] }
                    .joinToString("")
            return "fp-farm-$suffix"
        }

        private companion object {
            /** Live-verified calibration: 215,759 chars ≈ 40,367 Qwen tokens. */
            const val CHARS_PER_TOKEN = 5.34

            /** The playbook's live-verified farm prompt token target. */
            const val DEFAULT_FARM_TARGET_TOKENS = 40_367L

            /** In-memory anti-repetition window (structural signatures). */
            const val SIGNATURE_HISTORY = 64

            /** Regeneration budget before accepting a repeated signature. */
            const val MAX_SIGNATURE_RETRIES = 8

            /** At most three depth clauses appended when padding. */
            const val MAX_EXPANDERS = 3

            /** Entropy suffix of the nonce line. */
            const val NONCE_SUFFIX_CHARS = 8

            /** url-safe-ish alphabet for the nonce suffix. */
            const val NONCE_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

            /** Safety valve for farm section count (~300 chars per order). */
            const val MAX_FARM_SECTIONS = 1_000

            /** Hard upper bound for single-session prompts (the 200–320 band). */
            const val MAX_PROMPT_CHARS = 320

            /** Hard lower bound for single-session prompts (the 200–320 band). */
            const val MIN_PROMPT_CHARS = 200

            /** AI rejections before accepting anyway (logged warning). */
            const val MAX_AI_REJECTIONS = 3

            /** Log tag for the AI-gate warnings. */
            const val TAG = "PromptForge"
        }
    }
