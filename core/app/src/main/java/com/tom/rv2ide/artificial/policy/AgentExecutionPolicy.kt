package com.tom.rv2ide.artificial.policy

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.preference.PreferenceManager
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.tools.AgentToolRegistry

enum class AgentExecutionMode(
    val key: String,
    val displayName: String,
    val shortBadge: String,
    val description: String,
    @DrawableRes val iconRes: Int
) {
    AUTONOMOUS(
        key = "autonomous",
        displayName = "Turbo",
        shortBadge = "Turbo",
        description = "Autonomous multi-step execution inside the workspace with automatic rollback snapshots.",
        iconRes = R.drawable.ic_nav_ai_agent_badass
    ),
    SIDE_AGENT(
        key = "side_agent",
        displayName = "Approve",
        shortBadge = "Approve",
        description = "Interactive mode requiring explicit user approval before modifying files, deleting, building, or running commands.",
        iconRes = R.drawable.ic_chat
    ),
    PLAN_MODE(
        key = "plan_mode",
        displayName = "Plan Mode",
        shortBadge = "Plan Mode",
        description = "Read-only inspection and planning. No file writes, deletes, builds, or shell execution.",
        iconRes = R.drawable.ic_search
    );

    companion object {
        private const val PREF_KEY_EXECUTION_MODE = "pref_ai_agent_execution_mode"

        fun fromKey(key: String?): AgentExecutionMode {
            return entries.find { it.key.equals(key, ignoreCase = true) } ?: AUTONOMOUS
        }

        fun getSavedMode(context: Context): AgentExecutionMode {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val savedKey = try {
                prefs.getString(PREF_KEY_EXECUTION_MODE, AUTONOMOUS.key)
            } catch (_: Exception) {
                AUTONOMOUS.key
            }
            return fromKey(savedKey)
        }

        fun saveMode(context: Context, mode: AgentExecutionMode) {
            try {
                val prefs = PreferenceManager.getDefaultSharedPreferences(context)
                prefs.edit().putString(PREF_KEY_EXECUTION_MODE, mode.key).apply()
            } catch (_: Exception) {}
        }
    }
}

enum class ToolCategory(val displayName: String) {
    READ_ONLY("Read-Only Inspection"),
    REVERSIBLE_EDIT("Reversible File Edit"),
    POTENTIALLY_DESTRUCTIVE("Destructive Operation"),
    BUILD_TEST("Build & Test Execution"),
    EXTERNAL_NETWORK("External Network Operation")
}

sealed class ToolPolicyDecision {
    object Allow : ToolPolicyDecision()
    data class RequireUserApproval(val reason: String, val proposedDiffOrSummary: String? = null) : ToolPolicyDecision()
    data class Deny(val reason: String) : ToolPolicyDecision()
}

object AgentToolPolicy {

    fun categorizeTool(toolName: String): ToolCategory {
        val canonical = AgentToolRegistry.canonicalToolName(toolName)
        return when (canonical) {
            AgentToolRegistry.TOOL_APPLY_FILE_CHANGES,
            AgentToolRegistry.TOOL_CREATE_FILE,
            AgentToolRegistry.TOOL_RESOLVE_IMPORT,
            AgentToolRegistry.TOOL_ROLLBACK_AGENT_BATCH -> ToolCategory.REVERSIBLE_EDIT

            AgentToolRegistry.TOOL_DELETE_FILE,
            AgentToolRegistry.TOOL_RUN_TERMINAL_COMMAND -> ToolCategory.POTENTIALLY_DESTRUCTIVE

            AgentToolRegistry.TOOL_BUILD_CURRENT_PROJECT -> ToolCategory.BUILD_TEST

            AgentToolRegistry.TOOL_WEB_SEARCH,
            AgentToolRegistry.TOOL_OPEN_URL -> ToolCategory.EXTERNAL_NETWORK

            else -> ToolCategory.READ_ONLY
        }
    }

    fun evaluateExecution(
        toolName: String,
        mode: AgentExecutionMode,
        isExplicitlyApproved: Boolean = false
    ): ToolPolicyDecision {
        val category = categorizeTool(toolName)
        if (mode == AgentExecutionMode.AUTONOMOUS) {
            return ToolPolicyDecision.Allow
        }

        if (mode == AgentExecutionMode.PLAN_MODE) {
            return when (category) {
                ToolCategory.READ_ONLY,
                ToolCategory.EXTERNAL_NETWORK -> ToolPolicyDecision.Allow
                else -> ToolPolicyDecision.Deny("Plan Mode is read-only; mutations, builds, and commands are blocked.")
            }
        }

        // Approve Mode (SIDE_AGENT) Execution Policies:
        return when (category) {
            ToolCategory.READ_ONLY,
            ToolCategory.EXTERNAL_NETWORK -> ToolPolicyDecision.Allow

            ToolCategory.REVERSIBLE_EDIT,
            ToolCategory.BUILD_TEST,
            ToolCategory.POTENTIALLY_DESTRUCTIVE -> {
                if (isExplicitlyApproved) {
                    ToolPolicyDecision.Allow
                } else {
                    ToolPolicyDecision.RequireUserApproval(
                        reason = "Approve mode requires explicit user approval before executing this action.",
                        proposedDiffOrSummary = null
                    )
                }
            }
        }
    }
}
