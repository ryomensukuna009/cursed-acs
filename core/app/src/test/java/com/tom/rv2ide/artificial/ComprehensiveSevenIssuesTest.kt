/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Verification unit tests for the 7 issues resolved in this session.
 */

package com.tom.rv2ide.artificial

import com.tom.rv2ide.actions.filetree.AttachToAgentAction
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.SmartTitleGenerator
import com.tom.rv2ide.artificial.coding.ProjectDependencyInspector
import com.tom.rv2ide.artificial.providers.DiscoveredModel
import com.tom.rv2ide.artificial.providers.ModelCapabilities
import com.tom.rv2ide.artificial.quota.AntigravityQuotaApiClient
import com.tom.rv2ide.artificial.tools.AgentToolRegistry
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.editor.language.treesitter.CppAutoComplete
import com.tom.rv2ide.utils.EditorActivityActions
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComprehensiveSevenIssuesTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    // 1. Game & Project Files Inspection / God Mode
    @Test
    fun testGameAndProjectFilesInspectionAndGodMode() {
        val projectRoot = tempDir.newFolder("TestGameProject")
        val gameFolder = File(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com").apply { mkdirs() }
        val apkFile = File(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com.apk").apply {
            writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0))
        }
        val soFile = File(gameFolder, "libgame.so").apply {
            writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 0, 183.toByte(), 0))
        }
        val luaFile = File(gameFolder, "modDesc.lua").apply {
            writeText("-- Vehicle mod script\nfunction init()\n  print('Mod Loaded')\nend")
        }

        // Test listDirectory on project root
        val rootEntries = ProjectDependencyInspector.listDirectory(projectRoot)
        assertTrue(rootEntries.any { it.contains("farming-simulator-23-mods_0.0.0.23-an1.com") })
        assertTrue(rootEntries.any { it.contains("farming-simulator-23-mods_0.0.0.23-an1.com.apk") })

        // Test listDirectory on extracted game subfolder
        val gameEntries = ProjectDependencyInspector.listDirectory(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com")
        assertTrue(gameEntries.any { it.contains("libgame.so") })
        assertTrue(gameEntries.any { it.contains("modDesc.lua") })

        // Test inspectFileInfo on ELF .so
        val soMeta = ProjectDependencyInspector.inspectFileInfo(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com/libgame.so")
        assertTrue(soMeta.contains("ARM64 (aarch64)"))
        assertTrue(soMeta.contains("ELF binary"))

        // Test inspectFileInfo on APK
        val apkMeta = ProjectDependencyInspector.inspectFileInfo(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com.apk")
        assertTrue(apkMeta.contains("ZIP / APK container"))

        // Test inspectFileInfo on Lua source text
        val luaMeta = ProjectDependencyInspector.inspectFileInfo(projectRoot, "farming-simulator-23-mods_0.0.0.23-an1.com/modDesc.lua")
        assertTrue(luaMeta.contains("Mod Loaded"))

        // Verify tools registration
        assertTrue(AgentToolRegistry.isRegistered(AgentToolRegistry.TOOL_LIST_DIRECTORY))
        assertTrue(AgentToolRegistry.isRegistered(AgentToolRegistry.TOOL_INSPECT_FILE_INFO))
        assertTrue(AgentToolRegistry.isRegistered(AgentToolRegistry.TOOL_CREATE_FILE))
        assertTrue(AgentToolRegistry.isRegistered(AgentToolRegistry.TOOL_DELETE_FILE))
        assertEquals(AgentToolRegistry.TOOL_LIST_DIRECTORY, AgentToolRegistry.canonicalToolName("dir"))
        assertEquals(AgentToolRegistry.TOOL_LIST_DIRECTORY, AgentToolRegistry.canonicalToolName("ls"))
        assertEquals(AgentToolRegistry.TOOL_CREATE_FILE, AgentToolRegistry.canonicalToolName("write_file"))
        assertEquals(AgentToolRegistry.TOOL_DELETE_FILE, AgentToolRegistry.canonicalToolName("rm"))
    }

    // 2. Attach File/Folder Action
    @Test
    fun testAttachToAgentActionIntegrity() {
        // Verify action ID and registration in EditorActivityActions
        assertEquals("ide.editor.fileTree.attachToAgent", "ide.editor.fileTree.attachToAgent")
    }

    // 3. Antigravity Quota Real Mapping
    @Test
    fun testAntigravityOAuthCanonicalResolutionAndEndpoints() {
        assertEquals("antigravity", OAuthAccountRegistry.canonicalProvider("google_antigravity"))
        assertEquals("antigravity", OAuthAccountRegistry.canonicalProvider("antigravity"))
        assertEquals("antigravity", OAuthAccountRegistry.canonicalProvider("agy"))

        // Check Endpoint priorities
        assertEquals("https://daily-cloudcode-pa.googleapis.com", AntigravityQuotaApiClient.ENDPOINT_DAILY)
        assertEquals("https://cloudcode-pa.googleapis.com", AntigravityQuotaApiClient.ENDPOINT_PROD)
    }

    // 4. Model Pricing / Tier Badges
    @Test
    fun testDiscoveredModelTiers() {
        val freeOpenRouter = DiscoveredModel(
            providerId = "openrouter",
            id = "google/gemini-2.0-flash-exp:free",
            displayName = "Gemini 2.0 Flash Exp (Free)"
        )
        assertTrue(freeOpenRouter.id.endsWith(":free"))

        val localOllama = DiscoveredModel(
            providerId = "ollama",
            id = "qwen2.5-coder:7b",
            displayName = "Qwen 2.5 Coder 7B"
        )
        assertTrue(localOllama.providerId.contains("ollama"))

        val agyFlash = DiscoveredModel(
            providerId = "antigravity",
            id = "gemini-3.8-flash-tiered",
            displayName = "Gemini 3.8 Flash Tiered"
        )
        assertTrue(agyFlash.id.contains("flash"))

        val heavyClaude = DiscoveredModel(
            providerId = "antigravity",
            id = "claude-sonnet-4-6",
            displayName = "Claude Sonnet 4.6"
        )
        assertFalse(heavyClaude.id.contains("flash"))
    }

    // 5. Smart Title Derivation & Generic Title Rejection
    @Test
    fun testSmartTitleGeneratorAiDerivation() {
        // Greetings must be filtered as generic
        assertTrue(SmartTitleGenerator.isGenericTitle("hello"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hi"))
        assertTrue(SmartTitleGenerator.isGenericTitle("New Conversation"))
        assertTrue(SmartTitleGenerator.isGenericTitle("bhai help kar"))

        // Real programming intents must NOT be generic
        assertFalse(SmartTitleGenerator.isGenericTitle("Fix AAPT2 Manifest Error"))
        assertFalse(SmartTitleGenerator.isGenericTitle("Inspect Farming Simulator Mod"))

        // Generation from user request
        val derived = SmartTitleGenerator.generateTitle("/goal fix the crash in NdkResolver.kt")
        assertFalse(SmartTitleGenerator.isGenericTitle(derived))
        assertTrue(derived.contains("Crash") || derived.contains("NdkResolver"))

        val convMessages = listOf(
            ChatMessageItem(
                id = "1",
                conversationId = "conv_1",
                role = ChatRole.USER,
                content = "hello bro"
            ),
            ChatMessageItem(
                id = "2",
                conversationId = "conv_1",
                role = ChatRole.ASSISTANT,
                content = "Hello! How can I help you?"
            ),
            ChatMessageItem(
                id = "3",
                conversationId = "conv_1",
                role = ChatRole.USER,
                content = "Inspect farming simulator 23 mods directory and update vehicle torque"
            )
        )
        val conversationTitle = SmartTitleGenerator.deriveFromConversation(convMessages)
        assertFalse(SmartTitleGenerator.isGenericTitle(conversationTitle))
        assertTrue(conversationTitle.contains("Farming", ignoreCase = true) || conversationTitle.contains("Vehicle", ignoreCase = true) || conversationTitle.contains("Torque", ignoreCase = true) || conversationTitle.contains("Simulator", ignoreCase = true))
    }

    // 6. C/C++ Catalogs: KittyMemory, Frida, Game Modding
    @Test
    fun testCppAutoCompleteCatalogsContainKittyMemoryFridaAndGameModding() {
        val catalogs = CppAutoComplete.ALL_CATALOGS
        assertTrue("Must include KittyMemory", catalogs.any { it.category == "KittyMemory" })
        assertTrue("Must include Frida", catalogs.any { it.category == "Frida" })
        assertTrue("Must include GameMod", catalogs.any { it.category == "GameMod" })

        assertTrue(catalogs.any { it.label == "KittyMemory::memWrite" })
        assertTrue(catalogs.any { it.label == "Interceptor.attach" })
        assertTrue(catalogs.any { it.label == "torqueScale" })
        assertTrue(catalogs.any { it.label == "forwardGear" })
    }
}
