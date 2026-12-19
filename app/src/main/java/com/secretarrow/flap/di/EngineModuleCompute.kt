package com.secretarrow.flap.di

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.engine.BalanceProvider
import com.secretarrow.flap.engine.ChainBalanceProvider
import com.secretarrow.flap.engine.FlopMeshMeshApi
import com.secretarrow.flap.engine.InferenceRunTask
import com.secretarrow.flap.engine.MeshApi
import com.secretarrow.flap.engine.MinerDiscoveryTask
import com.secretarrow.flap.engine.MinerSelectionTask
import com.secretarrow.flap.engine.SessionMonitorTask
import com.secretarrow.flap.engine.SettlementCheckTask
import com.secretarrow.flap.engine.VoucherRulesWatchTask
import com.secretarrow.flap.engine.VoucherSyncTask
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * COMPUTE/MINER/INFERECE/SETTLEMENT/VOUCHER engine wiring (Wave 2, subagent 5):
 *
 *  - interface bindings: [MeshApi] → [FlopMeshMeshApi] and
 *    [BalanceProvider] → [ChainBalanceProvider] (both backed by the shared
 *    [com.secretarrow.flap.core.ChainClients]; engines never touch the
 *    concrete chain clients, so unit tests substitute in-memory fakes);
 *  - all seven automation tasks into the multibound engine set consumed by
 *    [com.secretarrow.flap.automation.AutomationTaskRegistry].
 *
 * [com.secretarrow.flap.engine.SpendingGuard], [com.secretarrow.flap.engine.MinerSelector] and
 * [com.secretarrow.flap.engine.VoucherLedger] are concrete @Singleton classes
 * with @Inject constructors — no separate bindings needed.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EngineModuleCompute {
    @Binds
    @Singleton
    abstract fun bindMeshApi(impl: FlopMeshMeshApi): MeshApi

    @Binds
    @Singleton
    abstract fun bindBalanceProvider(impl: ChainBalanceProvider): BalanceProvider

    @Binds
    @IntoSet
    abstract fun bindMinerDiscoveryTask(task: MinerDiscoveryTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindMinerSelectionTask(task: MinerSelectionTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindInferenceRunTask(task: InferenceRunTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindSessionMonitorTask(task: SessionMonitorTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindSettlementCheckTask(task: SettlementCheckTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindVoucherSyncTask(task: VoucherSyncTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun bindVoucherRulesWatchTask(task: VoucherRulesWatchTask): AutomationTask
}
