/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.activities

import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.widget.FrameLayout
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.core.graphics.Insets
import androidx.core.view.isVisible
import androidx.transition.TransitionManager
import androidx.transition.doOnEnd
import com.google.android.material.transition.MaterialSharedAxis
import com.tom.rv2ide.activities.editor.EditorActivityKt
import com.tom.rv2ide.app.EdgeToEdgeIDEActivity
import com.tom.rv2ide.databinding.ActivityMainBinding
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.templates.ITemplateProvider
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.ui.design.ThemePreferenceManager
import com.tom.rv2ide.utils.DialogUtils
import com.tom.rv2ide.utils.flashInfo
import com.tom.rv2ide.R
import com.tom.rv2ide.viewmodel.MainViewModel
import com.tom.rv2ide.viewmodel.MainViewModel.Companion.SCREEN_MAIN
import com.tom.rv2ide.viewmodel.MainViewModel.Companion.SCREEN_TEMPLATE_DETAILS
import com.tom.rv2ide.viewmodel.MainViewModel.Companion.SCREEN_TEMPLATE_LIST
import com.tom.rv2ide.setup.updater.lsp.KotlinLspUpdater
import com.tom.rv2ide.setup.updater.lsp.data.LSPProperties
import java.io.File

class MainActivity : EdgeToEdgeIDEActivity() {

  private lateinit var tomIDEUpdater: TomIDEUpdater
  private val viewModel by viewModels<MainViewModel>()
  private var _binding: ActivityMainBinding? = null

