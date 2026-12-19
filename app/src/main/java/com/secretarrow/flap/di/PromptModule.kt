package com.secretarrow.flap.di

import android.content.Context
import androidx.room.Room
import com.secretarrow.flap.core.data.db.PromptDao
import com.secretarrow.flap.core.data.db.PromptDb
import com.secretarrow.flap.engine.prompt.AiTextVerifier
import com.secretarrow.flap.engine.prompt.AiVerifierAdapter
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * PromptForge wiring (round 2):
 *
 *  - the dedicated [PromptDb] Room database (fl_prompts.db — schema-isolated
 *    from FlDatabase and AiDb, same destructive-on-downgrade-only migration
 *    policy) and its DAO;
 *  - the [AiTextVerifier] binding to [AiVerifierAdapter] (the ChatCompletionService-backed
 *    semantic gate; tests substitute their own fake via the interface).
 *
 * [com.secretarrow.flap.engine.prompt.PromptForge],
 * [com.secretarrow.flap.engine.prompt.PromptUniquenessLedger] and
 * [com.secretarrow.flap.engine.prompt.PromptAiVerifier] are concrete
 * @Singleton classes with @Inject constructors — no explicit providers
 * needed beyond the database and the verifier binding.
 */
@Module
@InstallIn(SingletonComponent::class)
object PromptDbModule {
    /** Separate Room instance for the prompt uniqueness ledger. */
    @Provides
    @Singleton
    fun providePromptDb(
        @ApplicationContext context: Context,
    ): PromptDb =
        Room
            .databaseBuilder(context, PromptDb::class.java, PromptDb.NAME)
            .fallbackToDestructiveMigrationOnDowngrade()
            .build()

    @Provides
    fun providePromptDao(db: PromptDb): PromptDao = db.promptDao()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class PromptBindingsModule {
    /** Production AI semantic gate; unit tests fake the [AiTextVerifier] interface. */
    @Binds
    @Singleton
    abstract fun bindAiTextVerifier(impl: AiVerifierAdapter): AiTextVerifier
}
