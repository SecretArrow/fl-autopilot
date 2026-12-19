package com.secretarrow.flap.di

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.WalletSpendLock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import javax.inject.Singleton

/**
 * Automation wiring: the (possibly empty until Wave 2 binds engines) set of
 * [AutomationTask]s, plus the global [SpendLock] binding.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class TaskModule {
    /** Multibound engine set — engines add themselves with @Binds @IntoSet. */
    @Multibinds
    abstract fun automationTasks(): Set<AutomationTask>

    @Binds
    @Singleton
    abstract fun bindSpendLock(impl: WalletSpendLock): SpendLock
}
