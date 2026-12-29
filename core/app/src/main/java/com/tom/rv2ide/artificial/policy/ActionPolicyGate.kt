package com.tom.rv2ide.artificial.policy



import android.app.Activity

import android.content.Context

import android.graphics.Color

import android.view.LayoutInflater

import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

import android.widget.TextView

import androidx.preference.PreferenceManager

import com.google.android.material.dialog.MaterialAlertDialogBuilder

import com.tom.rv2ide.R

import com.tom.rv2ide.app.BaseApplication

import com.tom.rv2ide.artificial.rules.WritingRules

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import org.slf4j.LoggerFactory

import java.io.File

import java.util.concurrent.ConcurrentHashMap

import kotlin.coroutines.resume

import android.graphics.drawable.GradientDrawable

import android.util.TypedValue

import com.tom.rv2ide.artificial.coding.CoordinatedFileEdit

import com.tom.rv2ide.artificial.diff.DiffEngine

import com.tom.rv2ide.artificial.diff.DiffVisualFormatter



enum class ActionType(val displayName: String) {

    MODIFY_FILE("Modify File"),

    CREATE_FILE("Create File"),

    DELETE_FILE("Delete File"),

    EXECUTE_COMMAND("Run Terminal Command"),

    EXECUTE_BUILD("Execute Project Build"),

    RESOLVE_IMPORT("Resolve & Insert Import"),

    GIT_OPERATION("Git Operation"),

    ROLLBACK_BATCH("Rollback Changes"),

    MCP_TOOL_CALL("MCP External Tool")

}



enum class ActionRiskLevel(val displayName: String) {

    READ_ONLY("READ ONLY"),

    SAFE_PROJECT_MUTATION("PROJECT MUTATION"),

    BUILD_OR_TEST("BUILD / TEST"),

    COMMAND_NON_DESTRUCTIVE("COMMAND"),

    COMMAND_DESTRUCTIVE("DESTRUCTIVE COMMAND"),

    DESTRUCTIVE_FILE_OP("DESTRUCTIVE FILE OP"),

    SENSITIVE_OR_OUT_OF_WORKSPACE("OUT OF WORKSPACE")

}



enum class UserApprovalResult {

    ALLOW_ONCE,

    ALLOW_ALWAYS,

    REFUSE,

    DENIED_BY_POLICY

}

enum class BuildApprovalDecision {
    BUILD_AND_FIX_ERRORS,
    SKIP_BUILD
}



data class PolicyEvaluation(

    val allowed: Boolean,

    val requiresPrompt: Boolean,

    val riskLevel: ActionRiskLevel,

    val reason: String

)



data class ScopedApprovalRule(

    val projectPath: String,

    val actionType: String,

    val resourcePattern: String

) {

    fun matches(targetProjectPath: String, targetActionType: ActionType, targetResource: String): Boolean {

        if (!projectPath.equals(targetProjectPath, ignoreCase = true) && projectPath != "*") {

            return false

        }

        if (!actionType.equals(targetActionType.name, ignoreCase = true) && actionType != "*") {

            return false

        }

        if (resourcePattern == "*" || resourcePattern.isBlank()) {

            return true

        }

        return try {

            val regex = Regex(resourcePattern)

            regex.containsMatchIn(targetResource)

        } catch (_: Exception) {

            targetResource.contains(resourcePattern, ignoreCase = true)

        }

    }



    fun serialize(): String = "$projectPath|$actionType|$resourcePattern"



    companion object {

        fun deserialize(serialized: String): ScopedApprovalRule? {

            val parts = serialized.split("|")

            if (parts.size < 3) return null

            return ScopedApprovalRule(parts[0], parts[1], parts[2])

        }

    }

}



object ActionPolicyGate {



    const val PREF_PERM_FILES = "pref_agent_permission_files"

    const val PREF_PERM_TERMINAL = "pref_agent_permission_terminal"

    const val PREF_PERM_BUILD = "pref_agent_permission_build"



    const val PERM_ASK_EVERY_TIME = "ASK_EVERY_TIME"

    const val PERM_ALWAYS_APPROVE = "ALWAYS_APPROVE"



    fun getFilePermission(context: Context): String {

        val sp = context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        return sp.getString(PREF_PERM_FILES, PERM_ASK_EVERY_TIME) ?: PERM_ASK_EVERY_TIME

    }



    fun setFilePermission(context: Context, value: String) {

        context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

            .edit().putString(PREF_PERM_FILES, value).apply()

        if (value == PERM_ASK_EVERY_TIME) {

            resetAlwaysApprovedRules(context, ActionType.MODIFY_FILE)

        }

    }



    fun getTerminalPermission(context: Context): String {

        val sp = context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        return sp.getString(PREF_PERM_TERMINAL, PERM_ASK_EVERY_TIME) ?: PERM_ASK_EVERY_TIME

    }



    fun setTerminalPermission(context: Context, value: String) {

        context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

            .edit().putString(PREF_PERM_TERMINAL, value).apply()

        if (value == PERM_ASK_EVERY_TIME) {

            resetAlwaysApprovedRules(context, ActionType.EXECUTE_COMMAND)

        }

    }



    fun getBuildPermission(context: Context): String {

        val sp = context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        return sp.getString(PREF_PERM_BUILD, PERM_ASK_EVERY_TIME) ?: PERM_ASK_EVERY_TIME

    }



    fun setBuildPermission(context: Context, value: String) {

        context.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

            .edit().putString(PREF_PERM_BUILD, value).apply()

        if (value == PERM_ASK_EVERY_TIME) {

            resetAlwaysApprovedRules(context, ActionType.EXECUTE_BUILD)

        }

    }





    private val log = LoggerFactory.getLogger(ActionPolicyGate::class.java)



    private const val PREF_KEY_SCOPED_APPROVAL_RULES = "pref_ai_scoped_approval_rules"



    // In-memory cache of one-shot approvals for the active IDE session

    private val sessionApprovedOnce = ConcurrentHashMap.newKeySet<String>()

    // Session-scoped allowlist of external folders keyed by "<projectRootCanon>::<externalFolderCanon>"
    private val sessionAllowedExternalFolders = ConcurrentHashMap.newKeySet<String>()

    // Serialize interactive approval prompts so parallel distinct-file edits never stack dialogs
    private val approvalDialogMutex = Mutex()

    // Foreground tracking via Application.ActivityLifecycleCallbacks (zero extra dependencies)
    private val lifecycleTrackingRegistered = AtomicBoolean(false)
    private val resumedActivityCount = AtomicInteger(0)
    private val notificationRequestSeq = AtomicInteger(28000)
    private val pendingNotificationApprovals = ConcurrentHashMap<Int, CompletableDeferred<UserApprovalResult>>()

    fun initForegroundTracking(context: Context) {
        if (!lifecycleTrackingRegistered.compareAndSet(false, true)) return
        try {
            val app = (context.applicationContext as? android.app.Application)
                ?: BaseApplication.getBaseInstance()
                ?: run {
                    lifecycleTrackingRegistered.set(false)
                    return
                }
            val current = BaseApplication.getCurrentActivity()
            if (current != null && !current.isFinishing && !current.isDestroyed) {
                resumedActivityCount.set(1)
            }
            app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {
                    resumedActivityCount.incrementAndGet()
                }
                override fun onActivityPaused(activity: Activity) {
                    resumedActivityCount.updateAndGet { c -> (c - 1).coerceAtLeast(0) }
                }
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        } catch (_: Throwable) {
            lifecycleTrackingRegistered.set(false)
        }
    }

    fun isAppInForeground(context: Context? = null): Boolean {
        if (context != null) initForegroundTracking(context)
        if (!lifecycleTrackingRegistered.get()) {
            val act = BaseApplication.getCurrentActivity()
            return act != null && !act.isFinishing && !act.isDestroyed
        }
        return resumedActivityCount.get() > 0
    }

    fun resolveNotificationApproval(
        context: Context,
        requestId: Int,
        result: UserApprovalResult
    ) {
        val deferred = pendingNotificationApprovals.remove(requestId)
        dismissApprovalNotification(context, requestId)
        deferred?.complete(result)
    }

    private fun dismissApprovalNotification(context: Context, requestId: Int) {
        try {
            val nm = context.applicationContext?.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                ?: context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            nm?.cancel(requestId)
        } catch (_: Throwable) {}
    }

