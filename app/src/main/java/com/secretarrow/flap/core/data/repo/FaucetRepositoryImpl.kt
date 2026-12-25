package com.secretarrow.flap.core.data.repo

import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.FlCoreException
import com.secretarrow.flap.core.chain.FaucetClientV2
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.WalletDao
import com.secretarrow.flap.core.data.model.ClaimEligibility
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimState
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetPoolSnapshot
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.data.model.WalletAccount
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * [FaucetRepository] for the official signed agent-claim protocol (the
 * @flop-labs/sdk `claimTestnetAgentFunds` contract, mirrored by
 * [FaucetClientV2]).
 *
 * The repository is deliberately local-first and honest: every eligibility
 * rule below mirrors a server-side limit, the server always re-checks, and
 * refusals are persisted for the audit trail instead of being hidden. Two
 * storage points carry the state:
 * - `faucet_claim` rows ([FaucetClaimDao]) are the full per-attempt history.
 *   Ambiguous `Unknown` outcomes keep their nonce + signature so [reconcile]
 *   can repeat the exact same request — never a fresh nonce.
 * - the wallet row's `claimStateJson` ([WalletDao.updateClaimState]; the row
 *   itself is owned by the multi-wallet store) caches the cooldown window,
 *   lifetime grant total and the local refill estimate.
 *
 * Pipeline of [claim]: chain-identity check → fresh /limits pre-flight
 * (see the PRE-FLIGHT note in the body — a busy faucet never even gets the
 * POST) → local eligibility → sr25519
 * signature over `flop-faucet-agent/v1|<D10 genesis>|<address>|<nonce>` →
 * POST → persist the [ClaimRecord] → update the wallet claim state → activity
 * log → schedule a follow-up (Retry-After / nextEligibleAt) through
 * [FaucetRetryScheduler] — local refusals included, so a transient failure
 * never stops the auto-claim loop. The seed phrase only ever exists in a local
 * of the signing step: it is never logged, never persisted here, never
 * transmitted.
 */
