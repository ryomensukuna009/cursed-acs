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



package com.tom.rv2ide.artificial.chat



import com.tom.rv2ide.artificial.transport.ChatRole

import com.tom.rv2ide.artificial.transport.CitationItem

import com.tom.rv2ide.artificial.transport.ToolCall

import com.tom.rv2ide.artificial.transport.ToolExecutionStatus

import com.tom.rv2ide.artificial.transport.ToolResultMessage

import com.tom.rv2ide.artificial.transport.UnifiedChatMessage

import java.util.UUID

import org.json.JSONArray

import org.json.JSONObject

enum class ActivityEventType {
    THINKING,
    TOOL_CALL,
    FILE_READ,
    FILE_WRITE,
    TERMINAL_COMMAND,
    SEARCH,
    TASK_PROGRESS,
    APPROVAL,
    VERIFICATION,
    ARTIFACT
}

enum class ActivityEventStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    WAITING_APPROVAL
}

data class AgentActivityEvent(
    val id: String = UUID.randomUUID().toString(),
    val eventType: ActivityEventType,
    val title: String,
    val subtitle: String? = null,
    val status: ActivityEventStatus = ActivityEventStatus.RUNNING,
    val content: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val filePath: String? = null,
    val isNewFile: Boolean = false,
    val linesAdded: Int = 0,
    val linesRemoved: Int = 0,
    val command: String? = null,
    val exitCode: Int? = null,
    val durationMs: Long = 0L,
    val timestamp: Long = System.currentTimeMillis(),
    val sequence: Int = 0,
    val turnId: String? = null,
    val summary: String? = null,
    val input: String? = null,
    val output: String? = null,
    val error: String? = null,
    val metadata: Map<String, String> = emptyMap()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("eventType", eventType.name)
        put("title", title)
        if (subtitle != null) put("subtitle", subtitle)
        put("status", status.name)
        if (content != null) put("content", content)
        if (toolCallId != null) put("toolCallId", toolCallId)
        if (toolName != null) put("toolName", toolName)
        if (filePath != null) put("filePath", filePath)
        put("isNewFile", isNewFile)
        put("linesAdded", linesAdded)
        put("linesRemoved", linesRemoved)
        if (command != null) put("command", command)
        if (exitCode != null) put("exitCode", exitCode)
        put("durationMs", durationMs)
        put("timestamp", timestamp)
        put("sequence", sequence)
        if (turnId != null) put("turnId", turnId)
        if (summary != null) put("summary", summary)
        if (input != null) put("input", input)
        if (output != null) put("output", output)
        if (error != null) put("error", error)
        if (metadata.isNotEmpty()) {
            val metaObj = JSONObject()
            metadata.forEach { (k, v) -> metaObj.put(k, v) }
            put("metadata", metaObj)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): AgentActivityEvent {
            val typeStr = obj.optString("eventType", ActivityEventType.TASK_PROGRESS.name)
            val type = runCatching { ActivityEventType.valueOf(typeStr) }
                .getOrDefault(ActivityEventType.TASK_PROGRESS)
            val statusStr = obj.optString("status", ActivityEventStatus.COMPLETED.name)
            val status = runCatching { ActivityEventStatus.valueOf(statusStr) }
                .getOrDefault(ActivityEventStatus.COMPLETED)
            val metaMap = mutableMapOf<String, String>()
            val metaObj = obj.optJSONObject("metadata")
            if (metaObj != null) {
                val keys = metaObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    metaMap[k] = metaObj.optString(k, "")
                }
            }
            val contentVal = obj.optString("content", "").takeIf { it.isNotEmpty() }
                ?: obj.optString("output", "").takeIf { it.isNotEmpty() }
            val subtitleVal = obj.optString("subtitle", "").takeIf { it.isNotEmpty() }
                ?: obj.optString("summary", "").takeIf { it.isNotEmpty() }

            return AgentActivityEvent(
                id = obj.optString("id", UUID.randomUUID().toString()),
                eventType = type,
                title = obj.optString("title", ""),
                subtitle = subtitleVal,
                status = status,
                content = contentVal,
                toolCallId = obj.optString("toolCallId", "").takeIf { it.isNotEmpty() },
                toolName = obj.optString("toolName", "").takeIf { it.isNotEmpty() },
                filePath = obj.optString("filePath", "").takeIf { it.isNotEmpty() },
                isNewFile = obj.optBoolean("isNewFile", false),
                linesAdded = obj.optInt("linesAdded", 0),
                linesRemoved = obj.optInt("linesRemoved", 0),
                command = obj.optString("command", "").takeIf { it.isNotEmpty() }
                    ?: obj.optString("input", "").takeIf { it.isNotEmpty() && type == ActivityEventType.TERMINAL_COMMAND },
                exitCode = if (obj.has("exitCode")) obj.optInt("exitCode") else null,
                durationMs = obj.optLong("durationMs", 0L),
                timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                sequence = obj.optInt("sequence", 0),
                turnId = obj.optString("turnId", "").takeIf { it.isNotEmpty() },
                summary = obj.optString("summary", "").takeIf { it.isNotEmpty() } ?: subtitleVal,
                input = obj.optString("input", "").takeIf { it.isNotEmpty() },
                output = obj.optString("output", "").takeIf { it.isNotEmpty() } ?: contentVal,
                error = obj.optString("error", "").takeIf { it.isNotEmpty() },
                metadata = metaMap
            )
        }
    }
}

