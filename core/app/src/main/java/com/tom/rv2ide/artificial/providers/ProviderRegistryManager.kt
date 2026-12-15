/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.providers

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.tom.rv2ide.artificial.discovery.ModelDiscoveryService
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Storage abstraction so [ProviderRegistryManager] can run both on Android SharedPreferences
 * and in pure JVM unit tests.
 */
interface KeyValueStore {
    fun getString(key: String, default: String?): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

class SharedPrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String, default: String?): String? = prefs.getString(key, default)
    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

class InMemoryKeyValueStore(initial: Map<String, Any> = emptyMap()) : KeyValueStore {
    private val map = initial.toMutableMap()
    override fun getString(key: String, default: String?): String? = map[key] as? String ?: default
    override fun putString(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
    override fun getBoolean(key: String, default: Boolean): Boolean = map[key] as? Boolean ?: default
    override fun putBoolean(key: String, value: Boolean) {
        map[key] = value
    }
}

/**
 * Manages AI provider profiles, cached discovered models, active provider/model selection,
 * and safe migration from legacy ACS settings.
 */
class ProviderRegistryManager(
    private val store: KeyValueStore,
    private val discoveryService: ModelDiscoveryService = ModelDiscoveryService(),
    private val context: Context? = null
) {

    constructor(
        context: Context?,
        discoveryService: ModelDiscoveryService = ModelDiscoveryService()
    ) : this(
        store = if (context != null) {
            SharedPrefsKeyValueStore(PreferenceManager.getDefaultSharedPreferences(context.applicationContext))
        } else {
            InMemoryKeyValueStore()
        },
        discoveryService = discoveryService,
        context = context?.applicationContext
    )

    companion object {
        private const val KEY_PROFILES_JSON = "roxum_ai_provider_profiles_v1"
        private const val KEY_MODEL_CACHE_PREFIX = "roxum_ai_models_cache_v1_"
        private const val KEY_MIGRATED_V1 = "roxum_ai_migrated_v1"
        private const val LEGACY_PROVIDER_KEY = "ai_provider_name"
        private const val LEGACY_MODEL_KEY = "ai_agent_model_name"
        private const val LEGACY_LOCAL_URL_KEY = "local_llm_base_url"
        private const val LEGACY_LOCAL_MODEL_KEY = "local_llm_model_name"

        @Volatile
        private var instance: ProviderRegistryManager? = null

        val onProviderOrModelChanged = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)

        fun notifyProviderOrModelChanged() {
            onProviderOrModelChanged.tryEmit(Unit)
        }

        @Synchronized
        fun getInstance(context: Context): ProviderRegistryManager {
            instance?.let { return it }
            SecureKeyStore.init(context.applicationContext)
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            return ProviderRegistryManager(SharedPrefsKeyValueStore(prefs)).also {
                instance = it
            }
        }

        @Synchronized
        fun setInstanceForTesting(manager: ProviderRegistryManager?) {
            instance = manager
        }
    }

    init {
        ensureInitializedAndMigrated()
    }

    val onProviderOrModelChanged: kotlinx.coroutines.flow.SharedFlow<Unit>
        get() = Companion.onProviderOrModelChanged

    fun notifyProviderOrModelChanged() {
        Companion.notifyProviderOrModelChanged()
    }

