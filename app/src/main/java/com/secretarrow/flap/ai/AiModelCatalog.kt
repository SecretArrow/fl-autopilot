package com.secretarrow.flap.ai

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Raised when FREE MODE is on but no usable free model exists. */
class FreeModeNoModelAvailable(message: String) : Exception(message)

/**
 * Model-catalog filter criteria (search/filter/sort for the model picker).
 */
data class OrModelFilter(
    val query: String? = null,
    val freeOnly: Boolean = false,
    val provider: String? = null,
    val minContext: Long? = null,
)

/**
 * OpenRouter model catalog with a DataStore JSON cache (the full catalog is
 * a list — a JSON string under one key keeps it simple and atomic, with a
 * `fetchedAt` timestamp beside it).
 *
 * FREE MODE resolution ([resolveModel]) — the chain, in order:
 * 1. per-purpose model, when set AND (paid mode OR still free);
 * 2. global default model, when set AND (paid mode OR still free);
 * 3. paid mode: fall back to the auto-pick (largest context, known provider);
 *    FREE MODE: NEVER falls back to a paid model — the auto-pick only
 *    considers free models, and when none exists the chain ends in the typed
 *    [FreeModeNoModelAvailable] error instead of silently paying.
 *
 * "Auto-pick best free": free models with a non-blank provider, largest
 * context first, then newest, then id for stability. `openrouter/auto` is
 * deliberately NOT used: the router may pick a paid model, which would
 * silently spend money in free mode.
 */
@Singleton
class AiModelCatalog
    @Inject
    constructor(
        private val api: OpenRouterApi,
        private val dataStore: DataStore<Preferences>,
        private val settingsStore: AiSettingsStore,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        private val mutex = Mutex()

        /** Cached catalog (empty until the first successful [refresh]). */
        val catalog: Flow<List<OrModel>> =
            dataStore.data.map { prefs -> prefs[KEY_CATALOG]?.let { decode(it) } ?: emptyList() }

        /** Epoch ms of the last successful catalog refresh (null = never). */
        val fetchedAtEpochMs: Flow<Long?> = dataStore.data.map { prefs -> prefs[KEY_FETCHED_AT] }

        /** The free subset of the catalog ([OrModel.isFree]: BOTH prices zero). */
        val freeModels: Flow<List<OrModel>> = catalog.map { models -> models.filter { it.isFree } }

        /**
         * Fetches the live catalog from OpenRouter and replaces the cache.
         * Throws the typed [OrException] on network/server failure (cache is
         * kept untouched then).
         */
        suspend fun refresh(): List<OrModel> {
            val models = api.models()
            mutex.withLock {
                dataStore.edit { prefs ->
                    prefs[KEY_CATALOG] = json.encodeToString(ListSerializer(OrModel.serializer()), models)
                    prefs[KEY_FETCHED_AT] = clock()
                }
            }
            return models
        }

        /**
         * Applies [filter] to [models] (query matches id or name,
         * case-insensitive). Sorting: free first, then name.
         */
        fun filter(
            models: List<OrModel>,
            filter: OrModelFilter,
        ): List<OrModel> {
            val query = filter.query?.trim()?.lowercase()
            return models
                .asSequence()
                .filter { !filter.freeOnly || it.isFree }
                .filter { filter.provider.isNullOrBlank() || it.provider.equals(filter.provider, ignoreCase = true) }
                .filter { filter.minContext == null || it.contextLength >= filter.minContext }
                .filter { query.isNullOrEmpty() || it.id.lowercase().contains(query) || it.name.lowercase().contains(query) }
                .sortedWith(compareByDescending<OrModel> { it.isFree }.thenBy { it.name.lowercase() })
                .toList()
        }

        /**
         * Resolves the concrete model id for one request. See class KDoc for
         * the full chain; in FREE MODE the result is GUARANTEED to be a
         * currently-free catalog model (or this throws
         * [FreeModeNoModelAvailable]).
         *
         * @param catalogModels snapshot to resolve against (avoids re-reading
         *   DataStore per attempt); when empty the cached flow is read once.
         */
        suspend fun resolveModel(
            purpose: AiPurpose,
            settings: AiSettings,
            catalogModels: List<OrModel>? = null,
        ): String {
            val models = catalogModels ?: catalog.first()
            val freeMode = settings.freeModeOnly
            val byId = models.associateBy { it.id }

            fun usable(id: String?): Boolean {
                if (id.isNullOrBlank()) return false
                val model = byId[id] ?: return !freeMode // unknown id: paid mode may try it, free mode may not
                return !freeMode || model.isFree
            }

            // 1. per-purpose model
            settings.perPurposeModels[purpose.name]?.let { purposeId ->
                if (usable(purposeId)) return purposeId
            }
            // 2. global default model
            settings.defaultModelId?.let { defaultId ->
                if (usable(defaultId)) return defaultId
            }
            // 3. auto-pick
            val candidates = if (freeMode) models.filter { it.isFree } else models
            val best = autoPick(candidates)
            if (best != null) return best.id
            throw if (freeMode) {
                FreeModeNoModelAvailable(
                    "Free mode is ON but no free model is available (catalog size ${models.size}); " +
                        "refresh the catalog or disable free mode",
                )
            } else {
                FreeModeNoModelAvailable("No model available (catalog size ${models.size}); refresh the catalog")
            }
        }

        /**
         * Re-resolves a FREE model after the previously-selected one turned
         * out unavailable: same chain, but the failed id is excluded from the
         * auto-pick so a flaky free model is not re-selected forever.
         *
         * @param catalogModels snapshot to resolve against; when null the
         *   cached flow is read once.
         */
        suspend fun resolveFreeModelExcluding(
            purpose: AiPurpose,
            settings: AiSettings,
            excludeModelId: String,
            catalogModels: List<OrModel>? = null,
        ): String {
            val models = catalogModels ?: catalog.first()
            val free = models.filter { it.isFree && it.id != excludeModelId }
            val byId = free.associateBy { it.id }
            settings.perPurposeModels[purpose.name]?.let { purposeId -> if (byId[purposeId] != null) return purposeId }
            settings.defaultModelId?.let { defaultId -> if (byId[defaultId] != null) return defaultId }
            val best = autoPick(free)
                ?: throw FreeModeNoModelAvailable(
                    "Free mode is ON and model $excludeModelId is unavailable; no alternative free model",
                )
            return best.id
        }

        /** Pricing of one model for cost estimation (null when not cataloged). */
        suspend fun pricingOf(modelId: String): Pair<Double, Double>? =
            catalog.first().firstOrNull { it.id == modelId }?.let { it.promptPricePerMToken to it.completionPricePerMToken }

        /** Auto-pick: largest context first, then newest, then id (deterministic). */
        private fun autoPick(models: List<OrModel>): OrModel? =
            models
                .filter { it.provider.isNotBlank() }
                .sortedWith(
                    compareByDescending<OrModel> { it.contextLength }
                        .thenByDescending { it.createdAtEpochMs }
                        .thenBy { it.id },
                )
                .firstOrNull()

        private fun decode(raw: String): List<OrModel> =
            runCatching { json.decodeFromString(ListSerializer(OrModel.serializer()), raw) }.getOrNull() ?: emptyList()

        companion object {
            private val KEY_CATALOG = stringPreferencesKey("ai_model_catalog")
            private val KEY_FETCHED_AT = longPreferencesKey("ai_model_catalog_fetched_at")
            private val json = Json { ignoreUnknownKeys = true }
        }
    }