enum class VerificationLevel(val label: String) {

    BUILT_AND_VERIFIED("Built & Verified"),

    RUNTIME_VERIFIED("Runtime Verified"),

    TESTS_PASSED("Tests Passed"),

    STATICALLY_VERIFIED("Statically Verified"),

    EDITED_UNVERIFIED("Edited (Unverified)"),

    IMPLEMENTED_UNVERIFIED("Implemented (Unverified)"),

    NOT_VERIFIED("Not Verified"),

    FAILED_WITH_ERRORS("Verification Failed"),

    ROLLED_BACK("Rolled Back")

}



data class ChatFileModification(

    val filePath: String,

    val fileName: String,

    val isNewFile: Boolean,

    val success: Boolean,

    val statusMessage: String = if (success) (if (isNewFile) "Created" else "Modified") else "Failed",

    val linesAdded: Int = 0,

    val linesRemoved: Int = 0,

    val unifiedDiff: String? = null

) {

    fun toJson(): JSONObject = JSONObject().apply {

        put("filePath", filePath)

        put("fileName", fileName)

        put("isNewFile", isNewFile)

        put("success", success)

        put("statusMessage", statusMessage)

        put("linesAdded", linesAdded)

        put("linesRemoved", linesRemoved)

        if (unifiedDiff != null) put("unifiedDiff", unifiedDiff)

    }



    companion object {

        fun fromJson(obj: JSONObject): ChatFileModification = ChatFileModification(

            filePath = obj.optString("filePath", ""),

            fileName = obj.optString("fileName", ""),

            isNewFile = obj.optBoolean("isNewFile", false),

            success = obj.optBoolean("success", false),

            statusMessage = obj.optString("statusMessage", ""),

            linesAdded = obj.optInt("linesAdded", 0),

            linesRemoved = obj.optInt("linesRemoved", 0),

            unifiedDiff = obj.optString("unifiedDiff", "").takeIf { it.isNotBlank() }

        )

    }

}



