package com.secretarrow.flap.ai

import com.secretarrow.flap.core.data.db.AiKeyDao
import com.secretarrow.flap.core.data.db.AiKeyEntity
import com.secretarrow.flap.core.data.db.AiRequestDao
import com.secretarrow.flap.core.data.db.AiRequestEntity
import com.secretarrow.flap.core.notifications.NotifAction
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.testing.FakeCryptoVault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/*
 * In-memory fakes for the OpenRouter AI tests: scriptable [OpenRouterApi],
 * in-memory DAOs (no Room, no Robolectric), a recording [Notifier], and a
 * DataStore-free settings holder. Everything runs on the test dispatcher.
 */

/**
 * Scriptable [OpenRouterApi]: per-key chat results (thrown typed exceptions
 * or successful results), presettable catalog, recorded calls. The plaintext
 * keys passed by AiKeyManager are recorded so tests can assert they never
 * leak into errors or storage.
 */
class FakeOpenRouterApi : OpenRouterApi {
    data class ChatCall(
        val model: String,
        val apiKey: String,
        val temperature: Double?,
        val maxTokens: Long?,
    )

    /** Outcome per key: either a typed OrException to throw or a result to return. */
    val chatResults = mutableMapOf<String, Any>()

    /** Outcome per (key, model): takes precedence over [chatResults]. */
    val chatResultsByModel = mutableMapOf<Pair<String, String>, Any>()

    var modelsResult: List<OrModel> = emptyList()

    var validateResult: MutableMap<String, OrKeyInfo> = mutableMapOf()

    /** Keys that fail validation with 401 (INVALID). */
    var invalidKeys = mutableSetOf<String>()

    val chatCalls = mutableListOf<ChatCall>()
    val validateCalls = mutableListOf<String>()

    override suspend fun validateKey(apiKey: String): OrKeyInfo {
        validateCalls += apiKey
        invalidKeys.firstOrNull { it == apiKey }?.let { throw OrException.OrInvalidKey() }
        return validateResult[apiKey] ?: OrKeyInfo(KeyStatus.VALID, null, null, null, null, null)
    }

    override suspend fun models(): List<OrModel> = modelsResult

    override suspend fun chatCompletion(
        model: String,
        messages: List<AiChatMessage>,
        apiKey: String,
        temperature: Double?,
        maxTokens: Long?,
        promptPricePerMToken: Double,
        completionPricePerMToken: Double,
    ): OrChatResult {
        chatCalls += ChatCall(model, apiKey, temperature, maxTokens)
        val outcome = chatResultsByModel[apiKey to model] ?: chatResults[apiKey]
        when (outcome) {
            is Throwable -> throw outcome
            is OrChatResult ->
                return OrChatResult(
                    content = outcome.content,
                    model = outcome.model,
                    tokensIn = outcome.tokensIn,
                    tokensOut = outcome.tokensOut,
                    costUsd =
                        OpenRouterClient.estimateCost(
                            outcome.tokensIn,
                            outcome.tokensOut,
                            promptPricePerMToken,
                            completionPricePerMToken,
                        ),
                )
            else -> throw OrException.OrServerError(500)
        }
    }
}

/** In-memory [AiKeyDao] (sorted like the SQL: preferred DESC, priority ASC, createdAt ASC). */
class FakeAiKeyDao : AiKeyDao {
    val rows = MutableStateFlow<List<AiKeyEntity>>(emptyList())

    override fun observeAll(): Flow<List<AiKeyEntity>> = rows

    override suspend fun all(): List<AiKeyEntity> = rows.value.sorted()

    override suspend fun get(id: String): AiKeyEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun upsert(key: AiKeyEntity) {
        rows.value = rows.value.filterNot { it.id == key.id } + key
    }

    override suspend fun delete(id: String) {
        rows.value = rows.value.filterNot { it.id == id }
    }

    override suspend fun clear() {
        rows.value = emptyList()
    }

    private fun List<AiKeyEntity>.sorted(): List<AiKeyEntity> =
        sortedWith(
            compareByDescending<AiKeyEntity> { it.preferred }
                .thenBy { it.priority }
                .thenBy { it.createdAtEpochMs },
        )
}

/** In-memory [AiRequestDao] (newest first). */
class FakeAiRequestDao : AiRequestDao {
    val rows = MutableStateFlow<List<AiRequestEntity>>(emptyList())
    private var nextId = 1L

    override fun observeRecent(limit: Int): Flow<List<AiRequestEntity>> = rows.map { list -> list.sortedByDescending { it.atEpochMs }.take(limit) }

    override suspend fun all(): List<AiRequestEntity> = rows.value

    override suspend fun insert(request: AiRequestEntity): Long {
        val id = nextId++
        rows.value = rows.value + request.copy(id = id)
        return id
    }

    override suspend fun pruneKeeping(keep: Int) {
        rows.value = rows.value.sortedByDescending { it.atEpochMs }.take(keep)
    }

    override suspend fun clear() {
        rows.value = emptyList()
    }
}

/** Recording [Notifier] — asserts AI failures surface on the AUTOMATION category. */
class RecordingAiNotifier : Notifier {
    data class Posted(
        val category: NotifCategory,
        val title: String,
        val text: String,
    )

    val posts = mutableListOf<Posted>()

    override fun ensureChannels() = Unit

    override fun areNotificationsEnabled(): Boolean = true

    override fun post(
        category: NotifCategory,
        id: Int,
        title: String,
        text: String,
        deeplink: String,
        ongoing: Boolean,
        actions: List<NotifAction>,
        progress: Pair<Int, Int>?,
    ) {
        posts += Posted(category, title, text)
    }

    override fun postService(
        title: String,
        text: String,
        paused: Boolean,
        actions: List<NotifAction>,
    ) = Unit

    override fun cancel(id: Int) = Unit

    override fun cancelAll() = Unit
}

/** In-memory AiSettingsStore substitute (no DataStore/Context). */
class FakeAiSettingsStore(
    initial: AiSettings = AiSettings(),
) {
    val flow = MutableStateFlow(initial)

    val settings: Flow<AiSettings> = flow

    suspend fun update(transform: (AiSettings) -> AiSettings) {
        flow.value = transform(flow.value)
    }

    suspend fun purposeModel(purpose: AiPurpose): String? = flow.value.perPurposeModels[purpose.name]
}

/** Builds an [AiKeyManager] wired to fakes; the vault is identity (FakeCryptoVault). */
fun fakeKeyManager(
    dao: FakeAiKeyDao = FakeAiKeyDao(),
    api: FakeOpenRouterApi = FakeOpenRouterApi(),
    clock: () -> Long = { 1_000L },
): Pair<AiKeyManager, FakeCryptoVault> {
    val vault = FakeCryptoVault()
    return AiKeyManager(keyDao = dao, vault = vault, api = api, clock = clock) to vault
}

/** Test model helper: free when both prices are 0, else paid. */
fun testModel(
    id: String,
    context: Long = 4096,
    promptPrice: Double = 0.0,
    completionPrice: Double = 0.0,
    provider: String = id.substringBefore('/').ifBlank { "test" },
): OrModel =
    OrModel(
        id = id,
        name = id,
        provider = provider,
        contextLength = context,
        promptPricePerMToken = promptPrice,
        completionPricePerMToken = completionPrice,
        capabilities = listOf("tools"),
        createdAtEpochMs = 0,
    )
