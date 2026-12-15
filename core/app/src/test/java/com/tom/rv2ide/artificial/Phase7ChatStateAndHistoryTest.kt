package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.chat.ChatConversation
import com.tom.rv2ide.artificial.chat.ChatFileModification
import com.tom.rv2ide.artificial.chat.ChatMarkdownRenderer
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.chat.MarkdownBlock
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.CitationItem
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase7ChatStateAndHistoryTest {

    @Test
    fun `chat conversation serialization preserves multi-turn messages, citations, and file modifications`() {
        val turn1User = ChatMessageItem(
            id = "u1",
            conversationId = "conv-1",
            role = ChatRole.USER,
            content = "Remember the secret codeword ORBIT-749."
        )
        val turn1Assistant = ChatMessageItem(
            id = "a1",
            conversationId = "conv-1",
            role = ChatRole.ASSISTANT,
            content = "I have noted the secret codeword **ORBIT-749**.",
            providerId = "google_gemini",
            providerName = "Google Gemini",
            modelId = "gemini-2.5-flash",
            citations = listOf(
                CitationItem(
                    title = "Android Developer Guide",
                    url = "https://developer.android.com",
                    snippet = "Official Android docs",
                    sourceType = "gemini"
                )
            ),
            fileModifications = listOf(
                ChatFileModification(
                    filePath = "/proj/app/src/main/java/MainActivity.kt",
                    fileName = "MainActivity.kt",
                    isNewFile = false,
                    success = true
                )
            )
        )
        val turn2User = ChatMessageItem(
            id = "u2",
            conversationId = "conv-1",
            role = ChatRole.USER,
            content = "What codeword did I tell you earlier?"
        )
        val turn2Assistant = ChatMessageItem(
            id = "a2",
            conversationId = "conv-1",
            role = ChatRole.ASSISTANT,
            content = "You told me the codeword is `ORBIT-749`."
        )

        val conv = ChatConversation(
            id = "conv-1",
            title = "Remember codeword",
            projectPath = "/proj",
            messages = listOf(turn1User, turn1Assistant, turn2User, turn2Assistant)
        )

        val json = conv.toJson()
        val restored = ChatConversation.fromJson(json)

        assertEquals(4, restored.messages.size)
        assertEquals("Remember the secret codeword ORBIT-749.", restored.messages[0].content)
        assertEquals("I have noted the secret codeword **ORBIT-749**.", restored.messages[1].content)
        assertEquals(1, restored.messages[1].citations.size)
        assertEquals("https://developer.android.com", restored.messages[1].citations[0].url)
        assertEquals(1, restored.messages[1].fileModifications.size)
        assertEquals("MainActivity.kt", restored.messages[1].fileModifications[0].fileName)
        assertEquals("What codeword did I tell you earlier?", restored.messages[2].content)
        assertEquals("You told me the codeword is `ORBIT-749`.", restored.messages[3].content)
    }

    @Test
    fun `ConversationSessionManager retains multi-turn history, separates tool status from content, and builds model request messages`() {
        val tempDir = Files.createTempDirectory("roxum_phase7_session").toFile()
        try {
            val manager = ConversationSessionManager(tempDir)
            manager.setActiveProjectPath("/storage/emulated/0/MyProject")

            // Turn 1: User sends message + Assistant streams + completes
            val u1 = manager.appendUserMessage("My project secret codeword is ORBIT-749.")
            val a1 = manager.beginAssistantMessage(
                providerId = "google_gemini",
                providerName = "Google Gemini",
                modelId = "gemini-2.5-flash"
            )
            manager.updateAssistantStreamingState(
                messageId = a1.id,
                fullTextSoFar = "I will remember ",
                activeToolStatus = "Reading MainActivity.kt..."
            )
            // Tool status updates must not overwrite streamed text
            val midStream = manager.getActiveConversation().messages.last()
            assertEquals("I will remember", midStream.content)
            assertEquals("Reading MainActivity.kt...", midStream.activeToolStatus)

            manager.completeAssistantMessage(
                messageId = a1.id,
                finalModelText = "I will remember ORBIT-749 for future turns."
            )

            // Turn 2: User sends follow-up question
            val followUpRaw = "What was the secret codeword I told you?"
            manager.appendUserMessage(followUpRaw)
            val a2 = manager.beginAssistantMessage(
                providerId = "google_gemini",
                providerName = "Google Gemini",
                modelId = "gemini-2.5-flash"
            )

            // Build model request messages during Turn 2
            val requestMessages = manager.buildModelRequestMessages(
                conversationId = null,
                latestUserPromptWithProjectContext = "=== PROJECT ===\n$followUpRaw",
                latestRawUserText = followUpRaw
            )

            // Should contain Turn 1 USER, Turn 1 ASSISTANT, and Turn 2 USER (with project context)
            assertEquals(3, requestMessages.size)
            assertEquals(ChatRole.USER, requestMessages[0].role)
            assertTrue(requestMessages[0].content.contains("ORBIT-749"))
            assertEquals(ChatRole.ASSISTANT, requestMessages[1].role)
            assertTrue(requestMessages[1].content.contains("I will remember ORBIT-749"))
            assertEquals(ChatRole.USER, requestMessages[2].role)
            assertTrue(requestMessages[2].content.contains(followUpRaw))

            manager.completeAssistantMessage(
                messageId = a2.id,
                finalModelText = "Your secret codeword is ORBIT-749."
            )

            // Verify all 4 messages remain visible in UI conversation list
            val finalConv = manager.getActiveConversation()
            assertEquals(4, finalConv.messages.size)
            assertEquals(u1.id, finalConv.messages[0].id)

            // Verify disk reload preserves all 4 turns
            val reloadedManager = ConversationSessionManager(tempDir)
            val reloadedConv = reloadedManager.getActiveConversation("/storage/emulated/0/MyProject")
            assertEquals(4, reloadedConv.messages.size)
            assertEquals("Your secret codeword is ORBIT-749.", reloadedConv.messages[3].content)

            // Verify prepareRetryOrRegenerate on Turn 2 assistant bubble removes only a2 and keeps u1, a1, u2
            val retryPrompt = reloadedManager.prepareRetryOrRegenerate(a2.id)
            assertEquals(followUpRaw, retryPrompt)
            assertEquals(3, reloadedManager.getActiveConversation().messages.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `markdown block parser splits prose and fenced code blocks including unclosed streaming fences`() {
        val streamingInput = """
            Here is the updated Kotlin class:
            ```kotlin
            package com.example.app
            
            class Greeter {
                fun greet(): String = "Hello"
            }
            ```
            And here is an in-progress XML block:
            ```xml
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android">
        """.trimIndent()

        val blocks = ChatMarkdownRenderer.parseBlocks(streamingInput)
        assertEquals(4, blocks.size)

        assertTrue(blocks[0] is MarkdownBlock.TextBlock)
        assertEquals("Here is the updated Kotlin class:", (blocks[0] as MarkdownBlock.TextBlock).text)

        assertTrue(blocks[1] is MarkdownBlock.CodeBlock)
        val ktBlock = blocks[1] as MarkdownBlock.CodeBlock
        assertEquals("kotlin", ktBlock.language)
        assertTrue(ktBlock.isComplete)
        assertTrue(ktBlock.code.contains("class Greeter"))

        assertTrue(blocks[2] is MarkdownBlock.TextBlock)
        assertTrue(blocks[3] is MarkdownBlock.CodeBlock)
        val xmlBlock = blocks[3] as MarkdownBlock.CodeBlock
        assertEquals("xml", xmlBlock.language)
        assertFalse("Unclosed streaming fence should be marked incomplete without crashing", xmlBlock.isComplete)
        assertTrue(xmlBlock.code.contains("<LinearLayout"))
    }

    @Test
    fun `activityTimeline serialization preserves chronological event sequence and distinct thinking periods`() {
        val think1 = AgentActivityEvent(
            id = "t1",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 1.2s",
            content = "Planning to inspect MainActivity.kt",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 1000L
        )
        val read1 = AgentActivityEvent(
            id = "r1",
            eventType = ActivityEventType.FILE_READ,
            title = "Read MainActivity.kt",
            filePath = "/storage/emulated/0/MyProject/MainActivity.kt",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 2000L
        )
        val think2 = AgentActivityEvent(
            id = "t2",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 2.4s",
            content = "Now modifying MainActivity.kt with the requested button click listener",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 3000L
        )
        val write1 = AgentActivityEvent(
            id = "w1",
            eventType = ActivityEventType.FILE_WRITE,
            title = "Modified MainActivity.kt",
            filePath = "/storage/emulated/0/MyProject/MainActivity.kt",
            linesAdded = 8,
            linesRemoved = 2,
            content = "@@ -10,2 +10,8 @@\n+ button.setOnClickListener { ... }",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 4000L
        )
        val term1 = AgentActivityEvent(
            id = "cmd1",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command succeeded",
            command = "gradlew assembleDebug",
            exitCode = 0,
            content = "BUILD SUCCESSFUL in 12s",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 5000L
        )

        val message = ChatMessageItem(
            id = "msg_antigravity_1",
            conversationId = "conv-1",
            role = ChatRole.ASSISTANT,
            content = "I have updated `MainActivity.kt` with the button listener and verified the build succeeds.",
            activityTimeline = listOf(think1, read1, think2, write1, term1)
        )

        val json = message.toJson()
        val restored = ChatMessageItem.fromJson(json)

        // 1. Exact chronological sequence count
        assertEquals(5, restored.activityTimeline.size)

        // 2. Distinct thinking periods must NOT be merged
        assertEquals(ActivityEventType.THINKING, restored.activityTimeline[0].eventType)
        assertEquals("Planning to inspect MainActivity.kt", restored.activityTimeline[0].content)

        assertEquals(ActivityEventType.FILE_READ, restored.activityTimeline[1].eventType)
        assertEquals("/storage/emulated/0/MyProject/MainActivity.kt", restored.activityTimeline[1].filePath)

        assertEquals(ActivityEventType.THINKING, restored.activityTimeline[2].eventType)
        assertEquals("Now modifying MainActivity.kt with the requested button click listener", restored.activityTimeline[2].content)

        // Actions appear strictly below preceding thinking card
        assertEquals(ActivityEventType.FILE_WRITE, restored.activityTimeline[3].eventType)
        assertEquals(8, restored.activityTimeline[3].linesAdded)
        assertEquals(2, restored.activityTimeline[3].linesRemoved)

        assertEquals(ActivityEventType.TERMINAL_COMMAND, restored.activityTimeline[4].eventType)
        assertEquals(0, restored.activityTimeline[4].exitCode)
        assertEquals("gradlew assembleDebug", restored.activityTimeline[4].command)

        // Final answer text is clean and separated from activity timeline
        assertEquals("I have updated `MainActivity.kt` with the button listener and verified the build succeeds.", restored.content)
    }

    @Test
    fun `legacy conversation JSON without activityTimeline seamlessly migrates toolStatusHistory and fileModifications into activityTimeline`() {
        val legacyJson = JSONObject().apply {
            put("id", "legacy_msg_1")
            put("conversationId", "conv-legacy")
            put("role", "ASSISTANT")
            put("content", "Completed modifications.")
            put("timestamp", 10000L)
            put("toolStatusHistory", JSONArray().apply {
                put("Reading app/src/main/AndroidManifest.xml...")
                put("Executing gradlew assembleDebug...")
                put("Build verification: PASSED")
            })
            put("fileModifications", JSONArray().apply {
                put(JSONObject().apply {
                    put("filePath", "/project/AndroidManifest.xml")
                    put("fileName", "AndroidManifest.xml")
                    put("isNewFile", false)
                    put("success", true)
                    put("statusMessage", "Modified")
                })
            })
        }

        val restored = ChatMessageItem.fromJson(legacyJson)
        assertNotNull(restored.activityTimeline)
        assertTrue("Legacy messages must migrate statuses into activityTimeline", restored.activityTimeline.isNotEmpty())

        val eventTypes = restored.activityTimeline.map { it.eventType }
        assertTrue(eventTypes.contains(ActivityEventType.FILE_READ))
        assertTrue(eventTypes.contains(ActivityEventType.TERMINAL_COMMAND))
        assertTrue(eventTypes.contains(ActivityEventType.VERIFICATION))
        assertTrue(eventTypes.contains(ActivityEventType.FILE_WRITE))
    }

    @Test
    fun `ConversationSessionManager appendOrUpdateActivityEvent manages chronological timeline in real time`() {
        val tempDir = Files.createTempDirectory("roxum_antigravity_test").toFile()
        try {
            val manager = ConversationSessionManager(tempDir)
            manager.appendUserMessage("Add a login screen")
            val assistant = manager.beginAssistantMessage()

            // 1. Model starts thinking
            val thinkEvent = AgentActivityEvent(
                id = "think_1",
                eventType = ActivityEventType.THINKING,
                title = "Thinking & analyzing...",
                status = ActivityEventStatus.RUNNING
            )
            manager.appendOrUpdateActivityEvent(assistant.id, thinkEvent)

            var msg = manager.getActiveConversation().messages.last()
            assertEquals(1, msg.activityTimeline.size)
            assertEquals(ActivityEventStatus.RUNNING, msg.activityTimeline[0].status)

            // 2. Model finishes thinking with duration and reasoning
            val completedThink = thinkEvent.copy(
                title = "Thought for 1.8s",
                content = "I should create LoginActivity.kt and add it to the manifest.",
                status = ActivityEventStatus.COMPLETED
            )
            manager.appendOrUpdateActivityEvent(assistant.id, completedThink)

            msg = manager.getActiveConversation().messages.last()
            assertEquals(1, msg.activityTimeline.size)
            assertEquals(ActivityEventStatus.COMPLETED, msg.activityTimeline[0].status)
            assertEquals("Thought for 1.8s", msg.activityTimeline[0].title)

            // 3. Model creates a file (action strictly below thinking)
            val fileEvent = AgentActivityEvent(
                id = "write_1",
                eventType = ActivityEventType.FILE_WRITE,
                title = "Created LoginActivity.kt",
                filePath = "LoginActivity.kt",
                isNewFile = true,
                linesAdded = 45,
                status = ActivityEventStatus.COMPLETED
            )
            manager.appendOrUpdateActivityEvent(assistant.id, fileEvent)

            msg = manager.getActiveConversation().messages.last()
            assertEquals(2, msg.activityTimeline.size)
            assertEquals(ActivityEventType.THINKING, msg.activityTimeline[0].eventType)
            assertEquals(ActivityEventType.FILE_WRITE, msg.activityTimeline[1].eventType)

            // 4. Model completes assistant message with clean answer
            manager.completeAssistantMessage(
                messageId = assistant.id,
                finalModelText = "Created LoginActivity with a responsive Jetpack Compose login screen."
            )

            val finalized = manager.getActiveConversation().messages.last()
            assertEquals("Created LoginActivity with a responsive Jetpack Compose login screen.", finalized.content)
            assertEquals(2, finalized.activityTimeline.size)
            assertFalse(finalized.isStreaming)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `multi-turn agent activity timeline preserves unmerged consecutive thinking cards and interleaved actions in strict chronological order`() {
        val think1 = AgentActivityEvent(
            id = "think_turn_0",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 1.2s",
            content = "1. Planning to inspect MainActivity.kt structure.",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 1000L
        )
        val read1 = AgentActivityEvent(
            id = "tool_read_1",
            eventType = ActivityEventType.FILE_READ,
            title = "Read MainActivity.kt",
            filePath = "/app/src/main/MainActivity.kt",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 2000L
        )
        val think2 = AgentActivityEvent(
            id = "think_turn_1",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 2.4s",
            content = "2. File inspected. Now inserting the new button click listener.",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 3000L
        )
        val write1 = AgentActivityEvent(
            id = "tool_write_1",
            eventType = ActivityEventType.FILE_WRITE,
            title = "Modified MainActivity.kt",
            filePath = "/app/src/main/MainActivity.kt",
            linesAdded = 14,
            linesRemoved = 2,
            content = "@@ -25,2 +25,14 @@\n+ button.setOnClickListener { navigate() }",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 4000L
        )
        val think3 = AgentActivityEvent(
            id = "think_turn_2",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 0.8s",
            content = "3. Mod completed. Running Gradle assembleDebug to verify compilation.",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 5000L
        )
        val term1 = AgentActivityEvent(
            id = "tool_cmd_1",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command succeeded",
            command = "./gradlew assembleDebug",
            exitCode = 0,
            content = "BUILD SUCCESSFUL in 8s",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 6000L
        )
        val task1 = AgentActivityEvent(
            id = "task_progress_1",
            eventType = ActivityEventType.TASK_PROGRESS,
            title = "Task List Updated",
            content = "- [x] Inspect MainActivity\n- [x] Add button listener\n- [x] Verify assembleDebug",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 7000L
        )
        val approval1 = AgentActivityEvent(
            id = "approval_1",
            eventType = ActivityEventType.APPROVAL,
            title = "File Modification Approved",
            subtitle = "MainActivity.kt",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 8000L
        )
        val artifact1 = AgentActivityEvent(
            id = "artifact_1",
            eventType = ActivityEventType.ARTIFACT,
            title = "Walkthrough Artifact",
            subtitle = "Login Screen Implementation",
            content = "### Changes Summary\n- Added button listener\n- Verified build passes",
            status = ActivityEventStatus.COMPLETED,
            timestamp = 9000L
        )

        val fullTimeline = listOf(think1, read1, think2, write1, think3, term1, task1, approval1, artifact1)

        val message = ChatMessageItem(
            id = "msg_full_antigravity",
            conversationId = "conv-full",
            role = ChatRole.ASSISTANT,
            content = "I have updated `MainActivity.kt` with the button click listener and verified the build succeeds.",
            activityTimeline = fullTimeline
        )

        val json = message.toJson()
        val restored = ChatMessageItem.fromJson(json)

        // 1. Exact chronological sequence of 9 cards preserved
        assertEquals(9, restored.activityTimeline.size)

        // 2. Consecutive thinking cards must remain distinct and unmerged
        assertEquals("think_turn_0", restored.activityTimeline[0].id)
        assertEquals("1. Planning to inspect MainActivity.kt structure.", restored.activityTimeline[0].content)
        assertFalse("Thinking 1 must not contain Thinking 2 content", restored.activityTimeline[0].content!!.contains("File inspected"))

        assertEquals("tool_read_1", restored.activityTimeline[1].id)
        assertEquals(ActivityEventType.FILE_READ, restored.activityTimeline[1].eventType)

        assertEquals("think_turn_1", restored.activityTimeline[2].id)
        assertEquals("2. File inspected. Now inserting the new button click listener.", restored.activityTimeline[2].content)
        assertFalse("Thinking 2 must not be merged with Thinking 1", restored.activityTimeline[2].content!!.contains("Planning to inspect"))

        assertEquals("tool_write_1", restored.activityTimeline[3].id)
        assertEquals(ActivityEventType.FILE_WRITE, restored.activityTimeline[3].eventType)
        assertEquals(14, restored.activityTimeline[3].linesAdded)
        assertEquals(2, restored.activityTimeline[3].linesRemoved)

        assertEquals("think_turn_2", restored.activityTimeline[4].id)
        assertEquals("3. Mod completed. Running Gradle assembleDebug to verify compilation.", restored.activityTimeline[4].content)

        assertEquals("tool_cmd_1", restored.activityTimeline[5].id)
        assertEquals(ActivityEventType.TERMINAL_COMMAND, restored.activityTimeline[5].eventType)
        assertEquals(0, restored.activityTimeline[5].exitCode)

        assertEquals("task_progress_1", restored.activityTimeline[6].id)
        assertEquals(ActivityEventType.TASK_PROGRESS, restored.activityTimeline[6].eventType)

        assertEquals("approval_1", restored.activityTimeline[7].id)
        assertEquals(ActivityEventType.APPROVAL, restored.activityTimeline[7].eventType)

        assertEquals("artifact_1", restored.activityTimeline[8].id)
        assertEquals(ActivityEventType.ARTIFACT, restored.activityTimeline[8].eventType)

        // 3. Final message body prose is separated from timeline
        assertEquals("I have updated `MainActivity.kt` with the button click listener and verified the build succeeds.", restored.content)
    }

    @Test
    fun `ConversationSessionManager in-place event updates transition status, duration, and exitCode without reordering`() {
        val tempDir = Files.createTempDirectory("roxum_inplace_test").toFile()
        try {
            val manager = ConversationSessionManager(tempDir)
            manager.appendUserMessage("Run build")
            val assistant = manager.beginAssistantMessage()

            val runningCmd = AgentActivityEvent(
                id = "cmd_exec_1",
                eventType = ActivityEventType.TERMINAL_COMMAND,
                title = "Executing command...",
                command = "gradlew assembleDebug",
                status = ActivityEventStatus.RUNNING,
                timestamp = 1000L
            )
            manager.appendOrUpdateActivityEvent(assistant.id, runningCmd)

            var msg = manager.getActiveConversation().messages.last()
            assertEquals(1, msg.activityTimeline.size)
            assertEquals(ActivityEventStatus.RUNNING, msg.activityTimeline[0].status)
            assertEquals(null, msg.activityTimeline[0].exitCode)

            // In-place update to COMPLETED with duration and exit code
            val completedCmd = runningCmd.copy(
                title = "Command completed (exit 0)",
                status = ActivityEventStatus.COMPLETED,
                exitCode = 0,
                durationMs = 4500L,
                content = "BUILD SUCCESSFUL in 4s"
            )
            manager.appendOrUpdateActivityEvent(assistant.id, completedCmd)

            msg = manager.getActiveConversation().messages.last()
            // Timeline count must NOT increment for an in-place update
            assertEquals(1, msg.activityTimeline.size)
            assertEquals(ActivityEventStatus.COMPLETED, msg.activityTimeline[0].status)
            assertEquals(0, msg.activityTimeline[0].exitCode)
            assertEquals(4500L, msg.activityTimeline[0].durationMs)
            assertEquals("BUILD SUCCESSFUL in 4s", msg.activityTimeline[0].content)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