data class AgentCompletionReport(

    val goalOrRootCause: String,

    val filesModified: List<String>,

    val mainChangesSummary: String,

    val validationChecksRun: List<String>,

    val validationPassed: Boolean,

    val verificationLevel: VerificationLevel,

    val repairAttemptsUsed: Int = 0,

    val remainingErrors: List<String> = emptyList(),

    val nextActionableStep: String? = null,

    val rollbackSessionId: String? = null,

    val isRolledBack: Boolean = false

) {

    fun formatSummaryText(): String = buildString {

        if (isRolledBack) {

            appendLine("↩️ All file modifications from this run were reverted.")

            return@buildString

        }

        if (validationPassed) {

            appendLine("✅ Build and verification completed successfully.")

        } else if (remainingErrors.isNotEmpty()) {

            appendLine("⚠️ Verification found ${remainingErrors.size} issue${if (remainingErrors.size == 1) "" else "s"}.")

        }

        if (filesModified.isNotEmpty()) {

            appendLine("Files (${filesModified.size}): ${filesModified.joinToString(", ") { java.io.File(it).name }}")

        }

        if (mainChangesSummary.isNotBlank()) {

            appendLine(mainChangesSummary)

        } else if (goalOrRootCause.isNotBlank()) {

            appendLine(goalOrRootCause)

        }

        if (remainingErrors.isNotEmpty()) {

            remainingErrors.take(3).forEach { err ->

                appendLine("  • $err")

            }

        }

    }.trim()



    fun toJson(): JSONObject = JSONObject().apply {

        put("goalOrRootCause", goalOrRootCause)

        put("filesModified", JSONArray(filesModified))

        put("mainChangesSummary", mainChangesSummary)

        put("validationChecksRun", JSONArray(validationChecksRun))

        put("validationPassed", validationPassed)

        put("verificationLevel", verificationLevel.name)

        put("repairAttemptsUsed", repairAttemptsUsed)

        put("remainingErrors", JSONArray(remainingErrors))

        if (nextActionableStep != null) put("nextActionableStep", nextActionableStep)

        if (rollbackSessionId != null) put("rollbackSessionId", rollbackSessionId)

        put("isRolledBack", isRolledBack)

    }



    companion object {

        fun fromJson(obj: JSONObject): AgentCompletionReport {

            val filesArr = obj.optJSONArray("filesModified") ?: JSONArray()

            val checksArr = obj.optJSONArray("validationChecksRun") ?: JSONArray()

            val errsArr = obj.optJSONArray("remainingErrors") ?: JSONArray()

            val levelName = obj.optString("verificationLevel", VerificationLevel.EDITED_UNVERIFIED.name)

            val level = try {

                VerificationLevel.valueOf(levelName)

            } catch (_: Exception) {

                VerificationLevel.EDITED_UNVERIFIED

            }

            return AgentCompletionReport(

                goalOrRootCause = obj.optString("goalOrRootCause", ""),

                filesModified = (0 until filesArr.length()).mapNotNull { filesArr.optString(it).takeIf { s -> s.isNotEmpty() } },

                mainChangesSummary = obj.optString("mainChangesSummary", ""),

                validationChecksRun = (0 until checksArr.length()).mapNotNull { checksArr.optString(it).takeIf { s -> s.isNotEmpty() } },

                validationPassed = obj.optBoolean("validationPassed", true),

                verificationLevel = level,

                repairAttemptsUsed = obj.optInt("repairAttemptsUsed", 0),

                remainingErrors = (0 until errsArr.length()).mapNotNull { errsArr.optString(it).takeIf { s -> s.isNotEmpty() } },

                nextActionableStep = obj.optString("nextActionableStep", "").takeIf { it.isNotBlank() },

                rollbackSessionId = obj.optString("rollbackSessionId", "").takeIf { it.isNotBlank() },

                isRolledBack = obj.optBoolean("isRolledBack", false)

            )

        }

    }

}



data class AttachedMentionRef(
    val type: String,
    val label: String,
    val relativePath: String? = null,
    val summaryBadge: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("label", label)
        if (relativePath != null) put("relativePath", relativePath)
        if (summaryBadge != null) put("summaryBadge", summaryBadge)
    }

    companion object {
        fun fromJson(obj: JSONObject): AttachedMentionRef = AttachedMentionRef(
            type = obj.optString("type", "FILE"),
            label = obj.optString("label", ""),
            relativePath = obj.optString("relativePath", "").takeIf { it.isNotBlank() },
            summaryBadge = obj.optString("summaryBadge", "").takeIf { it.isNotBlank() }
        )
    }
}

sealed class AssistantBlock {
    data class TimelineGroup(
        val id: String = UUID.randomUUID().toString(),
        val steps: List<AgentActivityEvent>,
        val summaryLabel: String = "",
        val isExpanded: Boolean = false
    ) : AssistantBlock()

