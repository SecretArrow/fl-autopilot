package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.InferenceSession
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TransactionRecord
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import com.secretarrow.flap.engine.prompt.ForgePurpose
import com.secretarrow.flap.engine.prompt.ForgeRequest
import com.secretarrow.flap.engine.prompt.PromptForge
import com.secretarrow.flap.engine.prompt.PromptUniquenessLedger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Forges a distinct, REAL-work inference prompt per session (mode "unique").
 *
 * SUPERSEDED (kept for reference): the PromptForge engine
 * (engine/prompt/PromptForge.kt) replaced this legacy forge in the unique
 * mode path — a six-layer corpus (≈ 1.9 × 10^9 structural combinations)
 * plus a SHA-256 hash ledger and an optional AI semantic gate.
 */
internal object InferencePrompts {
    private val TOPICS =
        listOf(
            "distributed AI inference networks",
            "Substrate-based testnet token economies",
            "sr25519 signature schemes in Polkadot SDK chains",
            "escrow-based payment channels for GPU compute",
            "federated learning vs centralized model serving",
            "zero-knowledge proofs for compute verification",
            "model quantization trade-offs at the edge",
            "speculative decoding for autoregressive LLMs",
            "on-chain voucher ledgers and settlement guarantees",
            "peer-to-peer miner discovery protocols",
            "KV-cache memory management for long contexts",
            "Mixture-of-Experts routing strategies",
            "token bucket rate limiting in public faucets",
            "Byzantine fault tolerance in validator sets",
            "compact BIGNUM encodings in extrinsic payloads",
        )

    private val ANGLES =
        listOf(
            "current state of the art and the main open problems",
            "how the economics work today and where incentives misalign",
            "the security model and its known weaknesses",
            "scalability bottlenecks and promising mitigations",
            "a comparison of the leading implementations and their trade-offs",
            "how a small team would adopt this pragmatically today",
        )

    /**
     * One unique prompt: topic + angle + depth/structure requirements +
     * session-unique id. Always 200+ characters of real, coherent work.
     */
    fun forge(sessionId: String): String {
        val topic = TOPICS[Random.nextInt(TOPICS.size)]
        val angle = ANGLES[Random.nextInt(ANGLES.size)]
        return "Write a technical briefing on $topic, focusing on $angle. " +
            "Cover the core mechanism, at least two concrete examples with numbers, " +
            "and the main risks practitioners should monitor. Be specific and factual; " +
            "where estimates are uncertain, say so explicitly. Session $sessionId."
    }
}

/**
 * TaskId.INFERENCE_RUN — THE spend of the COMPUTE pipeline.
 *
 * Buys exactly one real inference session through flopmesh with real escrow:
 *
 *  a. **Wallet gate** — no wallet → `Skipped`.
 *  b. **Concurrency gate** — an existing PENDING/RUNNING session → `Skipped`
 *     (never a double-buy; the cap is 1 concurrent session — a conservative
 *     default that matches the protocol's settlement cadence and keeps the
 *     escrow exposure bounded while voucher settlement is still being
 *     verified).
 *  c. **Selection** — `minerSelector.selectNow()` (runs the full scoring
 *     inline when the cached selection is null).
 *  d. **Escrow** — the My-Flop v1.19 formula, live-verified against the
 *     indexer: `escrow = min(maxSessionEscrowFlop, max(minEscrowFlop, 0.05))`
 *     (spend the minimal need, never drain the wallet; a large escrow adds no
 *     voucher because `voucher = min(paid, G_n × 2e-8)` is G_n-limited).
 *  e. **SpendingGuard** — every cap (reserve, global daily, task daily,
 *     single-operation) checked immediately before the buy; refusal →
 *     `Skipped(reason)` with NO spend.
 *  f. **Under the spend lock** — `POST /api/session` with the SS58 address,
 *     offer id, escrow as `maxFlop`, model, `maxTokens` (clamped 256..8192)
 *     and the prompt (unique mode: forged per session; fixed mode: the user's
 *     `inferenceFixedPrompt`).
 *  g. **Outcome mapping** — HTTP 200 → persist `SessionEntity(PENDING)` +
 *     `TransactionEntity(SESSION_ESCROW, OUTBOUND)` and post a COMPUTE_MINERS
 *     "Session started" notification; 404/501 → `Skipped` (the session
 *     gateway being down is a normal testnet condition, not an error); any
 *     other code → `Error` (retry with backoff).
 */
