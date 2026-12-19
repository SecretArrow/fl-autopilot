package com.secretarrow.flap.di

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.engine.BalanceReader
import com.secretarrow.flap.engine.ChainBalanceReader
import com.secretarrow.flap.engine.ChainVoucherSummaryReader
import com.secretarrow.flap.engine.NetworkCheckTask
import com.secretarrow.flap.engine.TxRecoveryTask
import com.secretarrow.flap.engine.VoucherSummaryReader
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * RECOVERY engine wiring:
 *
 *  - interface bindings: [BalanceReader] → [ChainBalanceReader] and
 *    [VoucherSummaryReader] → [ChainVoucherSummaryReader] (both read-only
 *    chain ports from RecoveryPorts.kt, backed by the shared
 *    [com.secretarrow.flap.core.ChainClients]; unit tests substitute fakes);
 *  - [TxRecoveryTask] and [NetworkCheckTask] into the multibound
 *    [AutomationTask] set consumed by
 *    [com.secretarrow.flap.automation.AutomationTaskRegistry]
 *    (NetworkCheckTask was previously unbound — its probes feed the
 *    [com.secretarrow.flap.engine.NetworkMonitor] every engine consults).
 *
 * NOTE: [com.secretarrow.flap.engine.RecoveryNetworkGate] →
 * [com.secretarrow.flap.engine.NetworkMonitor] is NOT bound here — EngineModuleFarm
 * (Wave 3) already owns that binding, and a second one would be a duplicate
 * Hilt binding.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EngineModuleRecovery {
    @Binds
    @Singleton
    abstract fun bindBalanceReader(impl: ChainBalanceReader): BalanceReader

    @Binds
    @Singleton
    abstract fun bindVoucherSummaryReader(impl: ChainVoucherSummaryReader): VoucherSummaryReader

    @Binds
    @IntoSet
    abstract fun bindTxRecoveryTask(task: TxRecoveryTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindNetworkCheckTask(task: NetworkCheckTask): AutomationTask
}