    data class MarkdownSegment(
        val id: String = UUID.randomUUID().toString(),
        val text: String
    ) : AssistantBlock()

    data class ThinkingSegment(
        val id: String = UUID.randomUUID().toString(),
        val text: String,
        val durationMs: Long = 0L,
        val isExpanded: Boolean = false
    ) : AssistantBlock()

    fun toJson(): JSONObject = JSONObject().apply {
        when (this@AssistantBlock) {
            is TimelineGroup -> {
                put("type", "timeline_group")
                put("id", id)
                put("summaryLabel", summaryLabel)
                put("isExpanded", isExpanded)
                val arr = JSONArray()
                steps.forEach { arr.put(it.toJson()) }
                put("steps", arr)
            }
            is MarkdownSegment -> {
                put("type", "markdown")
                put("id", id)
                put("text", text)
            }
            is ThinkingSegment -> {
                put("type", "thinking")
                put("id", id)
                put("text", text)
                put("durationMs", durationMs)
                put("isExpanded", isExpanded)
            }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): AssistantBlock? {
            val id = obj.optString("id", UUID.randomUUID().toString()).ifBlank { UUID.randomUUID().toString() }
            return when (obj.optString("type", "").lowercase()) {
                "timeline_group" -> {
                    val stepsArr = obj.optJSONArray("steps") ?: JSONArray()
                    val steps = (0 until stepsArr.length()).mapNotNull { idx ->
                        stepsArr.optJSONObject(idx)?.let { AgentActivityEvent.fromJson(it) }
                    }
                    TimelineGroup(
                        id = id,
                        steps = steps,
                        summaryLabel = obj.optString("summaryLabel", ""),
                        isExpanded = obj.optBoolean("isExpanded", false)
                    )
                }
                "markdown" -> {
                    val text = obj.optString("text", "")
                    if (text.isEmpty()) null else MarkdownSegment(id = id, text = text)
                }
                "thinking" -> {
                    val text = obj.optString("text", "")
                    if (text.isEmpty()) null else ThinkingSegment(
                        id = id,
                        text = text,
                        durationMs = obj.optLong("durationMs", 0L),
                        isExpanded = obj.optBoolean("isExpanded", false)
                    )
                }
                else -> null
            }
        }
    }
}