@Singleton
class FaucetRepositoryImpl
    @Inject
    constructor(
        private val bridge: FlCoreBridge,
        private val walletRepository: WalletRepository,
        private val walletDao: WalletDao,
        private val claimDao: FaucetClaimDao,
        private val activityRepository: ActivityRepository,
        private val retryScheduler: FaucetRetryScheduler,
    ) : FaucetRepository {
        private val statusFlow = MutableStateFlow<FaucetStatusSnapshot?>(null)

        /** Serializes claim pipelines so a double-tap can never double-sign. */
        private val claimMutex = Mutex()

        override val status: StateFlow<FaucetStatusSnapshot?> = statusFlow.asStateFlow()

        /**
         * GET /limits → fresh snapshot. A failure propagates as an exception and
         * the flow keeps the last good value (callers show stale-but-labeled
         * data instead of pretending nothing was known).
         */
        override suspend fun refreshStatus(): FaucetStatusSnapshot =
            withContext(Dispatchers.IO) {
                val snapshot = bridge.faucetStatusV2()
                statusFlow.value = snapshot
                snapshot
            }

        /**
         * The cached /limits snapshot, refreshed when missing or older than
         * [STATUS_STALE_MS] — a day-old snapshot must never gate claims. When
         * the refresh fails, the stale snapshot is kept (labeled by its own
         * asOfEpochMs) and this never crashes: the server re-checks every rule.
         */
        private suspend fun currentSnapshot(): FaucetStatusSnapshot? {
            val cached = statusFlow.value
            if (cached == null || System.currentTimeMillis() - cached.asOfEpochMs > STATUS_STALE_MS) {
                runCatching { refreshStatus() }
            }
            return statusFlow.value
        }

        /**
         * Local, honest eligibility estimate for one wallet. Never a promise —
         * the server has the final word on every rule checked here.
         */
        override suspend fun claimEligibility(accountId: String): ClaimEligibility =
            withContext(Dispatchers.IO) {
                // Background callers (FaucetReadyWorker) may run before any
                // status fetch in this process — hydrate / refresh when stale.
                val account = walletRepository.getAccount(accountId)
                account?.let { eligibility(it, currentSnapshot()) }
                    ?: ClaimEligibility(
                        eligible = false,
                        reason = REASON_ACCOUNT_MISSING,
                        expectedKind = EXPECTED_KIND_STARTER,
                    )
            }

        /**
         * The full claim pipeline for one wallet. [autoTriggered] marks a
         * background (opt-in auto-claim) call; the pipeline is identical — the
         * local eligibility gate below is what makes both callers skip the POST
         * when claiming would be pointless.
         */
        override suspend fun claim(
            accountId: String,
            autoTriggered: Boolean,
        ): ClaimRecord =
            withContext(Dispatchers.IO) {
                claimMutex.withLock {
                    val account =
                        walletRepository.getAccount(accountId)
                            ?: throw FlCoreException("Account not found")
                    // Bind the endpoint to the D10 testnet before anything is
                    // signed (defends against DNS hijack / stale endpoints).
                    val chain = bridge.faucetChainInfo()
                    if (chain.network != NETWORK_TESTNET || !chain.genesisHash.equals(FlConstants.D10_GENESIS_HASH, ignoreCase = true)) {
                        throw FlCoreException("Faucet chain identity mismatch")
                    }
                    // PRE-FLIGHT (live-tuned 2026-12-25): force a FRESH
                    // /limits read before every POST — the signing hold and
                    // the queue-accepting flag change every ~30 s, so the
                    // 15-min staleness window is far too wide (live evidence:
                    // 4/4 claim POSTs were shed pre-origin and the flags
                    // predicted every one; the GET is CF-cached, ≤50–200 ms).
                    // The eligibility rules below then refuse locally on
                    // `signingHeld` / `queue.accepting == false` WITHOUT any
                    // POST — eligibility is kept and the next task tick
                    // re-checks. A failed refresh keeps the last snapshot
                    // (the server re-checks every rule anyway).
                    runCatching { refreshStatus() }
                    val eligibility = eligibility(account, currentSnapshot())
                    if (!eligibility.eligible) {
                        val record = refusedLocally(account, eligibility.reason)
                        // A local refusal must never stop the auto-claim loop:
                        // book a ready-check at the blocker's own retry window
                        // when one exists, else a bounded fallback so a
                        // transient failure (offline /limits, drained pool)
                        // retries instead of silencing the worker forever.
                        retryScheduler.scheduleReadyCheck(
                            eligibility.nextEligibleAtEpochMs ?: (System.currentTimeMillis() + LOCAL_REFUSAL_FALLBACK_MS),
                        )
                        record
                    } else {
                        val nonce = System.currentTimeMillis().toString()
                        val message =
                            listOf(FaucetClientV2.CLAIM_MESSAGE_PREFIX, FlConstants.D10_GENESIS_HASH, account.address, nonce)
                                .joinToString("|")
                        // revealMnemonic already throws a clear FlCoreException
                        // when the seed is not locally available; it propagates.
                        val mnemonic = walletRepository.revealMnemonic(accountId)
                        val signatureHex = bridge.sr25519SignMessage(mnemonic, message)
                        val result =
                            bridge.faucetClaimSigned(
                                account.address,
                                nonce,
                                signatureHex,
                                asyncClaims = chain.asyncClaims == true,
                            )
                        val record = persistClaim(account, nonce, signatureHex, result)
                        val walletState = applyOutcomeToWallet(record, result, countAttempt = true)
                        activityRepository.record(
                            accountId = accountId,
                            address = account.address,
                            kind = ActivityKinds.FAUCET_CLAIM,
                            detail = activityDetail(result, result.tier),
                            freeFlop = null,
                            nonce = null,
                        )
                        scheduleFollowUp(record, result, walletState, statusFlow.value, eligibility.expectedKind)
                        record
                    }
                }
            }

        override fun claimsFor(accountId: String): Flow<List<ClaimRecord>> = claimDao.observeForAccount(accountId).map { rows -> rows.map { it.toRecord() } }

        override fun recentClaims(): Flow<List<ClaimRecord>> = claimDao.observeAll().map { rows -> rows.map { it.toRecord() } }

        /**
         * Closes ambiguous claims by repeating the SAME address + nonce +
         * signature. `Granted`/`Refused` (and captcha-gated `RequiresWeb`) are
         * settled; a still-`Unknown` answer stays open for the next pass.
         * Records older than 48 h are marked reconciled with reason `stale`
         * (their outcome stays Unknown — that is the honest answer) so nothing
         * retries forever. Returns how many records were closed this pass.
         *
         * Serialized under [claimMutex]: periodic and one-shot reconcile
         * workers can interleave with a claim pipeline, and two concurrent
         * passes would double-POST the same nonce and double-count the grant.
         */
        override suspend fun reconcile(): Int =
            withContext(Dispatchers.IO) {
                claimMutex.withLock {
                    var resolved = 0
                    val now = System.currentTimeMillis()
                    for (record in claimDao.allUnreconciled()) {
                        if (now - record.requestedAtEpochMs > RECONCILE_STALE_MS) {
                            claimDao.update(
                                record.copy(
                                    amountFlop = null,
                                    txHash = null,
                                    transferStatus = null,
                                    reason = STALE_REASON,
                                    action = null,
                                    message = "No definitive answer within 48 h — retries abandoned",
                                    retryAfterSeconds = null,
                                    nextEligibleAtEpochMs = null,
                                    nextFreeAtEpochMs = null,
                                    rewardGuidance = null,
                                    inferenceSpendUrl = null,
                                    reconciled = true,
                                ),
                            )
                            resolved++
                            continue
                        }
                        // Reconciliation settles an ambiguous claim with the
                        // SAME address + nonce + signature — never a fresh
                        // nonce. Records that hold an asynchronous-claim
                        // receipt settle on the read-only status lane instead
                        // of re-POSTing.
                        val result =
                            record.receipt?.let { bridge.faucetClaimStatus(it) }
                                ?: bridge.faucetClaimSigned(record.address, record.nonce, record.signatureHex, asyncClaims = true)
                        val settled = result.kind != ClaimOutcomeKind.Unknown
                        claimDao.update(
                            record.copy(
                                outcomeKind = result.kind.name,
                                amountFlop = result.amountFlop,
                                txHash = result.txHash,
                                transferStatus = result.transferStatus,
                                reason = result.reason,
                                action = result.action,
                                message = result.message,
                                retryAfterSeconds = result.retryAfterSeconds,
                                nextEligibleAtEpochMs = result.nextEligibleAtEpochMs,
                                nextFreeAtEpochMs = result.nextFreeAtEpochMs,
                                rewardGuidance = result.rewardGuidance,
                                inferenceSpendUrl = result.inferenceSpendUrl,
                                receipt = result.receipt ?: record.receipt,
                                reconciled = settled,
                            ),
                        )
                        if (settled) {
                            if (result.kind == ClaimOutcomeKind.Granted) {
                                applyOutcomeToWallet(record.toRecord(), result, countAttempt = false)
                            }
                            resolved++
                        }
                    }
                    resolved
                }
            }

        /**
         * Read-only /chain identity probe: the same endpoint binding [claim]
         * verifies (network == testnet AND genesis == D10 genesis) before
         * anything is signed. Engines call this to fail fast with a terminal
         * outcome when the faucet endpoint is not the D10 testnet (stale
         * endpoint config, DNS hijack, wrong deployment).
         */
        override suspend fun faucetChainInfo(): FaucetChainInfo = bridge.faucetChainInfo()

        /**
         * Single-record variant of [reconcile] for the FAUCET_STATUS_VERIFY
         * engine: settles ONE ambiguous claim on the read-only status lane when
         * it holds an asynchronous receipt, else by repeating the SAME address +
         * nonce + signature — never a fresh nonce. A still-`Unknown` answer is
         * returned unreconciled (the next pass retries); a `Granted` outcome is
         * folded into the wallet claim state exactly like [reconcile] does
         * (without counting the attempt twice). Serialized under [claimMutex]
         * so it can never interleave with a claim pipeline or a full reconcile.
         */
        override suspend fun reconcileClaim(record: ClaimRecord): ClaimRecord =
            withContext(Dispatchers.IO) {
                claimMutex.withLock {
                    val row = claimDao.get(record.id)
                    if (row == null || row.reconciled) {
                        return@withLock (row ?: claimDao.allUnreconciled().firstOrNull { it.id == record.id })?.toRecord() ?: record
                    }
                    // Same never-fresh-nonce rule as reconcile(): receipt lane
                    // when the async claim holds a receipt, else re-POST the
                    // identical signed request.
                    val result =
                        row.receipt?.let { bridge.faucetClaimStatus(it) }
                            ?: bridge.faucetClaimSigned(row.address, row.nonce, row.signatureHex, asyncClaims = true)
                    val settled = result.kind != ClaimOutcomeKind.Unknown
                    val updated =
                        row.copy(
                            outcomeKind = result.kind.name,
                            amountFlop = result.amountFlop,
                            txHash = result.txHash,
                            transferStatus = result.transferStatus,
                            reason = result.reason,
                            action = result.action,
                            message = result.message,
                            retryAfterSeconds = result.retryAfterSeconds,
                            nextEligibleAtEpochMs = result.nextEligibleAtEpochMs,
                            nextFreeAtEpochMs = result.nextFreeAtEpochMs,
                            rewardGuidance = result.rewardGuidance,
                            inferenceSpendUrl = result.inferenceSpendUrl,
                            receipt = result.receipt ?: row.receipt,
                            reconciled = settled,
                        )
                    claimDao.update(updated)
                    if (settled && result.kind == ClaimOutcomeKind.Granted) {
                        applyOutcomeToWallet(row.toRecord(), result, countAttempt = false)
                    }
                    updated.toRecord()
                }
            }

        // ------------------------------------------------------------------
        // Eligibility (local, honest — the server re-checks every rule)
        // ------------------------------------------------------------------

        /**
         * Rule order (each rule mirrors a server-side limit; the server
         * re-checks everything and has the final word):
         * 1. missing status snapshot → unknown;
         * 2. faucet not open / not funded → out of funds;
         * 3. SHARED faucet daily budget exhausted → wait for the daily window
         *    (only when the payload advertises a limit: an omitted dailyCap
         *    block stays unknown locally and never blocks);
         * 4. per-wallet 24 h cooldown after the last GRANTED claim;
         * 5. stored next-eligible window from a previous server refusal;
         * 6. the pool of the expected kind (starter → ordinaryStarter, refill →
         *    refill) is drained; the captcha-gated chatStarter pool is never
         *    claimed automatically;
         * 7. refill requires the previous grant to have been spent on inference
         *    first — recomputed LIVE from the current cached balance, never
         *    from the stored refillEligible flag; unknown balance does not
         *    block (the server decides);
         * 8. per-IP grant budget: the server counts GRANTED grants per IP, not
         *    attempts, so the local estimate counts persisted `Granted`
         *    outcomes in the rolling 24 h — a local estimate only (this device
         *    is one IP to the faucet and the server keeps the real count);
         * 9. otherwise eligible.
         */
        private suspend fun eligibility(
            account: WalletAccount,
            snapshot: FaucetStatusSnapshot?,
        ): ClaimEligibility {
            // One row read yields both the cached claim state and the CURRENT
            // cached balance the refill gate recomputes from.
            val row = walletDao.get(account.id)
            val state = decodeClaimState(row?.claimStateJson)
            val freeFlop = row?.balanceFreeFlop?.toDoubleOrNull()
            val expectedKind = if (state == null || state.lifetimeGrantedFlop <= 0L) EXPECTED_KIND_STARTER else EXPECTED_KIND_REFILL
            val now = System.currentTimeMillis()
            val ipGrantsUsed = ipGrantsUsedToday(now)
            val ipBudget = snapshot?.perClient?.ipGrantsPerDay ?: DEFAULT_IP_GRANTS_PER_DAY
            val pool = poolFor(expectedKind, snapshot)
            val cooldownEnd = state?.lastClaimAtEpochMs?.plus((snapshot?.cooldownSeconds ?: 0L) * MILLIS_PER_SECOND)
            val storedWindow = state?.nextEligibleAtEpochMs
            val blocker =
                when {
                    snapshot == null -> Blocker(REASON_STATUS_UNAVAILABLE, null)
                    !snapshot.funded || snapshot.status != FAUCET_STATUS_OPEN -> Blocker(REASON_OUT_OF_FUNDS, null)
                    // The faucet is holding new grants for safety — nothing to
                    // sign until it opens again (watch the announcements).
                    snapshot.signingHeld == true -> Blocker(REASON_SIGNING_HELD, null)
                    // The asynchronous claim queue refuses new work — a POST now
                    // would be shed pre-origin (retryable, never a final refusal).
                    snapshot.queueAccepting == false -> Blocker(REASON_QUEUE_FULL, null)
                    // No advertised limit (omitted dailyCap block) → unknown,
                    // not exhausted — only a real limit can gate the claim.
                    snapshot.dailyCapLimitFlop > 0 && snapshot.dailyCapRemainingFlop <= 0 -> Blocker(REASON_DAILY_CAP, snapshot.dailyCapNextFreeAtEpochMs)
                    cooldownEnd != null && cooldownEnd > now -> Blocker(REASON_COOLDOWN, cooldownEnd)
                    storedWindow != null && storedWindow > now -> Blocker(REASON_NEXT_WINDOW, storedWindow)
                    pool != null && pool.remainingFlop <= 0 -> Blocker("The $expectedKind pool is empty — it refills automatically", pool.nextFreeAtEpochMs)
                    refillNeedsSpend(expectedKind, state, freeFlop, snapshot) -> Blocker(refillSpendReason(snapshot.minimumRefillSpendFlop), null)
                    ipGrantsUsed >= ipBudget -> Blocker(REASON_IP_CAP, null)
                    else -> null
                }
            // Rich info for UI/tools: only meaningful once a snapshot exists.
            val ipUsed = snapshot?.let { ipGrantsUsed }
            val ipCap = snapshot?.perClient?.ipGrantsPerDay
            val poolRemaining = snapshot?.let { pool?.remainingFlop }
            return if (blocker == null) {
                ClaimEligibility(
                    eligible = true,
                    reason = "Ready to claim a $expectedKind grant",
                    expectedKind = expectedKind,
                    ipGrantsUsedToday = ipUsed,
                    ipGrantsPerDay = ipCap,
                    poolRemainingFlop = poolRemaining,
                )
            } else {
                ClaimEligibility(
                    eligible = false,
                    reason = blocker.reason,
                    nextEligibleAtEpochMs = blocker.nextEligibleAtEpochMs,
                    expectedKind = expectedKind,
                    ipGrantsUsedToday = ipUsed,
                    ipGrantsPerDay = ipCap,
                    poolRemainingFlop = poolRemaining,
                )
            }
        }

        /** A blocking eligibility rule with its (optional) retry window. */
        private data class Blocker(
            val reason: String,
            val nextEligibleAtEpochMs: Long?,
        )

        /**
         * Local per-IP grant estimate for the rolling 24 h window: counts only
         * persisted `Granted` outcomes across all wallets, because the server
         * counts granted grants per IP — refused or ambiguous attempts are
         * free. Honest estimate only; the server keeps the authoritative count.
         */
        private suspend fun ipGrantsUsedToday(now: Long): Int =
            claimDao.observeAll().first().count {
                it.outcomeKind == ClaimOutcomeKind.Granted.name && it.requestedAtEpochMs >= now - ROLLING_DAY_MS
            }

        /** The pool the next claim of [expectedKind] draws from (chatStarter is captcha-gated, never automatic). */
        private fun poolFor(
            expectedKind: String,
            snapshot: FaucetStatusSnapshot?,
        ): FaucetPoolSnapshot? =
            when (expectedKind) {
                EXPECTED_KIND_REFILL -> snapshot?.refillPool
                else -> snapshot?.ordinaryStarterPool
            }

        /**
         * True when a refill claim needs the previous grant spent on inference
         * first. The spend estimate is recomputed LIVE from the CURRENT cached
         * balance — `spent = lifetimeGrantedFlop − freeFlop` — instead of
         * trusting the persisted `refillEligible` flag, which only refreshes on
         * claim outcomes and would otherwise keep blocking every refill long
         * after the grant was spent. Unknown balance (no row / unparsable) does
         * not block — the server makes the final call.
         */
        private fun refillNeedsSpend(
            expectedKind: String,
            state: FaucetClaimState?,
            freeFlop: Double?,
            snapshot: FaucetStatusSnapshot,
        ): Boolean =
            expectedKind == EXPECTED_KIND_REFILL &&
                snapshot.rolloverRequiresSpend == true &&
                state != null &&
                state.lifetimeGrantedFlop > 0L &&
                freeFlop != null &&
                state.lifetimeGrantedFlop - freeFlop < snapshot.minimumRefillSpendFlop

        /** Human-readable refill spend gate with a sensibly formatted minimum. */
        private fun refillSpendReason(minimumSpendFlop: Double): String {
            val whole = minimumSpendFlop.isFinite() && minimumSpendFlop == floor(minimumSpendFlop)
            val amount = if (whole) minimumSpendFlop.toLong().toString() else minimumSpendFlop.toString()
            return "Refill requires spending about $amount FLOP of test FLOP on inference first"
        }

        // ------------------------------------------------------------------
        // Combined follow-up scheduling
        // ------------------------------------------------------------------

        /**
         * Schedules ONE follow-up for a persisted claim outcome: the latest of
         * every window the protocol and the snapshot provide — the wallet's
         * cooldown / next-eligible window, the server's Retry-After /
         * nextEligibleAt / nextFreeAt, the expected pool's next free moment and
         * the shared daily-cap window. A refused outcome with no other window
         * falls back to the last granted grant + the per-IP cooldown (the
         * server counts grants per IP). A +30–120 s deterministic pseudo-jitter
         * (from the nonce) spreads retries; the moment is capped at 24 h out.
         * When nothing is known, nothing is scheduled. Ambiguous (`Unknown`)
         * outcomes additionally get a one-shot reconciliation pass in five
         * minutes that repeats the SAME nonce + signature.
         */
        private suspend fun scheduleFollowUp(
            record: ClaimRecord,
            result: FaucetClaimV2Result,
            walletState: FaucetClaimState,
            snapshot: FaucetStatusSnapshot?,
            expectedKind: String,
        ) {
            val now = System.currentTimeMillis()
            val windows =
                listOfNotNull(
                    walletState.nextEligibleAtEpochMs,
                    result.retryAfterSeconds?.let { record.requestedAtEpochMs + it * MILLIS_PER_SECOND },
                    result.nextFreeAtEpochMs,
                    result.nextEligibleAtEpochMs,
                    poolFor(expectedKind, snapshot)?.nextFreeAtEpochMs,
                    snapshot?.dailyCapNextFreeAtEpochMs,
                )
            val fallback = if (result.kind == ClaimOutcomeKind.Refused && windows.isEmpty()) lastGrantCooldownEnd(snapshot) else null
            val nextAttempt =
                (windows.maxOrNull() ?: fallback)
                    ?.plus(jitterMs(record.nonce))
                    ?.coerceAtMost(now + ROLLING_DAY_MS)
            retryScheduler.scheduleReadyCheck(nextAttempt)
            if (result.kind == ClaimOutcomeKind.Unknown) {
                retryScheduler.scheduleReconcileCheck(RECONCILE_CHECK_DELAY_MS)
            }
        }

        /** Deterministic +30–120 s pseudo-jitter derived from the claim nonce. */
        private fun jitterMs(nonce: String): Long {
            val step = (nonce.toLongOrNull() ?: 0L) % JITTER_STEPS
            return JITTER_MIN_MS + step * MILLIS_PER_SECOND
        }

        /**
         * End of the per-IP cooldown for the most recent granted grant (all
         * wallets — the faucet counts per client/IP), used when a refusal
         * carries no window of its own.
         */
        private suspend fun lastGrantCooldownEnd(snapshot: FaucetStatusSnapshot?): Long? {
            val ipCooldownSeconds = snapshot?.perClient?.ipCooldownSeconds ?: return null
            val lastGrantAt =
                claimDao
                    .observeAll()
                    .first()
                    .filter { it.outcomeKind == ClaimOutcomeKind.Granted.name }
                    .maxOfOrNull { it.requestedAtEpochMs } ?: return null
            return lastGrantAt + ipCooldownSeconds * MILLIS_PER_SECOND
        }

        private fun decodeClaimState(raw: String?): FaucetClaimState? = raw?.let { runCatching { json.decodeFromString<FaucetClaimState>(it) }.getOrNull() }

        // ------------------------------------------------------------------
        // Claim outcome bookkeeping
        // ------------------------------------------------------------------

        /** Persists a local refusal (nothing was signed or sent) for the audit trail. */
        private suspend fun refusedLocally(
            account: WalletAccount,
            reason: String,
        ): ClaimRecord {
            val id =
                claimDao.insert(
                    FaucetClaimEntity(
                        accountId = account.id,
                        address = account.address,
                        nonce = "",
                        signatureHex = "",
                        requestedAtEpochMs = System.currentTimeMillis(),
                        outcomeKind = ClaimOutcomeKind.Refused.name,
                        reason = LOCAL_REFUSAL_REASON,
                        message = reason,
                        reconciled = true,
                    ),
                )
            activityRepository.record(
                accountId = account.id,
                address = account.address,
                kind = ActivityKinds.FAUCET_CLAIM,
                detail = "Faucet claim refused: $reason",
                freeFlop = null,
                nonce = null,
            )
            return claimDao.get(id)?.toRecord() ?: throw FlCoreException("Claim record could not be stored")
        }

        /** Persists one POST outcome; Unknown keeps its nonce + signature for [reconcile]. */
        private suspend fun persistClaim(
            account: WalletAccount,
            nonce: String,
            signatureHex: String,
            result: FaucetClaimV2Result,
        ): ClaimRecord {
            val id =
                claimDao.insert(
                    FaucetClaimEntity(
                        accountId = account.id,
                        address = account.address,
                        nonce = nonce,
                        signatureHex = signatureHex,
                        requestedAtEpochMs = System.currentTimeMillis(),
                        outcomeKind = result.kind.name,
                        amountFlop = result.amountFlop,
                        txHash = result.txHash,
                        transferStatus = result.transferStatus,
                        reason = result.reason,
                        action = result.action,
                        message = result.message,
                        retryAfterSeconds = result.retryAfterSeconds,
                        nextEligibleAtEpochMs = result.nextEligibleAtEpochMs,
                        nextFreeAtEpochMs = result.nextFreeAtEpochMs,
                        rewardGuidance = result.rewardGuidance,
                        inferenceSpendUrl = result.inferenceSpendUrl,
                        receipt = result.receipt,
                        reconciled = result.kind != ClaimOutcomeKind.Unknown,
                    ),
                )
            return claimDao.get(id)?.toRecord() ?: throw FlCoreException("Claim record could not be stored")
        }

        /**
         * Folds one outcome into the wallet's cached claim state. [countAttempt]
         * is true for the original pipeline and false for reconciliation, which
         * never counts the same POST twice. Only a `Granted` outcome starts the
         * per-wallet cooldown — refused or ambiguous attempts must never arm
         * the 24h window and mask the server-mandated retry windows. A record
         * older than the state's last claim (a late-resolved 5xx) only adds its
         * confirmed grant amount — the newer claim's timing stands.
         */
        private suspend fun applyOutcomeToWallet(
            record: ClaimRecord,
            result: FaucetClaimV2Result,
            countAttempt: Boolean,
        ): FaucetClaimState {
            val row = walletDao.get(record.accountId)
            val previous = decodeClaimState(row?.claimStateJson)
            val freeFlop = row?.balanceFreeFlop?.toDoubleOrNull()
            val snapshot = statusFlow.value
            val granted = result.kind == ClaimOutcomeKind.Granted
            val grantedAmount = if (granted) result.amountFlop ?: 0L else 0L
            val newerState = previous?.takeIf { it.lastClaimAtEpochMs > record.requestedAtEpochMs }
            val candidate =
                FaucetClaimState(
                    lastOutcomeKind = result.kind.name,
                    // The cooldown anchor stays at the last GRANTED claim; a
                    // refusal keeps whatever earlier grant timing existed.
                    lastClaimAtEpochMs = if (granted) record.requestedAtEpochMs else previous?.lastClaimAtEpochMs ?: 0L,
                    nextEligibleAtEpochMs =
                        when {
                            newerState != null -> newerState.nextEligibleAtEpochMs
                            granted -> record.requestedAtEpochMs + (snapshot?.cooldownSeconds ?: 0L) * MILLIS_PER_SECOND
                            result.reason == AGENT_DAILY_CAP -> result.nextEligibleAtEpochMs
                            // Live-tuned (2026-12-25): a `faucet_busy` refusal
                            // pins the wallet's next-eligible window at
                            // now + max(2×Retry-After, 5 min), DOUBLING per
                            // consecutive busy outcome (capped at 60 min) — the
                            // raw Retry-After (22–36 s observed) re-POSTs into a
                            // queue that drains in minutes-to-hours. Any
                            // non-busy outcome breaks the trailing busy run and
                            // resets the factor (derived from the claim history
                            // itself — see [trailingBusyOutcomes]).
                            isBusyRefusal(result) -> record.requestedAtEpochMs + busyBackoffMs(result)
                            else -> null
                        },
                    lifetimeGrantedFlop = (previous?.lifetimeGrantedFlop ?: 0L) + grantedAmount,
                    claimCount = (previous?.claimCount ?: 0) + if (countAttempt) 1 else 0,
                    refillEligible = refillEstimate(previous, freeFlop, granted, snapshot),
                )
            val state = newerState?.copy(lifetimeGrantedFlop = candidate.lifetimeGrantedFlop) ?: candidate
            walletDao.updateClaimState(record.accountId, json.encodeToString(state))
            return state
        }

        /**
         * Honest local refill estimate: the previous grant counts as spent on
         * inference once the cached free balance dropped at least
         * `minimumRefillSpendFlop` below everything the faucet ever granted.
         * Unknown balance → unknown (null); a grant that just arrived resets it.
         */
        private fun refillEstimate(
            previous: FaucetClaimState?,
            freeFlop: Double?,
            granted: Boolean,
            snapshot: FaucetStatusSnapshot?,
        ): Boolean? =
            when {
                granted -> false
                previous == null || previous.lifetimeGrantedFlop <= 0L -> false
                freeFlop == null -> null
                else -> previous.lifetimeGrantedFlop - freeFlop >= (snapshot?.minimumRefillSpendFlop ?: DEFAULT_MIN_REFILL_SPEND_FLOP)
            }

        // ------------------------------------------------------------------
        // faucet_busy backoff (live-tuned 2026-12-25)
        // ------------------------------------------------------------------

        /** A definitive `faucet_busy` refusal (the reason field is protocol-stable). */
        private fun isBusyRefusal(result: FaucetClaimV2Result): Boolean = result.kind == ClaimOutcomeKind.Refused && result.reason == REASON_FAUCET_BUSY

        /**
         * Backoff after a busy refusal: `max(2 × Retry-After, 5 min)` doubled
         * per CONSECUTIVE busy outcome (this one included), capped at 60 min.
         * The trailing run is read from the persisted claim history — the
         * just-persisted busy row is the newest, so the count is ≥ 1, and any
         * non-busy outcome (granted, other refusal, local refusal) breaks the
         * run and resets the factor on the next busy outcome.
         */
        private suspend fun busyBackoffMs(result: FaucetClaimV2Result): Long {
            val retryAfterMs = (result.retryAfterSeconds ?: 0L) * MILLIS_PER_SECOND
            val base = maxOf(BUSY_BACKOFF_MIN_MS, 2L * retryAfterMs)
            val consecutive = trailingBusyOutcomes().coerceAtLeast(1)
            val factor = 1L shl (consecutive - 1).coerceAtMost(MAX_BACKOFF_POWER)
            return (base * factor).coerceAtMost(BUSY_BACKOFF_MAX_MS)
        }

        /** Length of the trailing run of busy refusals in the claim history (newest first). */
        private suspend fun trailingBusyOutcomes(): Int {
            val history = claimDao.observeAll().first()
            return history.takeWhile { it.outcomeKind == ClaimOutcomeKind.Refused.name && it.reason == REASON_FAUCET_BUSY }.size
        }

        /**
         * Human activity-log detail for one POST outcome. The live success
         * payload also carries a `tier` (e.g. "anon_agent") which is appended
         * when present.
         */
        private fun activityDetail(
            result: FaucetClaimV2Result,
            tier: String? = null,
        ): String =
            when (result.kind) {
                ClaimOutcomeKind.Granted ->
                    buildString {
                        append("Faucet claim granted: ${result.amountFlop ?: 0L} FLOP")
                        tier?.let { append(" (tier $it)") }
                    }
                ClaimOutcomeKind.Refused -> "Faucet claim refused: ${result.reason ?: result.message ?: "unknown reason"}"
                ClaimOutcomeKind.RequiresWeb -> "Faucet claim requires the web faucet (captcha-gated pool)"
                ClaimOutcomeKind.Unknown -> "Faucet claim outcome unknown — it will be retried with the same signature"
            }

        /** Maps a stored row to its public view (legacy outcome names degrade to Unknown). */
        private fun FaucetClaimEntity.toRecord(): ClaimRecord =
            ClaimRecord(
                id = id,
                accountId = accountId,
                address = address,
                nonce = nonce,
                signatureHex = signatureHex,
                requestedAtEpochMs = requestedAtEpochMs,
                kind = runCatching { ClaimOutcomeKind.valueOf(outcomeKind) }.getOrDefault(ClaimOutcomeKind.Unknown),
                amountFlop = amountFlop,
                txHash = txHash,
                transferStatus = transferStatus,
                reason = reason,
                action = action,
                message = message,
                retryAfterSeconds = retryAfterSeconds,
                nextEligibleAtEpochMs = nextEligibleAtEpochMs,
                nextFreeAtEpochMs = nextFreeAtEpochMs,
                rewardGuidance = rewardGuidance,
                inferenceSpendUrl = inferenceSpendUrl,
                reconciled = reconciled,
                receipt = receipt,
            )

        companion object {
            /** Same tolerant Json the rest of the app uses for stored models. */
            private val json = Json { ignoreUnknownKeys = true }

            private const val NETWORK_TESTNET = "testnet"
            private const val FAUCET_STATUS_OPEN = "open"
            private const val EXPECTED_KIND_STARTER = "starter"
            private const val EXPECTED_KIND_REFILL = "refill"
            private const val REASON_ACCOUNT_MISSING = "Account not found"
            private const val REASON_STATUS_UNAVAILABLE = "Faucet status unavailable"
            private const val REASON_OUT_OF_FUNDS = "Faucet is out of funds — wait for a refill"
            private const val REASON_SIGNING_HELD = "The faucet is holding new grants for safety — watch the announcements"
            private const val REASON_QUEUE_FULL = "The claim queue is full right now — the app retries automatically"
            private const val REASON_DAILY_CAP = "Faucet daily budget exhausted — next window opens soon"
            private const val REASON_COOLDOWN = "Per-wallet 24h cooldown active"
            private const val REASON_NEXT_WINDOW = "Next claim window not open yet"
            private const val REASON_IP_CAP = "Daily IP grant budget likely used on this network (local estimate)"
            private const val LOCAL_REFUSAL_REASON = "local_ineligible"
            private const val STALE_REASON = "stale"
            private const val AGENT_DAILY_CAP = "agent_daily_cap"

            /** Protocol-stable refusal reason for a pre-origin capacity shed. */
            private const val REASON_FAUCET_BUSY = "faucet_busy"

            /** First busy backoff floor: 5 minutes (queue drain is minutes-to-hours, never seconds). */
            private const val BUSY_BACKOFF_MIN_MS = 5L * 60 * 1_000

            /** Busy backoff ceiling: 60 minutes. */
            private const val BUSY_BACKOFF_MAX_MS = 60L * 60 * 1_000

            /** Doubling exponent cap (2^6 × 5 min ≫ 60 min, so the ceiling binds first). */
            private const val MAX_BACKOFF_POWER = 6
            private const val DEFAULT_IP_GRANTS_PER_DAY = 3
            private const val DEFAULT_MIN_REFILL_SPEND_FLOP = 0.5
            private const val MILLIS_PER_SECOND = 1_000L
            private const val ROLLING_DAY_MS = 24L * 60 * 60 * 1_000
            private const val RECONCILE_STALE_MS = 48L * 60 * 60 * 1_000
            private const val RECONCILE_CHECK_DELAY_MS = 5L * 60 * 1_000
            private const val JITTER_MIN_MS = 30_000L
            private const val JITTER_STEPS = 91

            /** A /limits snapshot older than this is re-fetched before it gates a claim. */
            private const val STATUS_STALE_MS = 15L * 60 * 1_000

            /**
             * Bounded fallback for local refusals with no eligibility window of
             * their own: 60 s, so the 10-second cadence world keeps retrying
             * quickly instead of going quiet for half an hour (the server's
             * own per-IP cooldown stays the effective rate limiter).
             */
            private const val LOCAL_REFUSAL_FALLBACK_MS = 60L * 1_000
        }
    }
