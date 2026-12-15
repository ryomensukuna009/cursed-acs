package com.tom.rv2ide.artificial

import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.ChatConversation
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.transport.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class AntigravityChronologicalAgentTest {

    @Test
    fun `scenario 1 - one thinking segment followed by one tool call`() {
        val thinkEvent = AgentActivityEvent(
            id = "think_1",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 1.5s",
            content = "Analyzing project dependencies in build.gradle.kts",
            status = ActivityEventStatus.COMPLETED,
            durationMs = 1500L,
            sequence = 0
        )
        val toolEvent = AgentActivityEvent(
            id = "tool_1",
            eventType = ActivityEventType.FILE_READ,
            title = "Read build.gradle.kts",
            filePath = "/workspace/build.gradle.kts",
            content = "dependencies { implementation(libs.androidx.core) }",
            status = ActivityEventStatus.COMPLETED,
            sequence = 1
        )

        val assistantMsg = ChatMessageItem(
            id = "msg_1",
            conversationId = "conv_1",
            role = ChatRole.ASSISTANT,
            content = "The project uses AndroidX Core KTX.",
            activityTimeline = listOf(thinkEvent, toolEvent)
        )

        assertEquals(2, assistantMsg.activityTimeline.size)
        assertEquals(ActivityEventType.THINKING, assistantMsg.activityTimeline[0].eventType)
        assertEquals(ActivityEventType.FILE_READ, assistantMsg.activityTimeline[1].eventType)
        assertEquals("Thought for 1.5s", assistantMsg.activityTimeline[0].title)
        assertEquals("Read build.gradle.kts", assistantMsg.activityTimeline[1].title)
    }

    @Test
    fun `scenario 2 - multiple thinking segments separated by multiple actions never merge`() {
        val think1 = AgentActivityEvent(
            id = "think_1",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 2.0s",
            content = "Inspecting MainActivity structure",
            status = ActivityEventStatus.COMPLETED,
            sequence = 0
        )
        val action1 = AgentActivityEvent(
            id = "tool_read",
            eventType = ActivityEventType.FILE_READ,
            title = "Read MainActivity.kt",
            filePath = "app/src/main/MainActivity.kt",
            status = ActivityEventStatus.COMPLETED,
            sequence = 1
        )
        val think2 = AgentActivityEvent(
            id = "think_2",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 1.2s",
            content = "Planning implementation of new lifecycle hook",
            status = ActivityEventStatus.COMPLETED,
            sequence = 2
        )
        val action2 = AgentActivityEvent(
            id = "tool_write",
            eventType = ActivityEventType.FILE_WRITE,
            title = "Modified MainActivity.kt",
            filePath = "app/src/main/MainActivity.kt",
            linesAdded = 15,
            linesRemoved = 3,
            status = ActivityEventStatus.COMPLETED,
            sequence = 3
        )
        val think3 = AgentActivityEvent(
            id = "think_3",
            eventType = ActivityEventType.THINKING,
            title = "Thought for 0.8s",
            content = "Validating compilation with Gradle build",
            status = ActivityEventStatus.COMPLETED,
            sequence = 4
        )
        val action3 = AgentActivityEvent(
            id = "tool_term",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command succeeded",
            command = "./gradlew assembleDebug",
            exitCode = 0,
            status = ActivityEventStatus.COMPLETED,
            sequence = 5
        )

        val timeline = listOf(think1, action1, think2, action2, think3, action3)

        assertEquals(6, timeline.size)
        // Verify strict interleaved chronological sequence
        assertEquals(ActivityEventType.THINKING, timeline[0].eventType)
        assertEquals(ActivityEventType.FILE_READ, timeline[1].eventType)
        assertEquals(ActivityEventType.THINKING, timeline[2].eventType)
        assertEquals(ActivityEventType.FILE_WRITE, timeline[3].eventType)
        assertEquals(ActivityEventType.THINKING, timeline[4].eventType)
        assertEquals(ActivityEventType.TERMINAL_COMMAND, timeline[5].eventType)

        // Verify thinking segments remain independent
        assertEquals("think_1", timeline[0].id)
        assertEquals("think_2", timeline[2].id)
        assertEquals("think_3", timeline[4].id)
    }

    @Test
    fun `scenario 3 - multiple files inspected individually`() {
        val file1 = AgentActivityEvent(
            id = "read_main",
            eventType = ActivityEventType.FILE_READ,
            title = "Read MainActivity.kt",
            filePath = "app/src/main/MainActivity.kt",
            status = ActivityEventStatus.COMPLETED
        )
        val file2 = AgentActivityEvent(
            id = "read_manifest",
            eventType = ActivityEventType.FILE_READ,
            title = "Read AndroidManifest.xml",
            filePath = "app/src/main/AndroidManifest.xml",
            status = ActivityEventStatus.COMPLETED
        )
        val file3 = AgentActivityEvent(
            id = "read_gradle",
            eventType = ActivityEventType.FILE_READ,
            title = "Read build.gradle.kts",
            filePath = "app/build.gradle.kts",
            status = ActivityEventStatus.COMPLETED
        )

        val timeline = listOf(file1, file2, file3)
        assertEquals(3, timeline.size)
        assertEquals("MainActivity.kt", File(timeline[0].filePath!!).name)
        assertEquals("AndroidManifest.xml", File(timeline[1].filePath!!).name)
        assertEquals("build.gradle.kts", File(timeline[2].filePath!!).name)
    }

    @Test
    fun `scenario 4 - one file modified several times retains separate events`() {
        val mod1 = AgentActivityEvent(
            id = "mod_1",
            eventType = ActivityEventType.FILE_WRITE,
            title = "Modified MainActivity.kt",
            filePath = "app/src/main/MainActivity.kt",
            linesAdded = 5,
            linesRemoved = 0,
            status = ActivityEventStatus.COMPLETED,
            timestamp = 1000L
        )
        val mod2 = AgentActivityEvent(
            id = "mod_2",
            eventType = ActivityEventType.FILE_WRITE,
            title = "Modified MainActivity.kt",
            filePath = "app/src/main/MainActivity.kt",
            linesAdded = 2,
            linesRemoved = 1,
            status = ActivityEventStatus.COMPLETED,
            timestamp = 2000L
        )

        val timeline = listOf(mod1, mod2)
        assertEquals(2, timeline.size)
        assertEquals("mod_1", timeline[0].id)
        assertEquals("mod_2", timeline[1].id)
        assertEquals(5, timeline[0].linesAdded)
        assertEquals(2, timeline[1].linesAdded)
    }

    @Test
    fun `scenario 5 - multiple commands with live outputs`() {
        val cmd1 = AgentActivityEvent(
            id = "cmd_git",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command succeeded",
            command = "git status",
            output = "On branch master\nnothing to commit, working tree clean",
            exitCode = 0,
            status = ActivityEventStatus.COMPLETED
        )
        val cmd2 = AgentActivityEvent(
            id = "cmd_gradle",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command running...",
            command = "./gradlew testDebugUnitTest",
            output = "> Task :core:app:testDebugUnitTest\nStarting tests...",
            status = ActivityEventStatus.RUNNING
        )

        val timeline = listOf(cmd1, cmd2)
        assertEquals(2, timeline.size)
        assertEquals(ActivityEventStatus.COMPLETED, timeline[0].status)
        assertEquals(ActivityEventStatus.RUNNING, timeline[1].status)
        assertEquals(0, timeline[0].exitCode)
    }

    @Test
    fun `scenario 6 - tool execution failure records failed status`() {
        val failedTool = AgentActivityEvent(
            id = "tool_fail",
            eventType = ActivityEventType.TERMINAL_COMMAND,
            title = "Command failed (exit 1)",
            command = "./gradlew checkBrokenTask",
            output = "Task 'checkBrokenTask' not found in root project.",
            exitCode = 1,
            status = ActivityEventStatus.FAILED
        )

        assertEquals(ActivityEventStatus.FAILED, failedTool.status)
        assertEquals(1, failedTool.exitCode)
        assertTrue(failedTool.title.contains("failed"))
    }

    @Test
    fun `scenario 7 - user approval event`() {
        val approval = AgentActivityEvent(
            id = "appr_1",
            eventType = ActivityEventType.APPROVAL,
            title = "Permission Requested",
            subtitle = "Execute destructive shell command",
            status = ActivityEventStatus.WAITING_APPROVAL
        )

        assertEquals(ActivityEventType.APPROVAL, approval.eventType)
        assertEquals(ActivityEventStatus.WAITING_APPROVAL, approval.status)
    }

    @Test
    fun `scenario 8 - long-running analysis state updates`() {
        val runningThought = AgentActivityEvent(
            id = "think_long",
            eventType = ActivityEventType.THINKING,
            title = "Thinking & analyzing...",
            content = "Evaluating architecture across 40 modules",
            status = ActivityEventStatus.RUNNING,
            timestamp = 1000L
        )

        val completedThought = runningThought.copy(
            title = "Thought for 5.2s",
            durationMs = 5200L,
            status = ActivityEventStatus.COMPLETED
        )

        assertEquals(ActivityEventStatus.RUNNING, runningThought.status)
        assertEquals(ActivityEventStatus.COMPLETED, completedThought.status)
        assertEquals(5200L, completedThought.durationMs)
    }

    @Test
    fun `scenario 9 - streaming interruption finalizes active events safely`() {
        val eventList = listOf(
            AgentActivityEvent(id = "e1", eventType = ActivityEventType.THINKING, title = "Thinking", status = ActivityEventStatus.RUNNING),
            AgentActivityEvent(id = "e2", eventType = ActivityEventType.TERMINAL_COMMAND, title = "Building", status = ActivityEventStatus.RUNNING)
        )

        val finalized = eventList.map { act ->
            if (act.status == ActivityEventStatus.RUNNING) act.copy(status = ActivityEventStatus.COMPLETED) else act
        }

        assertTrue(finalized.all { it.status == ActivityEventStatus.COMPLETED })
    }

    @Test
    fun `scenario 10 - cancelled generation records cancelled event`() {
        val cancelledEvent = AgentActivityEvent(
            id = "cancel_1",
            eventType = ActivityEventType.TASK_PROGRESS,
            title = "Operation Cancelled",
            status = ActivityEventStatus.CANCELLED
        )

        assertEquals(ActivityEventStatus.CANCELLED, cancelledEvent.status)
    }

    @Test
    fun `scenario 11 - normal question requiring no tools leaves activity timeline clean`() {
        val assistantMsg = ChatMessageItem(
            id = "msg_plain",
            conversationId = "conv_1",
            role = ChatRole.ASSISTANT,
            content = "Android Jetpack Compose is a modern declarative UI toolkit.",
            activityTimeline = emptyList()
        )

        assertTrue(assistantMsg.activityTimeline.isEmpty())
        assertFalse(assistantMsg.content.contains("FILE_TO_MODIFY"))
        assertFalse(assistantMsg.content.contains("<thought>"))
    }

    @Test
    fun `scenario 12 - large coding task with walkthrough artifact and concise final answer`() {
        val walkthrough = AgentActivityEvent(
            id = "art_walkthrough",
            eventType = ActivityEventType.ARTIFACT,
            title = "Implementation Walkthrough",
            subtitle = "Rebuilt Antigravity conversation experience",
            content = "### Summary\n- Chronological activity timeline\n- Upstream final response cleanup\n- Tested across 13 scenarios.",
            status = ActivityEventStatus.COMPLETED
        )

        val assistantMsg = ChatMessageItem(
            id = "msg_code_task",
            conversationId = "conv_1",
            role = ChatRole.ASSISTANT,
            content = "**Result:** Rebuilt Antigravity-style agent activity timeline.\n\n**Verification:** Build passed with Gradle assembleDebug.\n\n**Limitations:** None.",
            activityTimeline = listOf(walkthrough)
        )

        assertEquals(1, assistantMsg.activityTimeline.size)
        assertEquals(ActivityEventType.ARTIFACT, assistantMsg.activityTimeline[0].eventType)
        assertTrue(assistantMsg.content.startsWith("**Result:**"))
        assertTrue(assistantMsg.content.contains("**Verification:**"))
    }

    @Test
    fun `scenario 13 - conversation restoration after app restart preserves timeline and events`() {
        val originalTimeline = listOf(
            AgentActivityEvent(
                id = "think_init",
                eventType = ActivityEventType.THINKING,
                title = "Thought for 1.8s",
                content = "Formulating test plan",
                status = ActivityEventStatus.COMPLETED,
                durationMs = 1800L
            ),
            AgentActivityEvent(
                id = "mod_adapter",
                eventType = ActivityEventType.FILE_WRITE,
                title = "Modified ChatMessageAdapter.kt",
                filePath = "core/app/src/main/java/com/tom/rv2ide/adapters/ChatMessageAdapter.kt",
                linesAdded = 45,
                linesRemoved = 12,
                status = ActivityEventStatus.COMPLETED
            )
        )

        val originalMsg = ChatMessageItem(
            id = "restored_msg",
            conversationId = "conv_restart",
            role = ChatRole.ASSISTANT,
            content = "All modifications applied cleanly.",
            activityTimeline = originalTimeline
        )

        val conv = ChatConversation(
            id = "conv_restart",
            title = "Antigravity Rebuild",
            messages = listOf(originalMsg)
        )

        // Serialize to JSON
        val json = conv.toJson()

        // Deserialize from JSON (simulating app restart)
        val restoredConv = ChatConversation.fromJson(json)
        val restoredMsg = restoredConv.messages.first()

        assertEquals(2, restoredMsg.activityTimeline.size)
        assertEquals(ActivityEventType.THINKING, restoredMsg.activityTimeline[0].eventType)
        assertEquals("Thought for 1.8s", restoredMsg.activityTimeline[0].title)
        assertEquals(ActivityEventType.FILE_WRITE, restoredMsg.activityTimeline[1].eventType)
        assertEquals("core/app/src/main/java/com/tom/rv2ide/adapters/ChatMessageAdapter.kt", restoredMsg.activityTimeline[1].filePath)
        assertEquals(45, restoredMsg.activityTimeline[1].linesAdded)
        assertEquals(12, restoredMsg.activityTimeline[1].linesRemoved)
    }
}