data class ChatMessageItem(

    val id: String = UUID.randomUUID().toString(),

    val conversationId: String,

    val role: ChatRole,

    val content: String,

    val rawModelResponse: String? = null,

    val timestamp: Long = System.currentTimeMillis(),

    val providerId: String? = null,

    val providerName: String? = null,

    val modelId: String? = null,

    val isStreaming: Boolean = false,

    val isError: Boolean = false,

    val isCancelled: Boolean = false,

    val activeToolStatus: String? = null,

    val toolStatusHistory: List<String> = emptyList(),

    val activityTimeline: List<AgentActivityEvent> = emptyList(),

    val citations: List<CitationItem> = emptyList(),

    val fileModifications: List<ChatFileModification> = emptyList(),

    val completionReport: AgentCompletionReport? = null,

    val toolCalls: List<ToolCall> = emptyList(),

    val toolResult: ToolResultMessage? = null,

    val imageBase64: String? = null,

    val imageMimeType: String? = null,

    val checkpointSessionId: String? = null,

    val checkpointFiles: List<String> = emptyList(),

    val isCheckpointReverted: Boolean = false,

    val requestStartMs: Long = 0L,

    val firstTokenMs: Long = 0L,

    val completionMs: Long = 0L,

    val outputTokens: Int = 0,

    val tokensPerSecond: Double = 0.0,

    val promptTokens: Int = 0,

    val cachedTokens: Int = 0,

    val attachedMentions: List<AttachedMentionRef> = emptyList(),

    val blocks: List<AssistantBlock> = emptyList()
) {

    fun toJson(): JSONObject = JSONObject().apply {

        put("id", id)

        put("conversationId", conversationId)

        put("role", role.name)

        put("content", content)

        if (rawModelResponse != null) put("rawModelResponse", rawModelResponse)

        put("timestamp", timestamp)

        if (providerId != null) put("providerId", providerId)

        if (providerName != null) put("providerName", providerName)

        if (modelId != null) put("modelId", modelId)

        put("isStreaming", false) // Never persist an active streaming state on disk

        put("isError", isError)

        put("isCancelled", isCancelled)

        put("toolStatusHistory", JSONArray(toolStatusHistory))

        val actArr = JSONArray()
        activityTimeline.forEach { act -> actArr.put(act.toJson()) }
        put("activityTimeline", actArr)



        val citArr = JSONArray()

        citations.forEach { c ->

            citArr.put(c.toJson())

        }

        put("citations", citArr)



        val modArr = JSONArray()

        fileModifications.forEach { m -> modArr.put(m.toJson()) }

        put("fileModifications", modArr)



        if (imageBase64 != null) put("imageBase64", imageBase64)
        if (imageMimeType != null) put("imageMimeType", imageMimeType)
        if (checkpointSessionId != null) put("checkpointSessionId", checkpointSessionId)
        if (checkpointFiles.isNotEmpty()) put("checkpointFiles", JSONArray(checkpointFiles))
        if (isCheckpointReverted) put("isCheckpointReverted", true)
        if (requestStartMs > 0L) put("requestStartMs", requestStartMs)
        if (firstTokenMs > 0L) put("firstTokenMs", firstTokenMs)
        if (completionMs > 0L) put("completionMs", completionMs)
        if (outputTokens > 0) put("outputTokens", outputTokens)
        if (tokensPerSecond > 0.0) put("tokensPerSecond", tokensPerSecond)
        if (promptTokens > 0) put("promptTokens", promptTokens)
        if (cachedTokens > 0) put("cachedTokens", cachedTokens)
        if (attachedMentions.isNotEmpty()) {
            val mArr = JSONArray()
            attachedMentions.forEach { mArr.put(it.toJson()) }
            put("attachedMentions", mArr)
        }
        if (blocks.isNotEmpty()) {
            val bArr = JSONArray()
            blocks.forEach { bArr.put(it.toJson()) }
            put("blocks", bArr)
        }

        if (toolCalls.isNotEmpty()) {

            val tcArr = JSONArray()

            toolCalls.forEach { tc ->

                val tcObj = JSONObject().apply {
                    put("id", tc.id)
                    put("name", tc.name)
                    put("argumentsJson", tc.argumentsJson)
                    if (!tc.thoughtSignature.isNullOrBlank()) {
                        put("thoughtSignature", tc.thoughtSignature)
                    }
                }

                tcArr.put(tcObj)

            }

            put("toolCalls", tcArr)

        }



        if (toolResult != null) {

            val trObj = JSONObject().apply {

                put("toolCallId", toolResult.toolCallId)

                put("toolName", toolResult.toolName)

                put("content", toolResult.content)

                put("isError", toolResult.isError)

                put("status", toolResult.status.name)

                put("executionStarted", toolResult.executionStarted)

                put("mutationOccurred", toolResult.mutationOccurred)

                put("isRecoverable", toolResult.isRecoverable)

                if (toolResult.exitCode != null) put("exitCode", toolResult.exitCode)

            }

            put("toolResult", trObj)

        }



        if (completionReport != null) {

            put("completionReport", completionReport.toJson())

        }

    }



    fun toUnifiedChatMessage(): UnifiedChatMessage {

        return UnifiedChatMessage(

            role = this.role,

            content = this.content,

            toolCalls = this.toolCalls,

            toolResult = this.toolResult,
            imageBase64 = this.imageBase64,
            imageMimeType = this.imageMimeType
        )

    }



    companion object {

        fun fromUnifiedChatMessage(uMsg: UnifiedChatMessage, convId: String): ChatMessageItem {

            return ChatMessageItem(

                conversationId = convId,

                role = uMsg.role,

                content = uMsg.content,

                toolCalls = uMsg.toolCalls,

                toolResult = uMsg.toolResult,
                imageBase64 = uMsg.imageBase64,
                imageMimeType = uMsg.imageMimeType
            )

        }



        fun fromJson(obj: JSONObject): ChatMessageItem {

            val roleStr = obj.optString("role", ChatRole.USER.name)

            val role = try {

                ChatRole.valueOf(roleStr)

            } catch (_: Exception) {

                ChatRole.USER

            }

            val toolHistArr = obj.optJSONArray("toolStatusHistory") ?: JSONArray()

            val toolHist = (0 until toolHistArr.length()).mapNotNull {

                toolHistArr.optString(it).takeIf { s -> s.isNotBlank() }

            }

            val citArr = obj.optJSONArray("citations") ?: JSONArray()
            val citations = (0 until citArr.length()).mapNotNull { idx ->
                citArr.optJSONObject(idx)?.let { c -> runCatching { CitationItem.fromJson(c) }.getOrNull() }
            }

            val modArr = obj.optJSONArray("fileModifications") ?: JSONArray()
            val mods = (0 until modArr.length()).mapNotNull { idx ->
                modArr.optJSONObject(idx)?.let { runCatching { ChatFileModification.fromJson(it) }.getOrNull() }
            }

            val actArr = obj.optJSONArray("activityTimeline")
            val timeline = if (actArr != null && actArr.length() > 0) {
                (0 until actArr.length()).mapNotNull { idx ->
                    actArr.optJSONObject(idx)?.let { runCatching { AgentActivityEvent.fromJson(it) }.getOrNull() }
                }
            } else {
                val migrated = mutableListOf<AgentActivityEvent>()
                for (status in toolHist) {
                    val eventType = when {
                        status.contains("read", true) || status.contains("file", true) -> ActivityEventType.FILE_READ
                        status.contains("edit", true) || status.contains("write", true) || status.contains("patch", true) -> ActivityEventType.FILE_WRITE
                        status.contains("command", true) || status.contains("exec", true) || status.contains("terminal", true) -> ActivityEventType.TERMINAL_COMMAND
                        status.contains("search", true) || status.contains("grep", true) || status.contains("find", true) -> ActivityEventType.SEARCH
                        status.contains("build", true) || status.contains("test", true) || status.contains("verify", true) -> ActivityEventType.VERIFICATION
                        else -> ActivityEventType.TASK_PROGRESS
                    }
                    migrated.add(
                        AgentActivityEvent(
                            id = UUID.randomUUID().toString(),
                            eventType = eventType,
                            title = status,
                            status = ActivityEventStatus.COMPLETED
                        )
                    )
                }
                for (mod in mods) {
                    if (migrated.none { it.filePath == mod.filePath }) {
                        migrated.add(
                            AgentActivityEvent(
                                id = UUID.randomUUID().toString(),
                                eventType = ActivityEventType.FILE_WRITE,
                                title = if (mod.isNewFile) "Created ${mod.fileName}" else "Modified ${mod.fileName}",
                                filePath = mod.filePath,
                                isNewFile = mod.isNewFile,
                                status = if (mod.success) ActivityEventStatus.COMPLETED else ActivityEventStatus.FAILED
                            )
                        )
                    }
                }
                migrated
            }

            val reportObj = obj.optJSONObject("completionReport")

            val report = reportObj?.let { AgentCompletionReport.fromJson(it) }



            val tcArr = obj.optJSONArray("toolCalls")

            val parsedToolCalls = if (tcArr != null) {

                (0 until tcArr.length()).mapNotNull { idx ->

                    val tcObj = tcArr.optJSONObject(idx) ?: return@mapNotNull null

                    ToolCall(
                        id = tcObj.optString("id", ""),
                        name = tcObj.optString("name", ""),
                        argumentsJson = tcObj.optString("argumentsJson", "{}"),
                        thoughtSignature = tcObj.optString("thoughtSignature", "").ifBlank { tcObj.optString("thought_signature", "") }.ifBlank { null }
                    )

                }

            } else emptyList()



            val trObj = obj.optJSONObject("toolResult")

            val parsedToolResult = if (trObj != null) {

                val isErr = trObj.optBoolean("isError", false)

                val defaultStatus = if (isErr) ToolExecutionStatus.EXECUTION_FAILURE else ToolExecutionStatus.SUCCESS

                val statusStr = trObj.optString("status", "")

                val status = try {

                    if (statusStr.isNotEmpty()) ToolExecutionStatus.valueOf(statusStr) else defaultStatus

                } catch (_: Exception) {

                    defaultStatus

                }

                val exitCode = if (trObj.has("exitCode")) trObj.optInt("exitCode") else null

                ToolResultMessage(

                    toolCallId = trObj.optString("toolCallId", ""),

                    toolName = trObj.optString("toolName", ""),

                    content = trObj.optString("content", ""),

                    isError = isErr,

                    status = status,

                    executionStarted = trObj.optBoolean("executionStarted", true),

                    mutationOccurred = trObj.optBoolean("mutationOccurred", false),

                    isRecoverable = trObj.optBoolean("isRecoverable", true),

                    exitCode = exitCode

                )

            } else null



            val cpFilesArr = obj.optJSONArray("checkpointFiles")
            val parsedCheckpointFiles = if (cpFilesArr != null) {
                (0 until cpFilesArr.length()).mapNotNull { idx ->
                    cpFilesArr.optString(idx, "").takeIf { it.isNotBlank() }
                }
            } else emptyList()

            val mentionsArr = obj.optJSONArray("attachedMentions")
            val parsedMentions = if (mentionsArr != null) {
                (0 until mentionsArr.length()).mapNotNull { idx ->
                    mentionsArr.optJSONObject(idx)?.let { runCatching { AttachedMentionRef.fromJson(it) }.getOrNull() }
                }
            } else emptyList()

            val blocksArr = obj.optJSONArray("blocks")
            val parsedBlocks = if (blocksArr != null) {
                (0 until blocksArr.length()).mapNotNull { idx ->
                    blocksArr.optJSONObject(idx)?.let { runCatching { AssistantBlock.fromJson(it) }.getOrNull() }
                }
            } else emptyList()

            return ChatMessageItem(

                id = obj.optString("id", UUID.randomUUID().toString()),

                conversationId = obj.optString("conversationId", ""),

                role = role,

                content = obj.optString("content", ""),

                rawModelResponse = obj.optString("rawModelResponse", "").takeIf { it.isNotEmpty() },

                timestamp = obj.optLong("timestamp", System.currentTimeMillis()),

                providerId = obj.optString("providerId", "").takeIf { it.isNotEmpty() },

                providerName = obj.optString("providerName", "").takeIf { it.isNotEmpty() },

                modelId = obj.optString("modelId", "").takeIf { it.isNotEmpty() },

                isStreaming = false,

                isError = obj.optBoolean("isError", false),

                isCancelled = obj.optBoolean("isCancelled", false),

                activeToolStatus = null,

                toolStatusHistory = toolHist,

                activityTimeline = timeline,

                citations = citations,

                fileModifications = mods,

                completionReport = report,

                toolCalls = parsedToolCalls,

                toolResult = parsedToolResult,

                imageBase64 = obj.optString("imageBase64", "").takeIf { it.isNotEmpty() },

                imageMimeType = obj.optString("imageMimeType", "").takeIf { it.isNotEmpty() },

                checkpointSessionId = obj.optString("checkpointSessionId", "").takeIf { it.isNotEmpty() },

                checkpointFiles = parsedCheckpointFiles,

                isCheckpointReverted = obj.optBoolean("isCheckpointReverted", false),

                requestStartMs = obj.optLong("requestStartMs", 0L),

                firstTokenMs = obj.optLong("firstTokenMs", 0L),

                completionMs = obj.optLong("completionMs", 0L),

                outputTokens = obj.optInt("outputTokens", 0),

                tokensPerSecond = obj.optDouble("tokensPerSecond", 0.0).let { if (it.isNaN() || it.isInfinite()) 0.0 else it },

                promptTokens = obj.optInt("promptTokens", 0),

                cachedTokens = obj.optInt("cachedTokens", 0),

                attachedMentions = parsedMentions,

                blocks = parsedBlocks

            )

        }

    }

}



