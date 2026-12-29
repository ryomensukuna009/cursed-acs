/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Sidebar action that opens the categorized secondary tools overflow sheet.
 */

package com.tom.rv2ide.actions.sidebar

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.requireContext
import com.tom.rv2ide.activities.AssetStudioActivity
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.activities.PreferencesActivity
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.databinding.LayoutSidebarOverflowSheetBinding
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.utils.EditorSidebarActions
import kotlin.reflect.KClass
import kotlinx.coroutines.launch

class MoreToolsSidebarAction(context: Context, override val order: Int) : AbstractSidebarAction() {

    override val id: String = ID
    override val fragmentClass: KClass<out Fragment>? = null

    init {
        label = "More"
        subtitle = "IDE tools & overflow"
        icon = ContextCompat.getDrawable(context, com.tom.rv2ide.resources.R.drawable.ic_lucide_layout_grid)
        iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_layout_grid
    }

    companion object {
        const val ID = "ide.editor.sidebar.more_tools"
    }

    override suspend fun execAction(data: ActionData): Any {
        val context = data.requireContext()
        val dialog = BottomSheetDialog(context)
        val binding = LayoutSidebarOverflowSheetBinding.inflate(dialog.layoutInflater)
        dialog.setContentView(binding.root)
        CursedDialogHelper.styleBottomSheetDialog(dialog)

        val isOffline = com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild
        binding.switchBuildMode.isChecked = isOffline
        fun updateBuildModeUI(offline: Boolean) {
            if (offline) {
                binding.tvBuildModeTitle.text = "Offline NDK Builder Active"
                binding.tvBuildModeSubtitle.text = "Fast offline native build pipeline without Gradle daemon"
            } else {
                binding.tvBuildModeTitle.text = "Standard Gradle Active"
                binding.tvBuildModeSubtitle.text = "Standard Gradle daemon with multi-module resolution"
            }
        }
        updateBuildModeUI(isOffline)

        binding.cardBuildModeToggle.setOnClickListener {
            binding.switchBuildMode.isChecked = !binding.switchBuildMode.isChecked
        }

        binding.switchBuildMode.setOnCheckedChangeListener { btn, isChecked ->
            if (isChecked && !com.tom.rv2ide.ndk.NdkResolver.isOfflineNdkInstalled()) {
                btn.isChecked = false
                com.tom.rv2ide.preferences.internal.BuildPreferences.buildMode =
                    com.tom.rv2ide.preferences.internal.BuildPreferences.BUILD_MODE_GRADLE
                updateBuildModeUI(false)
                val offlineDir = com.tom.rv2ide.ndk.NdkResolver.getOfflineNdkBaseDir().absolutePath
                com.tom.rv2ide.utils.flashError("Offline NDK is not installed in $offlineDir. Install Offline NDK first.")
                return@setOnCheckedChangeListener
            }
            val targetMode = if (isChecked) {
                com.tom.rv2ide.preferences.internal.BuildPreferences.BUILD_MODE_OFFLINE_NDK
            } else {
                com.tom.rv2ide.preferences.internal.BuildPreferences.BUILD_MODE_GRADLE
            }
            com.tom.rv2ide.preferences.internal.BuildPreferences.buildMode = targetMode
            com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onBuildModeChanged(context)
            updateBuildModeUI(isChecked)

            (context as? BaseEditorActivity)?.let { activity ->
                activity.content.bottomSheet.setStatus("", android.view.Gravity.CENTER)
            }

            val modeName = if (isChecked) "Offline NDK Builder" else "Standard Gradle"
            CursedToast.info(context, "Build mode: $modeName")
        }

        binding.toolGitClient.setOnClickListener {
            dialog.dismiss()
            val projectDir = com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir
            val hasGitRepo = projectDir != null && java.io.File(projectDir, ".git").exists()
            if (hasGitRepo) {
                EditorSidebarActions.switchToSecondaryAction(GitClientAction.ID)
            } else {
                // Show choice dialog: Open Git Client or Clone Repository
                val choices = arrayOf("Open Git Client", "Clone Git Repository")
                com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                    .setTitle("Git Version Control")
                    .setItems(choices) { _, which ->
                        when (which) {
                            0 -> EditorSidebarActions.switchToSecondaryAction(GitClientAction.ID)
                            1 -> {
                                (context as? BaseEditorActivity)?.let { activity ->
                                    val cloneSheet = com.google.android.material.bottomsheet.BottomSheetDialog(activity)
                                    val sheetBinding = com.tom.rv2ide.databinding.BottomsheetGitCloneBinding.inflate(activity.layoutInflater)
                                    sheetBinding.btnCancel.setOnClickListener { cloneSheet.dismiss() }
                                    sheetBinding.btnClone.setOnClickListener {
                                        val url = sheetBinding.etRepoUrl.text?.toString()?.trim()
                                        if (url.isNullOrBlank()) {
                                            com.tom.rv2ide.utils.flashError("Please enter a repository URL")
                                            return@setOnClickListener
                                        }
                                        cloneSheet.dismiss()
                                        val repoName = url.substringAfterLast('/').substringBeforeLast(".git")
                                        val destDir = java.io.File(com.tom.rv2ide.utils.Environment.PROJECTS_DIR, repoName)
                                        if (destDir.exists()) {
                                            com.tom.rv2ide.utils.flashError("Target directory already exists: " + destDir.name)
                                            return@setOnClickListener
                                        }
                                        val allowBackground =
                                            com.tom.rv2ide.preferences.internal.GeneralPreferences.backgroundProjectCloning
                                        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                                        var progressDialog: androidx.appcompat.app.AlertDialog? = null
                                        val cloneScope =
                                            if (allowBackground) {
                                              com.tom.rv2ide.artificial.services.AgentExecutionService.start(
                                                  activity,
                                                  "Cloning $repoName..."
                                              )
                                              kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                                            } else {
                                              val pd =
                                                  com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                                                      .setTitle("Cloning $repoName")
                                                      .setMessage("Cloning in foreground (Background Project Cloning is OFF)...")
                                                      .setCancelable(false)
                                                      .setNegativeButton(android.R.string.cancel) { d, _ ->
                                                        cancelFlag.set(true)
                                                        d.dismiss()
                                                      }
                                                      .show()
                                              progressDialog = pd
                                              androidx.lifecycle.LifecycleOwner::class.java
                                                  .cast(activity)
                                                  .let { owner ->
                                                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                                                  }
                                            }
                                        val job =
                                            cloneScope.launch {
                                              try {
                                                val cloneCmd = org.eclipse.jgit.api.Git.cloneRepository()
                                                    .setURI(url)
                                                    .setDirectory(destDir)
                                                    .setProgressMonitor(
                                                        object : org.eclipse.jgit.lib.ProgressMonitor {
                                                          override fun start(totalTasks: Int) {}
                                                          override fun beginTask(title: String?, totalWork: Int) {}
                                                          override fun update(completed: Int) {}
                                                          override fun endTask() {}
                                                          override fun showDuration(enabled: Boolean) {}
                                                          override fun isCancelled(): Boolean = cancelFlag.get()
                                                        }
                                                    )
                                                val git = cloneCmd.call()
                                                git?.close()
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                    if (allowBackground) {
                                                      com.tom.rv2ide.artificial.services.AgentExecutionService.stop(activity)
                                                    } else {
                                                      runCatching { progressDialog?.dismiss() }
                                                    }
                                                    com.tom.rv2ide.utils.flashSuccess("Repository cloned to: " + destDir.name)
                                                    com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                                                        .setTitle("Repository Cloned")
                                                        .setMessage("Successfully cloned to '" + destDir.name + "'. Open project now?")
                                                        .setPositiveButton("Open") { _, _ ->
                                                            activity.openProject(destDir)
                                                        }
                                                        .setNegativeButton("Later", null)
                                                        .show()
                                                }
                                              } catch (e: Exception) {
                                                if (cancelFlag.get()) {
                                                  runCatching { destDir.deleteRecursively() }
                                                }
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                                    if (allowBackground) {
                                                      com.tom.rv2ide.artificial.services.AgentExecutionService.stop(activity)
                                                    } else {
                                                      runCatching { progressDialog?.dismiss() }
                                                    }
                                                    if (cancelFlag.get()) {
                                                      com.tom.rv2ide.utils.flashInfo("Clone cancelled")
                                                    } else {
                                                      com.tom.rv2ide.utils.flashError("Clone failed: " + e.message)
                                                    }
                                                }
                                              }
                                            }
                                        if (!allowBackground) {
                                          progressDialog?.setOnDismissListener {
                                            if (job.isActive && !cancelFlag.get()) {
                                              cancelFlag.set(true)
                                              job.cancel()
                                            }
                                          }
                                        }
                                    }
                                    cloneSheet.setContentView(sheetBinding.root)
                                    cloneSheet.show()
                                }
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        binding.toolBuildVariants.setOnClickListener {
            dialog.dismiss()
            EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.buildVariants")
        }

        val assetStudioEnabled = com.tom.rv2ide.preferences.internal.GeneralPreferences.enableAssetStudio
        val subModuleEnabled = com.tom.rv2ide.preferences.internal.GeneralPreferences.enableSubModuleMaker
        binding.toolAssetStudio.visibility = if (assetStudioEnabled) android.view.View.VISIBLE else android.view.View.GONE
        binding.toolSubModules.visibility = if (subModuleEnabled) android.view.View.VISIBLE else android.view.View.GONE

        binding.toolAssetStudio.setOnClickListener {
            dialog.dismiss()
            if (!com.tom.rv2ide.preferences.internal.GeneralPreferences.enableAssetStudio) {
                CursedToast.info(context, "Asset Studio is disabled. Enable it in Settings → General → Project.")
                return@setOnClickListener
            }
            context.startActivity(Intent(context, AssetStudioActivity::class.java))
        }

        binding.toolSubModules.setOnClickListener {
            dialog.dismiss()
            if (!com.tom.rv2ide.preferences.internal.GeneralPreferences.enableSubModuleMaker) {
                CursedToast.info(context, "Sub-Module Maker is disabled. Enable it in Settings → General → Project.")
                return@setOnClickListener
            }
            EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.subModule")
        }

        binding.toolOptionalAddons.setOnClickListener {
            val prefs = com.tom.rv2ide.preferences.internal.GeneralPreferences
            val names = arrayOf(
                "Asset Studio (Icons & Vectors)",
                "Sub-Module Maker"
            )
            val checked = booleanArrayOf(prefs.enableAssetStudio, prefs.enableSubModuleMaker)
            com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("Optional IDE Add-ons")
                .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton("Apply") { _, _ ->
                    prefs.enableAssetStudio = checked[0]
                    prefs.enableSubModuleMaker = checked[1]
                    if (!checked[0]) {
                        val addonDir = java.io.File(context.filesDir, "optional_addons")
                        runCatching { if (addonDir.exists()) addonDir.deleteRecursively() }
                    }
                    binding.toolAssetStudio.visibility =
                        if (prefs.enableAssetStudio) android.view.View.VISIBLE else android.view.View.GONE
                    binding.toolSubModules.visibility =
                        if (prefs.enableSubModuleMaker) android.view.View.VISIBLE else android.view.View.GONE
                    com.tom.rv2ide.utils.flashSuccess("Optional add-ons updated")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.toolClearBuildCache.setOnClickListener {
            dialog.dismiss()
            val isBuilding = (context as? BaseEditorActivity)?.editorViewModel?.let { it.isBuildInProgress || it.isInitializing } == true ||
                com.tom.rv2ide.builder.SharedBuildOrchestrator.isBuildRunning() ||
                com.tom.rv2ide.lookup.Lookup.getDefault().lookup(com.tom.rv2ide.projects.builder.BuildService.KEY_BUILD_SERVICE)?.isBuildInProgress == true
            if (isBuilding) {
                com.tom.rv2ide.utils.flashError("Cannot clear build cache while a build is in progress.")
                return@setOnClickListener
            }

            com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("Clear Build Cache")
                .setMessage("Wipe all Gradle caches, build/ output folders, .cxx/ native compilation directories, and temp files for this project?")
                .setPositiveButton("Clear") { _, _ ->
                    val progressDialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                        .setTitle("Clearing Build Cache")
                        .setMessage("Wiping build artifacts and cache folders…")
                        .setCancelable(false)
                        .create()
                    progressDialog.show()

                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        var freedBytes = 0L
                        fun deleteRecursive(f: java.io.File) {
                            if (!f.exists()) return
                            if (f.isDirectory) {
                                f.listFiles()?.forEach { deleteRecursive(it) }
                            }
                            freedBytes += f.length()
                            f.delete()
                        }

                        val projectDir = com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir
                            ?: try {
                                com.tom.rv2ide.preferences.internal.GeneralPreferences.lastOpenedProject?.let { java.io.File(it) }
                            } catch (_: Throwable) { null }
                        if (projectDir != null && projectDir.exists()) {
                            deleteRecursive(java.io.File(projectDir, ".gradle/caches"))
                            deleteRecursive(java.io.File(projectDir, ".gradle/buildOutputCleanup"))
                            deleteRecursive(java.io.File(projectDir, "build"))
                            deleteRecursive(java.io.File(projectDir, ".cxx"))

                            try {
                                projectDir.walkTopDown().maxDepth(5).forEach { dir ->
                                    if (dir.isDirectory && (dir.name == "build" || dir.name == ".cxx")) {
                                        deleteRecursive(dir)
                                    }
                                }
                            } catch (_: Throwable) {}
                        }

                        try {
                            val tmpDir = java.io.File(context.cacheDir, "offline_build_tmp")
                            deleteRecursive(tmpDir)
                            val envTmp = com.tom.rv2ide.utils.Environment.TMP_DIR
                            if (envTmp.exists()) {
                                envTmp.listFiles()?.forEach { file ->
                                    if (file.name.startsWith("build") || file.name.startsWith("aapt") || file.name.startsWith("gradle")) {
                                        deleteRecursive(file)
                                    }
                                }
                            }
                        } catch (_: Throwable) {}

                        try {
                            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().clearBuildDiagnostics()
                        } catch (_: Throwable) {}

                        val freedMb = String.format(java.util.Locale.US, "%.1f", freedBytes / (1024.0 * 1024.0))
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            progressDialog.dismiss()
                            com.tom.rv2ide.utils.flashSuccess("Build cache cleared successfully ($freedMb MB freed).")
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.toolNdkManagement.setOnClickListener {
            dialog.dismiss()
            context.startActivity(Intent(context, IDEConfigurations::class.java))
        }

        binding.toolTerminal.setOnClickListener {
            dialog.dismiss()
            (context as? BaseEditorActivity)?.showTerminal()
        }

        binding.toolSidePanelWidth.setOnClickListener {
            dialog.dismiss()
            com.tom.rv2ide.utils.SidePanelWidthDialog.show(context)
        }

        binding.toolPreferences.setOnClickListener {
            dialog.dismiss()
            context.startActivity(Intent(context, PreferencesActivity::class.java))
        }

        binding.toolCloseProject.setOnClickListener {
            dialog.dismiss()
            (context as? BaseEditorActivity)?.doConfirmProjectClose()
        }

        dialog.show()
        return true
    }
}
