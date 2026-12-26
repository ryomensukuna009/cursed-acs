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

package com.tom.rv2ide.ui

import android.app.Activity
import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.RelativeLayout
import androidx.annotation.GravityInt
import androidx.appcompat.widget.TooltipCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.transition.TransitionManager
import com.blankj.utilcode.util.KeyboardUtils
import com.blankj.utilcode.util.SizeUtils
import com.blankj.utilcode.util.ThreadUtils.runOnUiThread
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.tabs.TabLayout.OnTabSelectedListener
import com.google.android.material.tabs.TabLayout.Tab
import com.google.android.material.tabs.TabLayoutMediator
import com.google.android.material.transition.MaterialSharedAxis
import com.tom.rv2ide.R
import com.tom.rv2ide.adapters.DiagnosticsAdapter
import com.tom.rv2ide.adapters.EditorBottomSheetTabAdapter
import com.tom.rv2ide.adapters.SearchListAdapter
import com.tom.rv2ide.databinding.LayoutEditorBottomSheetBinding
import com.tom.rv2ide.fragments.DiagnosticsListFragment
import com.tom.rv2ide.fragments.output.BuildOutputFragment
import com.tom.rv2ide.fragments.output.ShareableOutputFragment
import com.tom.rv2ide.models.LogLine
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.tasks.TaskExecutor.CallbackWithError
import com.tom.rv2ide.tasks.TaskExecutor.executeAsync
import com.tom.rv2ide.tasks.TaskExecutor.executeAsyncProvideError
import com.tom.rv2ide.utils.IntentUtils.shareFile
import com.tom.rv2ide.utils.Symbols.forFile
import com.tom.rv2ide.utils.flashError
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.Callable
import kotlin.math.roundToInt
import org.slf4j.LoggerFactory

/**
 * Bottom sheet shown in editor activity.
 *
 * @author Akash Yadav
 */