    private suspend fun requestApprovalViaNotification(
        context: Context,
        title: String,
        body: String
    ): UserApprovalResult {
        val appCtx = context.applicationContext ?: context
        if (!com.tom.rv2ide.artificial.services.AgentExecutionService.hasNotificationPermission(appCtx)) {
            return UserApprovalResult.REFUSE
        }
        val requestId = notificationRequestSeq.incrementAndGet()
        val deferred = CompletableDeferred<UserApprovalResult>()
        pendingNotificationApprovals[requestId] = deferred
        try {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                ?: return UserApprovalResult.REFUSE
            com.tom.rv2ide.artificial.services.AgentExecutionService.ensureAlertsChannel(appCtx, nm)
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE

            val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(com.tom.rv2ide.BuildConfig.APPLICATION_ID)
            val contentIntent = if (launchIntent != null) {
                android.app.PendingIntent.getActivity(appCtx, requestId, launchIntent, flags)
            } else null

            val allowIntent = android.content.Intent(appCtx, com.tom.rv2ide.artificial.services.AttentionActionReceiver::class.java).apply {
                action = com.tom.rv2ide.artificial.services.AttentionActionReceiver.ACTION_APPROVE_ONCE
                putExtra(com.tom.rv2ide.artificial.services.AttentionActionReceiver.EXTRA_REQUEST_ID, requestId)
            }
            val denyIntent = android.content.Intent(appCtx, com.tom.rv2ide.artificial.services.AttentionActionReceiver::class.java).apply {
                action = com.tom.rv2ide.artificial.services.AttentionActionReceiver.ACTION_DENY
                putExtra(com.tom.rv2ide.artificial.services.AttentionActionReceiver.EXTRA_REQUEST_ID, requestId)
            }

            val allowPi = android.app.PendingIntent.getBroadcast(appCtx, requestId * 2, allowIntent, flags)
            val denyPi = android.app.PendingIntent.getBroadcast(appCtx, requestId * 2 + 1, denyIntent, flags)

            val notification = androidx.core.app.NotificationCompat.Builder(
                appCtx,
                com.tom.rv2ide.artificial.services.AgentExecutionService.CHANNEL_ALERTS_ID
            )
                .setSmallIcon(R.drawable.ic_launcher_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setOngoing(true)
                .addAction(0, "Allow Once", allowPi)
                .addAction(0, "Deny", denyPi)
                .apply {
                    if (contentIntent != null) setContentIntent(contentIntent)
                }
                .build()

            nm.notify(requestId, notification)
            return kotlinx.coroutines.withTimeoutOrNull(60_000L) { deferred.await() } ?: UserApprovalResult.REFUSE
        } catch (t: Throwable) {
            log.warn("ActionPolicyGate: Background approval notification failed: {}", t.message)
            return UserApprovalResult.REFUSE
        } finally {
            pendingNotificationApprovals.remove(requestId)
            dismissApprovalNotification(appCtx, requestId)
        }
    }



    fun clearSessionApprovals() {

        sessionApprovedOnce.clear()
        sessionAllowedExternalFolders.clear()

    }

    fun resolveCanonicalTarget(rawPath: String, projectRoot: File?): File {
        val cleaned = rawPath.trim().removeSurrounding("\"").removeSurrounding("'")
        val expanded = if (cleaned.startsWith("~/") || cleaned == "~") {
            val home = try { com.tom.rv2ide.utils.Environment.HOME?.absolutePath } catch (_: Throwable) { null }
            if (!home.isNullOrBlank()) {
                if (cleaned == "~") home else home.trimEnd('/') + cleaned.removePrefix("~")
            } else cleaned
        } else cleaned
        val rawFile = File(expanded)
        val candidate = if (rawFile.isAbsolute || projectRoot == null) rawFile else File(projectRoot, expanded)
        return runCatching { candidate.canonicalFile }.getOrDefault(candidate.absoluteFile)
    }

    private val userAttachedCanonicalPaths = ConcurrentHashMap.newKeySet<String>()

    fun registerUserAttachmentPath(file: File?) {
        if (file == null) return
        val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        if (canon.isNotBlank()) userAttachedCanonicalPaths.add(canon)
    }

    fun isExemptUserAttachmentPath(target: File): Boolean {
        val targetCanon = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
        if (targetCanon in userAttachedCanonicalPaths) return true
        val baseApp = runCatching { BaseApplication.getBaseInstance() }.getOrNull()
        val attachRoots = listOfNotNull(
            baseApp?.cacheDir?.let { File(it, "attachments") },
            baseApp?.filesDir?.let { File(it, "attachments") }
        )
        for (root in attachRoots) {
            val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
            if (targetCanon == rootCanon || targetCanon.startsWith(rootCanon + File.separator)) {
                return true
            }
        }
        return false
    }

    fun isPathOutsideProject(target: File, projectRoot: File?): Boolean {
        if (projectRoot == null || !projectRoot.exists()) return false
        if (isExemptUserAttachmentPath(target)) return false
        val rootCanon = runCatching { projectRoot.canonicalPath }.getOrDefault(projectRoot.absolutePath)
        val targetCanon = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
        return targetCanon != rootCanon && !targetCanon.startsWith(rootCanon + File.separator)
    }

    fun isPathOutsideProject(rawPath: String, projectRoot: File?): Boolean {
        if (projectRoot == null || !projectRoot.exists()) return false
        val cleaned = rawPath.trim()
        if (cleaned.isEmpty() || cleaned == ".") return false
        val target = resolveCanonicalTarget(cleaned, projectRoot)
        return isPathOutsideProject(target, projectRoot)
    }

    fun extractOutOfWorkspacePathsFromCommand(
        command: String,
        workingDir: File?,
        projectRoot: File?
    ): List<File> {
        if (projectRoot == null || !projectRoot.exists()) return emptyList()
        val found = LinkedHashMap<String, File>()
        if (workingDir != null && isPathOutsideProject(workingDir, projectRoot)) {
            val canon = runCatching { workingDir.canonicalFile }.getOrDefault(workingDir.absoluteFile)
            found[canon.path] = canon
        }
        val safeSystemPrefixes = listOf(
            "/dev/null", "/dev/zero", "/dev/urandom", "/dev/random", "/dev/stdin", "/dev/stdout", "/dev/stderr",
            "/proc/", "/sys/", "/system/bin/", "/system/xbin/", "/apex/", "/usr/bin/", "/bin/", "/sbin/"
        )
        val tokenRegex = Regex(""""([^"]+)"|'([^']+)'|(\S+)""")
        for (m in tokenRegex.findAll(command)) {
            var tok = (m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }).trim()
            if (tok.isEmpty() || tok.startsWith("-") || tok.contains("://")) continue
            if (tok.contains('=')) {
                val rhs = tok.substringAfter('=')
                if (rhs.startsWith("/") || rhs.startsWith("~/") || rhs.startsWith("../")) {
                    tok = rhs
                } else continue
            }
            val looksLikeExternalPath = tok.startsWith("/") || tok.startsWith("~/") || tok == "~" ||
                tok == ".." || tok.startsWith("../") || tok.contains("/../")
            if (!looksLikeExternalPath) continue
            if (safeSystemPrefixes.any { tok == it.trimEnd('/') || tok.startsWith(it) }) continue
            val resolved = resolveCanonicalTarget(tok, workingDir ?: projectRoot)
            if (isPathOutsideProject(resolved, projectRoot) && !isExemptUserAttachmentPath(resolved)) {
                found[resolved.path] = resolved
            }
        }
        return found.values.toList()
    }

    private fun isExternalFolderAllowedForSession(rootKey: String, targetCanon: File): Boolean {
        var cur: File? = if (targetCanon.isDirectory) targetCanon else targetCanon.parentFile
        while (cur != null) {
            val p = runCatching { cur.canonicalPath }.getOrDefault(cur.absolutePath)
            if (sessionAllowedExternalFolders.contains("$rootKey::$p")) return true
            cur = cur.parentFile
        }
        return false
    }

    /**
     * Authoritative #1 check for Turbo Mode:
     * True iff Plan Mode / Approve Mode is NOT selected and Turbo/Autonomous mode is active.
     * In Turbo Mode ZERO confirmation/permission prompts may ever trigger anywhere in the app.
     */
    fun isTurboModeActive(context: Context? = null): Boolean {
        val ctx = context ?: BaseApplication.getCurrentActivity() ?: BaseApplication.getBaseInstance() ?: return false
        val mode = AgentExecutionMode.getSavedMode(ctx)
        if (mode == AgentExecutionMode.PLAN_MODE || mode == AgentExecutionMode.SIDE_AGENT) {
            return false
        }
        return mode == AgentExecutionMode.AUTONOMOUS || ApprovalManager.isTurbo(ctx)
    }

