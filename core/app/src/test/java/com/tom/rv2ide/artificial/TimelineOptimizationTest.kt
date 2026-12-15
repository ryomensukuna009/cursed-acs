package com.tom.rv2ide.artificial

import com.tom.rv2ide.adapters.ChatMessageAdapter
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineOptimizationTest {

    @Test
    fun `long tasks consolidate multiple read events without fracturing on micro-thinking steps`() {
        // Simulate an agent loop with 16 alternating steps (read, think, read, think...)
        val events = mutableListOf<AgentActivityEvent>()
        for (i in 1..8) {
            events.add(
                AgentActivityEvent(
                    id = "read_$i",
                    eventType = ActivityEventType.FILE_READ,
                    title = "Read file$i.kt",
                    filePath = "/src/file$i.kt",
                    status = ActivityEventStatus.COMPLETED
                )
            )
            events.add(
                AgentActivityEvent(
                    id = "think_$i",
                    eventType = ActivityEventType.THINKING,
                    title = "Thought process",
                    content = "Brief thought $i",
                    status = ActivityEventStatus.COMPLETED
                )
            )
        }

        // Add a currently running step at the end
        events.add(
            AgentActivityEvent(
                id = "running_step",
                eventType = ActivityEventType.TERMINAL_COMMAND,
                title = "Running build",
                command = "gradlew assembleDebug",
                status = ActivityEventStatus.RUNNING
            )
        )

        // Verify that 17 raw events are intelligently grouped rather than spawning 17 separate cards
        val timelineItems = ChatMessageAdapter.groupTimelineEvents(events)

        // Timeline items should be significantly compacted (under 10 items instead of 17)
        assertTrue(
            "Expected compacted timeline under 10 items, but got ${timelineItems.size}",
            timelineItems.size <= 10
        )

        // The running step must be present as a Single item
        val runningItem = timelineItems.find {
            it is ChatMessageAdapter.TimelineItem.Single && it.event.status == ActivityEventStatus.RUNNING
        }
        assertTrue("Running step must be preserved as an active card", runningItem != null)
    }

    @Test
    fun `failed step is never hidden inside a collapsed batch`() {
        val events = listOf(
            AgentActivityEvent(
                id = "cmd_1",
                eventType = ActivityEventType.TERMINAL_COMMAND,
                title = "Exec git status",
                status = ActivityEventStatus.COMPLETED
            ),
            AgentActivityEvent(
                id = "cmd_2",
                eventType = ActivityEventType.TERMINAL_COMMAND,
                title = "Exec build failure",
                status = ActivityEventStatus.FAILED,
                exitCode = 1
            )
        )

        val timelineItems = ChatMessageAdapter.groupTimelineEvents(events)

        val failedItem = timelineItems.find {
            it is ChatMessageAdapter.TimelineItem.Single && it.event.status == ActivityEventStatus.FAILED
        }
        assertTrue("Failed step must always be kept standalone for visibility", failedItem != null)
    }
}
