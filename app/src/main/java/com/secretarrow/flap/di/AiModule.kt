package com.secretarrow.flap.di

import android.content.Context
import androidx.room.Room
import com.secretarrow.flap.ai.AiKeyManager
import com.secretarrow.flap.ai.ChatCompletionService
import com.secretarrow.flap.ai.OpenRouterApi
import com.secretarrow.flap.ai.OpenRouterClient
import com.secretarrow.flap.core.data.db.AiDb
import com.secretarrow.flap.core.data.db.AiKeyDao
import com.secretarrow.flap.core.data.db.AiRequestDao
import com.secretarrow.flap.core.data.db.AiSessionDao
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * AI (OpenRouter) wiring: the dedicated [AiDb] Room database (same migration
 * policy as FlDatabase — destructive fallback on downgrade only), its DAOs,
 * and the [OpenRouterApi] interface binding. The managers
 * ([AiKeyManager], [ChatCompletionService]) are @Inject constructors with
 * @Singleton scope and need no explicit providers.
 */
/**
 * Wall-clock provider for the AI subsystem ([ChatCompletionService] takes
 * `() -> Long` for testable timestamps). Dagger cannot use Kotlin default
 * parameter values, so the function type needs an explicit binding.
 */
@Module
@InstallIn(SingletonComponent::class)
object AiClockModule {
    @Provides
    @Singleton
    fun provideClock(): () -> Long = System::currentTimeMillis
}

@Module
@InstallIn(SingletonComponent::class)
object AiDbModule {
    /**
     * Separate Room instance for AI data (keys, request history, chat
     * sessions) — schema-isolated from the wallet/automation database.
     */
    @Provides
    @Singleton
    fun provideAiDb(
        @ApplicationContext context: Context,
    ): AiDb =
        Room
            .databaseBuilder(context, AiDb::class.java, AiDb.NAME)
            .fallbackToDestructiveMigrationOnDowngrade()
            .build()

    @Provides
    fun provideAiKeyDao(db: AiDb): AiKeyDao = db.aiKeyDao()

    @Provides
    fun provideAiRequestDao(db: AiDb): AiRequestDao = db.aiRequestDao()

    @Provides
    fun provideAiSessionDao(db: AiDb): AiSessionDao = db.aiSessionDao()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AiBindingsModule {
    /** Production OpenRouter client; tests fake the [OpenRouterApi] interface. */
    @Binds
    @Singleton
    abstract fun bindOpenRouterApi(impl: OpenRouterClient): OpenRouterApi
}
