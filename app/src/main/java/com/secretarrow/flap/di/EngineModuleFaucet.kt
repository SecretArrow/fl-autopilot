package com.secretarrow.flap.di

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.engine.BalanceCheckTask
import com.secretarrow.flap.engine.FaucetCheckTask
import com.secretarrow.flap.engine.FaucetClaimExecutor
import com.secretarrow.flap.engine.FaucetClaimExecutorImpl
import com.secretarrow.flap.engine.FaucetClaimTask
import com.secretarrow.flap.engine.FaucetStatusVerifyTask
import com.secretarrow.flap.engine.RefillCheckTask
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

/**
 * Faucet & refill engine wiring: contributes the five faucet/balance engines
 * to the multibound [AutomationTask] set (looked up by TaskId in
 * AutomationTaskRegistry) and binds the shared [FaucetClaimExecutor] used by
 * both FAUCET_CLAIM and REFILL_CHECK.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EngineModuleFaucet {
    @Binds
    @IntoSet
    abstract fun faucetCheck(t: FaucetCheckTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun faucetClaim(t: FaucetClaimTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun faucetStatusVerify(t: FaucetStatusVerifyTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun balanceCheck(t: BalanceCheckTask): AutomationTask

    @Binds
    @IntoSet
    abstract fun refillCheck(t: RefillCheckTask): AutomationTask

    @Binds
    @Singleton
    abstract fun faucetClaimExecutor(t: FaucetClaimExecutorImpl): FaucetClaimExecutor
}
