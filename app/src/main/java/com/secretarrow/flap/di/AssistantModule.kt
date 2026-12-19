package com.secretarrow.flap.di

import com.secretarrow.flap.ai.assistant.AiProvider
import com.secretarrow.flap.ai.assistant.AiProviderAdapter
import com.secretarrow.flap.ai.assistant.AssistantScheduler
import com.secretarrow.flap.ai.assistant.AssistantSchedulerAdapter
import com.secretarrow.flap.ai.assistant.AssistantServiceController
import com.secretarrow.flap.ai.assistant.AssistantServiceControllerAdapter
import com.secretarrow.flap.ai.assistant.ToolExecutor
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Singleton

/**
 * Assistant wiring:
 *  - the (possibly empty) multibound [ToolExecutor] set consumed by
 *    [com.secretarrow.flap.ai.assistant.AssistantEngine] and
 *    [com.secretarrow.flap.ai.assistant.AutonomousJobs];
 *  - [AiProvider] bound to the ChatCompletionService adapter;
 *  - the two testability seams over [com.secretarrow.flap.automation.SchedulerEngine]
 *    and the autopilot service controls.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AssistantModule {
    /** Multibound tool set — every executor adds itself with @Binds @IntoSet. */
    @Multibinds
    abstract fun toolExecutors(): Set<ToolExecutor>

    @Binds
    @Singleton
    abstract fun bindAiProvider(impl: AiProviderAdapter): AiProvider

    @Binds
    @Singleton
    abstract fun bindAssistantScheduler(impl: AssistantSchedulerAdapter): AssistantScheduler

    @Binds
    @Singleton
    abstract fun bindAssistantServiceController(impl: AssistantServiceControllerAdapter): AssistantServiceController
}
