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

    @Volatile
    private var profilesMemoryCache: List<ProviderProfile>? = null
    private val modelsMemoryCache = java.util.concurrent.ConcurrentHashMap<String, List<DiscoveredModel>>()
    private val effectiveCapsMemoryCache = java.util.concurrent.ConcurrentHashMap<String, ModelCapabilities>()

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
        private const val KEY_FAVORITES_JSON = "roxum_ai_favorite_providers_v1"
        private const val KEY_MODEL_CACHE_PREFIX = "roxum_ai_models_cache_v1_"

        @Volatile
        private var cachedCatalogEntries: List<CatalogProviderEntry>? = null
        private const val KEY_MIGRATED_V1 = "roxum_ai_migrated_v1"
        private const val KEY_FIX21_PROVIDERS_CLEANUP = "roxum_ai_fix21_providers_cleanup_v1"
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
            return ProviderRegistryManager(
                store = SharedPrefsKeyValueStore(prefs),
                context = context.applicationContext
            ).also {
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
        effectiveCapsMemoryCache.clear()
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
            // Merge any newly introduced preset templates without overwriting existing user profiles,
            // and purge retired built-in clutter IDs cleanly once via Fix 21 migration.
            val current = getAllProfiles().toMutableList()
            val retiredBuiltInIds = setOf(
                "github", "github_oauth", "github_copilot",
                "gemini_native", "together", "grok", "kimi",
                "xkiro", "xkrio",
                "qwen", "qwen_oauth", "qwen-code", "dashscope",
                "localllm"
            )
            val hadRetiredGeminiGrounding = current.firstOrNull { it.id.equals("gemini_native", ignoreCase = true) }?.enableGeminiNativeGrounding == true
            val fix21Done = store.getBoolean(KEY_FIX21_PROVIDERS_CLEANUP, false)
            val removedRetired = current.removeAll { prof ->
                val lower = prof.id.lowercase()
                lower in setOf("github", "github_oauth", "github_copilot") ||
                    (!fix21Done && lower in retiredBuiltInIds)
            }
            val existingIds = current.map { it.id.lowercase() }.toSet()
            val legacyLocalUrl = store.getString(LEGACY_LOCAL_URL_KEY, null)
            val legacyLocalModel = store.getString(LEGACY_LOCAL_MODEL_KEY, null)
            var changed = removedRetired
            for (preset in ProviderTemplates.allDefaultProfiles(legacyLocalUrl, legacyLocalModel) + ProviderTemplates.defaultOpenCode()) {
                if (preset.id.lowercase() !in existingIds) {
                    current.add(preset)
                    changed = true
                }
            }

            if (!fix21Done) {
                val geminiIdx = current.indexOfFirst { it.id.equals("gemini", ignoreCase = true) }
                if (geminiIdx >= 0) {
                    val existingGemini = current[geminiIdx]
                    if (existingGemini.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
                        current[geminiIdx] = ProviderTemplates.defaultGeminiOpenAI().copy(
                            enabled = existingGemini.enabled,
                            selectedModelId = existingGemini.selectedModelId.ifBlank { "gemini-2.5-flash" },
                            enableGeminiNativeGrounding = existingGemini.enableGeminiNativeGrounding || hadRetiredGeminiGrounding
                        )
                        changed = true
                    }
                }
                val ollamaIdx = current.indexOfFirst { it.id.equals("ollama", ignoreCase = true) }
                if (ollamaIdx >= 0 && current[ollamaIdx].displayName.contains("LAN / Custom Host")) {
                    current[ollamaIdx] = current[ollamaIdx].copy(displayName = "Ollama / Local OpenAI")
                    changed = true
                }
                val activeId = store.getString(LEGACY_PROVIDER_KEY, "gemini")?.lowercase().orEmpty()
                if (activeId in retiredBuiltInIds) {
                    val nextActive = if (activeId == "gemini_native") "gemini" else (current.firstOrNull { it.id == "openrouter" }?.id ?: current.firstOrNull()?.id ?: "gemini")
                    store.putString(LEGACY_PROVIDER_KEY, nextActive)
                    current.firstOrNull { it.id == nextActive }?.getEffectiveModelId()?.takeIf { it.isNotBlank() }?.let {
                        store.putString(LEGACY_MODEL_KEY, it)
                    }
                }
                store.putBoolean(KEY_FIX21_PROVIDERS_CLEANUP, true)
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
        profilesMemoryCache?.let { return it }
        val raw = store.getString(KEY_PROFILES_JSON, null)
        if (raw.isNullOrBlank()) {
            return ProviderTemplates.allDefaultProfiles().also { profilesMemoryCache = it }
        }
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
            val resolved = if (list.isEmpty()) ProviderTemplates.allDefaultProfiles() else list
            profilesMemoryCache = resolved
            resolved
        } catch (_: Exception) {
            ProviderTemplates.allDefaultProfiles().also { profilesMemoryCache = it }
        }
    }

    fun getEnabledProfiles(): List<ProviderProfile> {
        return getAllProfiles().filter { it.enabled }
    }

    fun getProfile(providerId: String): ProviderProfile? {
        val canonicalId = when (providerId.lowercase()) {
            "anthropic" -> "claude"
            "xkrio" -> "xkiro"
            "openrouter_oauth", "openrouter-oauth" -> "openrouter"
            "opencode_zen", "opencode-zen" -> "opencode"
            "qwen_oauth", "qwen-code", "dashscope" -> "qwen"
            else -> providerId
        }
        val found = getAllProfiles().firstOrNull { it.id.equals(canonicalId, ignoreCase = true) }
        if (found == null && canonicalId.equals("opencode", ignoreCase = true)) {
            val builtInOpenCode = ProviderTemplates.defaultOpenCode()
            saveProfile(builtInOpenCode)
            return builtInOpenCode
        }
        return found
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
        context?.let { ctx ->
            val reg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctx)
            val canonOauth = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.canonicalProvider(canonical)
            if (reg.getGlobalActiveProvider() != canonOauth) {
                reg.setGlobalActiveTarget(canonOauth, "")
            }
        }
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
        context?.let { ctx ->
            val reg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctx)
            val canonOauth = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.canonicalProvider(canonical)
            if (reg.getGlobalActiveProvider() != canonOauth) {
                reg.setGlobalActiveTarget(canonOauth, "")
            }
        }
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
        val appCtx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        val poolHasKey = appCtx?.let { ProviderKeyPoolManager.getInstance(it).getKeys(profile.id).isNotEmpty() } == true
        val oauthHasAccount = appCtx?.let {
            com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(it).getAccounts(profile.id).isNotEmpty()
        } == true
        return when (profile.authStyle) {
            AuthStyle.NONE -> true
            else -> poolHasKey || oauthHasAccount || SecureKeyStore.hasProviderApiKey(profile.id)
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

    private fun normalizeModelLookupId(providerId: String?, rawModelId: String): String {
        var norm = rawModelId.trim().lowercase(java.util.Locale.ROOT).removePrefix("models/")
        val canonical = when (providerId?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()) {
            "anthropic" -> "claude"
            "agy" -> "antigravity"
            "opencode_zen", "opencode-zen" -> "opencode"
            else -> providerId?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        }
        if (canonical.isNotBlank() && norm.startsWith("$canonical/")) {
            norm = norm.removePrefix("$canonical/")
        }
        if (norm.startsWith("opencode/") && (canonical.isBlank() || canonical == "opencode")) {
            norm = norm.removePrefix("opencode/")
        }
        return norm
    }

    /**
     * Returns cached models for [providerId]. Does NOT make any network call.
     */
    fun getCachedModels(providerId: String): List<DiscoveredModel> {
        val canonical = when (providerId.lowercase(java.util.Locale.ROOT)) {
            "anthropic" -> "claude"
            "opencode_zen", "opencode-zen" -> "opencode"
            else -> providerId.lowercase(java.util.Locale.ROOT)
        }
        val profile = getProfile(canonical)
        val cacheKey = buildModelCacheKey(canonical, profile)
        val sanitizedCached = modelsMemoryCache[cacheKey] ?: run {
            val raw = store.getString(cacheKey, null)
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
            val migratedKey = "roxum_ai_models_caps_fix46f_$canonical"
            val migrated = if (cached.isNotEmpty() && !store.getBoolean(migratedKey, false)) {
                val catalogMgr = runCatching {
                    context?.let { com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(it) }
                        ?: com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance()
                }.getOrNull()
                val cleaned = cached.map { m ->
                    val normId = normalizeModelLookupId(canonical, m.id)
                    val caps = m.capabilities
                    val isExplicitTextOnly = catalogMgr?.isExplicitlyTextOnlyModel(normId) == true
                    val updatedCaps = when {
                        // Clear stale false-positive vision (e.g. deepseek-v4.1-flash-free cached via old attachment==true / deepseek-v4 regex)
                        caps.supportsVision == TriStateCapability.SUPPORTED &&
                            (isExplicitTextOnly || (canonical == "opencode" && catalogMgr?.isVisionSupported(normId, canonical) == false)) -> {
                            caps.copy(inputModalities = listOf("text"))
                        }
                        // Restore falsely stripped vision models
                        caps.supportsVision == TriStateCapability.UNSUPPORTED &&
                            !isExplicitTextOnly &&
                            catalogMgr?.isVisionSupported(normId, canonical) == true -> {
                            caps.copy(inputModalities = listOf("text", "image"))
                        }
                        else -> caps
                    }
                    if (updatedCaps !== caps) m.copy(capabilities = updatedCaps) else m
                }
                if (cleaned != cached) {
                    saveCachedModelsForProfile(canonical, profile, cleaned)
                }
                store.putBoolean(migratedKey, true)
                cleaned
            } else {
                cached
            }
            modelsMemoryCache[cacheKey] = migrated
            migrated
        }

        val manual = profile?.manualModelIdOverride?.trim().orEmpty()
        val selected = profile?.selectedModelId?.trim().orEmpty()

        val result = sanitizedCached.toMutableList()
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
        val canonical = when (providerId.trim().lowercase(java.util.Locale.ROOT)) {
            "anthropic" -> "claude"
            "opencode_zen", "opencode-zen" -> "opencode"
            else -> providerId.trim().lowercase(java.util.Locale.ROOT)
        }
        val normLookup = normalizeModelLookupId(providerId, modelId)
        val capsCacheKey = "$canonical::$normLookup"
        effectiveCapsMemoryCache[capsCacheKey]?.let { return it }

        val profile = getProfile(providerId)
        val catalogMgr = runCatching {
            com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(context)
        }.getOrNull()
        val catalogCaps = catalogMgr?.let {
            runCatching { it.getCapabilities(modelId, providerId) }.getOrNull()
        } ?: ModelCapabilities()
        val bareLookup = normLookup.substringAfterLast('/')
        val cachedModels = getCachedModels(providerId)
        val cached = (cachedModels.firstOrNull { it.id.equals(modelId, ignoreCase = true) }
            ?: cachedModels.firstOrNull { normalizeModelLookupId(providerId, it.id) == normLookup }
            ?: cachedModels.firstOrNull { normalizeModelLookupId(providerId, it.id).substringAfterLast('/') == bareLookup })
            ?.capabilities
        val baseCaps = cached ?: catalogCaps

        // Strict priority: 1) Live Provider / OpenCode API metadata, 2) Catalog (models_dev.json), 3) Heuristics
        val apiVision = cached?.supportsVision ?: TriStateCapability.UNKNOWN
        val effectiveVision = when {
            apiVision != TriStateCapability.UNKNOWN -> apiVision
            catalogCaps.supportsVision != TriStateCapability.UNKNOWN -> catalogCaps.supportsVision
            else -> TriStateCapability.UNSUPPORTED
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
        ).also {
            effectiveCapsMemoryCache[capsCacheKey] = it
        }
    }

    @Synchronized
    fun saveCachedModels(providerId: String, models: List<DiscoveredModel>) {
        saveCachedModelsForProfile(providerId, getProfile(providerId), models)
    }

    @Synchronized
    fun saveCachedModelsForProfile(profile: ProviderProfile, models: List<DiscoveredModel>) {
        saveCachedModelsForProfile(profile.id, profile, models)
    }

    private fun saveCachedModelsForProfile(providerId: String, profile: ProviderProfile?, models: List<DiscoveredModel>) {
        val canonical = when (providerId.lowercase(java.util.Locale.ROOT)) {
            "anthropic" -> "claude"
            "opencode_zen", "opencode-zen" -> "opencode"
            else -> providerId.lowercase(java.util.Locale.ROOT)
        }
        val arr = JSONArray()
        models.forEach { arr.put(it.toJson()) }
        val cacheKey = buildModelCacheKey(canonical, profile)
        store.putString(cacheKey, arr.toString())
        store.putBoolean("roxum_ai_models_caps_fix46e_$canonical", true)
        modelsMemoryCache[cacheKey] = models.toList()
        effectiveCapsMemoryCache.clear()
    }

    @Synchronized
    fun clearCachedModels(providerId: String) {
        clearCachedModels(providerId, getProfile(providerId))
    }

    private fun clearCachedModels(providerId: String, profile: ProviderProfile?) {
        val canonical = if (providerId == "anthropic") "claude" else providerId
        val cacheKey = buildModelCacheKey(canonical, profile)
        store.putString(cacheKey, null)
        store.putString("$KEY_MODEL_CACHE_PREFIX$canonical", null)
        modelsMemoryCache.remove(cacheKey)
        effectiveCapsMemoryCache.clear()
    }

    /**
     * Refreshes the provider's model catalogue from its configured live endpoint and updates cache & status.
     */
    private fun resolveProfileApiKey(profileId: String): String? {
        val appCtx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        val lower = profileId.trim().lowercase(java.util.Locale.ROOT)
        // Prioritize active OAuth account token for OAuth providers (Antigravity, OpenAI/ChatGPT OAuth, etc.)
        if (lower in setOf("antigravity", "agy", "openai", "grok", "kimi", "qwen")) {
            val oauthToken = appCtx?.let {
                runCatching {
                    val reg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(it)
                    val acc = reg.getActiveAccount(profileId) ?: reg.getActiveAccount(if (lower == "agy") "antigravity" else lower)
                    acc?.accessToken?.takeIf { tok -> tok.isNotBlank() && !tok.equals("public", ignoreCase = true) }
                }.getOrNull()
            }
            if (!oauthToken.isNullOrBlank()) return oauthToken
        }
        val poolKey = appCtx?.let {
            runCatching {
                ProviderKeyPoolManager.getInstance(it).getActiveHealthyKey(profileId)?.second
                    ?.takeIf { tok -> tok.isNotBlank() && !tok.equals("public", ignoreCase = true) }
            }.getOrNull()
        }
        if (!poolKey.isNullOrBlank()) return poolKey
        return SecureKeyStore.getProviderApiKey(profileId)?.takeIf { it.isNotBlank() && !it.equals("public", ignoreCase = true) }
    }

    suspend fun refreshModelsForProfile(profileId: String): ModelDiscoveryResult {
        val profile = getProfile(profileId)
            ?: return ModelDiscoveryResult(
                status = DiscoveryStatus.NETWORK_ERROR,
                errorMessage = "Provider profile '$profileId' not found.",
                isLive = false
            )
        val apiKey = resolveProfileApiKey(profile.id)
        val result = discoveryService.discoverModels(profile, apiKey)

        val now = System.currentTimeMillis()
        val isGenuineLiveSuccess = result.isSuccess && result.isLive && !result.usedFallback && result.models.isNotEmpty()
        val updatedProfile = if (isGenuineLiveSuccess) {
            saveCachedModelsForProfile(profile, result.models)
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
            // Auto-bust stale poisoned fallback cache so UI cannot mistake fallback defaults for live models
            val cached = getCachedModels(profile.id)
            if (isLikelyPoisonedFallbackCache(profile.id, cached)) {
                clearCachedModels(profile.id, profile)
            }
            profile.copy(
                lastDiscoveryStatus = result.status,
                lastDiscoveryTimeMs = now,
                lastDiscoveryError = result.fallbackReason ?: result.errorMessage
            )
        }
        saveProfile(updatedProfile)
        return result
    }

    private fun isLikelyPoisonedFallbackCache(providerId: String, cached: List<DiscoveredModel>): Boolean {
        if (cached.isEmpty()) return false
        val canonical = providerId.trim().lowercase()
        val ids = cached.map { it.id.trim() }.toSet()
        return when (canonical) {
            "openai" -> ids.size <= 7 && ids.contains("chatgpt-4o-latest") && ids.contains("gpt-4-turbo")
            "antigravity", "agy" -> (ids.size == 8 || ids.size == 11) && ids.contains("gemini-3.8-flash-high") && !ids.any { it.contains("hydrogen", ignoreCase = true) }
            else -> false
        }
    }

    suspend fun testProfileConnection(profile: ProviderProfile, overrideApiKey: String? = null): ConnectionTestResult {
        val key = overrideApiKey ?: resolveProfileApiKey(profile.id)
        val now = System.currentTimeMillis()
        val disc = discoveryService.discoverModels(profile, key, maxPages = 1)
        if (disc.isSuccess && disc.isLive && !disc.usedFallback && disc.models.isNotEmpty()) {
            saveCachedModelsForProfile(profile, disc.models)
        }
        val result = when {
            disc.isSuccess && !disc.usedFallback && (disc.status == DiscoveryStatus.SUCCESS || disc.status == DiscoveryStatus.EMPTY) -> ConnectionTestResult(
                success = true,
                httpStatusCode = disc.httpStatusCode,
                latencyMs = disc.latencyMs,
                message = "Connected successfully (${disc.models.size} models discovered in ${disc.latencyMs}ms).",
                discoveredModelCount = disc.models.size
            )
            disc.status == DiscoveryStatus.UNSUPPORTED_ENDPOINT -> ConnectionTestResult(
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
        if (ctx != null && ProviderKeyPoolManager.getInstance(ctx).getKeys(profile.id).isNotEmpty()) return true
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

    @Synchronized
    fun getFailedCustomProfiles(): List<ProviderProfile> {
        return getAllProfiles().filter { !it.isBuiltInPreset && getConnectionState(it) == ProviderConnectionStatus.TEST_FAILED }
    }

    @Synchronized
    fun removeFailedCustomProfiles(): Int {
        val failedIds = getFailedCustomProfiles().map { it.id }
        if (failedIds.isEmpty()) return 0
        val ctx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        var removedCount = 0
        for (id in failedIds) {
            if (ctx != null) {
                runCatching { ProviderKeyPoolManager.getInstance(ctx).clearAllKeys(id) }
            }
            if (removeProfile(id)) removedCount++
        }
        if (removedCount > 0) notifyProviderOrModelChanged()
        return removedCount
    }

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
        val trimmed = modelId.trim()
        saveProfile(p.copy(selectedModelId = trimmed))
        if (getActiveProviderId().equals(providerId, ignoreCase = true) && trimmed.isNotEmpty()) {
            store.putString(LEGACY_MODEL_KEY, trimmed)
            notifyProviderOrModelChanged()
        }
    }

    fun setManualModelOverride(providerId: String, manualModelId: String) {
        val p = getProfile(providerId) ?: return
        val trimmed = manualModelId.trim()
        saveProfile(p.copy(manualModelIdOverride = trimmed))
        if (getActiveProviderId().equals(providerId, ignoreCase = true) && trimmed.isNotEmpty()) {
            store.putString(LEGACY_MODEL_KEY, trimmed)
            notifyProviderOrModelChanged()
        }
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
        val isUnauthorized: Boolean = false,
        val usedAmount: Double? = null,
        val limitAmount: Double? = null,
        val remainingAmount: Double? = null,
        val usedPercent: Float? = null,
        val resetAtMs: Long? = null,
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
        force: Boolean = false,
        baseUrlOverride: String? = null
    ): ProviderQuotaSnapshot = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val canonical = when (providerId.trim().lowercase(java.util.Locale.ROOT)) {
            "anthropic" -> "claude"
            "agy" -> "antigravity"
            "xkrio" -> "xkiro"
            else -> providerId.trim().lowercase(java.util.Locale.ROOT)
        }
        val profile = getProfile(canonical)
        val appCtx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        if (appCtx != null) {
            com.tom.rv2ide.artificial.transport.UnifiedTransportClient.attachAppContext(appCtx)
        }
        val poolKey = appCtx?.let {
            ProviderKeyPoolManager.getInstance(it).getActiveHealthyKey(canonical)?.second
                ?: ProviderKeyPoolManager.getInstance(it).let { pool ->
                    pool.getActiveEntry(canonical)?.let { e -> pool.getPlaintextKey(canonical, e.id) }
                }
        }
        val rawKey = apiKeyOrToken?.trim()?.takeIf { it.isNotBlank() }
            ?: poolKey?.trim()?.takeIf { it.isNotBlank() }
            ?: SecureKeyStore.getProviderApiKey(canonical).trim()
        val keyFingerprint = if (rawKey.isNotBlank()) rawKey.takeLast(8) else "none"
        val effectiveBaseUrl = baseUrlOverride?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: profile?.baseUrl?.trim()?.trimEnd('/').orEmpty()
        val cacheKey = "$canonical|$effectiveBaseUrl|$keyFingerprint|${modelId.orEmpty().lowercase(java.util.Locale.ROOT)}"

        if (!force) {
            val cached = quotaSnapshotCache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < 45_000L) {
                return@withContext cached
            }
        }

        val isOpenAi = canonical == "openai" || canonical == "chatgpt"
        val engineSnap = if (appCtx != null) {
            com.tom.rv2ide.artificial.quota.ProviderQuotaEngine.fetchDynamicApiQuota(
                context = appCtx,
                profile = profile,
                providerId = canonical,
                apiKeyOrToken = rawKey,
                modelId = modelId,
                force = force,
                baseUrlOverride = baseUrlOverride
            )
        } else null

        val result = when {
            engineSnap != null -> engineSnap
            isOpenAi && (rawKey.startsWith("ey") || rawKey.length > 100) -> {
                val gpt = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.fetchChatGptQuota(rawKey)
                if (gpt.remainingFraction != null) {
                    val pct = (gpt.remainingFraction * 100.0).toInt().coerceIn(0, 100)
                    val usedPct = (1.0 - gpt.remainingFraction).toFloat().coerceIn(0f, 1f)
                    ProviderQuotaSnapshot(
                        providerId = canonical,
                        headline = gpt.label,
                        detailText = "Account Quota: ${gpt.label}",
                        remainingPercent = pct,
                        isSupported = true,
                        isExhausted = gpt.isExhausted,
                        usedPercent = usedPct
                    )
                } else if (appCtx != null) {
                    com.tom.rv2ide.artificial.quota.ProviderQuotaEngine.evaluateUniversalHeaderAndLocalQuota(
                        appCtx, canonical, rawKey, modelId
                    )
                } else {
                    buildHeaderOrUnsupportedSnapshot(canonical, "Quota not exposed by provider")
                }
            }
            appCtx != null -> {
                com.tom.rv2ide.artificial.quota.ProviderQuotaEngine.evaluateUniversalHeaderAndLocalQuota(
                    appCtx, canonical, rawKey, modelId
                )
            }
            else -> buildHeaderOrUnsupportedSnapshot(canonical, "Quota not exposed by provider (make a request for rate limits)", rawKey)
        }

        if (force && appCtx != null && !result.isExhausted && !result.isUnauthorized && !result.isError) {
            ProviderKeyPoolManager.getInstance(appCtx).clearCooldownIfHealthy(canonical, rawKey.takeIf { it.isNotBlank() })
        }
        quotaSnapshotCache[cacheKey] = result
        result
    }

    private fun buildHeaderOrUnsupportedSnapshot(
        providerId: String,
        fallbackMsg: String,
        credentialKey: String? = null
    ): ProviderQuotaSnapshot {
        val headers = com.tom.rv2ide.artificial.transport.UnifiedTransportClient.getRateLimitTelemetry(providerId, credentialKey)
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

    private fun optNullableDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optDouble(key, Double.NaN)
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    private fun fetchOpenRouterQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        appContext: Context? = null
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
            baseUrl.contains("openrouter.ai", ignoreCase = true) && baseUrl.contains("/api/v1", ignoreCase = true) ->
                baseUrl.substringBefore("/api/v1") + "/api/v1"
            baseUrl.isBlank() || baseUrl.contains("openrouter.ai", ignoreCase = true) ->
                "https://openrouter.ai/api/v1"
            baseUrl.contains("/api/v1", ignoreCase = true) ->
                baseUrl.substringBefore("/api/v1") + "/api/v1"
            else -> baseUrl.removeSuffix("/chat/completions").trimEnd('/')
        }

        var keyLimit: Double? = null
        var keyRemaining: Double? = null
        var keyUsage: Double? = null
        var keyUsageDaily: Double? = null
        var isFreeTier = false
        var rateLimitInfo = ""
        var keyHttpErr: Int? = null
        var keyErrMsg: String? = null

        fun queryKeyEndpoint(url: String): Boolean {
            try {
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $apiKey")
                    .header("HTTP-Referer", "https://github.com/ryomensukuna009/cursed-acs")
                    .header("X-Title", "CURSED ACS")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                quotaHttpClient.newCall(req).execute().use { resp ->
                    com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp, apiKey, this.context)
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && body.isNotBlank()) {
                        val data = JSONObject(body).optJSONObject("data")
                        if (data != null) {
                            keyLimit = optNullableDouble(data, "limit")
                            keyRemaining = optNullableDouble(data, "limit_remaining")
                            keyUsage = optNullableDouble(data, "usage")
                            keyUsageDaily = optNullableDouble(data, "usage_daily")
                            isFreeTier = data.optBoolean("is_free_tier", false)
                            val rl = data.optJSONObject("rate_limit")
                            if (rl != null && !data.isNull("rate_limit")) {
                                val reqs = rl.optInt("requests", 0)
                                val interval = rl.optString("interval", "")
                                if (reqs > 0 && interval.isNotBlank()) {
                                    rateLimitInfo = "$reqs req/$interval"
                                }
                            }
                            return true
                        }
                    } else {
                        keyHttpErr = resp.code
                        keyErrMsg = resp.message
                    }
                }
            } catch (e: Exception) {
                keyErrMsg = e.message ?: "Network error"
            }
            return false
        }

        val keyOk = queryKeyEndpoint("$apiRoot/key")
        if (!keyOk && keyHttpErr == 404) {
            queryKeyEndpoint("$apiRoot/auth/key")
        }

        var totalCredits: Double? = null
        var totalUsage: Double? = null
        var creditsHttpErr: Int? = null
        var creditsErrMsg: String? = null

        if (keyLimit == null || keyLimit!! <= 0.0) {
            try {
                val req = okhttp3.Request.Builder()
                    .url("$apiRoot/credits")
                    .header("Authorization", "Bearer $apiKey")
                    .header("HTTP-Referer", "https://github.com/ryomensukuna009/cursed-acs")
                    .header("X-Title", "CURSED ACS")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                quotaHttpClient.newCall(req).execute().use { resp ->
                    com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp, apiKey, this.context)
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && body.isNotBlank()) {
                        val data = JSONObject(body).optJSONObject("data")
                        if (data != null) {
                            totalCredits = optNullableDouble(data, "total_credits")
                            totalUsage = optNullableDouble(data, "total_usage")
                        }
                    } else {
                        creditsHttpErr = resp.code
                        creditsErrMsg = resp.message
                    }
                }
            } catch (e: Exception) {
                creditsErrMsg = e.message ?: "Network error"
            }
        }

        val fmt = { v: Double -> String.format(java.util.Locale.US, "$%.2f", v) }
        val fmt4 = { v: Double -> String.format(java.util.Locale.US, "$%.4f", v) }

        if (keyLimit != null && keyLimit!! > 0.0) {
            val used = keyUsage ?: (keyRemaining?.let { (keyLimit!! - it).coerceAtLeast(0.0) } ?: 0.0)
            val rem = keyRemaining ?: (keyLimit!! - used).coerceAtLeast(0.0)
            val usedFrac = (used / keyLimit!!).toFloat().coerceIn(0f, 1f)
            val remPct = ((1f - usedFrac) * 100f).toInt().coerceIn(0, 100)
            val headline = "${fmt(rem)} / ${fmt(keyLimit!!)} left ($remPct%)"
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = headline,
                detailText = "OpenRouter Key Limit: ${fmt4(rem)} remaining of ${fmt(keyLimit!!)} (used ${fmt4(used)})" +
                    (if (rateLimitInfo.isNotBlank()) " · $rateLimitInfo" else ""),
                remainingPercent = remPct,
                isSupported = true,
                isExhausted = rem <= 0.0,
                usedAmount = used,
                limitAmount = keyLimit,
                remainingAmount = rem,
                usedPercent = usedFrac
            )
        }

        if (totalCredits != null && totalCredits!! > 0.0) {
            val used = totalUsage ?: 0.0
            val rem = (totalCredits!! - used).coerceAtLeast(0.0)
            val usedFrac = (used / totalCredits!!).toFloat().coerceIn(0f, 1f)
            val remPct = ((1f - usedFrac) * 100f).toInt().coerceIn(0, 100)
            val keyPart = if (rateLimitInfo.isNotBlank()) " · $rateLimitInfo" else ""
            val headline = "${fmt(rem)} / ${fmt(totalCredits!!)} credits ($remPct%)"
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = headline,
                detailText = "OpenRouter Credits: ${fmt4(rem)} remaining of ${fmt(totalCredits!!)} (used ${fmt4(used)})$keyPart",
                remainingPercent = remPct,
                isSupported = true,
                isExhausted = rem <= 0.0,
                usedAmount = used,
                limitAmount = totalCredits,
                remainingAmount = rem,
                usedPercent = usedFrac
            )
        }

        if (keyOk || keyUsage != null || isFreeTier || rateLimitInfo.isNotBlank()) {
            val poolEntry = appContext?.let { ProviderKeyPoolManager.getInstance(it).findEntryByPlaintext(providerId, apiKey) }
            val reqToday = poolEntry?.requestsUsedToday ?: 0
            val dailyHit = poolEntry?.status == KeyEntryStatus.EXHAUSTED
            if (isFreeTier) {
                val usedFrac = if (dailyHit) 1.0f else (reqToday.toFloat() / ProviderKeyPoolManager.OPENROUTER_FREE_DAILY_LIMIT.toFloat()).coerceIn(0f, 1f)
                val remPct = ((1f - usedFrac) * 100f).toInt().coerceIn(0, 100)
                val headline = if (dailyHit) {
                    "Free Tier · Daily limit reached"
                } else {
                    "Free Tier · $reqToday/${ProviderKeyPoolManager.OPENROUTER_FREE_DAILY_LIMIT} req today"
                }
                val dailyPart = keyUsageDaily?.let { " · Today ${fmt4(it)}" } ?: ""
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = headline,
                    detailText = "OpenRouter $headline$dailyPart" + (if (rateLimitInfo.isNotBlank()) " · $rateLimitInfo" else ""),
                    remainingPercent = remPct,
                    isSupported = true,
                    isExhausted = dailyHit,
                    usedAmount = keyUsageDaily ?: keyUsage,
                    usedPercent = usedFrac
                )
            }
            val usedStr = keyUsage?.let { "Used: ${fmt4(it)}" } ?: ""
            val dailyStr = keyUsageDaily?.let { "Today: ${fmt4(it)}" } ?: ""
            val parts = listOfNotNull(
                "Pay-As-You-Go",
                usedStr.takeIf { it.isNotBlank() },
                dailyStr.takeIf { it.isNotBlank() },
                rateLimitInfo.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = parts,
                detailText = "OpenRouter Account: $parts",
                remainingPercent = 100,
                isSupported = true,
                usedAmount = keyUsage,
                usedPercent = 0f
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
            isError = true,
            isUnauthorized = errCode == 401 || errCode == 403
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
                com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders(providerId, resp, apiKey, this.context)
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

    data class CatalogProviderEntry(
        val id: String,
        val name: String,
        val category: String,
        val protocol: ApiProtocol,
        val baseUrl: String,
        val authStyle: AuthStyle,
        val freeTier: Boolean,
        val modelsEndpointPath: String,
        val chatEndpointPath: String,
        val defaultModels: List<String>,
        val docUrl: String
    )

    fun loadCatalogEntries(ctx: Context? = context): List<CatalogProviderEntry> {
        cachedCatalogEntries?.let { return it }
        val appCtx = ctx?.applicationContext ?: runCatching {
            com.tom.rv2ide.app.IDEApplication.instance.applicationContext
        }.getOrNull() ?: return emptyList()
        return synchronized(Companion) {
            cachedCatalogEntries?.let { return@synchronized it }
            val parsed = runCatching {
                val raw = appCtx.assets.open("providers_catalog.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(raw)
                val arr = root.optJSONArray("providers") ?: JSONArray()
                val out = ArrayList<CatalogProviderEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    val baseUrl = o.optString("baseUrl", "").trim()
                    if (id.isEmpty() || baseUrl.isEmpty()) continue
                    val defArr = o.optJSONArray("defaultModels")
                    val defs = if (defArr != null) {
                        (0 until defArr.length()).mapNotNull { defArr.optString(it).takeIf { s -> s.isNotBlank() } }
                    } else emptyList()
                    out.add(
                        CatalogProviderEntry(
                            id = id,
                            name = o.optString("name", id).ifBlank { id },
                            category = o.optString("category", "OpenAI-Compat"),
                            protocol = ApiProtocol.fromNameOrDefault(o.optString("protocol")),
                            baseUrl = baseUrl,
                            authStyle = AuthStyle.fromNameOrDefault(o.optString("authStyle")),
                            freeTier = o.optBoolean("freeTier", false),
                            modelsEndpointPath = o.optString("modelsEndpointPath", "/models").ifBlank { "/models" },
                            chatEndpointPath = o.optString("chatEndpointPath", "/chat/completions").ifBlank { "/chat/completions" },
                            defaultModels = defs,
                            docUrl = o.optString("docUrl", "")
                        )
                    )
                }
                out
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) cachedCatalogEntries = parsed
            parsed
        }
    }

    @Synchronized
    fun getFavoriteProviderIds(): Set<String> {
        val raw = store.getString(KEY_FAVORITES_JSON, null) ?: return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().lowercase().takeIf { s -> s.isNotEmpty() } }.toSet()
        }.getOrDefault(emptySet())
    }

    fun isFavoriteProvider(providerId: String): Boolean {
        return providerId.trim().lowercase() in getFavoriteProviderIds()
    }

    @Synchronized
    fun toggleFavoriteProvider(providerId: String): Boolean {
        val key = providerId.trim().lowercase()
        if (key.isEmpty()) return false
        val favs = getFavoriteProviderIds().toMutableSet()
        val nowFav = if (key in favs) {
            favs.remove(key)
            false
        } else {
            favs.add(key)
            true
        }
        val arr = JSONArray()
        favs.sorted().forEach { arr.put(it) }
        store.putString(KEY_FAVORITES_JSON, arr.toString())
        notifyProviderOrModelChanged()
        return nowFav
    }

    fun getSortedProfilesWithFavoritesFirst(onlyEnabled: Boolean = false): List<ProviderProfile> {
        val favs = getFavoriteProviderIds()
        val base = if (onlyEnabled) getAllProfiles().filter { it.enabled } else getAllProfiles()
        return base.sortedWith(
            compareByDescending<ProviderProfile> { it.id.lowercase() in favs }
                .thenByDescending { hasValidCredentials(it) || it.authStyle == AuthStyle.NONE }
                .thenBy { it.displayName.lowercase() }
        )
    }

    @Synchronized
    fun createOrGetProfileFromCatalog(entry: CatalogProviderEntry): Pair<ProviderProfile, Boolean> {
        val existing = getProfile(entry.id)
        if (existing != null) return existing to false
        val profile = ProviderProfile(
            id = entry.id,
            displayName = entry.name,
            protocol = entry.protocol,
            baseUrl = entry.baseUrl,
            authStyle = entry.authStyle,
            modelsEndpointPath = entry.modelsEndpointPath,
            chatEndpointPath = entry.chatEndpointPath,
            selectedModelId = entry.defaultModels.firstOrNull().orEmpty(),
            allowCleartextHttp = entry.baseUrl.startsWith("http://", ignoreCase = true),
            enabled = true,
            isPresetTemplate = false,
            isBuiltInPreset = false
        )
        return profile to true
    }

    private fun saveProfilesInternal(profiles: List<ProviderProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        store.putString(KEY_PROFILES_JSON, arr.toString())
        profilesMemoryCache = profiles.toList()
        modelsMemoryCache.clear()
        effectiveCapsMemoryCache.clear()
    }
}