    @Synchronized
    private fun ensureInitializedAndMigrated() {
        val rawProfiles = store.getString(KEY_PROFILES_JSON, null)
        val alreadyMigrated = store.getBoolean(KEY_MIGRATED_V1, false)

        if (rawProfiles.isNullOrBlank()) {
            val legacyLocalUrl = store.getString(LEGACY_LOCAL_URL_KEY, null)
            val legacyLocalModel = store.getString(LEGACY_LOCAL_MODEL_KEY, null)
            val activeLegacyProvider = store.getString(LEGACY_PROVIDER_KEY, "gemini") ?: "gemini"
            val activeLegacyModel = store.getString(LEGACY_MODEL_KEY, null)

            val defaults = ProviderTemplates.allDefaultProfiles(legacyLocalUrl, legacyLocalModel).map { profile ->
                if (profile.id == activeLegacyProvider && !activeLegacyModel.isNullOrBlank()) {
                    profile.copy(selectedModelId = activeLegacyModel)
                } else {
                    profile
                }
            }
            saveProfilesInternal(defaults)
            store.putBoolean(KEY_MIGRATED_V1, true)
        } else {
            // Merge any newly introduced preset templates (e.g. Antigravity) without overwriting existing profiles
            val current = getAllProfiles().toMutableList()
            val existingIds = current.map { it.id.lowercase() }.toSet()
            val legacyLocalUrl = store.getString(LEGACY_LOCAL_URL_KEY, null)
            val legacyLocalModel = store.getString(LEGACY_LOCAL_MODEL_KEY, null)
            var changed = false
            for (preset in ProviderTemplates.allDefaultProfiles(legacyLocalUrl, legacyLocalModel)) {
                if (preset.id.lowercase() !in existingIds) {
                    current.add(preset)
                    changed = true
                }
            }

            // Upgrade legacy Antigravity profiles to daily CloudCode PA endpoint
            val agyIdx = current.indexOfFirst { it.id.equals("antigravity", ignoreCase = true) || it.id.equals("agy", ignoreCase = true) }
            if (agyIdx >= 0) {
                val existingAgy = current[agyIdx]
                if (existingAgy.baseUrl.contains("generativelanguage.googleapis.com") ||
                    existingAgy.chatEndpointPath.contains("chat/completions") ||
                    (existingAgy.baseUrl.contains("cloudcode-pa.googleapis.com") && !existingAgy.baseUrl.contains("daily-cloudcode-pa"))
                ) {
                    val freshAgy = ProviderTemplates.defaultAntigravity().copy(
                        enabled = existingAgy.enabled,
                        selectedModelId = existingAgy.selectedModelId.ifBlank { "gemini-3.8-flash-tiered" }
                    )
                    current[agyIdx] = freshAgy
                    changed = true
                }
            }
            val xkrioIdx = current.indexOfFirst { it.id.equals("xkrio", ignoreCase = true) || it.id.equals("xkiro", ignoreCase = true) }
            if (xkrioIdx >= 0) {
                val existing = current[xkrioIdx]
                val badModel = existing.selectedModelId.contains(":free") || existing.selectedModelId.isBlank() || existing.selectedModelId == "deepseek/deepseek-v4.1-flash:free"
                val newModel = if (badModel) "deepseek/deepseek-chat" else existing.selectedModelId
                val freshXkiro = existing.copy(
                    id = "xkiro",
                    displayName = "xKiro AI",
                    baseUrl = if (existing.baseUrl.isBlank()) "https://api.xkiro.com/v1" else existing.baseUrl,
                    selectedModelId = newModel
                )
                current[xkrioIdx] = freshXkiro
                changed = true
            }
            if (changed) {
                saveProfilesInternal(current)
            }
            if (!alreadyMigrated) {
                store.putBoolean(KEY_MIGRATED_V1, true)
            }
        }
    }

