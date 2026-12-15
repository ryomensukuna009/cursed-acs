package com.tom.rv2ide

import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.ChatFileModification
import com.tom.rv2ide.artificial.chat.SmartTitleGenerator
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.ToolCall
import com.tom.rv2ide.utils.BuildOutputFormatter
import com.tom.rv2ide.utils.Symbols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ComprehensiveRobustnessTest {

    @Test
    fun testBuildOutputFormatterMultiLineAndEmojis() {
        val multilineError = """
            > Task :app:compileDebugKotlin FAILED
            e: /home/user/App/MainActivity.kt: (15, 23): Unresolved reference: foo
            w: /home/user/App/Utils.kt: (4, 1): Variable 'temp' is never used
            * What went wrong:
            Execution failed for task ':app:compileDebugKotlin'.
            BUILD FAILED in 3s
        """.trimIndent()

        val formatted = BuildOutputFormatter.formatLine(multilineError)
        assertTrue("Must format FAILED task with ❌❌", formatted.contains("❌❌ Task :app:compileDebugKotlin FAILED"))
        assertTrue("Must format Kotlin error with ❌❌ [ERROR]", formatted.contains("❌❌ [ERROR] /home/user/App/MainActivity.kt: (15, 23): Unresolved reference: foo"))
        assertTrue("Must format Kotlin warning with ⚠️⚠️ [WARNING]", formatted.contains("⚠️⚠️ [WARNING] /home/user/App/Utils.kt: (4, 1): Variable 'temp' is never used"))
        assertTrue("Must format What went wrong divider with ❌❌", formatted.contains("❌❌ What went wrong:"))
        assertTrue("Must format BUILD FAILED banner with ❌❌", formatted.contains("❌❌ BUILD FAILED in 3s ❌❌"))
    }

    @Test
    fun testBuildOutputFormatterSuccessBanner() {
        val successLog = "BUILD SUCCESSFUL in 2s"
        val formatted = BuildOutputFormatter.formatLine(successLog)
        assertTrue(formatted.contains("✅✅ BUILD SUCCESSFUL in 2s"))
        assertTrue(formatted.contains("════════════════════════════════════════"))
    }

    @Test
    fun testBuildOutputFormatterClangAndCMake() {
        val clangError = "/workspace/native-lib.cpp:10:5: error: use of undeclared identifier 'nullptr_t'"
        val formattedClang = BuildOutputFormatter.formatLine(clangError)
        assertTrue(formattedClang.contains("❌❌ [ERROR]"))

        val cmakeWarn = "CMake Warning at CMakeLists.txt:12: Disabling optimization"
        val formattedCmake = BuildOutputFormatter.formatLine(cmakeWarn)
        assertTrue(formattedCmake.contains("⚠️⚠️ [WARNING]"))
    }

    @Test
    fun testSmartTitleGeneratorFiltersGreetings() {
        // Must reject all greeting variations
        assertTrue(SmartTitleGenerator.isGenericTitle("hello"))
        assertTrue(SmartTitleGenerator.isGenericTitle("Hello"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hi"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hii"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hiii"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hey"))
        assertTrue(SmartTitleGenerator.isGenericTitle("heyy"))
        assertTrue(SmartTitleGenerator.isGenericTitle("hlo"))
        assertTrue(SmartTitleGenerator.isGenericTitle("Good morning"))
        assertTrue(SmartTitleGenerator.isGenericTitle("How are you"))
        assertTrue(SmartTitleGenerator.isGenericTitle("Kaise ho"))
        assertTrue(SmartTitleGenerator.isGenericTitle("New Conversation"))
        assertTrue(SmartTitleGenerator.isGenericTitle("Untitled Chat"))

        // Meaningful topics must NOT be generic
        assertFalse(SmartTitleGenerator.isGenericTitle("Fix Gradle Build Error"))
        assertFalse(SmartTitleGenerator.isGenericTitle("Add Room Database Migration"))
        assertFalse(SmartTitleGenerator.isGenericTitle("Configure NDK Toolchain"))
    }

    @Test
    fun testSmartTitleGeneratorDerivesSemanticIntent() {
        val userPrompt = "hii bhai, please help me implement camera preview in MainActivity"
        val title = SmartTitleGenerator.generateTitle(userPrompt)
        assertFalse("Title must not be generic", SmartTitleGenerator.isGenericTitle(title))
        assertTrue("Title should capture camera preview", title.contains("Camera Preview", ignoreCase = true) || title.contains("Implement Camera", ignoreCase = true))

        // Entire conversation with file modification
        val messages = listOf(
            ChatMessageItem(
                conversationId = "conv-1",
                role = ChatRole.USER,
                content = "hello"
            ),
            ChatMessageItem(
                conversationId = "conv-1",
                role = ChatRole.ASSISTANT,
                content = "Hello! How can I help you?",
                fileModifications = listOf(
                    ChatFileModification(
                        filePath = "/app/src/main/java/AuthManager.kt",
                        fileName = "AuthManager.kt",
                        isNewFile = true,
                        success = true
                    )
                )
            )
        )

        val derived = SmartTitleGenerator.deriveFromConversation(messages)
        assertEquals("Edit AuthManager.kt", derived)
    }

    @Test
    fun testSmartTitleGeneratorDirectivesAndColloquials() {
        val prompt1 = "/goal fix upward auto-scrolling issue in chat"
        val title1 = SmartTitleGenerator.generateTitle(prompt1)
        assertFalse(SmartTitleGenerator.isGenericTitle(title1))
        assertTrue("Should strip /goal: $title1", title1.startsWith("Fix Upward", ignoreCase = true))

        val prompt2 = "Task: Add 120 FPS high refresh rate support"
        val title2 = SmartTitleGenerator.generateTitle(prompt2)
        assertFalse(SmartTitleGenerator.isGenericTitle(title2))
        assertTrue("Should strip Task: prefix: $title2", title2.startsWith("Add 120 FPS", ignoreCase = true))

        val prompt3 = "1. pata nahi kyu bhayankar lag ho raha hai editor me"
        val title3 = SmartTitleGenerator.generateTitle(prompt3)
        assertFalse(SmartTitleGenerator.isGenericTitle(title3))
        assertTrue("Should strip number and Hindi fillers: $title3", title3.contains("Editor", ignoreCase = true))
    }

    @Test
    fun testSmartTitleGeneratorToolActionFallback() {
        val messages = listOf(
            ChatMessageItem(
                conversationId = "conv-2",
                role = ChatRole.USER,
                content = "hlo"
            ),
            ChatMessageItem(
                conversationId = "conv-2",
                role = ChatRole.ASSISTANT,
                content = "Running Gradle assemble...",
                toolCalls = listOf(
                    ToolCall(id = "c1", name = "execute_build", argumentsJson = "{}")
                )
            )
        )
        val derived = SmartTitleGenerator.deriveFromConversation(messages)
        assertEquals("Project Build", derived)
    }

    @Test
    fun testSymbolsForFileTypes() {
        val cppFile = File("native-lib.cpp")
        val cppSymbols = Symbols.forFile(cppFile)
        assertTrue(cppSymbols.any { it.label == "->" })
        assertTrue(cppSymbols.any { it.label == "::" })
        assertTrue(cppSymbols.any { it.label == "#" })

        val jsonFile = File("settings.json")
        val jsonSymbols = Symbols.forFile(jsonFile)
        assertTrue(jsonSymbols.any { it.label == "true" })
        assertTrue(jsonSymbols.any { it.label == "null" })

        val ktFile = File("MainActivity.kt")
        val ktSymbols = Symbols.forFile(ktFile)
        assertTrue(ktSymbols.any { it.commit == "{}" })
    }

    @Test
    fun testAntigravityDualQuotaStructure() {
        val dual = AntigravityManager.AntigravityDualQuota(
            sessionFraction = 0.85,
            weeklyFraction = 0.95,
            modelQuotas = mapOf("gemini-3.8-flash-high" to 0.85)
        )
        assertEquals(0.85, dual.sessionFraction!!, 0.001)
        assertEquals(0.95, dual.weeklyFraction!!, 0.001)
        assertEquals(1, dual.modelQuotas.size)
    }

    @Test
    fun testAntigravityCountdownFormatting() {
        val future = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(System.currentTimeMillis() + 7200_000L)) // 2 hours in future

        val cd = AntigravityManager.formatQuotaResetCountdown(future)
        assertTrue("Countdown should contain 'Resets in': $cd", cd.contains("Resets in"))
    }

    @Test
    fun testBuildAiExplainPromptProhibitsModifications() {
        val diag = com.tom.rv2ide.lsp.models.DiagnosticItem(
            message = "Unresolved reference: unresolvedSymbol",
            code = "UNRESOLVED_REFERENCE",
            range = com.tom.rv2ide.models.Range(
                com.tom.rv2ide.models.Position(10, 5),
                com.tom.rv2ide.models.Position(10, 15)
            ),
            source = "KOTLIN",
            severity = com.tom.rv2ide.lsp.models.DiagnosticSeverity.ERROR
        )
        val prompt = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().buildAiExplainPrompt(diag, File("Sample.kt"))
        assertTrue("Must have file header", prompt.contains("Sample.kt"))
        assertTrue("Must include CRITICAL INSTRUCTION FOR AI", prompt.contains("CRITICAL INSTRUCTION FOR AI"))
        assertTrue("Must forbid tool calls", prompt.contains("DO NOT execute any tool calls or modify files on disk"))
        assertTrue("Must require explanation", prompt.contains("ONLY explain what this error means"))
    }

    @Test
    fun testWindowsPathSeparatorResolution() {
        val registry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
        val tempDir = java.nio.file.Files.createTempDirectory("acs_test_proj").toFile()
        try {
            val srcDir = File(tempDir, "app/src/main/java/com/example")
            srcDir.mkdirs()
            val sampleFile = File(srcDir, "MainActivity.kt")
            sampleFile.writeText("package com.example\nclass MainActivity")

            registry.setProjectRoot(tempDir)
            // Test with forward slash relative path
            val resolved = registry.resolveDiagnosticFile(File("app/src/main/java/com/example/MainActivity.kt"))
            assertEquals(sampleFile.canonicalPath, resolved.canonicalPath)

            // Test with naked file name search
            val resolvedNaked = registry.resolveDiagnosticFile(File("MainActivity.kt"))
            assertEquals(sampleFile.canonicalPath, resolvedNaked.canonicalPath)
        } finally {
            tempDir.deleteRecursively()
            registry.setProjectRoot(null)
        }
    }

    @Test
    fun testSmartTitleGeneratorSummarizesAcross3Messages() {
        val msgs = listOf(
            ChatMessageItem(
                conversationId = "conv-multi",
                role = ChatRole.USER,
                content = "Please configure CameraX preview"
            ),
            ChatMessageItem(
                conversationId = "conv-multi",
                role = ChatRole.USER,
                content = "Also handle runtime permissions"
            ),
            ChatMessageItem(
                conversationId = "conv-multi",
                role = ChatRole.USER,
                content = "And bind to lifecycle"
            )
        )
        val title = SmartTitleGenerator.summarizeFirst3UserMessages(msgs)
        assertFalse("Title must not be generic", SmartTitleGenerator.isGenericTitle(title))
        assertNotEquals("New Conversation", title)
        // Must contain terms from the messages
        assertTrue("Title should be informative", title.split(" ").size >= 2)
    }

    @Test
    fun testCodingToolbarActionSymbols() {
        val javaSymbols = Symbols.forFile(File("MainActivity.java"))
        assertTrue("Toolbar should have block comment /*", javaSymbols.any { it.label == "/*" })
        assertTrue("Toolbar should have move line up ▲L", javaSymbols.any { it.label == "▲L" })
        assertTrue("Toolbar should have move line down ▼L", javaSymbols.any { it.label == "▼L" })
        assertTrue("Toolbar should have go to line ⌕#", javaSymbols.any { it.label == "⌕#" })
    }

    @Test
    fun testEditorSyncManagerNotification() {
        val tempFile = File.createTempFile("editor_sync_test", ".kt")
        try {
            tempFile.writeText("class Test")
            // Calling notifyFileModified without attached activity should be a safe no-op
            com.tom.rv2ide.editor.sync.EditorSyncManager.notifyFileModified(tempFile)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testAntigravityWeeklyQuotaDoesNotPolluteFrom5h() = kotlinx.coroutines.runBlocking {
        // When token is blank, returns clean structure with null buckets and rawLoaded false
        val emptyQuota = AntigravityManager.fetchAntigravityFullQuota("")
        assertFalse(emptyQuota.rawLoaded)
        assertEquals(emptyQuota.geminiWeekly, null)
    }

    @Test
    fun testAntigravityModelHierarchy() {
        // Genuine models are recognized
        assertTrue(AntigravityManager.isGenuineAntigravityModel("gemini-2.5-pro"))
        assertTrue(AntigravityManager.isGenuineAntigravityModel("claude-3-7-sonnet"))
        // Auxiliary embeddings are rejected
        assertFalse(AntigravityManager.isGenuineAntigravityModel("text-embedding-004"))
        assertFalse(AntigravityManager.isGenuineAntigravityModel("embedding-gecko"))
    }
}