@Singleton
class InferenceRunTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val minerSelector: MinerSelector,
        private val spendingGuard: SpendingGuard,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val settingsRepository: SettingsRepository,
        private val notifier: Notifier,
        private val configStore: TaskConfigStore,
        private val promptForge: PromptForge,
        private val promptLedger: PromptUniquenessLedger,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.INFERENCE_RUN

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                TaskOutcome.Error("inference run failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            // (a) A wallet must exist.
            val address = ctx.walletAddress ?: return TaskOutcome.Skipped("no wallet")

            // (b) Never buy when a session is already active (cap = 1).
            val active = sessionDao.active()
            if (active.isNotEmpty()) {
                val session = active.first()
                return TaskOutcome.Skipped(
                    "session already active (offer ${session.offerId}, bought ${ageMinutes(session.boughtAtEpochMs, ctx)} min ago)",
                )
            }

            // (c) Selection — cached or freshly computed inline.
            val selection =
                minerSelector.selected.value
                    ?: minerSelector.selectNow(ctx.now)
                    ?: return TaskOutcome.Skipped("no usable miner offer")

            // (d) Escrow — the live-verified My-Flop formula.
            val settings = settingsRepository.settings.first()
            val escrow =
                minOf(
                    settings.maxSessionEscrowFlop,
                    maxOf(selection.minEscrowFlop, ESCROW_FLOOR_FLOP),
                )

            // (e) SpendingGuard gate — every spend passes here first.
            val config = configStore.configs.first()[taskId]
            val caps =
                SpendCaps(
                    minReserveFlop = config?.minReserveFlop ?: DEFAULT_MIN_RESERVE_FLOP,
                    taskDailyBudgetFlop = config?.maxDailySpendFlop ?: 0.0,
                    maxSingleFlop = settings.maxSessionEscrowFlop,
                )
            val decision = spendingGuard.checkApproval(address, escrow, caps)
            if (!decision.approved) {
                return TaskOutcome.Skipped("spending guard refused: ${decision.reason}")
            }

            // (f) The spend — under the global spend lock, with a fresh op id
            // recorded in the scheduler state lane for idempotency.
            val opId = spendingGuard.newOpId("session")
            val prompt = buildPrompt(settings.inferencePromptMode, settings.inferenceFixedPrompt, opId)
            val maxTokens = settings.inferenceMaxTokens.coerceIn(MIN_TOKENS, MAX_TOKENS)
            configStore.updateState(taskId) { it.copy(pendingOpId = opId) }

            val response =
                ctx.spendLock.withLock {
                    meshApi.buySession(
                        address = address,
                        offerId = selection.offerId,
                        maxFlop = escrow,
                        model = selection.model,
                        maxTokens = maxTokens,
                        prompt = prompt,
                    )
                }

            // (g) Outcome mapping.
            return when {
                response.ok && response.code == 200 -> {
                    val now = ctx.now()
                    val sessionId =
                        sessionDao.insert(
                            InferenceSession(
                                offerId = selection.offerId,
                                minerAddress = selection.minerAddress,
                                model = selection.model,
                                promptChars = prompt.length,
                                maxTokens = maxTokens,
                                escrowFlop = escrow,
                                status = SessionStatus.PENDING,
                                boughtAtEpochMs = now,
                            ).toEntity(),
                        )
                    transactionDao.insert(
                        TransactionRecord(
                            kind = TxKind.SESSION_ESCROW,
                            direction = Direction.OUTBOUND,
                            address = address,
                            counterparty = selection.minerAddress,
                            amountFlop = escrow,
                            chainStatus = "Submitted",
                            submittedAtEpochMs = now,
                            note = "offer ${selection.offerId} op $opId",
                        ).toEntity(),
                    )
                    notifier.post(
                        category = NotifCategory.COMPUTE_MINERS,
                        id = NotifIds.eventId(NotifCategory.COMPUTE_MINERS, SESSION_STARTED_SEQ),
                        title = "Session started",
                        text =
                            "Inference session bought from ${short(selection.minerAddress)} " +
                                "with $escrow FLOP escrow",
                        deeplink = NotifDeeplinks.DASHBOARD,
                    )
                    TaskOutcome.Ok(
                        message = "session bought (offer ${selection.offerId}, escrow $escrow FLOP)",
                        spentFlop = escrow,
                        mutated = true,
                    )
                }

                response.code == 404 || response.code == 501 ->
                    TaskOutcome.Skipped("session gateway unavailable (http ${response.code})")

                else ->
                    TaskOutcome.Error(
                        "session buy failed (http ${response.code}): ${response.body.take(200)}",
                    )
            }
        }

        /**
         * Unique mode forges per-session real work via PromptForge (corpus
         * draw + hash-ledger verification + optional AI semantic gate — see
         * [PromptForge.forgeUntilUnique]); fixed mode uses the user's text.
         */
        private suspend fun buildPrompt(
            mode: String,
            fixedPrompt: String,
            opId: String,
        ): String =
            if (mode.equals(FIXED_MODE, ignoreCase = true) && fixedPrompt.isNotBlank()) {
                fixedPrompt
            } else {
                promptForge
                    .forgeUntilUnique(
                        ForgeRequest(targetChars = 260, purpose = ForgePurpose.SINGLE_SESSION),
                        ledger = promptLedger,
                    ).text
            }

        private fun ageMinutes(
            epochMs: Long,
            ctx: TaskContext,
        ): Long = ((ctx.now() - epochMs) / 60_000L).coerceAtLeast(0L)

        private fun short(address: String): String = if (address.length <= 13) address else "${address.take(6)}…${address.takeLast(6)}"

        private companion object {
            /** My-Flop v1.19 spend floor — the minimal meaningful escrow. */
            const val ESCROW_FLOOR_FLOP = 0.05

            const val MIN_TOKENS = 256
            const val MAX_TOKENS = 8192
            const val DEFAULT_MIN_RESERVE_FLOP = 1.0
            const val FIXED_MODE = "fixed"

            /** Stable notification slot for "session started". */
            const val SESSION_STARTED_SEQ = 2
        }
    }