    @Synchronized
    fun getAllProfiles(): List<ProviderProfile> {
        val raw = store.getString(KEY_PROFILES_JSON, null)
        if (raw.isNullOrBlank()) return ProviderTemplates.allDefaultProfiles()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<ProviderProfile>()
            var needsResave = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                var profile = ProviderProfile.fromJson(obj)
                if (profile.id.equals("antigravity", ignoreCase = true) || profile.id.equals("agy", ignoreCase = true)) {
                    if (profile.baseUrl.contains("cloudcode-pa.googleapis.com") && !profile.baseUrl.contains("daily-cloudcode-pa")) {
                        profile = profile.copy(
                            baseUrl = "https://daily-cloudcode-pa.googleapis.com",
                            modelsEndpointPath = "/v1internal:fetchAvailableModels",
                            chatEndpointPath = "/v1internal:streamGenerateContent?alt=sse"
                        )
                        needsResave = true
                    }
                }
                list.add(profile)
            }
            if (needsResave) {
                saveProfilesInternal(list)
            }
            if (list.isEmpty()) ProviderTemplates.allDefaultProfiles() else list
        } catch (_: Exception) {
            ProviderTemplates.allDefaultProfiles()
        }
    }

    fun getEnabledProfiles(): List<ProviderProfile> {
        return getAllProfiles().filter { it.enabled }
    }

    fun getProfile(providerId: String): ProviderProfile? {
        val canonicalId = when (providerId.lowercase()) {
            "anthropic" -> "claude"
            "xkrio" -> "xkiro"
            else -> providerId
        }
        return getAllProfiles().firstOrNull { it.id.equals(canonicalId, ignoreCase = true) }
    }

    @Synchronized
    fun saveProfile(profile: ProviderProfile) {
        val list = getAllProfiles().toMutableList()
        val index = list.indexOfFirst { it.id.equals(profile.id, ignoreCase = true) }
        if (index >= 0) {
            list[index] = profile
        } else {
            list.add(profile)
        }
        saveProfilesInternal(list)

        // If this is the active provider, sync selected model to legacy key for backward compatibility
        if (getActiveProviderId().equals(profile.id, ignoreCase = true)) {
            val effectiveModel = profile.getEffectiveModelId()
            if (effectiveModel.isNotBlank()) {
                store.putString(LEGACY_MODEL_KEY, effectiveModel)
            }
        }
    }

    @Synchronized
    fun removeProfile(providerId: String): Boolean {
        val existingProfile = getProfile(providerId)
        val list = getAllProfiles().toMutableList()
        val removed = list.removeAll { it.id.equals(providerId, ignoreCase = true) }
        if (removed) {
            if (list.isEmpty()) {
                list.addAll(ProviderTemplates.allDefaultProfiles())
            }
            saveProfilesInternal(list)
            SecureKeyStore.clearProviderApiKey(providerId)
            clearCachedModels(providerId, existingProfile)
            if (getActiveProviderId().equals(providerId, ignoreCase = true)) {
                val next = list.first()
                setActiveProviderAndModel(next.id, next.getEffectiveModelId())
            }
        }
        return removed
    }

    fun getActiveProviderId(): String {
        val saved = store.getString(LEGACY_PROVIDER_KEY, "gemini") ?: "gemini"
        return if (saved == "anthropic") "claude" else saved
    }

    fun getActiveProfile(): ProviderProfile {
        val activeId = getActiveProviderId()
        return getProfile(activeId) ?: getAllProfiles().first()
    }

    fun getActiveModelId(): String {
        val profile = getActiveProfile()
        val effective = profile.getEffectiveModelId()
        if (effective.isNotBlank()) return effective
        return store.getString(LEGACY_MODEL_KEY, "gemini-2.5-flash") ?: "gemini-2.5-flash"
    }

    @Synchronized
    fun setActiveProvider(providerId: String) {
        val canonical = when (providerId.lowercase()) {
            "anthropic" -> "claude"
            "xkrio" -> "xkiro"
            else -> providerId
        }
        store.putString(LEGACY_PROVIDER_KEY, canonical)
        val profile = getProfile(canonical)
        if (profile != null) {
            val model = profile.getEffectiveModelId()
            if (model.isNotBlank()) {
                store.putString(LEGACY_MODEL_KEY, model)
            }
        }
        notifyProviderOrModelChanged()
    }

    @Synchronized
    fun setActiveModel(modelId: String) {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return
        store.putString(LEGACY_MODEL_KEY, trimmed)
        val activeProfile = getActiveProfile()
        saveProfile(activeProfile.copy(selectedModelId = trimmed))
        notifyProviderOrModelChanged()
    }

    @Synchronized
    fun setActiveProviderAndModel(providerId: String, modelId: String) {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        store.putString(LEGACY_PROVIDER_KEY, canonical)
        val trimmedModel = modelId.trim()
        if (trimmedModel.isNotEmpty()) {
            store.putString(LEGACY_MODEL_KEY, trimmedModel)
        }
        val profile = getProfile(canonical)
        if (profile != null && trimmedModel.isNotEmpty()) {
            saveProfile(profile.copy(selectedModelId = trimmedModel))
        }
        notifyProviderOrModelChanged()
    }

    fun isProfileConfigured(providerId: String): Boolean {
        val profile = getProfile(providerId) ?: return false
        if (!profile.enabled) return false
        if (profile.baseUrl.isBlank()) return false
        return when (profile.authStyle) {
            AuthStyle.NONE -> true
            else -> SecureKeyStore.hasProviderApiKey(profile.id)
        }
    }

    /**
     * Builds a model cache key scoped by canonical provider ID plus a normalized hash
     * of `(baseUrl + protocol)` so endpoints and proxies never collide.
     */
    private fun buildModelCacheKey(providerId: String, profile: ProviderProfile? = getProfile(providerId)): String {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        val normUrl = profile?.baseUrl?.trim()?.trimEnd('/')?.lowercase(java.util.Locale.ROOT).orEmpty()
        val normProto = profile?.protocol?.name?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        val scopeInput = "$normUrl|$normProto"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(scopeInput.toByteArray(Charsets.UTF_8))
        val hexHash = digest.take(12).joinToString("") { "%02x".format(it) }
        return "$KEY_MODEL_CACHE_PREFIX${canonical}_$hexHash"
    }

    /**
     * Returns cached models for [providerId]. Does NOT make any network call.
     */
    fun getCachedModels(providerId: String): List<DiscoveredModel> {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        val profile = getProfile(canonical)
        val raw = store.getString(buildModelCacheKey(canonical, profile), null)
        val cached = if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optJSONObject(idx)?.let { DiscoveredModel.fromJson(it) }
                }
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val manual = profile?.manualModelIdOverride?.trim().orEmpty()
        val selected = profile?.selectedModelId?.trim().orEmpty()

        val result = cached.toMutableList()
        if (manual.isNotEmpty() && result.none { it.id == manual }) {
            result.add(
                0,
                DiscoveredModel(
                    providerId = canonical,
                    id = manual,
                    displayName = manual,
                    isManualEntry = true
                )
            )
        }
        if (selected.isNotEmpty() && result.none { it.id == selected }) {
            result.add(
                DiscoveredModel(
                    providerId = canonical,
                    id = selected,
                    displayName = selected,
                    isManualEntry = true
                )
            )
        }
        return result
    }

    /**
     * Filters available models for [providerId] by search query across ID, display name, and description.
     */
    fun searchModels(providerId: String, query: String): List<DiscoveredModel> {
        val all = getCachedModels(providerId)
        val q = query.trim().lowercase()
        if (q.isEmpty()) return all
        return all.filter { m ->
            m.id.lowercase().contains(q) ||
                m.displayName.lowercase().contains(q) ||
                (m.description?.lowercase()?.contains(q) == true)
        }
    }

    /**
     * Resolves the effective [ModelCapabilities] for the given provider and model ID,
     * applying any explicit user overrides configured on the profile.
     */
    fun getEffectiveModelCapabilities(providerId: String, modelId: String): ModelCapabilities {
        val profile = getProfile(providerId)
        val catalogCaps = try {
            com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance().getCapabilities(modelId, providerId)
        } catch (_: Exception) {
            ModelCapabilities()
        }
        val cached = getCachedModels(providerId).firstOrNull { it.id == modelId }?.capabilities
        val baseCaps = cached ?: catalogCaps

        val effectiveVision = if (catalogCaps.supportsVision == TriStateCapability.SUPPORTED || baseCaps.supportsVision == TriStateCapability.SUPPORTED) {
            TriStateCapability.SUPPORTED
        } else if (baseCaps.supportsVision != TriStateCapability.UNKNOWN) {
            baseCaps.supportsVision
        } else {
            catalogCaps.supportsVision
        }

        val effectiveTools = if (profile?.userOverrideToolCalling != null && profile.userOverrideToolCalling != TriStateCapability.UNKNOWN) {
            profile.userOverrideToolCalling
        } else if (catalogCaps.supportsToolCalling == TriStateCapability.SUPPORTED || baseCaps.supportsToolCalling == TriStateCapability.SUPPORTED) {
            TriStateCapability.SUPPORTED
        } else if (baseCaps.supportsToolCalling != TriStateCapability.UNKNOWN) {
            baseCaps.supportsToolCalling
        } else {
            catalogCaps.supportsToolCalling
        }

        val effectiveThinking = if (catalogCaps.supportsThinking == TriStateCapability.SUPPORTED || baseCaps.supportsThinking == TriStateCapability.SUPPORTED) {
            TriStateCapability.SUPPORTED
        } else if (baseCaps.supportsThinking != TriStateCapability.UNKNOWN) {
            baseCaps.supportsThinking
        } else {
            catalogCaps.supportsThinking
        }

        val effectiveCtx = profile?.userOverrideContextLength ?: baseCaps.contextLength ?: catalogCaps.contextLength
        val effectiveMaxOut = profile?.maxTokens?.takeIf { it > 0 }
            ?: baseCaps.maxOutputTokens?.takeIf { it > 0 }
            ?: catalogCaps.maxOutputTokens?.takeIf { it > 0 }

        val groundingSupport = if (profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableNativeGeminiGrounding) {
            TriStateCapability.SUPPORTED
        } else {
            baseCaps.supportsSearchGrounding
        }

        val effectiveInMods = when (effectiveVision) {
            TriStateCapability.SUPPORTED -> listOf("text", "image")
            TriStateCapability.UNSUPPORTED -> listOf("text")
            TriStateCapability.UNKNOWN -> baseCaps.inputModalities ?: catalogCaps.inputModalities
        }

        return baseCaps.copy(
            contextLength = effectiveCtx,
            maxOutputTokens = effectiveMaxOut,
            supportsToolCalling = effectiveTools,
            supportsThinking = effectiveThinking,
            supportsSearchGrounding = groundingSupport,
            inputModalities = effectiveInMods
        )
    }

    @Synchronized
    fun saveCachedModels(providerId: String, models: List<DiscoveredModel>) {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        val arr = JSONArray()
        models.forEach { arr.put(it.toJson()) }
        store.putString(buildModelCacheKey(canonical), arr.toString())
    }

    @Synchronized
    fun clearCachedModels(providerId: String) {
        clearCachedModels(providerId, getProfile(providerId))
    }

    private fun clearCachedModels(providerId: String, profile: ProviderProfile?) {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        store.putString(buildModelCacheKey(canonical, profile), null)
        store.putString("$KEY_MODEL_CACHE_PREFIX$canonical", null)
    }

    /**
     * Refreshes the provider's model catalogue from its configured live endpoint and updates cache & status.
     */
    suspend fun refreshModelsForProfile(profileId: String): ModelDiscoveryResult {
        val profile = getProfile(profileId)
            ?: return ModelDiscoveryResult(
                status = DiscoveryStatus.NETWORK_ERROR,
                errorMessage = "Provider profile '$profileId' not found."
            )
        val apiKey = SecureKeyStore.getProviderApiKey(profile.id)
        val result = discoveryService.discoverModels(profile, apiKey)

        val now = System.currentTimeMillis()
        val updatedProfile = if (result.isSuccess) {
            saveCachedModels(profile.id, result.models)
            val currentSelected = profile.selectedModelId.trim()
            val newSelected = when {
                currentSelected.isNotEmpty() && result.models.any { it.id == currentSelected } -> currentSelected
                currentSelected.isNotEmpty() && !profile.manualModelIdOverride.isNullOrBlank() -> currentSelected
                result.models.isNotEmpty() && currentSelected.isEmpty() -> result.models.first().id
                else -> currentSelected
            }
            profile.copy(
                selectedModelId = newSelected,
                lastDiscoveryStatus = result.status,
                lastDiscoveryTimeMs = now,
                lastDiscoveryError = null
            )
        } else {
            profile.copy(
                lastDiscoveryStatus = result.status,
                lastDiscoveryTimeMs = now,
                lastDiscoveryError = result.errorMessage
            )
        }
        saveProfile(updatedProfile)
        return result
    }

    suspend fun testProfileConnection(profile: ProviderProfile, overrideApiKey: String? = null): ConnectionTestResult {
        val key = overrideApiKey ?: SecureKeyStore.getProviderApiKey(profile.id)
        val now = System.currentTimeMillis()
        val disc = discoveryService.discoverModels(profile, key, maxPages = 1)
        if (disc.isSuccess && disc.models.isNotEmpty() && getProfile(profile.id) != null) {
            saveCachedModels(profile.id, disc.models)
        }
        val result = when (disc.status) {
            DiscoveryStatus.SUCCESS, DiscoveryStatus.EMPTY -> ConnectionTestResult(
                success = true,
                httpStatusCode = disc.httpStatusCode,
                latencyMs = disc.latencyMs,
                message = "Connected successfully (${disc.models.size} models discovered in ${disc.latencyMs}ms).",
                discoveredModelCount = disc.models.size
            )
            DiscoveryStatus.UNSUPPORTED_ENDPOINT -> ConnectionTestResult(
                success = false,
                httpStatusCode = disc.httpStatusCode,
                latencyMs = disc.latencyMs,
                message = disc.errorMessage ?: "Endpoint does not support model listing (HTTP ${disc.httpStatusCode}). You can enter a model ID manually."
            )
            else -> ConnectionTestResult(
                success = false,
                httpStatusCode = disc.httpStatusCode,
                latencyMs = disc.latencyMs,
                message = disc.errorMessage ?: "Connection test failed (${disc.status})."
            )
        }

        // Persist verified connection state on profile if registered
        val existing = getProfile(profile.id)
        if (existing != null) {
            val updated = existing.copy(
                lastConnectionTestSuccess = result.success,
                lastConnectionTestTimeMs = now,
                lastConnectionTestLatencyMs = result.latencyMs,
                lastConnectionTestMessage = result.message
            )
            saveProfile(updated)
        }

        return result
    }

    /**
     * Determines whether the given provider has real credentials configured (API key or OAuth token).
     */
    fun hasValidCredentials(profile: ProviderProfile): Boolean {
        if (hasProviderApiKey(profile.id)) return true
        val ctx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        val oauthReg = ctx?.let { com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(it) }
            ?: com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance()
        if (oauthReg?.getAccounts(profile.id)?.isNotEmpty() == true) return true
        if (profile.id.equals("antigravity", ignoreCase = true) || profile.id.equals("agy", ignoreCase = true)) {
            if (oauthReg?.getAccounts("antigravity")?.isNotEmpty() == true) return true
        }
        return false
    }

    /**
     * Determines the health and verification state of [profile].
     * Distinguishes a configured/untested provider from one that has passed a real connection test.
     */
    fun getConnectionState(profile: ProviderProfile): ProviderConnectionStatus {
        val hasCreds = hasValidCredentials(profile)
        if (!hasCreds && profile.authStyle != AuthStyle.NONE) {
            return ProviderConnectionStatus.KEY_REQUIRED
        }
        return when (profile.lastConnectionTestSuccess) {
            true -> ProviderConnectionStatus.VERIFIED
            false -> ProviderConnectionStatus.TEST_FAILED
            null -> ProviderConnectionStatus.CONFIGURED_UNTESTED
        }
    }

    /**
     * Automatically verifies all configured providers in background on app startup.
     */
    fun autoVerifyAllConfiguredProviders(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val profiles = getAllProfiles().filter { it.enabled }
            for (p in profiles) {
                if (hasValidCredentials(p) || p.authStyle == AuthStyle.NONE) {
                    try {
                        testProviderConnection(p.id)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    /**
     * Exports provider profiles as a JSON string.
     * By default, [includeSecrets] is false so API keys are NEVER included in exported configurations.
     */
    fun exportProfilesJson(includeSecrets: Boolean = false): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("activeProviderId", getActiveProviderId())
        root.put("activeModelId", getActiveModelId())
        val profilesArr = JSONArray()
        for (p in getAllProfiles()) {
            val pJson = p.toJson()
            if (includeSecrets) {
                val secret = SecureKeyStore.getProviderApiKey(p.id)
                if (secret.isNotBlank()) {
                    pJson.put("apiKey", secret)
                }
            } else {
                pJson.remove("apiKey")
            }
            profilesArr.put(pJson)
        }
        root.put("profiles", profilesArr)
        return root.toString(2)
    }

    fun setProviderApiKey(providerId: String, apiKey: String) {
        SecureKeyStore.putProviderApiKey(providerId, apiKey)
    }

    fun clearProviderApiKey(providerId: String) {
        SecureKeyStore.clearProviderApiKey(providerId)
    }

    fun hasProviderApiKey(providerId: String): Boolean {
        return SecureKeyStore.hasProviderApiKey(providerId)
    }

    fun deleteProfile(providerId: String): Boolean = removeProfile(providerId)

    fun cacheDiscoveredModels(providerId: String, models: List<DiscoveredModel>) =
        saveCachedModels(providerId, models)

    suspend fun fetchAndCacheModels(providerId: String): ModelDiscoveryResult =
        refreshModelsForProfile(providerId)

    suspend fun testProviderConnection(providerId: String): ConnectionTestResult {
        val p = getProfile(providerId)
            ?: return ConnectionTestResult(false, -1, 0L, "Provider profile '$providerId' not found.")
        return testProfileConnection(p)
    }

    fun selectModelForProvider(providerId: String, modelId: String) {
        val p = getProfile(providerId) ?: return
        saveProfile(p.copy(selectedModelId = modelId.trim()))
    }

    fun setManualModelOverride(providerId: String, manualModelId: String) {
        val p = getProfile(providerId) ?: return
        saveProfile(p.copy(manualModelIdOverride = manualModelId.trim()))
    }

    fun setActiveProviderId(providerId: String) = setActiveProvider(providerId)

    data class ProviderQuotaSnapshot(
        val providerId: String,
        val headline: String,
        val detailText: String,
        val remainingPercent: Int? = null,
        val isSupported: Boolean = true,
        val isError: Boolean = false,
        val isExhausted: Boolean = false,
        val fetchedAtMs: Long = System.currentTimeMillis()
    )

    private val quotaSnapshotCache = java.util.concurrent.ConcurrentHashMap<String, ProviderQuotaSnapshot>()

    private val quotaHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    suspend fun fetchProviderQuota(
        providerId: String,
        apiKeyOrToken: String? = null,
        modelId: String? = null,
        force: Boolean = false
    ): ProviderQuotaSnapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val canonical = when (providerId.trim().lowercase(java.util.Locale.ROOT)) {
            "anthropic" -> "claude"
            "agy" -> "antigravity"
            "xkrio" -> "xkiro"
            else -> providerId.trim().lowercase(java.util.Locale.ROOT)
        }
        val profile = getProfile(canonical)
        val rawKey = apiKeyOrToken?.trim()?.takeIf { it.isNotBlank() }
            ?: SecureKeyStore.getProviderApiKey(canonical).trim()
        val keyFingerprint = if (rawKey.isNotBlank()) rawKey.takeLast(8) else "none"
        val cacheKey = "$canonical|$keyFingerprint|${modelId.orEmpty().lowercase(java.util.Locale.ROOT)}"

        if (!force) {
            val cached = quotaSnapshotCache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < 60_000L) {
                return@withContext cached
            }
        }

        val baseUrl = profile?.baseUrl?.trim()?.trimEnd('/').orEmpty()
        val isOpenRouter = canonical == "openrouter" ||
            profile?.protocol == ApiProtocol.OPENROUTER ||
            baseUrl.contains("openrouter.ai", ignoreCase = true)
        val isDeepSeek = canonical == "deepseek" ||
            baseUrl.contains("api.deepseek.com", ignoreCase = true)
        val isOpenAi = canonical == "openai" || canonical == "chatgpt"

        val result = when {
            isOpenRouter -> fetchOpenRouterQuota(canonical, baseUrl, rawKey)
            isDeepSeek -> fetchDeepSeekQuota(canonical, baseUrl, rawKey)
            isOpenAi && (rawKey.startsWith("ey") || rawKey.length > 100) -> {
                val gpt = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.fetchChatGptQuota(rawKey)
                if (gpt.remainingFraction != null) {
                    val pct = (gpt.remainingFraction * 100.0).toInt().coerceIn(0, 100)
                    ProviderQuotaSnapshot(
                        providerId = canonical,
                        headline = gpt.label,
                        detailText = "Account Quota: ${gpt.label}",
                        remainingPercent = pct,
                        isSupported = true,
                        isExhausted = gpt.isExhausted
                    )
                } else {
                    buildHeaderOrUnsupportedSnapshot(canonical, "Quota not exposed by provider (make a request for rate limits)")
                }
            }
            else -> buildHeaderOrUnsupportedSnapshot(canonical, "Quota not exposed by provider (make a request for rate limits)")
        }

        quotaSnapshotCache[cacheKey] = result
        result
    }

    private fun buildHeaderOrUnsupportedSnapshot(
        providerId: String,
        fallbackMsg: String
    ): ProviderQuotaSnapshot {
        val headers = com.tom.rv2ide.artificial.transport.UnifiedTransportClient.getRateLimitTelemetry(providerId)
        if (headers != null) {
            val summary = headers.formatSummary()
            if (summary.isNotBlank()) {
                val pct = headers.computeRemainingPercent()
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = summary,
                    detailText = "Live Rate Limits: $summary",
                    remainingPercent = pct,
                    isSupported = true,
                    isExhausted = pct == 0
                )
            }
        }
        return ProviderQuotaSnapshot(
            providerId = providerId,
            headline = fallbackMsg,
            detailText = fallbackMsg,
            remainingPercent = null,
            isSupported = false
        )
    }

    private fun fetchOpenRouterQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String
    ): ProviderQuotaSnapshot {
        if (apiKey.isBlank()) {
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "API key required",
                detailText = "API key required to fetch OpenRouter quota",
                isSupported = false,
                isError = true
            )
        }
        val apiRoot = when {
            baseUrl.contains("/api/v1") -> baseUrl.substringBefore("/api/v1") + "/api/v1"
            baseUrl.isNotBlank() && baseUrl.contains("openrouter.ai") -> "https://openrouter.ai/api/v1"
            baseUrl.isNotBlank() -> baseUrl.removeSuffix("/chat/completions")
            else -> "https://openrouter.ai/api/v1"
        }

        var totalCredits: Double? = null
        var totalUsage: Double? = null
        var creditsHttpErr: Int? = null
        var creditsErrMsg: String? = null

        try {
            val req = okhttp3.Request.Builder()
                .url("$apiRoot/credits")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            quotaHttpClient.newCall(req).execute().use { resp ->
                com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp)
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful && body.isNotBlank()) {
                    val data = JSONObject(body).optJSONObject("data")
                    if (data != null) {
                        if (data.has("total_credits") && !data.isNull("total_credits")) {
                            totalCredits = data.optDouble("total_credits", Double.NaN).takeIf { !it.isNaN() }
                        }
                        if (data.has("total_usage") && !data.isNull("total_usage")) {
                            totalUsage = data.optDouble("total_usage", Double.NaN).takeIf { !it.isNaN() }
                        }
                    }
                } else {
                    creditsHttpErr = resp.code
                    creditsErrMsg = resp.message
                }
            }
        } catch (e: Exception) {
            creditsErrMsg = e.message ?: "Network error"
        }

        var keyLimit: Double? = null
        var keyRemaining: Double? = null
        var keyUsage: Double? = null
        var isFreeTier = false
        var rateLimitInfo = ""
        var keyHttpErr: Int? = null
        var keyErrMsg: String? = null

        try {
            val req = okhttp3.Request.Builder()
                .url("$apiRoot/auth/key")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            quotaHttpClient.newCall(req).execute().use { resp ->
                com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp)
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful && body.isNotBlank()) {
                    val data = JSONObject(body).optJSONObject("data")
                    if (data != null) {
                        if (data.has("limit") && !data.isNull("limit")) {
                            keyLimit = data.optDouble("limit", Double.NaN).takeIf { !it.isNaN() }
                        }
                        if (data.has("limit_remaining") && !data.isNull("limit_remaining")) {
                            keyRemaining = data.optDouble("limit_remaining", Double.NaN).takeIf { !it.isNaN() }
                        }
                        if (data.has("usage") && !data.isNull("usage")) {
                            keyUsage = data.optDouble("usage", Double.NaN).takeIf { !it.isNaN() }
                        }
                        isFreeTier = data.optBoolean("is_free_tier", false)
                        val rl = data.optJSONObject("rate_limit")
                        if (rl != null) {
                            val reqs = rl.optInt("requests", 0)
                            val interval = rl.optString("interval", "")
                            if (reqs > 0 && interval.isNotBlank()) {
                                rateLimitInfo = "$reqs req/$interval"
                            }
                        }
                    }
                } else {
                    keyHttpErr = resp.code
                    keyErrMsg = resp.message
                }
            }
        } catch (e: Exception) {
            keyErrMsg = e.message ?: "Network error"
        }

        val fmt = { v: Double -> String.format(java.util.Locale.US, "$%.2f", v) }
        val fmt4 = { v: Double -> String.format(java.util.Locale.US, "$%.4f", v) }

        if (totalCredits != null && totalCredits!! > 0.0) {
            val used = totalUsage ?: 0.0
            val rem = (totalCredits!! - used).coerceAtLeast(0.0)
            val pct = ((rem / totalCredits!!) * 100.0).toInt().coerceIn(0, 100)
            val keyPart = if (keyLimit != null && keyRemaining != null) {
                " · Key rem: ${fmt(keyRemaining!!)}/${fmt(keyLimit!!)}"
            } else if (rateLimitInfo.isNotBlank()) {
                " · $rateLimitInfo"
            } else ""
            val headline = "${fmt(rem)} / ${fmt(totalCredits!!)} credits ($pct%)"
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = headline,
                detailText = "OpenRouter Credits: ${fmt4(rem)} remaining of ${fmt(totalCredits!!)} (used ${fmt4(used)})$keyPart",
                remainingPercent = pct,
                isSupported = true,
                isExhausted = rem <= 0.0
            )
        }

        if (keyLimit != null && keyLimit!! > 0.0) {
            val rem = keyRemaining ?: (keyLimit!! - (keyUsage ?: 0.0)).coerceAtLeast(0.0)
            val pct = ((rem / keyLimit!!) * 100.0).toInt().coerceIn(0, 100)
            val headline = "Key: ${fmt(rem)} / ${fmt(keyLimit!!)} ($pct%)"
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = headline,
                detailText = "OpenRouter Key Limit: ${fmt4(rem)} remaining of ${fmt(keyLimit!!)}" +
                    (if (rateLimitInfo.isNotBlank()) " · $rateLimitInfo" else ""),
                remainingPercent = pct,
                isSupported = true,
                isExhausted = rem <= 0.0
            )
        }

        if (keyUsage != null || isFreeTier || rateLimitInfo.isNotBlank()) {
            val tierLabel = if (isFreeTier) "Free Tier" else "Pay-As-You-Go"
            val usedStr = keyUsage?.let { "Used: ${fmt4(it)}" } ?: ""
            val parts = listOfNotNull(
                tierLabel,
                usedStr.takeIf { it.isNotBlank() },
                rateLimitInfo.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = parts,
                detailText = "OpenRouter Account: $parts",
                remainingPercent = null,
                isSupported = true
            )
        }

        val errCode = keyHttpErr ?: creditsHttpErr
        val errDetail = when (errCode) {
            401, 403 -> "HTTP $errCode Unauthorized (check OpenRouter API key)"
            else -> keyErrMsg ?: creditsErrMsg ?: "Failed to fetch OpenRouter quota"
        }
        return ProviderQuotaSnapshot(
            providerId = providerId,
            headline = errDetail,
            detailText = "OpenRouter Quota Error: $errDetail",
            isSupported = false,
            isError = true
        )
    }

    private fun fetchDeepSeekQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String
    ): ProviderQuotaSnapshot {
        if (apiKey.isBlank()) {
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "API key required",
                detailText = "API key required to fetch DeepSeek balance",
                isSupported = false,
                isError = true
            )
        }
        val rootUrl = when {
            baseUrl.contains("/v1") -> baseUrl.substringBefore("/v1")
            baseUrl.isNotBlank() -> baseUrl.removeSuffix("/chat/completions")
            else -> "https://api.deepseek.com"
        }.trimEnd('/')

        try {
            val req = okhttp3.Request.Builder()
                .url("$rootUrl/user/balance")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            quotaHttpClient.newCall(req).execute().use { resp ->
                com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp)
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful && body.isNotBlank()) {
                    val json = JSONObject(body)
                    val isAvailable = json.optBoolean("is_available", false)
                    val infos = json.optJSONArray("balance_infos")
                    if (infos != null && infos.length() > 0) {
                        val parts = mutableListOf<String>()
                        for (i in 0 until infos.length()) {
                            val b = infos.optJSONObject(i) ?: continue
                            val currency = b.optString("currency", "USD")
                            val total = b.optString("total_balance", "0")
                            parts.add("$total $currency")
                        }
                        val balStr = parts.joinToString(" · ")
                        val headline = if (isAvailable) "Balance: $balStr" else "Depleted ($balStr)"
                        return ProviderQuotaSnapshot(
                            providerId = providerId,
                            headline = headline,
                            detailText = "DeepSeek Balance: $balStr (${if (isAvailable) "Available" else "Insufficient"})",
                            remainingPercent = if (isAvailable) 100 else 0,
                            isSupported = true,
                            isExhausted = !isAvailable
                        )
                    }
                    val statusMsg = if (isAvailable) "Balance available" else "Balance unavailable"
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = statusMsg,
                        detailText = "DeepSeek: $statusMsg",
                        remainingPercent = if (isAvailable) 100 else 0,
                        isSupported = true,
                        isExhausted = !isAvailable
                    )
                } else {
                    val msg = if (resp.code == 401 || resp.code == 403) {
                        "HTTP ${resp.code} Unauthorized (check DeepSeek API key)"
                    } else {
                        "HTTP ${resp.code} ${resp.message}".trim()
                    }
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = msg,
                        detailText = "DeepSeek Balance Error: $msg",
                        isSupported = false,
                        isError = true
                    )
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: "Network error"
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = msg,
                detailText = "DeepSeek Balance Error: $msg",
                isSupported = false,
                isError = true
            )
        }
    }

    private fun saveProfilesInternal(profiles: List<ProviderProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        store.putString(KEY_PROFILES_JSON, arr.toString())
    }
}
