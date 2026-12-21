package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.chain.FlConstants
import com.secretarrow.flap.core.data.repo.FaucetRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * FAUCET_CHECK — refresh the cached /limits snapshot (pools, cooldown, queue)
 * so every faucet gate in the app (eligibility, refill, dashboard) works from
 * fresh data instead of a stale one. Read-only: signs and POSTs nothing.
 *
 * The engine also probes the faucet /chain identity (the same endpoint binding
 * [com.secretarrow.flap.core.data.repo.FaucetRepositoryImpl] verifies before
 * anything is signed). A wrong network or genesis hash is surfaced as a
 * TERMINAL error — "fix the endpoint situation, don't keep retrying" — because
 * no faucet task can succeed while it persists. All other failures (offline,
 * 5xx, timeout) are ordinary retryable errors.
 */
@Singleton
class FaucetCheckTask
    @Inject
    constructor(
        private val faucetRepository: FaucetRepository,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.FAUCET_CHECK

        override suspend fun execute(context: TaskContext): TaskOutcome =
            try {
                // Endpoint identity first: a mismatch poisons every faucet task.
                val chain = faucetRepository.faucetChainInfo()
                if (chain.network != NETWORK_TESTNET || !chain.genesisHash.equals(FlConstants.D10_GENESIS_HASH, ignoreCase = true)) {
                    return TaskOutcome.Error(
                        "Faucet chain identity mismatch (network=${chain.network}, genesis=${chain.genesisHash})",
                        terminal = true,
                    )
                }
                val snapshot = faucetRepository.refreshStatus()
                // STABLE message: the pool's remaining FLOP changes with every
                // OTHER user's claim (~1 row/10 s otherwise); the log row only
                // needs to say the refresh worked. Live pool numbers stay in
                // the Faucet screen.
                TaskOutcome.Ok("faucet status refreshed (cooldown ${snapshot.cooldownSeconds}s)")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome.Error(e.message ?: e.javaClass.simpleName, terminal = false)
            }

        private companion object {
            const val NETWORK_TESTNET = "testnet"
        }
    }