    suspend fun requestOutOfWorkspaceAccess(
        actionLabel: String,
        targetPath: String,
        projectRoot: File?,
        engineLabel: String = "AI Agent"
    ): Boolean {
        val currentActivity = BaseApplication.getCurrentActivity()
        val context = currentActivity ?: BaseApplication.getBaseInstance() ?: return false
        // #1 short-circuit: Turbo mode allows all workspace and out-of-workspace access without prompting
        if (isTurboModeActive(context)) {
            return true
        }
        val targetCanon = resolveCanonicalTarget(targetPath, projectRoot)
        if (projectRoot != null && !isPathOutsideProject(targetCanon, projectRoot)) {
            return true
        }
        val executionMode = AgentExecutionMode.getSavedMode(context)
        val isWriteOrMutation = actionLabel.contains("edit", ignoreCase = true) ||
            actionLabel.contains("write", ignoreCase = true) ||
            actionLabel.contains("create", ignoreCase = true) ||
            actionLabel.contains("delete", ignoreCase = true) ||
            actionLabel.contains("command", ignoreCase = true)
        if (executionMode == AgentExecutionMode.PLAN_MODE && isWriteOrMutation) {
            return false
        }

        val rootKey = projectRoot?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) } ?: "<none>"
        if (isExternalFolderAllowedForSession(rootKey, targetCanon)) {
            return true
        }
        val folderCanon = if (targetCanon.isDirectory) {
            targetCanon.path
        } else {
            targetCanon.parentFile?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) } ?: targetCanon.path
        }

        return approvalDialogMutex.withLock {
            if (isExternalFolderAllowedForSession(rootKey, targetCanon)) {
                return@withLock true
            }
            if (!isAppInForeground(context)) {
                val notifRes = requestApprovalViaNotification(
                    context = context,
                    title = "Outside-Project $actionLabel ($engineLabel)",
                    body = targetCanon.path
                )
                return@withLock notifRes == UserApprovalResult.ALLOW_ONCE || notifRes == UserApprovalResult.ALLOW_ALWAYS
            }

            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { continuation ->
                    try {
                        val activity = BaseApplication.getCurrentActivity()
                        if (activity == null || activity.isFinishing || activity.isDestroyed) {
                            if (continuation.isActive) continuation.resume(false)
                            return@suspendCancellableCoroutine
                        }
                        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_approval_request, null)
                        val tvTitle = dialogView.findViewById<TextView>(R.id.tvApprovalTitle)
                        val tvEnginePill = dialogView.findViewById<TextView>(R.id.tvApprovalEnginePill)
                        val ivIcon = dialogView.findViewById<android.widget.ImageView>(R.id.ivApprovalIcon)
                        val iconBox = dialogView.findViewById<View>(R.id.layoutApprovalIconBox)
                        val tvAction = dialogView.findViewById<TextView>(R.id.tvApprovalAction)
                        val tvRisk = dialogView.findViewById<TextView>(R.id.tvApprovalRisk)
                        val tvTarget = dialogView.findViewById<TextView>(R.id.tvApprovalTarget)
                        val tvScope = dialogView.findViewById<TextView>(R.id.tvApprovalScope)
                        val tvLineStats = dialogView.findViewById<TextView>(R.id.tvApprovalLineStats)
                        val scrollDiff = dialogView.findViewById<View>(R.id.scrollViewDiff)
                        val scrollFiles = dialogView.findViewById<View>(R.id.scrollApprovalFiles)
                        val tvSessionHint = dialogView.findViewById<TextView>(R.id.tvApprovalSessionHint)
                        val btnHold = dialogView.findViewById<View>(R.id.btnApprovalHold)
                        val btnApprove = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnApprovalApproveOnce)
                        val btnAlways = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnApprovalApproveAlways)
                        val btnRefuse = dialogView.findViewById<View>(R.id.btnApprovalRefuse)

                        scrollFiles?.visibility = View.GONE
                        scrollDiff?.visibility = View.GONE
                        tvLineStats?.visibility = View.GONE
                        btnHold?.visibility = View.GONE

                        tvTitle?.text = "Outside-Project File Access"
                        tvEnginePill?.text = "$engineLabel · boundary"
                        tvRisk?.text = "OUT OF PROJECT"
                        tvRisk?.backgroundTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.errorTint(activity))
                        tvRisk?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(activity))
                        ivIcon?.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_triangle)
                        ivIcon?.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.error(activity))
                        iconBox?.backgroundTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.errorTint(activity))

                        tvAction?.text = "$actionLabel · ${targetCanon.name.ifBlank { targetCanon.path }}"
                        tvTarget?.text = targetCanon.path
                        tvScope?.text = "Opened project: ${projectRoot?.name ?: "None"}\nFolder grant: $folderCanon"
                        btnApprove?.text = "Allow Once"
                        btnAlways?.text = "Allow Folder"
                        tvSessionHint?.text = "Allow Folder permits access inside $folderCanon for this session"

                        val dialog = MaterialAlertDialogBuilder(activity)
                            .setView(dialogView)
                            .setCancelable(true)
                            .create()
                        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

                        continuation.invokeOnCancellation {
                            runCatching { dialog.dismiss() }
                        }
                        dialog.setOnCancelListener {
                            if (continuation.isActive) continuation.resume(false)
                        }
                        dialog.setOnDismissListener {
                            if (continuation.isActive) continuation.resume(false)
                        }
                        btnApprove?.setOnClickListener {
                            if (continuation.isActive) continuation.resume(true)
                            dialog.dismiss()
                        }
                        btnAlways?.setOnClickListener {
                            sessionAllowedExternalFolders.add("$rootKey::$folderCanon")
                            if (continuation.isActive) continuation.resume(true)
                            dialog.dismiss()
                        }
                        btnRefuse?.setOnClickListener {
                            if (continuation.isActive) continuation.resume(false)
                            dialog.dismiss()
                        }

                        dialog.show()
                        com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)
                    } catch (e: Exception) {
                        log.error("ActionPolicyGate: Exception showing outside-project guard dialog.", e)
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
            }
        }
    }



    fun grantSessionApproval(actionType: ActionType, targetDetail: String) {

        sessionApprovedOnce.add("${actionType.name}:$targetDetail")

    }



    var onHoldStateChanged: ((isHeld: Boolean, resumeAction: (() -> Unit)?) -> Unit)? = null

    private var activeHoldResume: (() -> Unit)? = null

    private var activeHoldCancel: (() -> Unit)? = null



    fun resumeHeldRequest() {

        activeHoldResume?.invoke()

    }



    fun cancelHold() {

        activeHoldCancel?.invoke()

        activeHoldCancel = null

        activeHoldResume = null

        onHoldStateChanged?.invoke(false, null)

    }



    /**

     * Checks if an action has been explicitly authorized via session approval or scoped rules.

     */

        /**
     * Synchronously checks whether an action is permitted without waiting for an interactive prompt.
     */
    fun isActionPermittedSync(
        context: Context,
        actionType: ActionType,
        targetDetail: String,
        projectRoot: File? = null
    ): Boolean {
        // #1 short-circuit: Turbo mode permits all actions synchronously without prompts
        if (isTurboModeActive(context)) {
            return true
        }
        if (isActionExplicitlyAuthorized(actionType, targetDetail, projectRoot)) {
            return true
        }
        val evaluation = evaluatePolicy(
            context = context,
            actionType = actionType,
            targetDetail = targetDetail,
            projectRoot = projectRoot
        )
        return evaluation.allowed
    }

    fun isActionExplicitlyAuthorized(actionType: ActionType, targetDetail: String, projectRoot: File? = null): Boolean {

        val actionKey = "${actionType.name}:$targetDetail"

        if (sessionApprovedOnce.contains(actionKey)) return true

        val app = BaseApplication.getBaseInstance() ?: return false

        return isAlwaysApproved(app, projectRoot, actionType, targetDetail, ActionRiskLevel.SAFE_PROJECT_MUTATION)

    }



    /**
     * Pre-build confirmation gate for Plan/Approve modes.
     * In Turbo Mode, builds execute immediately without showing any confirmation popup.
     */
    suspend fun requestPreBuildConfirmation(
        projectName: String,
        buildModeLabel: String,
        modifiedFilesCount: Int = 0
    ): BuildApprovalDecision {
        val turboCtx = BaseApplication.getCurrentActivity() ?: BaseApplication.getBaseInstance()
        if (isTurboModeActive(turboCtx)) {
            return BuildApprovalDecision.BUILD_AND_FIX_ERRORS
        }
        return approvalDialogMutex.withLock {
        val appCtx = BaseApplication.getBaseInstance()
        if (appCtx != null && !isAppInForeground(appCtx)) {
            val notifResult = requestApprovalViaNotification(
                context = appCtx,
                title = "Confirm Build: $projectName",
                body = "Build $projectName ($buildModeLabel)${if (modifiedFilesCount > 0) " · $modifiedFilesCount modified file(s)" else ""}?"
            )
            return@withLock if (notifResult == UserApprovalResult.ALLOW_ONCE || notifResult == UserApprovalResult.ALLOW_ALWAYS) {
                BuildApprovalDecision.BUILD_AND_FIX_ERRORS
            } else {
                BuildApprovalDecision.SKIP_BUILD
            }
        }
        withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            try {
                val activity = BaseApplication.getCurrentActivity()
                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                    if (continuation.isActive) continuation.resume(BuildApprovalDecision.SKIP_BUILD)
                    return@suspendCancellableCoroutine
                }

                val d = activity.resources.displayMetrics.density
                fun px(v: Int) = (v * d).toInt()

                var dialog: androidx.appcompat.app.AlertDialog? = null
                continuation.invokeOnCancellation {
                    try {
                        dialog?.dismiss()
                    } catch (_: Throwable) {}
                }

                val shell = com.tom.rv2ide.ui.design.CursedDialogHelper.createDialogShell(activity, 20)
                val modLine = if (modifiedFilesCount > 0) {
                    "\n\nModified files in this turn: $modifiedFilesCount ${if (modifiedFilesCount == 1) "file" else "files"}."
                } else ""
                shell.addView(
                    com.tom.rv2ide.ui.design.CursedDialogHelper.createHeader(
                        activity,
                        title = "Build Project?",
                        subtitle = null
                    )
                )
                val bodyTv = TextView(activity).apply {
                    text = "The agent wants to build $projectName using $buildModeLabel.$modLine"
                    textSize = 14f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(activity)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(activity))
                    setLineSpacing(0f, 1.3f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = px(10) }
                }
                shell.addView(bodyTv)

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = px(18) }
                }

                val skipBtn = com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(
                    activity,
                    "Skip Build",
                    com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.OUTLINE
                ) {
                    dialog?.dismiss()
                    if (continuation.isActive) continuation.resume(BuildApprovalDecision.SKIP_BUILD)
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0
                        weight = 1f
                        marginEnd = px(8)
                    }
                }

                val buildBtn = com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(
                    activity,
                    "Build & Fix Errors",
                    com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.PRIMARY
                ) {
                    dialog?.dismiss()
                    if (continuation.isActive) continuation.resume(BuildApprovalDecision.BUILD_AND_FIX_ERRORS)
                }.apply {
                    (layoutParams as LinearLayout.LayoutParams).apply {
                        width = 0
                        weight = 1.35f
                    }
                }

                btnRow.addView(skipBtn)
                btnRow.addView(buildBtn)
                shell.addView(btnRow)

                dialog = MaterialAlertDialogBuilder(activity, com.tom.rv2ide.resources.R.style.ThemeOverlay_Cursed_MaterialAlertDialog)
                    .setView(shell)
                    .setCancelable(true)
                    .create()
                dialog.setOnCancelListener {
                    if (continuation.isActive) continuation.resume(BuildApprovalDecision.SKIP_BUILD)
                }
                dialog.show()
                com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.90f)
                com.tom.rv2ide.ui.design.MotionHelper.animateDialogIn(shell)
            } catch (t: Throwable) {
                log.error("Failed to show pre-build confirmation dialog", t)
                if (continuation.isActive) continuation.resume(BuildApprovalDecision.SKIP_BUILD)
            }
        }
    }
    }
    }

    fun evaluatePolicy(

        context: Context,

        actionType: ActionType,

        targetDetail: String,

        projectRoot: File? = null,

        proposedDiff: String? = null,

        isExplicitlyDestructive: Boolean = false

    ): PolicyEvaluation {

        val riskLevel = determineRiskLevel(actionType, targetDetail, projectRoot, isExplicitlyDestructive)



        // 1. Check Agent Execution Mode (Plan Mode vs Turbo short-circuit vs Approve Mode)
        val executionMode = AgentExecutionMode.getSavedMode(context)

        if (executionMode == AgentExecutionMode.PLAN_MODE) {
            val isBlockedInPlan = when (actionType) {
                ActionType.MODIFY_FILE,
                ActionType.CREATE_FILE,
                ActionType.DELETE_FILE,
                ActionType.RESOLVE_IMPORT,
                ActionType.ROLLBACK_BATCH,
                ActionType.GIT_OPERATION,
                ActionType.EXECUTE_BUILD,
                ActionType.EXECUTE_COMMAND -> true
                ActionType.MCP_TOOL_CALL -> isExplicitlyDestructive
                else -> false
            }

            if (isBlockedInPlan) {
                return PolicyEvaluation(
                    allowed = false,
                    requiresPrompt = false,
                    riskLevel = riskLevel,
                    reason = if (actionType == ActionType.MCP_TOOL_CALL) {
                        "Plan Mode only allows read-only MCP tools (readOnlyHint=true)."
                    } else {
                        "Plan Mode is read-only. Switch to Approve or Turbo mode to modify files, build, or run commands."
                    }
                )
            }
            if (actionType == ActionType.MCP_TOOL_CALL) {
                return PolicyEvaluation(
                    allowed = true,
                    requiresPrompt = false,
                    riskLevel = ActionRiskLevel.READ_ONLY,
                    reason = "Read-only MCP tool allowed in Plan Mode."
                )
            }
        }

        // #1 short-circuit: Turbo Mode executes all actions autonomously with zero confirmation prompts
        if (isTurboModeActive(context)) {
            return PolicyEvaluation(
                allowed = true,
                requiresPrompt = false,
                riskLevel = riskLevel,
                reason = "Turbo mode active: auto-approved with zero confirmation prompts."
            )
        }

        // 1.1 Check Session & Scoped Approvals Early
        val actionKey = "${actionType.name}:$targetDetail"
        if (sessionApprovedOnce.contains(actionKey)) {
            return PolicyEvaluation(
                allowed = true,
                requiresPrompt = false,
                riskLevel = riskLevel,
                reason = "Approved for this session."
            )
        }

        if (isAlwaysApproved(context, projectRoot, actionType, targetDetail, riskLevel)) {
            return PolicyEvaluation(
                allowed = true,
                requiresPrompt = false,
                riskLevel = riskLevel,
                reason = "Matches user-configured scoped approval rule."
            )
        }

        if (executionMode == AgentExecutionMode.SIDE_AGENT) {

            val isMutating = when (actionType) {

                ActionType.MODIFY_FILE,

                ActionType.CREATE_FILE,

                ActionType.DELETE_FILE,

                ActionType.RESOLVE_IMPORT,

                ActionType.ROLLBACK_BATCH,

                ActionType.GIT_OPERATION,

                ActionType.EXECUTE_BUILD,

                ActionType.EXECUTE_COMMAND,

                ActionType.MCP_TOOL_CALL -> true

                else -> false

            }



            if (isMutating) {

                return PolicyEvaluation(

                    allowed = false,

                    requiresPrompt = true,

                    riskLevel = riskLevel,

                    reason = if (actionType == ActionType.MCP_TOOL_CALL) {
                        "Approve mode requires explicit user approval before executing external MCP tools."
                    } else {
                        "Approve mode requires explicit user approval before modifying files, deleting, building, or running commands."
                    }

                )

            }

        }



        // 2. Check Read-Only actions

        if (riskLevel == ActionRiskLevel.READ_ONLY) {

            return PolicyEvaluation(

                allowed = true,

                requiresPrompt = false,

                riskLevel = riskLevel,

                reason = "Read-only inspection action is inherently safe."

            )

        }



        // 2.1 Enforce Three Permission Categories (Files, Terminal, Build)

        val isAutonomousOrTurbo = ApprovalManager.isTurbo(context) || executionMode == AgentExecutionMode.AUTONOMOUS



        if (actionType == ActionType.EXECUTE_BUILD) {

            val buildPerm = getBuildPermission(context)

            if (buildPerm == PERM_ALWAYS_APPROVE || (isAutonomousOrTurbo && riskLevel == ActionRiskLevel.BUILD_OR_TEST)) {

                return PolicyEvaluation(

                    allowed = true,

                    requiresPrompt = false,

                    riskLevel = riskLevel,

                    reason = "Build operations approved."

                )

            } else if (buildPerm == PERM_ASK_EVERY_TIME && !isAutonomousOrTurbo) {

                return PolicyEvaluation(

                    allowed = false,

                    requiresPrompt = true,

                    riskLevel = riskLevel,

                    reason = "Project build requires user approval before starting."

                )

            }

        }



        if (actionType == ActionType.EXECUTE_COMMAND) {

            val termPerm = getTerminalPermission(context)

            if (termPerm == PERM_ALWAYS_APPROVE && riskLevel != ActionRiskLevel.COMMAND_DESTRUCTIVE) {

                return PolicyEvaluation(

                    allowed = true,

                    requiresPrompt = false,

                    riskLevel = riskLevel,

                    reason = "Terminal commands always approved in settings."

                )

            } else if (termPerm == PERM_ASK_EVERY_TIME && !isAutonomousOrTurbo) {

                return PolicyEvaluation(

                    allowed = false,

                    requiresPrompt = true,

                    riskLevel = riskLevel,

                    reason = "Terminal command requires user confirmation."

                )

            }

        }



        if (actionType == ActionType.MODIFY_FILE || actionType == ActionType.CREATE_FILE ||

            actionType == ActionType.DELETE_FILE || actionType == ActionType.RESOLVE_IMPORT) {

            val filePerm = getFilePermission(context)

            if (filePerm == PERM_ALWAYS_APPROVE && riskLevel == ActionRiskLevel.SAFE_PROJECT_MUTATION) {

                return PolicyEvaluation(

                    allowed = true,

                    requiresPrompt = false,

                    riskLevel = riskLevel,

                    reason = "File modifications always approved in settings."

                )

            } else if (filePerm == PERM_ASK_EVERY_TIME && !isAutonomousOrTurbo) {

                return PolicyEvaluation(

                    allowed = false,

                    requiresPrompt = true,

                    riskLevel = riskLevel,

                    reason = "File modifications require explicit user confirmation."

                )

            }

        }







        // 4. Check Approval Mode (Turbo vs Approve)

        if (isAutonomousOrTurbo) {

            val isBlockedCatastrophic = when (riskLevel) {

                ActionRiskLevel.COMMAND_DESTRUCTIVE,

                ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE -> true

                else -> false

            }



            if (isBlockedCatastrophic) {

                return PolicyEvaluation(

                    allowed = false,

                    requiresPrompt = false,

                    riskLevel = riskLevel,

                    reason = "Blocked in Turbo mode: Catastrophic shell pattern or out-of-workspace/sensitive target is prohibited."

                )

            } else {

                return PolicyEvaluation(

                    allowed = true,

                    requiresPrompt = false,

                    riskLevel = riskLevel,

                    reason = "Turbo mode active: Workspace operation executed autonomously with rollback snapshot."

                )

            }

        }



        // In Approve Mode ("Ask Before Changes"), every mutating, build, and command action requires user confirmation

        return PolicyEvaluation(

            allowed = false,

            requiresPrompt = true,

            riskLevel = riskLevel,

            reason = "Approve mode active: Explicit confirmation required before executing action."

        )

    }



    suspend fun checkAndRequestChangeSetApproval(

        edits: List<CoordinatedFileEdit>,

        projectRoot: File? = null

    ): UserApprovalResult {

        if (edits.isEmpty()) return UserApprovalResult.ALLOW_ONCE



        val currentActivity = BaseApplication.getCurrentActivity()

        val context = currentActivity ?: BaseApplication.getBaseInstance()

        if (context == null) {

            log.error("ActionPolicyGate: Application context is unavailable. Failing closed.")

            return UserApprovalResult.REFUSE

        }

        // #1 short-circuit: Turbo mode never triggers confirmation dialogs
        if (isTurboModeActive(context)) {
            return UserApprovalResult.ALLOW_ONCE
        }



        // 1. Check plan mode
        val executionMode = AgentExecutionMode.getSavedMode(context)
        if (executionMode == AgentExecutionMode.PLAN_MODE) {
            return UserApprovalResult.DENIED_BY_POLICY
        }



        // 2. Check Turbo mode short-circuit — never prompt or block in Turbo mode
        if (isTurboModeActive(context)) {
            return UserApprovalResult.ALLOW_ONCE
        }



        // 3. Prompt user for each file edit separately (Issue 5(i))

        for (edit in edits) {

            val actionType = if (edit.isNewFile) ActionType.CREATE_FILE else ActionType.MODIFY_FILE

            val actionKey = "${actionType.name}:${edit.targetFile.absolutePath}"

            if (sessionApprovedOnce.contains(actionKey) || isAlwaysApproved(context, projectRoot, actionType, edit.targetFile.absolutePath, ActionRiskLevel.SAFE_PROJECT_MUTATION)) {

                continue

            }

            val result = requestSingleEditApproval(edit, projectRoot)

            if (result == UserApprovalResult.REFUSE || result == UserApprovalResult.DENIED_BY_POLICY) {

                return result

            }

        }

        return UserApprovalResult.ALLOW_ONCE

    }



    private suspend fun requestSingleEditApproval(

        edit: CoordinatedFileEdit,

        projectRoot: File?

    ): UserApprovalResult = approvalDialogMutex.withLock {
        val appCtx = BaseApplication.getBaseInstance()
        if (appCtx != null && !isAppInForeground(appCtx)) {
            val relPath = formatRelativeProjectPath(edit.relativePath, projectRoot)
            val fileName = File(relPath).name.ifBlank { edit.relativePath }
            val actionLabel = if (edit.isNewFile) "Create" else "Edit"
            val notifResult = requestApprovalViaNotification(
                context = appCtx,
                title = "Approve $actionLabel: $fileName",
                body = "$relPath in ${projectRoot?.name ?: "Active Workspace"}"
            )
            if (notifResult == UserApprovalResult.ALLOW_ONCE) {
                val actionType = if (edit.isNewFile) ActionType.CREATE_FILE else ActionType.MODIFY_FILE
                sessionApprovedOnce.add("${actionType.name}:${edit.targetFile.absolutePath}")
            }
            return@withLock notifResult
        }
        withContext(Dispatchers.Main) {

        suspendCancellableCoroutine { continuation ->

            try {

                val actionType = if (edit.isNewFile) ActionType.CREATE_FILE else ActionType.MODIFY_FILE

                val actionKey = "${actionType.name}:${edit.targetFile.absolutePath}"



                val diff = DiffEngine.computeDiff(

                    relativePath = edit.relativePath,

                    originalContent = edit.originalContent,

                    newContent = edit.finalContent

                )

                var activeDialog: androidx.appcompat.app.AlertDialog? = null

                continuation.invokeOnCancellation {
                    try {
                        activeDialog?.dismiss()
                    } catch (_: Exception) {}
                }

                fun showDialog() {

                    val activity = BaseApplication.getCurrentActivity()

                    if (activity == null || activity.isFinishing || activity.isDestroyed) {

                        log.error("ActionPolicyGate: No active Activity available to present approval dialog.")

                        if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                        return

                    }



                    val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_approval_request, null)
                    val tvTitle = dialogView.findViewById<TextView>(R.id.tvApprovalTitle)
                    val tvEnginePill = dialogView.findViewById<TextView>(R.id.tvApprovalEnginePill)
                    val ivIcon = dialogView.findViewById<android.widget.ImageView>(R.id.ivApprovalIcon)
                    val iconBox = dialogView.findViewById<View>(R.id.layoutApprovalIconBox)
                    val tvAction = dialogView.findViewById<TextView>(R.id.tvApprovalAction)
                    val tvRisk = dialogView.findViewById<TextView>(R.id.tvApprovalRisk)
                    val tvTarget = dialogView.findViewById<TextView>(R.id.tvApprovalTarget)
                    val tvScope = dialogView.findViewById<TextView>(R.id.tvApprovalScope)
                    val tvLineStats = dialogView.findViewById<TextView>(R.id.tvApprovalLineStats)
                    val scrollDiff = dialogView.findViewById<View>(R.id.scrollViewDiff)
                    val tvDiff = dialogView.findViewById<TextView>(R.id.tvApprovalDiff)
                    val scrollFiles = dialogView.findViewById<View>(R.id.scrollApprovalFiles)

                    scrollFiles?.visibility = View.GONE

                    tvTitle?.text = if (edit.isNewFile) "Review New File" else "Review File Edit"
                    tvEnginePill?.text = if (edit.isNewFile) "CURSED · create" else "CURSED · edit"
                    ivIcon?.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_code_2)
                    ivIcon?.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(activity))
                    iconBox?.backgroundTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accentTint(activity))

                    tvRisk?.text = if (edit.isNewFile) "NEW FILE" else "SAFE EDIT"
                    tvRisk?.backgroundTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.successTint(activity))
                    tvRisk?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(activity))

                    val relPath = formatRelativeProjectPath(edit.relativePath, projectRoot)
                    tvAction?.text = File(relPath).name.ifBlank { edit.relativePath }
                    tvTarget?.text = relPath
                    val scopeName = projectRoot?.name ?: "Active Workspace"
                    tvScope?.text = "Project · $scopeName"

                    tvLineStats?.visibility = View.VISIBLE
                    tvLineStats?.text = formatLineStatsSpannable(diff.linesAdded, diff.linesRemoved)

                    scrollDiff?.visibility = View.VISIBLE
                    val dm = activity.resources.displayMetrics
                    val maxDiffPx = minOf((220 * dm.density).toInt(), (dm.heightPixels * 0.34).toInt())
                    (scrollDiff as? com.tom.rv2ide.ui.MaxHeightNestedScrollView)?.maxHeightPx = maxDiffPx

                    tvDiff?.text = formatUnifiedDiffObsidian(diff.toUnifiedDiff())

                    val dialog = MaterialAlertDialogBuilder(activity)
                        .setView(dialogView)
                        .setCancelable(true)
                        .create()
                    dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    activeDialog = dialog



                    dialog.setOnCancelListener {

                        activeHoldCancel = null

                        activeHoldResume = null

                        onHoldStateChanged?.invoke(false, null)

                        if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                    }



                    val btnHold = dialogView.findViewById<View>(R.id.btnApprovalHold)

                    val btnApprove = dialogView.findViewById<View>(R.id.btnApprovalApproveOnce)

                    val btnRefuse = dialogView.findViewById<View>(R.id.btnApprovalRefuse)

                    val btnAlways = dialogView.findViewById<View>(R.id.btnApprovalApproveAlways)



                    btnApprove?.setOnClickListener {

                        activeHoldCancel = null

                        activeHoldResume = null

                        onHoldStateChanged?.invoke(false, null)

                        dialog.dismiss()

                        sessionApprovedOnce.add(actionKey)

                        if (continuation.isActive) continuation.resume(UserApprovalResult.ALLOW_ONCE)

                    }



                    btnAlways?.setOnClickListener {

                        activeHoldCancel = null

                        activeHoldResume = null

                        onHoldStateChanged?.invoke(false, null)

                        dialog.dismiss()

                        setFilePermission(activity, PERM_ALWAYS_APPROVE)

                        sessionApprovedOnce.add(actionKey)

                        recordAlwaysApprovedRule(activity, projectRoot, actionType, edit.targetFile.absolutePath, ActionRiskLevel.SAFE_PROJECT_MUTATION)

                        if (continuation.isActive) continuation.resume(UserApprovalResult.ALLOW_ALWAYS)

                    }



                    btnRefuse?.setOnClickListener {

                        activeHoldCancel = null

                        activeHoldResume = null

                        onHoldStateChanged?.invoke(false, null)

                        dialog.dismiss()

                        if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                    }



                    btnHold?.setOnClickListener {
                        activeHoldCancel = null
                        activeHoldResume = null
                        onHoldStateChanged?.invoke(false, null)
                        dialog.dismiss()
                        if (continuation.isActive) continuation.resume(UserApprovalResult.DENIED_BY_POLICY)
                    }



                    dialog.show()
                    com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)

                }



                showDialog()

            } catch (e: Exception) {

                log.error("ActionPolicyGate: Exception showing single edit approval dialog.", e)

                if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

            }

        }

    }
    }



    suspend fun checkAndRequestApproval(

        actionType: ActionType,

        targetDetail: String,

        projectRoot: File? = null,

        proposedDiff: String? = null,

        isExplicitlyDestructive: Boolean = false,

        engineLabel: String? = null

    ): UserApprovalResult {

        val currentActivity = BaseApplication.getCurrentActivity()

        val context = currentActivity ?: BaseApplication.getBaseInstance()

        if (context == null) {

            log.error("ActionPolicyGate: Application context is unavailable. Failing closed.")

            return UserApprovalResult.REFUSE

        }

        // #1 short-circuit: Turbo mode never triggers confirmation dialogs
        if (isTurboModeActive(context)) {
            return UserApprovalResult.ALLOW_ONCE
        }



        val eval = evaluatePolicy(

            context = context,

            actionType = actionType,

            targetDetail = targetDetail,

            projectRoot = projectRoot,

            proposedDiff = proposedDiff,

            isExplicitlyDestructive = isExplicitlyDestructive

        )



        if (!eval.allowed && !eval.requiresPrompt) {

            log.warn("ActionPolicyGate: Action {} denied by policy: {}", actionType, eval.reason)

            return UserApprovalResult.DENIED_BY_POLICY

        }



        if (eval.allowed && !eval.requiresPrompt) {

            return UserApprovalResult.ALLOW_ONCE

        }



        // User confirmation prompt required
        return approvalDialogMutex.withLock {
            if (!isAppInForeground(context)) {
                val targetName = when (actionType) {
                    ActionType.EXECUTE_BUILD -> "Confirm Build: ${projectRoot?.name ?: targetDetail}"
                    ActionType.EXECUTE_COMMAND -> "Approve Command"
                    ActionType.DELETE_FILE -> "Approve Delete: ${File(targetDetail).name.ifBlank { targetDetail }}"
                    ActionType.CREATE_FILE -> "Approve Create: ${File(targetDetail).name.ifBlank { targetDetail }}"
                    ActionType.MODIFY_FILE -> "Approve Edit: ${File(targetDetail).name.ifBlank { targetDetail }}"
                    else -> "Approve ${actionType.displayName}"
                }
                val notifResult = requestApprovalViaNotification(
                    context = context,
                    title = targetName,
                    body = targetDetail.take(220)
                )
                if (notifResult == UserApprovalResult.ALLOW_ONCE) {
                    sessionApprovedOnce.add("${actionType.name}:$targetDetail")
                }
                return@withLock notifResult
            }

            withContext(Dispatchers.Main) {

            suspendCancellableCoroutine { continuation ->

                try {

                    val actionKey = "${actionType.name}:$targetDetail"

                    var activeDialog: androidx.appcompat.app.AlertDialog? = null

                    continuation.invokeOnCancellation {
                        try {
                            activeDialog?.dismiss()
                        } catch (_: Exception) {}
                    }

                    fun showDialog() {

                        val activity = BaseApplication.getCurrentActivity()

                        if (activity == null || activity.isFinishing || activity.isDestroyed) {

                            log.error("ActionPolicyGate: No active Activity available to present approval dialog. Failing closed.")

                            if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                            return

                        }



                        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_approval_request, null)
                        val tvTitle = dialogView.findViewById<TextView>(R.id.tvApprovalTitle)
                        val tvEnginePill = dialogView.findViewById<TextView>(R.id.tvApprovalEnginePill)
                        val ivIcon = dialogView.findViewById<android.widget.ImageView>(R.id.ivApprovalIcon)
                        val iconBox = dialogView.findViewById<View>(R.id.layoutApprovalIconBox)
                        val tvAction = dialogView.findViewById<TextView>(R.id.tvApprovalAction)
                        val tvRisk = dialogView.findViewById<TextView>(R.id.tvApprovalRisk)
                        val tvTarget = dialogView.findViewById<TextView>(R.id.tvApprovalTarget)
                        val tvScope = dialogView.findViewById<TextView>(R.id.tvApprovalScope)
                        val tvLineStats = dialogView.findViewById<TextView>(R.id.tvApprovalLineStats)
                        val scrollDiff = dialogView.findViewById<View>(R.id.scrollViewDiff)
                        val tvDiff = dialogView.findViewById<TextView>(R.id.tvApprovalDiff)
                        val scrollFiles = dialogView.findViewById<View>(R.id.scrollApprovalFiles)

                        scrollFiles?.visibility = View.GONE

                        val isFileAction = actionType == ActionType.MODIFY_FILE ||
                            actionType == ActionType.CREATE_FILE ||
                            actionType == ActionType.DELETE_FILE
                        val isBuildAction = actionType == ActionType.EXECUTE_BUILD
                        val isCmdAction = actionType == ActionType.EXECUTE_COMMAND

                        tvTitle?.text = when {
                            isBuildAction -> "Confirm Build Execution"
                            isCmdAction -> "Confirm Terminal Command"
                            actionType == ActionType.DELETE_FILE -> "Confirm File Deletion"
                            actionType == ActionType.CREATE_FILE -> "Review New File"
                            isFileAction -> "Review File Edit"
                            else -> actionType.displayName
                        }
                        val defaultToolTag = when {
                            isBuildAction -> "build"
                            isCmdAction -> "terminal"
                            actionType == ActionType.DELETE_FILE -> "delete"
                            actionType == ActionType.CREATE_FILE -> "create"
                            isFileAction -> "edit"
                            else -> "action"
                        }
                        tvEnginePill?.text = engineLabel?.takeIf { it.isNotBlank() } ?: "CURSED · $defaultToolTag"

                        val (riskLabel, riskBgColor, riskFgColor, iconTintColor, iconBgColor) = when (eval.riskLevel) {
                            ActionRiskLevel.READ_ONLY,
                            ActionRiskLevel.SAFE_PROJECT_MUTATION -> arrayOf(
                                if (actionType == ActionType.CREATE_FILE) "NEW FILE" else "SAFE EDIT",
                                com.tom.rv2ide.ui.design.DesignTokens.successTint(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.success(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.accent(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.accentTint(activity)
                            )
                            ActionRiskLevel.BUILD_OR_TEST -> arrayOf(
                                "BUILD",
                                com.tom.rv2ide.ui.design.DesignTokens.warningTint(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.warning(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.warning(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.warningTint(activity)
                            )
                            ActionRiskLevel.COMMAND_NON_DESTRUCTIVE -> arrayOf(
                                "COMMAND",
                                com.tom.rv2ide.ui.design.DesignTokens.infoTint(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.info(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.info(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.infoTint(activity)
                            )
                            ActionRiskLevel.COMMAND_DESTRUCTIVE,
                            ActionRiskLevel.DESTRUCTIVE_FILE_OP,
                            ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE -> arrayOf(
                                "HIGH RISK",
                                com.tom.rv2ide.ui.design.DesignTokens.errorTint(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.error(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.error(activity),
                                com.tom.rv2ide.ui.design.DesignTokens.errorTint(activity)
                            )
                        }
                        tvRisk?.text = riskLabel as String
                        tvRisk?.backgroundTintList = android.content.res.ColorStateList.valueOf(riskBgColor as Int)
                        tvRisk?.setTextColor(riskFgColor as Int)
                        ivIcon?.setImageResource(
                            when {
                                isFileAction && eval.riskLevel == ActionRiskLevel.SAFE_PROJECT_MUTATION -> com.tom.rv2ide.resources.R.drawable.ic_lucide_code_2
                                eval.riskLevel == ActionRiskLevel.COMMAND_DESTRUCTIVE ||
                                    eval.riskLevel == ActionRiskLevel.DESTRUCTIVE_FILE_OP ||
                                    eval.riskLevel == ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE -> com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_triangle
                                else -> com.tom.rv2ide.resources.R.drawable.ic_lucide_check_circle_2
                            }
                        )
                        ivIcon?.imageTintList = android.content.res.ColorStateList.valueOf(iconTintColor as Int)
                        iconBox?.backgroundTintList = android.content.res.ColorStateList.valueOf(iconBgColor as Int)

                        val scopeName = projectRoot?.name ?: "Active Workspace"
                        val buildModeLabel = if (com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild) "Offline NDK" else "Gradle"

                        if (isFileAction) {
                            val relPath = formatRelativeProjectPath(targetDetail, projectRoot)
                            tvAction?.text = File(relPath).name.ifBlank { targetDetail }
                            tvTarget?.text = relPath
                            tvScope?.text = "Project · $scopeName"
                        } else if (isBuildAction) {
                            tvAction?.text = scopeName
                            tvTarget?.text = targetDetail
                            tvScope?.text = "Toolchain · $buildModeLabel  ·  CWD: $scopeName"
                        } else {
                            tvAction?.text = if (isCmdAction) "Shell Command" else actionType.displayName
                            tvTarget?.text = targetDetail
                            tvScope?.text = "Working Dir · $scopeName  ·  $buildModeLabel"
                        }

                        if (!proposedDiff.isNullOrBlank()) {
                            scrollDiff?.visibility = View.VISIBLE
                            val dm2 = activity.resources.displayMetrics
                            val maxDiffPx2 = minOf((220 * dm2.density).toInt(), (dm2.heightPixels * 0.34).toInt())
                            (scrollDiff as? com.tom.rv2ide.ui.MaxHeightNestedScrollView)?.maxHeightPx = maxDiffPx2

                            val targetFile = File(targetDetail)
                            val origContent = if (isFileAction && targetFile.exists() && targetFile.isFile) {
                                runCatching { targetFile.readText() }.getOrNull()
                            } else null
                            val isDiffFormat = proposedDiff.contains("@@") ||
                                proposedDiff.startsWith("---") ||
                                proposedDiff.startsWith("+++") ||
                                proposedDiff.contains("*** Update File:") ||
                                proposedDiff.contains("\n+") ||
                                proposedDiff.contains("\n-")

                            val renderedDiffText = if (!isDiffFormat && (actionType == ActionType.MODIFY_FILE || actionType == ActionType.CREATE_FILE)) {
                                val computed = DiffEngine.computeDiff(targetFile.name, origContent, proposedDiff)
                                tvLineStats?.visibility = View.VISIBLE
                                tvLineStats?.text = formatLineStatsSpannable(computed.linesAdded, computed.linesRemoved)
                                computed.toUnifiedDiff()
                            } else {
                                val (added, removed) = countDiffAddedRemoved(proposedDiff)
                                if (added > 0 || removed > 0) {
                                    tvLineStats?.visibility = View.VISIBLE
                                    tvLineStats?.text = formatLineStatsSpannable(added, removed)
                                } else {
                                    tvLineStats?.visibility = View.GONE
                                }
                                proposedDiff
                            }
                            tvDiff?.text = formatUnifiedDiffObsidian(renderedDiffText)
                        } else {
                            tvLineStats?.visibility = View.GONE
                            scrollDiff?.visibility = View.GONE
                        }

                        val dialog = MaterialAlertDialogBuilder(activity)
                            .setView(dialogView)
                            .setCancelable(true)
                            .create()
                        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                        activeDialog = dialog



                        dialog.setOnCancelListener {

                            activeHoldCancel = null

                            activeHoldResume = null

                            onHoldStateChanged?.invoke(false, null)

                            if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                        }



                        val btnHold = dialogView.findViewById<View>(R.id.btnApprovalHold)

                        val btnApprove = dialogView.findViewById<View>(R.id.btnApprovalApproveOnce)

                        val btnRefuse = dialogView.findViewById<View>(R.id.btnApprovalRefuse)

                        val btnAlways = dialogView.findViewById<View>(R.id.btnApprovalApproveAlways)



                        btnApprove?.setOnClickListener {

                            activeHoldCancel = null

                            activeHoldResume = null

                            onHoldStateChanged?.invoke(false, null)

                            dialog.dismiss()

                            sessionApprovedOnce.add(actionKey)

                            if (continuation.isActive) continuation.resume(UserApprovalResult.ALLOW_ONCE)

                        }



                        btnAlways?.setOnClickListener {

                            activeHoldCancel = null

                            activeHoldResume = null

                            onHoldStateChanged?.invoke(false, null)

                            dialog.dismiss()

                            when (actionType) {

                                ActionType.EXECUTE_BUILD -> setBuildPermission(activity, PERM_ALWAYS_APPROVE)

                                ActionType.EXECUTE_COMMAND -> setTerminalPermission(activity, PERM_ALWAYS_APPROVE)

                                else -> setFilePermission(activity, PERM_ALWAYS_APPROVE)

                            }

                            recordAlwaysApprovedRule(activity, projectRoot, actionType, targetDetail, eval.riskLevel)

                            sessionApprovedOnce.add(actionKey)

                            if (continuation.isActive) continuation.resume(UserApprovalResult.ALLOW_ALWAYS)

                        }



                        btnRefuse?.setOnClickListener {

                            activeHoldCancel = null

                            activeHoldResume = null

                            onHoldStateChanged?.invoke(false, null)

                            dialog.dismiss()

                            if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                        }



                        btnHold?.setOnClickListener {
                            activeHoldCancel = null
                            activeHoldResume = null
                            onHoldStateChanged?.invoke(false, null)
                            dialog.dismiss()
                            if (continuation.isActive) continuation.resume(UserApprovalResult.DENIED_BY_POLICY)
                        }



                        dialog.show()
                        com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)

                    }



                    showDialog()

                } catch (e: Exception) {

                    log.error("ActionPolicyGate: Exception showing approval dialog.", e)

                    if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)

                }

            }

        }

    }
    }

    private fun formatRelativeProjectPath(rawPath: String, projectRoot: File?): String {
        val clean = rawPath.replace('\\', '/').trim()
        if (projectRoot != null) {
            val rootPrefix = projectRoot.absolutePath.replace('\\', '/').trimEnd('/') + "/"
            if (clean.startsWith(rootPrefix)) {
                return clean.removePrefix(rootPrefix)
            }
            val rel = runCatching { File(clean).relativeTo(projectRoot).path.replace('\\', '/') }.getOrNull()
            if (!rel.isNullOrBlank() && !rel.startsWith("..")) {
                return rel
            }
        }
        return clean.replace(Regex("^/storage/emulated/0/AndroidIDEProjects/[^/]+/"), "")
    }

    private fun countDiffAddedRemoved(rawDiff: String): Pair<Int, Int> {
        var added = 0
        var removed = 0
        for (line in rawDiff.lineSequence()) {
            if (line.startsWith("+") && !line.startsWith("+++")) added++
            else if (line.startsWith("-") && !line.startsWith("---")) removed++
        }
        return added to removed
    }

    private fun formatLineStatsSpannable(added: Int, removed: Int): CharSequence {
        val ctx = BaseApplication.getCurrentActivity() ?: BaseApplication.getBaseInstance()
        val addColor = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.success(it) } ?: Color.parseColor("#34D399")
        val remColor = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.error(it) } ?: Color.parseColor("#FF5C6C")
        val sb = android.text.SpannableStringBuilder()
        val addStr = "+$added"
        val addStart = sb.length
        sb.append(addStr)
        sb.setSpan(
            android.text.style.ForegroundColorSpan(addColor),
            addStart,
            sb.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(" / ")
        val remStart = sb.length
        sb.append("-$removed")
        sb.setSpan(
            android.text.style.ForegroundColorSpan(remColor),
            remStart,
            sb.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    private fun formatUnifiedDiffObsidian(rawDiff: String): CharSequence {
        val bounded = if (rawDiff.length > 6000) rawDiff.take(6000) + "\n... [diff truncated]" else rawDiff
        val sb = android.text.SpannableStringBuilder()
        val lines = bounded.lines()
        val ctx = BaseApplication.getCurrentActivity() ?: BaseApplication.getBaseInstance()
        val addBg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.successTint(it) } ?: Color.parseColor("#1A34D399")
        val addFg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.success(it) } ?: Color.parseColor("#34D399")
        val remBg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.errorTint(it) } ?: Color.parseColor("#24FF5C6C")
        val remFg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.error(it) } ?: Color.parseColor("#FF5C6C")
        val hunkFg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.info(it) } ?: Color.parseColor("#5AB0FF")
        val ctxFg = ctx?.let { com.tom.rv2ide.ui.design.DesignTokens.textPrimary(it) } ?: Color.parseColor("#ECEEF2")
        val padLines = lines.filterNot { line ->
            line.startsWith("--- ") || line.startsWith("+++ ") || line == "---" || line == "+++" || line.startsWith("*** Begin Patch") || line.startsWith("*** End Patch")
        }
        val toRender = if (padLines.isNotEmpty()) padLines else lines
        toRender.forEachIndexed { idx, line ->
            val start = sb.length
            sb.append(line)
            val end = sb.length
            when {
                line.startsWith("@@") || line.startsWith("*** ") -> {
                    sb.setSpan(android.text.style.ForegroundColorSpan(hunkFg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.startsWith("+") -> {
                    sb.setSpan(android.text.style.ForegroundColorSpan(addFg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(android.text.style.BackgroundColorSpan(addBg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                line.startsWith("-") -> {
                    sb.setSpan(android.text.style.ForegroundColorSpan(remFg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(android.text.style.BackgroundColorSpan(remBg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> {
                    sb.setSpan(android.text.style.ForegroundColorSpan(ctxFg), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (idx < toRender.lastIndex) sb.append('\n')
        }
        return sb
    }

    fun isCatastrophicShellCommand(command: String, projectRoot: File? = null): Boolean {
        val cmd = command.lowercase().replace(Regex("\\s+"), " ").trim()
        if (cmd.isEmpty()) return false
        val catastrophicPatterns = listOf(
            "rm -rf /", "rm -rf /*", "rm -r /", "rm -r /*", "rm -fr /", "rm -fr /*",
            "rm -rf ~", "rm -rf \$home", "rm -rf /sdcard", "rm -rf /storage",
            "rm -rf /data", "rm -rf /system", "rm -rf /vendor", "rm -rf /etc",
            "rm -rf ..", "rm -fr ..", "mkfs", "dd if=", "> /dev/", "shutdown", "reboot",
            "chmod -r 777 /", "chmod 777 /", "chown -r /", ":(){:|:&};:"
        )
        if (catastrophicPatterns.any { cmd.contains(it) }) {
            return true
        }
        // Block recursive rm targeting an absolute path outside projectRoot
        val rmRegex = Regex("""\brm\s+-[a-z]*[rf][a-z]*\s+(/[^\s;|&]+)""")
        for (match in rmRegex.findAll(cmd)) {
            val pathArg = match.groupValues[1]
            if (projectRoot == null) return true
            try {
                val rootCanon = projectRoot.canonicalPath
                val targetCanon = File(pathArg).canonicalPath
                if (targetCanon == rootCanon || !targetCanon.startsWith(rootCanon + File.separator)) {
                    return true
                }
            } catch (_: Exception) {
                return true
            }
        }
        return false
    }

    fun determineRiskLevel(
        actionType: ActionType,
        targetDetail: String,
        projectRoot: File? = null,
        isExplicitlyDestructive: Boolean = false
    ): ActionRiskLevel {
        if (actionType == ActionType.MCP_TOOL_CALL) {
            return ActionRiskLevel.COMMAND_NON_DESTRUCTIVE
        }
        if (isExplicitlyDestructive) {
            return ActionRiskLevel.DESTRUCTIVE_FILE_OP
        }

        if (actionType == ActionType.DELETE_FILE) {
            val lower = targetDetail.lowercase().replace('\\', '/')
            val isSensitive = lower.contains("/.git/") || lower.endsWith("/.git") ||
                lower.contains("/.gradle/") || lower.contains("/.id/") ||
                lower.endsWith(".jks") || lower.endsWith(".keystore") ||
                lower.contains("id_rsa") || lower.endsWith(".env")
            if (isSensitive || projectRoot == null) {
                return ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE
            }
            return try {
                val rootCanon = projectRoot.canonicalPath
                val targetCanon = File(targetDetail).canonicalPath
                if (targetCanon == rootCanon || !targetCanon.startsWith(rootCanon + File.separator)) {
                    ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE
                } else {
                    ActionRiskLevel.DESTRUCTIVE_FILE_OP
                }
            } catch (_: Exception) {
                ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE
            }
        }

        if (actionType == ActionType.EXECUTE_COMMAND) {
            return if (isCatastrophicShellCommand(targetDetail, projectRoot)) {
                ActionRiskLevel.COMMAND_DESTRUCTIVE
            } else {
                ActionRiskLevel.COMMAND_NON_DESTRUCTIVE
            }
        }

        if (actionType == ActionType.EXECUTE_BUILD) {
            return ActionRiskLevel.BUILD_OR_TEST
        }

        if (actionType == ActionType.MODIFY_FILE || actionType == ActionType.CREATE_FILE || actionType == ActionType.RESOLVE_IMPORT) {
            val lower = targetDetail.lowercase()
            val isSensitive = lower.contains(".git/") || lower.contains(".gradle/") || lower.contains(".id/") ||
                lower.endsWith(".jks") || lower.endsWith(".keystore") || lower.contains("id_rsa") || lower.endsWith(".env")

            if (isSensitive) {
                return ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE
            }

            if (projectRoot != null) {
                try {
                    val rootCanon = projectRoot.canonicalPath
                    val targetFile = File(targetDetail)
                    val targetCanon = targetFile.canonicalPath
                    if (!targetCanon.startsWith(rootCanon)) {
                        return ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE
                    }
                } catch (_: Exception) {}
            }
            return ActionRiskLevel.SAFE_PROJECT_MUTATION
        }

        return ActionRiskLevel.SAFE_PROJECT_MUTATION
    }

    private fun isAlwaysApproved(
        context: Context,
        projectRoot: File?,
        actionType: ActionType,
        targetDetail: String,
        riskLevel: ActionRiskLevel
    ): Boolean {
        if (riskLevel == ActionRiskLevel.COMMAND_DESTRUCTIVE ||
            riskLevel == ActionRiskLevel.DESTRUCTIVE_FILE_OP ||
            riskLevel == ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE) {
            return false
        }

        val projectPath = projectRoot?.canonicalPath ?: ""
        val rules = loadScopedRules(context)
        return rules.any { it.matches(projectPath, actionType, targetDetail) }
    }

    private fun recordAlwaysApprovedRule(

        context: Context,

        projectRoot: File?,

        actionType: ActionType,

        targetDetail: String,

        riskLevel: ActionRiskLevel

    ) {

        if (riskLevel == ActionRiskLevel.COMMAND_DESTRUCTIVE ||

            riskLevel == ActionRiskLevel.DESTRUCTIVE_FILE_OP ||

            riskLevel == ActionRiskLevel.SENSITIVE_OR_OUT_OF_WORKSPACE) {

            log.warn("ActionPolicyGate: Refusing to persist scoped approval for destructive action: {}", targetDetail)

            return

        }



        val projectPath = projectRoot?.canonicalPath ?: "*"

        val pattern = if (actionType == ActionType.MODIFY_FILE || actionType == ActionType.CREATE_FILE) {

            File(targetDetail).name

        } else {

            targetDetail.take(120)

        }



        val newRule = ScopedApprovalRule(

            projectPath = projectPath,

            actionType = actionType.name,

            resourcePattern = pattern

        )



        val currentRules = loadScopedRules(context).toMutableList()

        currentRules.add(newRule)

        saveScopedRules(context, currentRules)

    }



    private fun loadScopedRules(context: Context): List<ScopedApprovalRule> {

        return try {

            val sp = PreferenceManager.getDefaultSharedPreferences(context)

            val set = sp.getStringSet(PREF_KEY_SCOPED_APPROVAL_RULES, emptySet()) ?: emptySet()

            set.mapNotNull { ScopedApprovalRule.deserialize(it) }

        } catch (_: Exception) {

            emptyList()

        }

    }



    private fun saveScopedRules(context: Context, rules: List<ScopedApprovalRule>) {

        try {

            val sp = PreferenceManager.getDefaultSharedPreferences(context)

            val set = rules.map { it.serialize() }.toSet()

            sp.edit().putStringSet(PREF_KEY_SCOPED_APPROVAL_RULES, set).apply()

        } catch (_: Exception) {}

    }



    /**

     * Resets persisted scoped rules and clears session approvals for the specified action type,

     * or for all action types if null. Used by settings when toggling permissions back to Ask Every Time.

     */

    fun resetAlwaysApprovedRules(context: Context, actionType: ActionType? = null) {

        try {

            clearSessionApprovals()

            val current = loadScopedRules(context)

            val filtered = if (actionType != null) {

                current.filter { rule ->

                    if (actionType == ActionType.MODIFY_FILE) {

                        rule.actionType != ActionType.MODIFY_FILE.name &&

                        rule.actionType != ActionType.CREATE_FILE.name &&

                        rule.actionType != ActionType.DELETE_FILE.name

                    } else {

                        rule.actionType != actionType.name

                    }

                }

            } else {

                emptyList()

            }

            saveScopedRules(context, filtered)

        } catch (_: Exception) {}

    }



    /**

     * Resets all agent permissions (Files, Terminal, Build) to PERM_ASK_EVERY_TIME

     * and purges all persisted scoped rules and in-memory session approvals.

     */

    fun resetAllApprovalsToAskEveryTime(context: Context) {

        setFilePermission(context, PERM_ASK_EVERY_TIME)

        setTerminalPermission(context, PERM_ASK_EVERY_TIME)

        setBuildPermission(context, PERM_ASK_EVERY_TIME)

        resetAlwaysApprovedRules(context, null)

    }

}

