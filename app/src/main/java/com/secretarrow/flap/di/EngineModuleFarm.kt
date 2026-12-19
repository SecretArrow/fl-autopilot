package com.secretarrow.flap.di

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.engine.RecoveryNetworkGate
import com.secretarrow.flap.engine.NetworkMonitor
import com.secretarrow.flap.engine.farm.FarmStrategyTask
import com.secretarrow.flap.engine.farm.CapacityOracle
import com.secretarrow.flap.engine.farm.ChainCapacityOracle
import com.secretarrow.flap.engine.mailbox.HttpMailboxClient
import com.secretarrow.flap.engine.mailbox.MailboxClient
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * FARM engine wiring (Wave 3, farm strategy):
 *
 *  - [MailboxClient] → [HttpMailboxClient]: the live community offer mailbox
 *    (mailbox.testnet.flop.network) + the two miner-endpoint directories;
 *  - [CapacityOracle] → [ChainCapacityOracle]: the three live
 *    `state_getStorage` capacity reads;
 *  - [RecoveryNetworkGate] → [NetworkMonitor]: the shared network deferral
 *    gate consulted by [FarmStrategyTask] (and any later adopter);
 *  - [FarmStrategyTask] into the multibound [AutomationTask] set consumed by
 *    [com.secretarrow.flap.automation.AutomationTaskRegistry].
 *
 * [com.secretarrow.flap.engine.farm.FarmPlanner],
 * [com.secretarrow.flap.engine.farm.SessionRunner] and
 * [com.secretarrow.flap.engine.farm.FarmShooter] are concrete @Singleton
 * classes with @Inject constructors — no separate bindings needed.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EngineModuleFarm {
    @Binds
    @Singleton
    abstract fun bindMailboxClient(impl: HttpMailboxClient): MailboxClient

    @Binds
    @Singleton
    abstract fun bindCapacityOracle(impl: ChainCapacityOracle): CapacityOracle

    @Binds
    @Singleton
    abstract fun bindRecoveryNetworkGate(impl: NetworkMonitor): RecoveryNetworkGate

    @Binds
    @IntoSet
    abstract fun bindFarmStrategyTask(task: FarmStrategyTask): AutomationTask
}
