package com.secretarrow.flap.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskConfigStoreImpl
import com.secretarrow.flap.core.ChainClients
import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.KotlinFlCore
import com.secretarrow.flap.core.RpcKeys
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.KeystoreVault
import com.secretarrow.flap.core.data.db.ActivityEventDao
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationStateDao
import com.secretarrow.flap.core.data.db.BackupRegistryDao
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.FlDatabase
import com.secretarrow.flap.core.data.db.MinerDao
import com.secretarrow.flap.core.data.db.NetworkHealthDao
import com.secretarrow.flap.core.data.db.NotificationHistoryDao
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.WalletDao
import com.secretarrow.flap.core.data.repo.ActivityRepository
import com.secretarrow.flap.core.data.repo.ActivityRepositoryImpl
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.FaucetRepositoryImpl
import com.secretarrow.flap.core.data.repo.FaucetRetryScheduler
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.SettingsRepositoryImpl
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.data.repo.WalletRepositoryImpl
import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.core.notifications.SystemNotifier
import com.secretarrow.flap.work.WorkFaucetRetryScheduler
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

private const val DATASTORE_NAME = "fl_settings"

/** Marker for the verified built-in FLOP testnet RPC endpoints injected into [RpcNodeRegistry]. */
@javax.inject.Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class BuiltInRpcEndpoints

@Module
@InstallIn(SingletonComponent::class)
object DataStoreModule {
    @Provides
    @Singleton
    fun provideDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            // A corrupted preferences file must not crash every DataStore read
            // (Settings would never open); fall back to empty preferences so
            // the app starts with defaults instead.
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            produceFile = { context.preferencesDataStoreFile(DATASTORE_NAME) },
        )

    @Provides
    @Singleton
    fun provideDatabase(
        @ApplicationContext context: Context,
    ): FlDatabase =
        Room
            .databaseBuilder(context, FlDatabase::class.java, FlDatabase.NAME)
            .fallbackToDestructiveMigrationOnDowngrade()
            .build()

    @Provides
    fun provideActivityEventDao(db: FlDatabase): ActivityEventDao = db.activityEventDao()

    @Provides
    fun provideWalletDao(db: FlDatabase): WalletDao = db.walletDao()

    @Provides
    fun provideFaucetClaimDao(db: FlDatabase): FaucetClaimDao = db.faucetClaimDao()

    @Provides
    fun provideAutomationStateDao(db: FlDatabase): AutomationStateDao = db.automationStateDao()

    @Provides
    fun provideMinerDao(db: FlDatabase): MinerDao = db.minerDao()

    @Provides
    fun provideSessionDao(db: FlDatabase): SessionDao = db.sessionDao()

    @Provides
    fun provideTransactionDao(db: FlDatabase): TransactionDao = db.transactionDao()

    @Provides
    fun provideVoucherDao(db: FlDatabase): VoucherDao = db.voucherDao()

    @Provides
    fun provideNetworkHealthDao(db: FlDatabase): NetworkHealthDao = db.networkHealthDao()

    @Provides
    fun provideNotificationHistoryDao(db: FlDatabase): NotificationHistoryDao = db.notificationHistoryDao()

    @Provides
    fun provideAutomationLogDao(db: FlDatabase): AutomationLogDao = db.automationLogDao()

    @Provides
    fun provideBackupRegistryDao(db: FlDatabase): BackupRegistryDao = db.backupRegistryDao()

    @Provides
    @Singleton
    fun provideFlHttp(): FlHttp = FlHttp()

    /**
     * The verified built-in FLOP testnet RPC endpoints — injected (not
     * hard-wired) into [RpcNodeRegistry] so unit tests can pin the candidate
     * pool to their own mock nodes and never touch the real network.
     */
    @Provides
    @Singleton
    @BuiltInRpcEndpoints
    fun provideBuiltInRpcEndpoints(): List<String> = com.secretarrow.flap.core.chain.RpcNodeRegistry.BUILT_IN

    /**
     * Direct client surface for the automation engines. The multi-node RPC
     * provider feeds the [com.secretarrow.flap.core.chain.RpcNodeRegistry]'s
     * ordered candidate list (user customs → auto-selected defaults →
     * faucet-discovered nodes) into the failover-capable SubstrateRpc.
     */
    @Provides
    @Singleton
    fun provideChainClients(
        http: FlHttp,
        rpcNodes: com.secretarrow.flap.core.chain.RpcNodeRegistry,
        dataStore: DataStore<Preferences>,
    ): ChainClients =
        ChainClients(
            http = http,
            rpcUrlsProvider = {
                val custom =
                    runCatching {
                        runBlocking { dataStore.data.first()[RpcKeys.CUSTOM_RPC_URL] }
                    }.getOrNull()
                rpcNodes.setCustomUrls(custom)
                rpcNodes.orderedForFailover()
            },
        )
}

@Module
@InstallIn(SingletonComponent::class)
abstract class BindsModule {
    @Binds
    @Singleton
    abstract fun bindFlCoreBridge(impl: KotlinFlCore): FlCoreBridge

    @Binds
    @Singleton
    abstract fun bindCryptoVault(impl: KeystoreVault): CryptoVault

    @Binds
    @Singleton
    abstract fun bindWalletRepository(impl: WalletRepositoryImpl): WalletRepository

    @Binds
    @Singleton
    abstract fun bindSettingsRepository(impl: SettingsRepositoryImpl): SettingsRepository

    @Binds
    @Singleton
    abstract fun bindActivityRepository(impl: ActivityRepositoryImpl): ActivityRepository

    @Binds
    @Singleton
    abstract fun bindFaucetRepository(impl: FaucetRepositoryImpl): FaucetRepository

    @Binds
    @Singleton
    abstract fun bindFaucetRetryScheduler(impl: WorkFaucetRetryScheduler): FaucetRetryScheduler

    @Binds
    @Singleton
    abstract fun bindTaskConfigStore(impl: TaskConfigStoreImpl): TaskConfigStore

    @Binds
    @Singleton
    abstract fun bindNotifier(impl: SystemNotifier): Notifier
}
