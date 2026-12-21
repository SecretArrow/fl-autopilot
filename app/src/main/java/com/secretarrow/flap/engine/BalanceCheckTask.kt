package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Manifest-listed deep link to the Wallet screen (flap:// scheme). */
internal const val DEEPLINK_WALLET: String = "flap://wallet"

/**
 * BALANCE_CHECK — poll the on-chain balance (free/reserved/nonce) of the
 * single permanent wallet and keep the cached row fresh.
 *
 * The refresh itself records BALANCE_CHANGED / NONCE_CHANGED activity events
 * (WalletRepositoryImpl compares against the cached baseline), so this engine
 * only needs to refresh and evaluate. When free drops below the user's
 * low-balance threshold a "[FAIL] Low balance" notification is posted on the
 * WALLET_BALANCE channel (high priority by default). Never throws.
 */
@Singleton
class BalanceCheckTask
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val settingsRepository: SettingsRepository,
        private val notifier: Notifier,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.BALANCE_CHECK

        override suspend fun execute(context: TaskContext): TaskOutcome =
            try {
                val account =
                    walletRepository.activeAccount.first()
                        ?: return TaskOutcome.Skipped("no wallet")
                val refreshed = walletRepository.refreshBalance(account.id)
                val balance =
                    refreshed.balance
                        ?: return TaskOutcome.Error("balance unavailable for ${refreshed.address}")
                val free = balance.freeFlop.toDoubleOrNull() ?: 0.0
                val reserved = balance.reservedFlop.toDoubleOrNull() ?: 0.0
                val threshold = settingsRepository.settings.first().lowBalanceThresholdFlop
                if (threshold > 0.0 && free < threshold) {
                    notifier.post(
                        category = NotifCategory.WALLET_BALANCE,
                        id = NotifIds.eventId(NotifCategory.WALLET_BALANCE, LOW_BALANCE_SEQ),
                        title = "$NOTIF_FAIL_PREFIX Low balance",
                        text = "Wallet holds ${formatAmount(free)} FLOP — below the ${formatAmount(threshold)} FLOP threshold. Refill automation will top it up when allowed.",
                        deeplink = DEEPLINK_WALLET,
                    )
                }
                TaskOutcome.Ok(
                    // No nonce in the message: it changes with every submitted
                    // extrinsic, which alone would defeat the log's
                    // consecutive-repeat suppression. The nonce stays visible
                    // on the Wallet card.
                    "balance ${formatAmount(free)} free / ${formatAmount(reserved)} reserved",
                    mutated = true,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome.Error(e.message ?: e.javaClass.simpleName)
            }

        private companion object {
            /** Stable seq → one replaceable low-balance notification (never stacks). */
            const val LOW_BALANCE_SEQ = 0
        }
    }