class EditorBottomSheet
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    defStyleRes: Int = 0,
) : RelativeLayout(context, attrs, defStyleAttr, defStyleRes) {

  private val collapsedHeight: Float by lazy {
    val localContext = getContext() ?: return@lazy 0f
    localContext.resources.getDimension(R.dimen.editor_sheet_collapsed_height)
  }
  private val behavior: BottomSheetBehavior<EditorBottomSheet> by lazy {
    BottomSheetBehavior.from(this).apply {
      isFitToContents = false
      skipCollapsed = true
    }
  }

  @JvmField var binding: LayoutEditorBottomSheetBinding
  val pagerAdapter: EditorBottomSheetTabAdapter

  private var anchorOffset = 0
  private var isImeVisible = false
  private var windowInsets: Insets? = null
  @Volatile private var isSheetExpanded = false

  private val insetBottom: Int
    get() = if (isImeVisible) 0 else windowInsets?.bottom ?: 0

  companion object {

    private val log = LoggerFactory.getLogger(EditorBottomSheet::class.java)
    private const val COLLAPSE_HEADER_AT_OFFSET = 0.5f

    const val CHILD_HEADER = 0
    const val CHILD_SYMBOL_INPUT = 1
    const val CHILD_ACTION = 2
  }

  private fun initialize(context: FragmentActivity) {
    val mediator =
        TabLayoutMediator(binding.tabs, binding.pager, true, true) { tab, position ->
          tab.text = pagerAdapter.getTitle(position)
        }

    mediator.attach()
    setStatus("", android.view.Gravity.CENTER)
    binding.pager.isUserInputEnabled = false
    // Lazy-attach bottom sheet tabs (avoid pre-inflating all 6 heavy fragments/SoraEditors on project open)
    binding.pager.offscreenPageLimit = 1
    
    binding.tabs.addOnTabSelectedListener(
        object : OnTabSelectedListener {
          override fun onTabSelected(tab: Tab) {
            val fragment: Fragment? = pagerAdapter.getFragmentAtIndex(tab.position)
            if (fragment is ShareableOutputFragment) {
              binding.clearFab.show()
              binding.shareOutputFab.show()
              binding.headerContainer.visibility = View.VISIBLE
            } else {
              binding.clearFab.hide()
              binding.shareOutputFab.hide()
              // Hide header immediately for search/diagnostics
              if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                binding.headerContainer.visibility = View.GONE
              }
            }
          }

          override fun onTabUnselected(tab: Tab) {}

          override fun onTabReselected(tab: Tab) {}
        }
    )

    binding.shareOutputFab.setOnClickListener {
      val selectedIdx = binding.tabs.selectedTabPosition
      if (selectedIdx < 0) return@setOnClickListener
      val fragment = pagerAdapter.getFragmentAtIndex(selectedIdx)

      if (fragment !is ShareableOutputFragment) {
        log.error("Unknown fragment at tab {}: {}", selectedIdx, fragment)
        return@setOnClickListener
      }

      val filename = fragment.getFilename()

      @Suppress("DEPRECATION")
      val progress =
          android.app.ProgressDialog.show(context, null, context.getString(string.please_wait))
      executeAsync(fragment::getContent) {
        progress.dismiss()
        shareText(it, filename)
      }
    }

    TooltipCompat.setTooltipText(binding.clearFab, context.getString(string.title_clear_output))
    binding.clearFab.setOnClickListener {
      val selectedIdx = binding.tabs.selectedTabPosition
      if (selectedIdx < 0) return@setOnClickListener
      val fragment: Fragment? = pagerAdapter.getFragmentAtIndex(selectedIdx)
      if (fragment !is ShareableOutputFragment) {
        log.error("Unknown fragment at tab {}: {}", selectedIdx, fragment)
        return@setOnClickListener
      }
      fragment.clearOutput()
    }

    binding.headerContainer.setOnClickListener {
      if (behavior.state != BottomSheetBehavior.STATE_EXPANDED) {
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
      }
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
      this.windowInsets = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
      insets
    }
  }

  init {
    if (context !is FragmentActivity) {
      throw IllegalArgumentException("EditorBottomSheet must be set up with a FragmentActivity")
    }

    val inflater = LayoutInflater.from(context)
    binding = LayoutEditorBottomSheetBinding.inflate(inflater)
    pagerAdapter = EditorBottomSheetTabAdapter(context)
    binding.pager.adapter = pagerAdapter

    removeAllViews()
    addView(binding.root)

    initialize(context)
  }

  /** Set whether the input method is visible. */
  fun setImeVisible(isVisible: Boolean) {
    isImeVisible = isVisible
    behavior.isGestureInsetBottomIgnored = isVisible
  }

  fun setOffsetAnchor(view: View) {
    val listener =
        object : ViewTreeObserver.OnGlobalLayoutListener {
          override fun onGlobalLayout() {
            view.viewTreeObserver.removeOnGlobalLayoutListener(this)
            anchorOffset = view.height + SizeUtils.dp2px(1f)

            behavior.peekHeight = collapsedHeight.roundToInt()
            behavior.expandedOffset = anchorOffset
            behavior.isGestureInsetBottomIgnored = isImeVisible

            binding.root.updatePadding(bottom = anchorOffset + insetBottom)
            binding.headerContainer.apply {
              updatePaddingRelative(bottom = paddingBottom + insetBottom)
              updateLayoutParams<ViewGroup.LayoutParams> {
                height = (collapsedHeight + insetBottom).roundToInt()
              }
            }
          }
        }

    view.viewTreeObserver.addOnGlobalLayoutListener(listener)
  }

  fun onStateChanged(newState: Int) {
    val expanded = newState == BottomSheetBehavior.STATE_EXPANDED || newState == BottomSheetBehavior.STATE_HALF_EXPANDED
    isSheetExpanded = expanded
    pagerAdapter.buildOutputFragment?.setSheetVisible(expanded)
    pagerAdapter.logFragment?.setSheetVisible(expanded)
    if (newState == BottomSheetBehavior.STATE_EXPANDED) {
      val selectedTab = binding.tabs.selectedTabPosition
      val fragment = if (selectedTab >= 0) pagerAdapter.getFragmentAtIndex(selectedTab) else null
      val isOutputFragment = fragment is ShareableOutputFragment
      if (!isOutputFragment) {
        binding.headerContainer.visibility = View.GONE
      } else {
        binding.headerContainer.visibility = View.VISIBLE
        binding.headerContainer.alpha = 1f
        binding.headerContainer.translationY = 0f
      }
    } else if (newState == BottomSheetBehavior.STATE_COLLAPSED) {
      binding.headerContainer.visibility = View.VISIBLE
      binding.headerContainer.alpha = 1f
      binding.headerContainer.translationY = 0f
      if (!isImeVisible) {
        binding.headerContainer.displayedChild = CHILD_HEADER
      }
    }
  }

  fun onSlide(sheetOffset: Float) {
    // Zero-layout drag animation: ONLY GPU-accelerated alpha/translationY (never requestLayout/updateLayoutParams!)
    val clamped = sheetOffset.coerceIn(0f, 1f)
    if (clamped >= COLLAPSE_HEADER_AT_OFFSET) {
      val selectedTab = binding.tabs.selectedTabPosition
      val fragment = if (selectedTab >= 0) pagerAdapter.getFragmentAtIndex(selectedTab) else null
      if (fragment !is ShareableOutputFragment) {
        val fade = (1f - ((clamped - COLLAPSE_HEADER_AT_OFFSET) / (1f - COLLAPSE_HEADER_AT_OFFSET))).coerceIn(0f, 1f)
        binding.headerContainer.alpha = fade
        binding.headerContainer.translationY = -collapsedHeight * (1f - fade) * 0.35f
        return
      }
    }
    if (binding.headerContainer.alpha != 1f) {
      binding.headerContainer.alpha = 1f
    }
    if (binding.headerContainer.translationY != 0f) {
      binding.headerContainer.translationY = 0f
    }
  }

  fun showChild(index: Int) {
    binding.headerContainer.displayedChild = index
  }

  fun setActionText(text: CharSequence) {
    binding.bottomAction.actionText.text = text
  }

  fun setActionProgress(progress: Int) {
    binding.bottomAction.progress.setProgressCompat(progress, true)
  }

  fun appendApkLog(line: io.github.mohammedbaqernull.logger.model.LogEntry) {
    pagerAdapter.logFragment?.appendLogToEditor(line)
  }

  fun appendBuildOut(str: String?) {
    pagerAdapter.buildOutputFragment?.appendOutput(str)
  }

  fun clearBuildOutput() {
    pagerAdapter.buildOutputFragment?.clearOutput()
  }

  fun showBuildOutput() {
    runOnUiThread {
      val index = pagerAdapter.findIndexOfFragmentByClass(BuildOutputFragment::class.java)
      if (index >= 0 && index < binding.tabs.tabCount) {
        binding.tabs.getTabAt(index)?.select()
      }
    }
  }

  fun showTerminal() {
    runOnUiThread {
      val index = pagerAdapter.findIndexOfFragmentByClass(com.termux.app.TerminalFragment::class.java)
      if (index >= 0 && index < binding.tabs.tabCount) {
        binding.tabs.getTabAt(index)?.select()
      }
    }
  }

  fun showDiagnostics() {
    runOnUiThread {
      val index = pagerAdapter.findIndexOfFragmentByClass(DiagnosticsListFragment::class.java)
      if (index >= 0 && index < binding.tabs.tabCount) {
        binding.tabs.getTabAt(index)?.select()
      }
    }
  }

  fun handleDiagnosticsResultVisibility(errorVisible: Boolean) {
    runOnUiThread { pagerAdapter.diagnosticsFragment?.isEmpty = errorVisible }
  }

  fun handleSearchResultVisibility(errorVisible: Boolean) {
    runOnUiThread { pagerAdapter.searchResultFragment?.isEmpty = errorVisible }
  }

  fun setDiagnosticsAdapter(adapter: DiagnosticsAdapter) {
    runOnUiThread { pagerAdapter.diagnosticsFragment?.setAdapter(adapter) }
  }

  fun setSearchResultAdapter(adapter: SearchListAdapter) {
    runOnUiThread { pagerAdapter.searchResultFragment?.setAdapter(adapter) }
  }

  fun refreshSymbolInput(editor: CodeEditorView) {
    binding.symbolInput.refresh(editor.editor, forFile(editor.file))
  }

  fun onSoftInputChanged() {
    if (context !is Activity) {
      log.error("Bottom sheet is not attached to an activity!")
      return
    }
  
    binding.symbolInput.itemAnimator?.endAnimations()
  
    TransitionManager.beginDelayedTransition(
        binding.root,
        MaterialSharedAxis(MaterialSharedAxis.Y, false),
    )
  
    val activity = context as Activity
    val selectedTab = binding.tabs.selectedTabPosition
    val fragment = if (selectedTab >= 0) pagerAdapter.getFragmentAtIndex(selectedTab) else null
    
    val isOutputFragment = fragment is ShareableOutputFragment
    
    if (KeyboardUtils.isSoftInputVisible(activity)) {
      if (isOutputFragment) {
        binding.headerContainer.displayedChild = CHILD_SYMBOL_INPUT
      } else {
        binding.headerContainer.visibility = View.GONE
      }
    } else {
      if (isOutputFragment || behavior.state == BottomSheetBehavior.STATE_COLLAPSED) {
        binding.headerContainer.visibility = View.VISIBLE
        binding.headerContainer.displayedChild = CHILD_HEADER
      } else {
        binding.headerContainer.visibility = View.GONE
      }
    }
  }
  
  fun onTrimMemory(level: Int) {
    if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
      pagerAdapter.buildOutputFragment?.trimMemory(keepLatestLines = 500)
      pagerAdapter.logFragment?.trimMemory()
    }
  }

  fun setStatus(text: CharSequence, @GravityInt gravity: Int) {
    runOnUiThread {
      binding.buildStatus.let {
        it.statusText.gravity = android.view.Gravity.CENTER
        val resolved = if (text.isNullOrBlank()) {
          if (com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild) {
            "Default NDK Offline build is ready"
          } else {
            "Default Gradle build is ready"
          }
        } else {
          text
        }
        it.statusText.text = resolved
      }
    }
  }

  private fun shareFile(file: File) {
    shareFile(context, file, "text/plain")
  }

  @Suppress("DEPRECATION")
  private fun shareText(text: String?, type: String) {
    if (text == null || TextUtils.isEmpty(text)) {
      flashError(context.getString(string.msg_output_text_extraction_failed))
      return
    }
    val pd =
        android.app.ProgressDialog.show(
            context,
            null,
            context.getString(string.please_wait),
            true,
            false,
        )
    executeAsyncProvideError(
        Callable { writeTempFile(text, type) },
        CallbackWithError<File> { result: File?, error: Throwable? ->
          pd.dismiss()
          if (result == null || error != null) {
            log.warn("Unable to share output", error)
            return@CallbackWithError
          }
          shareFile(result)
        },
    )
  }


  private fun setupBlurEffect() {
      // Disabled RenderScript full-screen blur (40f radius) for smooth 60fps flat Obsidian rendering.
  }

  private fun writeTempFile(text: String, type: String): File {
    // use a common name to avoid multiple files
    val file: Path = context.filesDir.toPath().resolve("$type.txt")
    try {
      if (Files.exists(file)) {
        Files.delete(file)
      }
      Files.write(file, text.toByteArray(StandardCharsets.UTF_8), CREATE_NEW, WRITE)
    } catch (e: IOException) {
      log.error("Unable to write output to file", e)
    }
    return file.toFile()
  }
}
