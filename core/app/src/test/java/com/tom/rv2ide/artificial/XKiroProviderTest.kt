package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.agents.AIAgentRegistry
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.InMemoryKeyValueStore
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.ProviderTemplates
import com.tom.rv2ide.artificial.secrets.JvmAesGcmSecretBackend
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.OpenAICompatibleAdapter
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Validates BUG-06: xKiro provider configuration, alias reconciliation (xkrio <-> xkiro),
 * secure key retrieval, and OpenAI-compatible endpoint request construction.
 */
class XKiroProviderTest {

    @Before
    fun setUp() {
        SecureKeyStore.setBackendForTesting(JvmAesGcmSecretBackend())
    }

    @Test
    fun testXKiroPresetConfiguration() {
        val xkiro = ProviderTemplates.defaultXKiro()
        assertEquals("xkiro", xkiro.id)
        assertEquals("xKiro AI", xkiro.displayName)
        assertEquals(ApiProtocol.OPENAI_COMPATIBLE, xkiro.protocol)
        assertEquals("https://api.xkiro.com/v1", xkiro.baseUrl)
        assertEquals(AuthStyle.BEARER_HEADER, xkiro.authStyle)
        assertEquals("/models", xkiro.modelsEndpointPath)
        assertEquals("/chat/completions", xkiro.chatEndpointPath)
        assertEquals("deepseek/deepseek-chat", xkiro.selectedModelId)
        assertTrue(xkiro.isPresetTemplate)
    }

    @Test
    fun testXKiroAliasResolutionInRegistry() {
        val store = InMemoryKeyValueStore()
        val registry = ProviderRegistryManager(store)
        val profileFromXkrio = registry.getProfile("xkrio")
        assertNotNull("Requesting 'xkrio' alias must return xKiro profile", profileFromXkrio)
        assertEquals("xkiro", profileFromXkrio?.id)

        val profileFromXkiro = registry.getProfile("xkiro")
        assertNotNull("Requesting 'xkiro' must return xKiro profile", profileFromXkiro)
        assertEquals("xkiro", profileFromXkiro?.id)
    }

    @Test
    fun testXKiroSecureKeyStoreSymmetricalResolution() {
        // Saving under xkrio should be retrievable via xkiro
        SecureKeyStore.putProviderApiKey("xkrio", "sk-xkiro-secret-test-key")
        val keyViaXkiro = SecureKeyStore.getProviderApiKey("xkiro")
        assertEquals("sk-xkiro-secret-test-key", keyViaXkiro)
        assertTrue(SecureKeyStore.hasProviderApiKey("xkiro"))
        assertTrue(SecureKeyStore.hasProviderApiKey("xkrio"))
    }

    @Test
    fun testXKiroHttpRequestConstruction() {
        val profile = ProviderTemplates.defaultXKiro()
        val adapter = OpenAICompatibleAdapter()
        val request = UnifiedChatRequest(
            profile = profile,
            modelId = profile.selectedModelId,
            messages = listOf(
                UnifiedChatMessage(ChatRole.USER, "Hello xKiro")
            ),
            stream = true
        )

        val built = adapter.buildHttpRequest(request, "sk-xkiro-live-token")
        assertEquals("https://api.xkiro.com/v1/chat/completions", built.url)
        assertEquals("Bearer sk-xkiro-live-token", built.headers["Authorization"])
        assertEquals("xKiroCLI/1.0", built.headers["User-Agent"])
        assertTrue(built.bodyJson.contains("\"model\":\"deepseek/deepseek-chat\""))
        assertTrue(built.bodyJson.contains("\"stream\":true"))
    }
}
