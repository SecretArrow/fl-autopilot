package com.secretarrow.flap.di

import com.secretarrow.flap.ai.assistant.AppSettingsTool
import com.secretarrow.flap.ai.assistant.AppSettingsWriteTool
import com.secretarrow.flap.ai.assistant.DiagnosisTool
import com.secretarrow.flap.ai.assistant.LogsTool
import com.secretarrow.flap.ai.assistant.MasterSwitchTool
import com.secretarrow.flap.ai.assistant.MinersTool
import com.secretarrow.flap.ai.assistant.NavigateTool
import com.secretarrow.flap.ai.assistant.NetworkHealthTool
import com.secretarrow.flap.ai.assistant.ServiceControlTool
import com.secretarrow.flap.ai.assistant.SessionsTool
import com.secretarrow.flap.ai.assistant.TaskConfigTool
import com.secretarrow.flap.ai.assistant.TaskListTool
import com.secretarrow.flap.ai.assistant.TaskRunNowTool
import com.secretarrow.flap.ai.assistant.TaskToggleTool
import com.secretarrow.flap.ai.assistant.ToolExecutor
import com.secretarrow.flap.ai.assistant.TransactionsTool
import com.secretarrow.flap.ai.assistant.VouchersTool
import com.secretarrow.flap.ai.assistant.WalletStatusTool
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

/**
 * Every [ToolExecutor] joins the multibound set declared by
 * [AssistantModule.toolExecutors]. All sixteen tools are @Singleton classes
 * with @Inject constructors calling real repositories/DAOs/seams.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AssistantToolsModule {
    @Binds
    @IntoSet
    abstract fun navigateTool(tool: NavigateTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun walletStatusTool(tool: WalletStatusTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun taskListTool(tool: TaskListTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun taskToggleTool(tool: TaskToggleTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun taskRunNowTool(tool: TaskRunNowTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun taskConfigTool(tool: TaskConfigTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun masterSwitchTool(tool: MasterSwitchTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun serviceControlTool(tool: ServiceControlTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun logsTool(tool: LogsTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun sessionsTool(tool: SessionsTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun transactionsTool(tool: TransactionsTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun vouchersTool(tool: VouchersTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun networkHealthTool(tool: NetworkHealthTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun minersTool(tool: MinersTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun diagnosisTool(tool: DiagnosisTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun appSettingsTool(tool: AppSettingsTool): ToolExecutor

    @Binds
    @IntoSet
    abstract fun appSettingsWriteTool(tool: AppSettingsWriteTool): ToolExecutor
}