  private val onBackPressedCallback =
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          viewModel.apply {

            if (creatingProject.value == true) {
              return@apply
            }

            val newScreen =
                when (currentScreen.value) {
                  SCREEN_TEMPLATE_DETAILS -> SCREEN_TEMPLATE_LIST
                  SCREEN_TEMPLATE_LIST -> SCREEN_MAIN
                  else -> SCREEN_MAIN
                }

            if (currentScreen.value != newScreen) {
              setScreen(newScreen)
            }
          }
        }
      }

  private val binding: ActivityMainBinding
    get() = checkNotNull(_binding)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    tomIDEUpdater = TomIDEUpdater(this)
    tomIDEUpdater.checkForUpdates(manual = false)

    setupTopBarControls()
    openLastProject()

    viewModel.currentScreen.observe(this) { screen ->
      if (screen == -1) {
        return@observe
      }

      onScreenChanged(screen)
      onBackPressedCallback.isEnabled = screen != SCREEN_MAIN
    }

    if (viewModel.currentScreen.value == -1 && viewModel.previousScreen == -1) {
      viewModel.setScreen(SCREEN_MAIN)
    } else {
      onScreenChanged(viewModel.currentScreen.value)
    }
    
    onBackPressedDispatcher.addCallback(this, onBackPressedCallback)
  }

  private fun setupTopBarControls() {
    for (i in 0 until binding.appToolBar.childCount) {
      val child = binding.appToolBar.getChildAt(i) as? android.widget.TextView ?: continue
      if (child.text?.toString() == "CURSED ANDROID CODE STUDIO") {
        child.typeface = com.tom.rv2ide.ui.design.DesignTokens.soraSemibold(this)
        child.maxLines = 1
        child.ellipsize = TextUtils.TruncateAt.END
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            child,
            13,
            18,
            1,
            android.util.TypedValue.COMPLEX_UNIT_SP,
        )
        break
      }
    }
    val isDark = ThemePreferenceManager.isDarkActive(this)
    binding.btnMainThemeToggle.apply {
      setImageResource(
          if (isDark) com.tom.rv2ide.resources.R.drawable.ic_lucide_sun
          else com.tom.rv2ide.resources.R.drawable.ic_lucide_moon
      )
      MotionHelper.attachPressSpring(this)
      setOnClickListener { ThemePreferenceManager.toggleDarkLight(this@MainActivity) }
    }
    binding.btnMainSettings.apply {
      MotionHelper.attachPressSpring(this)
      setOnClickListener { startActivity(Intent(this@MainActivity, PreferencesActivity::class.java)) }
    }
  }

  override fun onApplySystemBarInsets(insets: Insets) {
    _binding?.fragmentContainersParent?.setPadding(insets.left, 0, insets.right, insets.bottom)
  }

  private fun onScreenChanged(screen: Int?) {
    val previous = viewModel.previousScreen
    if (previous != -1) {
      val setAxisToX =
          (previous == SCREEN_TEMPLATE_LIST || previous == SCREEN_TEMPLATE_DETAILS) &&
              (screen == SCREEN_TEMPLATE_LIST || screen == SCREEN_TEMPLATE_DETAILS)

      val axis =
          if (setAxisToX) {
            MaterialSharedAxis.X
          } else {
            MaterialSharedAxis.Y
          }

      val isForward = (screen ?: 0) - previous == 1

      val transition = MaterialSharedAxis(axis, isForward)
      transition.doOnEnd {
        viewModel.isTransitionInProgress = false
        onBackPressedCallback.isEnabled = viewModel.currentScreen.value != SCREEN_MAIN
      }

      viewModel.isTransitionInProgress = true
      TransitionManager.beginDelayedTransition(binding.root, transition)
    }

    val currentFragment =
        when (screen) {
          SCREEN_MAIN -> binding.main
          SCREEN_TEMPLATE_LIST ->
              com.tom.rv2ide.templates.AtcInterface().create(this)
          SCREEN_TEMPLATE_DETAILS -> binding.templateDetails
          else -> throw IllegalArgumentException("Invalid screen id: '$screen'")
        }

    for (fragment in arrayOf(binding.main, binding.templateList, binding.templateDetails)) {
      fragment.isVisible = fragment == currentFragment
    }
  }

  override fun bindLayout(): View {
    _binding = ActivityMainBinding.inflate(layoutInflater)
    return binding.root
  }

  private fun openLastProject() {
    binding.root.post { tryOpenLastProject() }
  }

  private fun tryOpenLastProject() {
    if (!GeneralPreferences.autoOpenProjects) {
      return
    }

    val openedProject = GeneralPreferences.lastOpenedProject
    if (GeneralPreferences.NO_OPENED_PROJECT == openedProject) {
      return
    }

    if (TextUtils.isEmpty(openedProject)) {
      app
      flashInfo(string.msg_opened_project_does_not_exist)
      return
    }

    val project = File(openedProject)
    if (!project.exists()) {
      flashInfo(string.msg_opened_project_does_not_exist)
      return
    }

    if (GeneralPreferences.confirmProjectOpen) {
      askProjectOpenPermission(project)
      return
    }

    openProject(project)
  }

  private fun askProjectOpenPermission(root: File) {
    val builder = DialogUtils.newMaterialDialogBuilder(this)
    builder.setTitle(string.title_confirm_open_project)
    builder.setMessage(getString(string.msg_confirm_open_project, root.absolutePath))
    builder.setCancelable(false)
    builder.setPositiveButton(string.yes) { _, _ -> openProject(root) }
    builder.setNegativeButton(string.no, null)
    builder.show()
  }

  internal fun openProject(root: File) {
    com.tom.rv2ide.templates.preferences.WizardPreferences.addRecentProject(this, root.absolutePath)
    SharedBuildOrchestrator_notifyProjectOpen(root)
    IProjectManager.getInstance().openProject(root)
    startActivity(Intent(this, EditorActivityKt::class.java))
  }

  private fun SharedBuildOrchestrator_notifyProjectOpen(root: File) {
    runCatching {
      com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(this).onProjectOpened(root, forceFresh = true)
    }
    com.tom.rv2ide.builder.SharedBuildOrchestrator.setActiveProjectDir(root)
  }

  override fun onDestroy() {
    tomIDEUpdater.cancelDownload()
    ITemplateProvider.getInstance().release()
    super.onDestroy()
    _binding = null
  }
}