package com.secretarrow.flap.engine.farm

import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TaskId.FARM_SESSION burst executor (playbook §6 "shots"): fires
 * [shotCount] sessions through [SessionRunner], staggered 55 s apart with a
 * 4–9 s jitter (never one burst block — the mailbox/miner rate limits and
 * the chain's per-block contention punish simultaneous opens), all running
 * concurrently after their stagger.
 *
 * Each shot picks the planner's best FITTING candidate not still in flight
 * (round-robin over the fitting list when there are fewer candidates than
 * shots — the planner refreshes before the burst so the list is fresh).
 * The runner records every session/escrow/voucher row; this class only
 * collects the [FarmSessionResult]s.
 *
 * Honest failure isolation: one shot failing never cancels the others
 * (own [SupervisorJob] scope); every result — including
 * [FarmSessionStatus.SKIPPED] guard refusals — is recorded and reported.
 */
@Singleton
class FarmShooter
    @Inject
    constructor(
        private val planner: FarmPlanner,
        private val runner: SessionRunner,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + io)

        private val shotsFlow = MutableStateFlow<List<FarmSessionResult>>(emptyList())

        /** Every recorded shot result of the current/last burst (append-only). */
        val shots: StateFlow<List<FarmSessionResult>> = shotsFlow.asStateFlow()

        private val activeCount = MutableStateFlow(0)

        /** Shots currently in flight (0 between bursts). */
        val activeShotCount: StateFlow<Int> = activeCount.asStateFlow()

        private var burstJob: Job? = null

        /**
         * Fires [shotCount] sessions as [walletAddress] via [mode].
         *
         * Stagger: shot *i* launches after `i × 55 s + jitter(4..9 s)`; shot 0
         * after just the jitter. All shots then run concurrently (each shot's
         * allowance wait is minutes long, so they overlap naturally).
         *
         * The plan is refreshed once up front; shots with no fitting candidate
         * at launch time record an honest SKIPPED result. Returns once every
         * shot has a result (the list is also published to [shots]).
         */
        suspend fun shoot(
            walletAddress: String,
            shotCount: Int,
            mode: ChannelMode = ChannelMode.MESH_GATEWAY,
        ): List<FarmSessionResult> =
            withContext(io) {
                if (shotCount <= 0) return@withContext emptyList()
                // One burst at a time — a second call joins the running one.
                burstJob?.let { existing ->
                    existing.join()
                    return@withContext shotsFlow.value
                }

                val plan = planner.refresh(walletAddress)
                val fitting = plan.fittingCandidates
                val results = MutableList(shotCount) { null as FarmSessionResult? }

                burstJob =
                    scope.launch {
                        val jobs =
                            (0 until shotCount).map { index ->
                                async {
                                    // Stagger: i × 55 s + 4..9 s jitter; shot 0 after the jitter alone.
                                    delay(index * STAGGER_MS + Random.nextLong(JITTER_MIN_MS, JITTER_MAX_MS))
                                    val candidate = fitting.getOrNull(index % fitting.size.coerceAtLeast(1))
                                    val result =
                                        if (candidate == null) {
                                            FarmSessionResult(
                                                status = FarmSessionStatus.SKIPPED,
                                                sessionId = null,
                                                gnTotal = 0,
                                                voucherFlop = 0.0,
                                                message = "no fitting candidate for shot $index (plan has ${fitting.size})",
                                            )
                                        } else {
                                            activeCount.value = activeCount.value + 1
                                            try {
                                                runner.runOneSession(
                                                    walletAddress = walletAddress,
                                                    candidate = candidate,
                                                    mode = mode,
                                                    promptText =
                                                        "farm shot $index: " +
                                                            PromptTexts.SHOT_PROMPTS[index % PromptTexts.SHOT_PROMPTS.size],
                                                )
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                FarmSessionResult(
                                                    status = FarmSessionStatus.FAILED,
                                                    sessionId = null,
                                                    gnTotal = 0,
                                                    voucherFlop = 0.0,
                                                    message = "shot $index crashed: ${e.message ?: e.javaClass.simpleName}",
                                                )
                                            } finally {
                                                activeCount.value = activeCount.value - 1
                                            }
                                        }
                                    results[index] = result
                                    shotsFlow.value = results.filterNotNull()
                                }
                            }
                        jobs.joinAll()
                        shotsFlow.value = results.filterNotNull()
                    }
                try {
                    burstJob?.join()
                } finally {
                    burstJob = null
                }
                shotsFlow.value
            }

        /** Simple real-work prompt seeds (each shot's runner call adds context). */
        private object PromptTexts {
            val SHOT_PROMPTS =
                listOf(
                    "Write a technical briefing on escrow-based payment channels for GPU compute, covering the mechanism, two concrete numeric examples, and the main operational risks.",
                    "Explain Substrate storage layout hashing (twox128 + blake2_128_concat) and derive the exact key bytes for a map item, showing each step.",
                    "Analyze token-bucket rate limiting for public testnet faucets: parameters, abuse cases, and a worked refill calculation.",
                    "Compare Mixture-of-Experts routing strategies at the edge, with the memory/latency arithmetic for a 14B-parameter model.",
                )
        }

        private companion object {
            /** 55 s between shot launches (playbook §6 stagger). */
            const val STAGGER_MS = 55_000L

            /** Jitter window added to each stagger (4–9 s). */
            const val JITTER_MIN_MS = 4_000L
            const val JITTER_MAX_MS = 9_000L
        }
    }