enum class AgentEngineType {
    CURSED,
    HERMES,
    OPENCODE
}

data class ChatConversation(

    val id: String = UUID.randomUUID().toString(),

    val title: String = "New Conversation",

    val projectPath: String = "",

    val createdAt: Long = System.currentTimeMillis(),

    val updatedAt: Long = System.currentTimeMillis(),

    val messages: List<ChatMessageItem> = emptyList(),

    val isCustomTitle: Boolean = false,

    val isTitleUserEdited: Boolean = isCustomTitle,

    val compactedBaseTokens: Int? = null,

    val compactedAtMessageCount: Int = 0,

    val sessionRequests: Int = 0,

    val sessionPromptTokens: Long = 0L,

    val sessionCachedTokens: Long = 0L,

    val sessionCompletionTokens: Long = 0L,

    val lastPromptTokens: Int = 0,

    val engineType: AgentEngineType = AgentEngineType.CURSED

) {

    fun toJson(): JSONObject = JSONObject().apply {

        put("id", id)

        put("title", title)

        put("projectPath", projectPath)

        put("createdAt", createdAt)

        put("updatedAt", updatedAt)

        put("isCustomTitle", isCustomTitle || isTitleUserEdited)

        put("isTitleUserEdited", isTitleUserEdited || isCustomTitle)

        if (compactedBaseTokens != null) {
            put("compactedBaseTokens", compactedBaseTokens)
            put("compactedAtMessageCount", compactedAtMessageCount)
        }

        if (sessionRequests > 0) put("sessionRequests", sessionRequests)
        if (sessionPromptTokens > 0L) put("sessionPromptTokens", sessionPromptTokens)
        if (sessionCachedTokens > 0L) put("sessionCachedTokens", sessionCachedTokens)
        if (sessionCompletionTokens > 0L) put("sessionCompletionTokens", sessionCompletionTokens)
        if (lastPromptTokens > 0) put("lastPromptTokens", lastPromptTokens)
        if (engineType != AgentEngineType.CURSED) put("engineType", engineType.name)

        val msgArr = JSONArray()

        messages.forEach { msgArr.put(it.toJson()) }

        put("messages", msgArr)

    }



    companion object {

        fun fromJson(obj: JSONObject): ChatConversation {

            val msgArr = obj.optJSONArray("messages") ?: JSONArray()

            val msgs = (0 until msgArr.length()).mapNotNull { idx ->

                msgArr.optJSONObject(idx)?.let { runCatching { ChatMessageItem.fromJson(it) }.getOrNull() }

            }

            val userEdited = obj.optBoolean("isTitleUserEdited", obj.optBoolean("isCustomTitle", false))

            val compBase = if (obj.has("compactedBaseTokens")) obj.optInt("compactedBaseTokens") else null

            val compAt = obj.optInt("compactedAtMessageCount", 0)

            return ChatConversation(

                id = obj.optString("id", UUID.randomUUID().toString()),

                title = obj.optString("title", "Conversation"),

                projectPath = obj.optString("projectPath", ""),

                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),

                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),

                messages = msgs,

                isCustomTitle = userEdited,

                isTitleUserEdited = userEdited,

                compactedBaseTokens = compBase,

                compactedAtMessageCount = compAt,

                sessionRequests = obj.optInt("sessionRequests", 0),

                sessionPromptTokens = obj.optLong("sessionPromptTokens", 0L),

                sessionCachedTokens = obj.optLong("sessionCachedTokens", 0L),

                sessionCompletionTokens = obj.optLong("sessionCompletionTokens", 0L),

                lastPromptTokens = obj.optInt("lastPromptTokens", 0),

                engineType = runCatching {
                    AgentEngineType.valueOf(obj.optString("engineType", AgentEngineType.CURSED.name))
                }.getOrDefault(AgentEngineType.CURSED)

            )

        }

    }

}

