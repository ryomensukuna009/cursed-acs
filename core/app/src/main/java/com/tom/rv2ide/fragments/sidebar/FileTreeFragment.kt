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
package com.tom.rv2ide.fragments.sidebar

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsCompat.Type.statusBars
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.blankj.utilcode.util.FileUtils
import com.blankj.utilcode.util.SizeUtils
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.ActionItem.Location.EDITOR_FILE_TREE
import com.tom.rv2ide.actions.ActionsRegistry
import com.tom.rv2ide.actions.filetree.FileClipboardManager
import com.tom.rv2ide.actions.internal.DefaultActionsRegistry
import com.tom.rv2ide.activities.FileBrowserActivity
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.adapters.viewholders.FileTreeViewHolder
import com.tom.rv2ide.adapters.viewholders.FileTreeViewHolder.TreeRowStateProvider
import com.tom.rv2ide.artificial.services.AgentExecutionService
import com.tom.rv2ide.databinding.BottomsheetGitCloneBinding
import com.tom.rv2ide.databinding.DialogFileSearchBinding
import com.tom.rv2ide.databinding.ItemSearchFileBinding
import com.tom.rv2ide.databinding.LayoutEditorFileTreeBinding
import com.tom.rv2ide.eventbus.events.editor.DocumentSaveEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentSelectedEvent
import com.tom.rv2ide.eventbus.events.file.FileCreationEvent
import com.tom.rv2ide.eventbus.events.file.FileDeletionEvent
import com.tom.rv2ide.eventbus.events.file.FileRenameEvent
import com.tom.rv2ide.eventbus.events.filetree.FileClickEvent
import com.tom.rv2ide.events.ExpandTreeNodeRequestEvent
import com.tom.rv2ide.events.ListProjectFilesRequestEvent
import com.tom.rv2ide.fragments.sheets.FileContextBottomSheet
import com.tom.rv2ide.fragments.sidebar.utils.FileTree.DialogProjectSettings
import com.tom.rv2ide.handlers.FileTreeActionHandler
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.projects.FileManager
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.tasks.TaskExecutor.executeAsync
import com.tom.rv2ide.tasks.callables.FileTreeCallable
import com.tom.rv2ide.tasks.callables.FileTreeCallable.SortMode
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.FileIconManager
import com.tom.rv2ide.utils.FileTreeGitStatusHelper
import com.tom.rv2ide.utils.FileTreeGitStatusHelper.GitFileBadge
import com.tom.rv2ide.utils.FolderExpansionStateManager
import com.tom.rv2ide.utils.doOnApplyWindowInsets
import com.tom.rv2ide.viewmodel.EditorViewModel
import com.tom.rv2ide.viewmodel.FileTreeViewModel
import com.unnamed.b.atv.model.TreeNode
import com.unnamed.b.atv.model.TreeNode.TreeNodeClickListener
import com.unnamed.b.atv.model.TreeNode.TreeNodeLongClickListener
import com.unnamed.b.atv.view.AndroidTreeView
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode.MAIN

class FileTreeFragment :
    BottomSheetDialogFragment(), TreeNodeClickListener, TreeNodeLongClickListener {

  private var binding: LayoutEditorFileTreeBinding? = null
  private var fileTreeView: AndroidTreeView? = null
  private var currentRootNode: TreeNode? = null
  private var selectedFile: File? = null
  private var selectedNode: TreeNode? = null
  private var activeOpenFilePath: String? = null

  private val viewModel by viewModels<FileTreeViewModel>(ownerProducer = { requireActivity() })
  private val editorViewModel by viewModels<EditorViewModel>(ownerProducer = { requireActivity() })

  private val gitBadgesMap = ConcurrentHashMap<String, GitFileBadge>()
  private val dirChildCountCache = ConcurrentHashMap<String, Int>()

  private var gitRefreshJob: Job? = null
  private var filterScanJob: Job? = null
  private var cachedFilterFiles: List<File> = emptyList()
  private var filterAdapter: FilteredFilesAdapter? = null
  private var isMultiSelectMode = false
  private val multiSelectedFiles = LinkedHashMap<String, File>()

  private val importDocumentLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
          importUriIntoTargetDir(uri)
        }
      }

  private var showHiddenFiles: Boolean
    get() =
        context
            ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getBoolean(KEY_SHOW_HIDDEN, true) ?: true
    set(value) {
      context
          ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          ?.edit()
          ?.putBoolean(KEY_SHOW_HIDDEN, value)
          ?.apply()
    }

  private var sortMode: SortMode
    get() {
      val name =
          context
              ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
              ?.getString(KEY_SORT_MODE, SortMode.NAME.name)
      return runCatching { SortMode.valueOf(name ?: SortMode.NAME.name) }
          .getOrDefault(SortMode.NAME)
    }
    set(value) {
      context
          ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          ?.edit()
          ?.putString(KEY_SORT_MODE, value.name)
          ?.apply()
    }

  private val rowStateProvider =
      object : TreeRowStateProvider {
        override fun isActiveOpenFile(file: File): Boolean {
          val activePath = activeOpenFilePath ?: return false
          return canonicalOrAbs(file) == activePath
        }

        override fun isOpenTabFile(file: File): Boolean {
          return openTabPaths.contains(canonicalOrAbs(file))
        }

        override fun isSelected(file: File): Boolean {
          val sel = selectedFile ?: return false
          return canonicalOrAbs(file) == canonicalOrAbs(sel)
        }

        override fun isMultiSelectMode(): Boolean = this@FileTreeFragment.isMultiSelectMode

        override fun isMultiSelected(file: File): Boolean {
          return multiSelectedFiles.containsKey(canonicalOrAbs(file))
        }

        override fun getGitBadge(file: File): GitFileBadge? {
          return gitBadgesMap[canonicalOrAbs(file)]
        }

        override fun getDirectoryChildCount(dir: File): Int? {
          return dirChildCountCache[dir.absolutePath]
        }

        override fun onRowMoreClicked(node: TreeNode, file: File) {
          selectedFile = file
          selectedNode = node
          updateSubtitlePath(file)
          refreshAllVisibleNodeStates()
          showContextSheetForFile(file, node)
        }

        override fun onChevronClicked(node: TreeNode, file: File) {
          toggleFolderExpandedOnly(node, file)
        }

        override fun onRowSwipeRename(node: TreeNode, file: File) {
          promptInlineRename(file)
        }

        override fun onRowSwipeDelete(node: TreeNode, file: File) {
          deleteFilesWithUndo(listOf(file))
        }
      }

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    if (!EventBus.getDefault().isRegistered(this)) {
      EventBus.getDefault().register(this)
    }

    binding = LayoutEditorFileTreeBinding.inflate(inflater, container, false)
    binding?.root?.doOnApplyWindowInsets { view, insets, _, _ ->
      insets.getInsets(statusBars()).apply { view.updatePadding(top = top + SizeUtils.dp2px(6f)) }
    }
    return binding!!.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    try {
      val pm = IProjectManager.getInstance()
      if (pm.isProjectOpened) {
        val rootFile = File(pm.projectDirPath)
        binding?.fileTreeLabel?.text = rootFile.name
        updateSubtitlePath(null)
      }
    } catch (_: Throwable) {}

    editorViewModel._displayedFile.observe(viewLifecycleOwner) { _ ->
      syncActiveOpenFile()
    }
    editorViewModel.observeFiles(viewLifecycleOwner) { _ ->
      syncActiveOpenFile()
    }
    syncActiveOpenFile()

    setupToolbarAndFilter()
    listProjectFiles()
  }

  @Volatile private var openTabPaths: Set<String> = emptySet()

  private fun syncActiveOpenFile() {
    val active =
        try {
          editorViewModel.getCurrentFile()
        } catch (_: Throwable) {
          null
        }
    activeOpenFilePath = active?.let { canonicalOrAbs(it) }
    openTabPaths =
        try {
          editorViewModel.getOpenedFiles().mapTo(HashSet()) { canonicalOrAbs(it) }
        } catch (_: Throwable) {
          emptySet()
        }
    if (selectedFile == null && active != null) {
      updateSubtitlePath(active)
    }
    refreshAllVisibleNodeStates()
    filterAdapter?.notifyDataSetChanged()
  }

  private fun setupToolbarAndFilter() {
    val b = binding ?: return
    val ctx = requireContext()

    TooltipCompat.setTooltipText(b.btnTreeFilter, "Search files")
    TooltipCompat.setTooltipText(b.btnTreeNewFile, "New file")
    TooltipCompat.setTooltipText(b.btnTreeNewFolder, "New folder")
    TooltipCompat.setTooltipText(b.btnTreeCollapseAll, "Collapse all")
    TooltipCompat.setTooltipText(b.refreshFilesBtn, "Refresh")
    TooltipCompat.setTooltipText(b.btnTreeOverflow, "More options")

    b.fileTreeSwipeRefresh.setColorSchemeColors(DesignTokens.accent(ctx))
    b.fileTreeSwipeRefresh.setProgressBackgroundColorSchemeColor(DesignTokens.surfaceRaised(ctx))
    b.fileTreeSwipeRefresh.setOnChildScrollUpCallback { _, _ ->
      if (b.filteredResultsList.visibility == View.VISIBLE) {
        b.filteredResultsList.canScrollVertically(-1)
      } else {
        (b.horizontalCroll.getChildAt(0) as? ScrollView)?.canScrollVertically(-1) == true
      }
    }
    b.fileTreeSwipeRefresh.setOnRefreshListener {
      saveTreeState()
      cachedFilterFiles = emptyList()
      listProjectFiles()
    }

    b.btnTreeFilter.setOnClickListener {
      if (b.fileTreeFilterContainer.visibility == View.VISIBLE) {
        closeInlineFilter()
      } else {
        openInlineFilter()
      }
    }

    b.btnTreeNewFile.setOnClickListener {
      val targetDir = resolveTargetDirectory() ?: return@setOnClickListener
      val targetNode = resolveNodeForFile(targetDir)
      dispatchTreeToolbarAction("ide.editor.fileTree.newFile", targetDir, targetNode)
    }

    b.btnTreeNewFolder.setOnClickListener {
      val targetDir = resolveTargetDirectory() ?: return@setOnClickListener
      val targetNode = resolveNodeForFile(targetDir)
      dispatchTreeToolbarAction("ide.editor.fileTree.newFolder", targetDir, targetNode)
    }

    b.btnTreeCollapseAll.setOnClickListener { collapseAllFolders() }

    b.refreshFilesBtn.setOnClickListener {
      saveTreeState()
      cachedFilterFiles = emptyList()
      b.loading.visibility = View.VISIBLE
      listProjectFiles()
    }

    b.btnTreeOverflow.setOnClickListener { anchor -> showTreeOverflowMenu(anchor) }

    b.btnClearTreeFilter.visibility = View.GONE
    b.btnClearTreeFilter.setOnClickListener { closeInlineFilter() }

    filterAdapter =
        FilteredFilesAdapter(
            onItemClick = { file -> openFileFromFilter(file) },
            onItemMore = { file -> showContextSheetForFile(file, resolveNodeForFile(file)) },
        )
    b.filteredResultsList.layoutManager = LinearLayoutManager(ctx)
    b.filteredResultsList.adapter = filterAdapter

    // Swipe gestures (right = Rename, left = Delete + Undo) on filtered search results
    val swipeCallback =
        object :
            ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
          override fun onMove(
              rv: RecyclerView,
              vh: RecyclerView.ViewHolder,
              target: RecyclerView.ViewHolder,
          ): Boolean = false

          override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
            val pos = vh.bindingAdapterPosition
            val targetFile = filterAdapter?.getFileAt(pos)
            filterAdapter?.notifyItemChanged(pos)
            if (targetFile != null && targetFile.exists()) {
              if (direction == ItemTouchHelper.RIGHT) {
                promptInlineRename(targetFile)
              } else if (direction == ItemTouchHelper.LEFT) {
                deleteFilesWithUndo(listOf(targetFile))
              }
            }
          }
        }
    ItemTouchHelper(swipeCallback).attachToRecyclerView(b.filteredResultsList)

    b.fileTreeFilterInput.addTextChangedListener(
        object : TextWatcher {
          override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

          override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

          override fun afterTextChanged(s: Editable?) {
            val q = s?.toString()?.trim().orEmpty()
            b.btnClearTreeFilter.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
            applyInlineFilter(q)
          }
        }
    )

    // Multi-Select Contextual Bar
    b.btnMultiClear.setOnClickListener { exitMultiSelectMode() }
    b.btnMultiCopy.setOnClickListener {
      val selected = deduplicateSelectionRoots(multiSelectedFiles.values)
      if (selected.isEmpty()) return@setOnClickListener
      if (selected.size == 1) FileClipboardManager.copy(selected.first())
      pickDestinationAndTransfer(selected, isMove = false)
    }
    b.btnMultiCut.setOnClickListener {
      val selected = deduplicateSelectionRoots(multiSelectedFiles.values)
      if (selected.isEmpty()) return@setOnClickListener
      if (selected.size == 1) FileClipboardManager.cut(selected.first())
      pickDestinationAndTransfer(selected, isMove = true)
    }
    b.btnMultiShare.setOnClickListener {
      shareFiles(multiSelectedFiles.values.filter { it.exists() })
    }
    b.btnMultiDelete.setOnClickListener {
      val selectedRoots = deduplicateSelectionRoots(multiSelectedFiles.values)
      if (selectedRoots.isEmpty()) return@setOnClickListener
      val totalSelected = multiSelectedFiles.values.count { it.exists() }
      confirmAndDeleteMultiple(selectedRoots, totalSelected)
    }

    // Empty folder CTA
    b.emptyFolderCreateBtn.setOnClickListener {
      val root = getProjectRootFile() ?: return@setOnClickListener
      dispatchTreeToolbarAction("ide.editor.fileTree.newFile", root, resolveNodeForFile(root))
    }

    // Floating Git Clone FAB (transparent overlay)
    TooltipCompat.setTooltipText(b.fabGitClone, "Clone Git repository")
    MotionHelper.attachPressSpring(b.fabGitClone)
    b.fabGitClone.setOnClickListener { showGitCloneBottomSheet() }
  }

  private fun openInlineFilter() {
    val b = binding ?: return
    val ctx = b.root.context
    if (!MotionHelper.isReduceMotionEnabled(ctx)) {
      TransitionManager.beginDelayedTransition(b.root, ChangeBounds().setDuration(140L))
    }
    b.fileTreeFilterContainer.visibility = View.VISIBLE
    b.fileTreeFilterInput.requestFocus()
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.showSoftInput(b.fileTreeFilterInput, InputMethodManager.SHOW_IMPLICIT)
    ensureFilterIndexLoaded()
  }

  private fun closeInlineFilter() {
    val b = binding ?: return
    val ctx = b.root.context
    if (!MotionHelper.isReduceMotionEnabled(ctx) && b.fileTreeFilterContainer.visibility == View.VISIBLE) {
      TransitionManager.beginDelayedTransition(b.root, ChangeBounds().setDuration(120L))
    }
    b.fileTreeFilterInput.setText("")
    b.btnClearTreeFilter.visibility = View.GONE
    b.fileTreeFilterContainer.visibility = View.GONE
    b.filteredResultsList.visibility = View.GONE
    b.emptyFilterView.visibility = View.GONE
    val isEmptyRoot = currentRootNode?.children?.firstOrNull()?.children?.isEmpty() == true
    b.horizontalCroll.visibility = if (isEmptyRoot) View.GONE else View.VISIBLE
    b.emptyFolderContainer.visibility = if (isEmptyRoot) View.VISIBLE else View.GONE
    b.fileTreeFilterCount.text = ""
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(b.fileTreeFilterInput.windowToken, 0)
  }

  private fun ensureFilterIndexLoaded(onReady: (() -> Unit)? = null) {
    if (cachedFilterFiles.isNotEmpty()) {
      onReady?.invoke()
      return
    }
    val projectDir = getProjectRootFile() ?: return
    filterScanJob?.cancel()
    filterScanJob =
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
          val collected = ArrayList<File>(256)
          val includeHidden = showHiddenFiles
          fun walk(dir: File) {
            val list = dir.listFiles() ?: return
            for (f in list) {
              val name = f.name
              if (!includeHidden && name.startsWith(".")) continue
              if (name == ".git" || name == ".gradle" || name == "build" || name == ".cxx") continue
              collected.add(f)
              if (f.isDirectory) walk(f)
            }
          }
          walk(projectDir)
          FileTreeCallable.sortFiles(collected.toTypedArray(), sortMode)
          cachedFilterFiles = collected
          withContext(Dispatchers.Main) {
            if (!isAdded || binding == null) return@withContext
            val currentQ = binding?.fileTreeFilterInput?.text?.toString()?.trim().orEmpty()
            if (currentQ.isNotEmpty()) {
              applyInlineFilter(currentQ)
            }
            onReady?.invoke()
          }
        }
  }

  private fun applyInlineFilter(query: String) {
    val b = binding ?: return
    if (query.isEmpty()) {
      b.filteredResultsList.visibility = View.GONE
      b.emptyFilterView.visibility = View.GONE
      b.horizontalCroll.visibility = View.VISIBLE
      b.fileTreeFilterCount.text = ""
      return
    }

    b.horizontalCroll.visibility = View.GONE
    b.filteredResultsList.visibility = View.VISIBLE

    if (cachedFilterFiles.isEmpty()) {
      ensureFilterIndexLoaded()
      return
    }

    val projectDir = getProjectRootFile()
    val matches =
        cachedFilterFiles
            .asSequence()
            .filter { f ->
              val rel =
                  if (projectDir != null) {
                    f.absolutePath.removePrefix(projectDir.absolutePath).trimStart(File.separatorChar)
                  } else {
                    f.name
                  }
              f.name.contains(query, ignoreCase = true) || rel.contains(query, ignoreCase = true)
            }
            .sortedWith(
                compareBy<File> { !it.name.startsWith(query, ignoreCase = true) }
                    .thenBy { !it.name.contains(query, ignoreCase = true) }
                    .thenBy { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
            .take(120)
            .toList()

    filterAdapter?.submit(matches, projectDir)
    b.fileTreeFilterCount.text = matches.size.toString()
    b.emptyFilterView.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
  }

  private fun openFileFromFilter(file: File) {
    selectedFile = file
    updateSubtitlePath(file)
    if (file.isDirectory) {
      closeInlineFilter()
      revealFile(file)
      return
    }
    val ev = FileClickEvent(file)
    ev.put(Context::class.java, requireContext())
    EventBus.getDefault().post(ev)
  }

  private data class DropdownRow(
      val label: String,
      val iconRes: Int,
      val checked: Boolean = false,
      val onClick: () -> Unit,
  )

  private fun showAnchoredDropdown(anchor: View, rows: List<DropdownRow>) {
    val ctx = requireContext()
    val d = DesignTokens.dp(ctx, 1)
    lateinit var popup: PopupWindow
    val container =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(d * 6, d * 6, d * 6, d * 6)
          background =
              DesignTokens.roundedSurface(
                  ctx,
                  fillColor = DesignTokens.surfaceRaised(ctx),
                  strokeColor = DesignTokens.border(ctx),
                  cornerDp = DesignTokens.RADIUS_CARD_DP,
                  strokeDp = 1,
              )
        }
    for (rowData in rows) {
      val itemRow =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = DesignTokens.dp(ctx, 44)
            setPadding(DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 6), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 6))
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            setOnClickListener {
              popup.dismiss()
              rowData.onClick()
            }
          }
      itemRow.addView(
          ImageView(ctx).apply {
            setImageResource(rowData.iconRes)
            imageTintList =
                ColorStateList.valueOf(
                    if (rowData.checked) DesignTokens.accent(ctx) else DesignTokens.textSecondary(ctx)
                )
            layoutParams =
                LinearLayout.LayoutParams(DesignTokens.dp(ctx, 18), DesignTokens.dp(ctx, 18)).apply {
                  marginEnd = DesignTokens.dp(ctx, 10)
                }
          }
      )
      itemRow.addView(
          TextView(ctx).apply {
            text = rowData.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface =
                if (rowData.checked) DesignTokens.figtreeSemibold(ctx)
                else DesignTokens.figtreeMedium(ctx)
            setTextColor(
                if (rowData.checked) DesignTokens.accent(ctx) else DesignTokens.textPrimary(ctx)
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )
      if (rowData.checked) {
        itemRow.addView(
            ImageView(ctx).apply {
              setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_check)
              imageTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
              layoutParams =
                  LinearLayout.LayoutParams(DesignTokens.dp(ctx, 16), DesignTokens.dp(ctx, 16)).apply {
                    marginStart = DesignTokens.dp(ctx, 8)
                  }
            }
        )
      }
      container.addView(itemRow)
    }

    popup =
        PopupWindow(
                container,
                DesignTokens.dp(ctx, 232),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true,
            )
            .apply {
              elevation = DesignTokens.dpF(ctx, 8f)
              setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
              isOutsideTouchable = true
            }
    popup.showAsDropDown(anchor, 0, DesignTokens.dp(ctx, 4), Gravity.END)
  }

  private fun showSortMenu(anchor: View) {
    fun applySort(mode: SortMode) {
      sortMode = mode
      cachedFilterFiles = emptyList()
      saveTreeState()
      listProjectFiles()
    }
    showAnchoredDropdown(
        anchor,
        listOf(
            DropdownRow(
                "Name (A–Z)",
                drawable.ic_lucide_arrow_up_down,
                sortMode == SortMode.NAME,
            ) { applySort(SortMode.NAME) },
            DropdownRow(
                "Type (Extension)",
                drawable.ic_lucide_file_code_2,
                sortMode == SortMode.TYPE,
            ) { applySort(SortMode.TYPE) },
            DropdownRow(
                "Modified (Newest)",
                drawable.ic_lucide_history,
                sortMode == SortMode.MODIFIED,
            ) { applySort(SortMode.MODIFIED) },
        ),
    )
  }

  private fun showTreeOverflowMenu(anchor: View) {
    showAnchoredDropdown(
        anchor,
        listOf(
            DropdownRow(
                "Show Hidden Files",
                drawable.ic_lucide_eye,
                showHiddenFiles,
            ) {
              showHiddenFiles = !showHiddenFiles
              cachedFilterFiles = emptyList()
              saveTreeState()
              listProjectFiles()
            },
            DropdownRow("Sort Files…", drawable.ic_lucide_arrow_up_down) {
              showSortMenu(anchor)
            },
            DropdownRow("Import File", drawable.ic_lucide_upload) {
              importDocumentLauncher.launch(arrayOf("*/*"))
            },
            DropdownRow("Search All Project Files", drawable.ic_lucide_search) {
              showFileSearchDialog()
            },
            DropdownRow("Open System File Browser", drawable.ic_lucide_folder_open) {
              startActivity(Intent(requireContext(), FileBrowserActivity::class.java))
            },
            DropdownRow("Project Backup & Settings", drawable.ic_lucide_sliders_horizontal) {
              DialogProjectSettings(requireContext()).show()
            },
        ),
    )
  }

  private fun collapseAllFolders() {
    val root = currentRootNode ?: return
    val tree = fileTreeView ?: return
    val projectRoot = root.children.firstOrNull() ?: return
    for (child in projectRoot.children) {
      if (child.isExpanded) {
        tree.collapseNode(child, true)
        updateChevronTreeRecursive(child)
      }
    }
    try {
      val ctx = context
      val pm = IProjectManager.getInstance()
      if (ctx != null && pm.isProjectOpened) {
        FolderExpansionStateManager.saveExpandedPaths(ctx, pm.projectDirPath, emptySet())
      }
    } catch (_: Throwable) {}
    viewModel.saveState(null)
  }

  private fun updateChevronTreeRecursive(node: TreeNode) {
    (node.viewHolder as? FileTreeViewHolder)?.updateChevronImmediate(node.isExpanded)
    for (c in node.children) {
      updateChevronTreeRecursive(c)
    }
  }

  private fun updateSubtitlePath(file: File?) {
    val b = binding ?: return
    val ctx = b.root.context
    val root = getProjectRootFile()
    if (root == null) {
      b.fileTreeSubtitle.text = "EXPLORER"
      b.fileTreeBreadcrumbRow.removeAllViews()
      return
    }
    val target = if (file != null && file.exists()) file else root
    val rel =
        runCatching {
              val r =
                  target.canonicalFile
                      .relativeTo(root.canonicalFile)
                      .path
                      .replace(File.separatorChar, '/')
              if (r.isBlank()) root.name else r
            }
            .getOrDefault(target.name)
    b.fileTreeSubtitle.text = rel

    // Populate interactive clickable breadcrumb strip
    val row = b.fileTreeBreadcrumbRow
    row.removeAllViews()

    val chain = ArrayList<File>()
    var cur: File? = target.canonicalFile
    val rootCanon = runCatching { root.canonicalFile }.getOrDefault(root)
    if (cur != null && cur.path.startsWith(rootCanon.path)) {
      while (cur != null && cur.path != rootCanon.path) {
        chain.add(cur)
        cur = cur.parentFile
      }
    }
    chain.add(rootCanon)
    chain.reverse()

    chain.forEachIndexed { idx, segmentFile ->
      val isLast = idx == chain.lastIndex
      val label =
          TextView(ctx).apply {
            text = segmentFile.name.ifBlank { "/" }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface =
                if (isLast) DesignTokens.figtreeSemibold(ctx)
                else DesignTokens.figtreeMedium(ctx)
            setTextColor(
                if (isLast) DesignTokens.accent(ctx) else DesignTokens.textSecondary(ctx)
            )
            setPadding(
                DesignTokens.dp(ctx, 4),
                DesignTokens.dp(ctx, 4),
                DesignTokens.dp(ctx, 4),
                DesignTokens.dp(ctx, 4),
            )
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            setOnClickListener {
              selectedFile = segmentFile
              selectedNode = resolveNodeForFile(segmentFile)
              updateSubtitlePath(segmentFile)
              if (segmentFile.isDirectory) {
                revealFile(segmentFile)
              } else {
                refreshAllVisibleNodeStates()
              }
            }
          }
      row.addView(label)

      if (!isLast) {
        row.addView(
            ImageView(ctx).apply {
              setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_chevron_right)
              imageTintList = ColorStateList.valueOf(DesignTokens.textSecondary(ctx))
              layoutParams =
                  LinearLayout.LayoutParams(
                      DesignTokens.dp(ctx, 12),
                      DesignTokens.dp(ctx, 12),
                  )
            }
        )
      }
    }

    b.fileTreeBreadcrumbScroll.post {
      b.fileTreeBreadcrumbScroll.fullScroll(View.FOCUS_RIGHT)
    }
  }

  private fun refreshAllVisibleNodeStates() {
    val root = currentRootNode ?: return
    fun walk(node: TreeNode) {
      (node.viewHolder as? FileTreeViewHolder)?.refreshVisualState()
      for (c in node.children) {
        walk(c)
      }
    }
    walk(root)
  }

  private fun refreshGitStatusAsync() {
    val projectDirPath =
        try {
          val pm = IProjectManager.getInstance()
          if (pm.isProjectOpened) pm.projectDirPath else null
        } catch (_: Throwable) {
          null
        } ?: return

    gitRefreshJob?.cancel()
    gitRefreshJob =
        viewLifecycleOwner.lifecycleScope.launch {
          val statusMap = FileTreeGitStatusHelper.loadStatusMap(projectDirPath)
          if (!isAdded || binding == null) return@launch
          gitBadgesMap.clear()
          gitBadgesMap.putAll(statusMap)
          refreshAllVisibleNodeStates()
          filterAdapter?.notifyDataSetChanged()
        }
  }

  private fun getProjectRootFile(): File? {
    val pm = IProjectManager.getInstance()
    if (!pm.isProjectOpened) return null
    val path = runCatching { pm.projectDirPath }.getOrNull() ?: return null
    return File(path).takeIf { it.exists() }
  }

  private fun resolveTargetDirectory(): File? {
    val sel = selectedFile?.takeIf { it.exists() }
    if (sel != null) {
      return if (sel.isDirectory) sel else sel.parentFile
    }
    return getProjectRootFile()
  }

  private fun resolveNodeForFile(file: File): TreeNode? {
    val selNode = selectedNode
    val selVal = selNode?.value as? File
    if (selNode != null && selVal != null && canonicalOrAbs(selVal) == canonicalOrAbs(file)) {
      return selNode
    }
    val root = currentRootNode ?: return null
    val targetPath = canonicalOrAbs(file)
    fun find(node: TreeNode): TreeNode? {
      val f = node.value as? File
      if (f != null && canonicalOrAbs(f) == targetPath) return node
      for (child in node.children) {
        find(child)?.let { return it }
      }
      return null
    }
    return find(root) ?: root.children.firstOrNull()
  }

  private fun dispatchTreeToolbarAction(actionId: String, targetFile: File, targetNode: TreeNode?) {
    val ctx: Context = activity ?: context ?: return
    val registry = ActionsRegistry.getInstance() as? DefaultActionsRegistry ?: return
    val action = registry.findAction(EDITOR_FILE_TREE, actionId) ?: return
    val data =
        ActionData().apply {
          put(Context::class.java, ctx)
          put(File::class.java, targetFile)
          put(TreeNode::class.java, targetNode ?: currentRootNode?.children?.firstOrNull())
        }
    action.prepare(data)
    if (action.enabled && action.visible) {
      registry.executeAction(action, data)
    }
  }

  private fun showContextSheetForFile(file: File, node: TreeNode?) {
    val host = activity as? EditorHandlerActivity ?: return
    val sheet = FileContextBottomSheet()
    sheet.configure(file, node) { targetNode, targetFile ->
      onClick(targetNode, targetFile)
    }
    sheet.show(host.supportFragmentManager, FileTreeActionHandler.TAG_FILE_OPTIONS_FRAGMENT)
  }

  /**
   * Expands ancestor directories, highlights, and scrolls to [target] in the File Manager tree.
   */
  fun revealFile(target: File) {
    if (!target.exists() || binding == null) return
    val projectRoot = getProjectRootFile() ?: return
    val rootNode = currentRootNode ?: return
    val projectNode = rootNode.children.firstOrNull() ?: return

    val targetCanon = canonicalOrAbs(target)
    val rootCanon = canonicalOrAbs(projectRoot)
    if (!targetCanon.startsWith(rootCanon)) return

    // Build chain of ancestor directories from projectRoot down to target's parent
    val chain = ArrayList<File>()
    var cur: File? = if (target.isDirectory) target else target.parentFile
    while (cur != null && canonicalOrAbs(cur) != rootCanon) {
      chain.add(cur)
      cur = cur.parentFile
    }
    chain.reverse()

    selectedFile = target
    updateSubtitlePath(target)

    fun stepExpand(parentNode: TreeNode, idx: Int) {
      if (binding == null) return
      if (idx >= chain.size) {
        val found = resolveNodeForFile(target)
        selectedNode = found
        refreshAllVisibleNodeStates()
        scrollToTreeNode(found)
        return
      }
      val wantedPath = canonicalOrAbs(chain[idx])
      val match =
          parentNode.children.firstOrNull { child ->
            val cf = child.value as? File ?: return@firstOrNull false
            canonicalOrAbs(cf) == wantedPath
          } ?: return

      if (match.isExpanded) {
        stepExpand(match, idx + 1)
      } else {
        setLoading(match)
        listNode(match) {
          expandNode(match, false)
          stepExpand(match, idx + 1)
        }
      }
    }

    if (!projectNode.isExpanded) {
      expandNode(projectNode, false)
    }
    stepExpand(projectNode, 0)
  }

  private fun scrollToTreeNode(node: TreeNode?) {
    val holderView = (node?.viewHolder as? FileTreeViewHolder)?.view ?: return
    holderView.post {
      val b = binding ?: return@post
      val treeScroll = b.horizontalCroll.getChildAt(0) as? ScrollView
      if (treeScroll != null) {
        val loc = IntArray(2)
        val scrollLoc = IntArray(2)
        holderView.getLocationInWindow(loc)
        treeScroll.getLocationInWindow(scrollLoc)
        val relY = loc[1] - scrollLoc[1] + treeScroll.scrollY - SizeUtils.dp2px(48f)
        treeScroll.smoothScrollTo(0, relY.coerceAtLeast(0))
      }
    }
  }

  override fun onPause() {
    super.onPause()
    try {
      saveCurrentExpandedState()
    } catch (_: Throwable) {}
  }

  override fun onDestroyView() {
    gitRefreshJob?.cancel()
    filterScanJob?.cancel()
    try {
      saveCurrentExpandedState()
    } catch (_: Throwable) {}
    super.onDestroyView()
    try {
      EventBus.getDefault().unregister(this)
    } catch (_: Throwable) {}

    try {
      saveTreeState()
    } catch (_: Throwable) {}

    binding = null
    fileTreeView = null
    currentRootNode = null
  }

  override fun onDestroy() {
    super.onDestroy()
    try {
      com.tom.rv2ide.utils.EditorSidebarActions.removeFragmentFromCache(
          "ide.editor.sidebar.fileTree"
      )
    } catch (_: Throwable) {}
  }

  fun saveTreeState() {
    try {
      saveCurrentExpandedState()
      viewModel.saveState(fileTreeView)
    } catch (_: Throwable) {}
  }

  private fun saveCurrentExpandedState() {
    try {
      val ctx = context ?: return
      val pm = IProjectManager.getInstance()
      if (!pm.isProjectOpened) return
      val projectDirPath = try { pm.projectDirPath } catch (_: Throwable) { null } ?: return
      val root = currentRootNode ?: return
      val set = mutableSetOf<String>()
      fun collect(node: TreeNode) {
        for (child in node.children) {
          val f = child.value as? File
          if (f != null && f.isDirectory && child.isExpanded) {
            set.add(f.absolutePath)
            collect(child)
          }
        }
      }
      collect(root)
      val treeScroll = binding?.horizontalCroll?.getChildAt(0) as? ScrollView
      val scrollY = treeScroll?.scrollY ?: FolderExpansionStateManager.getScrollY(ctx, projectDirPath)
      FolderExpansionStateManager.saveTreeState(ctx, projectDirPath, set, scrollY)
    } catch (_: Throwable) {}
  }

  override fun onClick(node: TreeNode, p2: Any) {
    val file = p2 as File
    if (!file.exists()) {
      return
    }
    if (isMultiSelectMode) {
      toggleMultiSelectSelection(node, file)
      return
    }

    selectedFile = file
    selectedNode = node
    updateSubtitlePath(file)
    refreshAllVisibleNodeStates()

    if (file.isDirectory) {
      if (node.isExpanded) {
        collapseNode(node)
      } else {
        setLoading(node)
        listNode(node) { expandNode(node) }
      }
    }
    val event = FileClickEvent(file)
    event.put(Context::class.java, requireContext())
    EventBus.getDefault().post(event)
  }

  private fun toggleFolderExpandedOnly(node: TreeNode, file: File) {
    if (!file.isDirectory) return
    if (node.isExpanded) {
      collapseNode(node)
    } else {
      setLoading(node)
      listNode(node) { expandNode(node) }
    }
  }

  private fun updateChevron(node: TreeNode) {
    if (node.viewHolder is FileTreeViewHolder) {
      (node.viewHolder as FileTreeViewHolder).updateChevron(node.isExpanded)
    }
  }

  private fun expandNode(node: TreeNode, animate: Boolean = true) {
    if (fileTreeView == null || binding == null) {
      return
    }
    if (animate) {
      TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds().setDuration(140L))
    }
    fileTreeView!!.expandNode(node)
    updateChevron(node)
  }

  private fun collapseNode(node: TreeNode, animate: Boolean = true) {
    if (fileTreeView == null || binding == null) {
      return
    }
    if (animate) {
      TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds().setDuration(140L))
    }
    fileTreeView!!.collapseNode(node)
    updateChevron(node)
  }

  private fun setLoading(node: TreeNode) {
    if (node.viewHolder is FileTreeViewHolder) {
      (node.viewHolder as FileTreeViewHolder).setLoading(true)
    }
  }

  private fun listNode(node: TreeNode, whenDone: Runnable) {
    node.children.clear()
    node.isExpanded = false
    val includeHidden = showHiddenFiles
    val mode = sortMode
    executeAsync({
      val raw =
          if (includeHidden) {
            node.value.listFiles()
          } else {
            node.value.listFiles(FileTreeCallable.HiddenFilesFilter())
          } ?: return@executeAsync null
      dirChildCountCache[node.value.absolutePath] = raw.size
      listFilesForNode(raw, node, includeHidden, mode)

      // Auto-compact single-directory package chains (AndroidIDE / IntelliJ convention)
      var temp = node
      while (temp.size() == 1) {
        temp = temp.childAt(0)
        if (!temp.value.isDirectory) {
          break
        }
        val childRaw =
            if (includeHidden) {
              temp.value.listFiles()
            } else {
              temp.value.listFiles(FileTreeCallable.HiddenFilesFilter())
            } ?: continue
        dirChildCountCache[temp.value.absolutePath] = childRaw.size
        listFilesForNode(childRaw, temp, includeHidden, mode)
        temp.isExpanded = true
      }
      null
    }) {
      if (binding != null) {
        whenDone.run()
      }
    }
  }

  private fun listFilesForNode(
      files: Array<File>,
      parent: TreeNode,
      includeHidden: Boolean,
      mode: SortMode,
  ) {
    FileTreeCallable.sortFiles(files, mode)
    for (file in files) {
      if (file.isDirectory) {
        val childList =
            if (includeHidden) file.list() else file.list { _, name -> !name.startsWith(".") }
        if (childList != null) {
          dirChildCountCache[file.absolutePath] = childList.size
        }
      }
      val node = TreeNode(file)
      node.viewHolder = FileTreeViewHolder(context, rowStateProvider)
      parent.addChild(node, false)
    }
  }

  override fun onLongClick(node: TreeNode, value: Any): Boolean {
    val file = value as File
    isMultiSelectMode = true
    toggleMultiSelectSelection(node, file)
    return true
  }

  private fun toggleMultiSelectSelection(node: TreeNode, file: File) {
    val key = canonicalOrAbs(file)
    if (multiSelectedFiles.containsKey(key)) {
      deselectFileAndDescendants(file, key)
    } else {
      selectFileAndDescendants(node, file, key)
    }
    if (multiSelectedFiles.isEmpty()) {
      exitMultiSelectMode()
    } else {
      selectedFile = file
      selectedNode = node
      updateSubtitlePath(file)
      updateMultiSelectBar()
      refreshAllVisibleNodeStates()
    }
  }

  private fun selectFileAndDescendants(node: TreeNode, file: File, rootKey: String) {
    multiSelectedFiles[rootKey] = file
    // Synchronously mark already-loaded child TreeNodes so expanded children update immediately.
    fun markLoadedChildren(parentNode: TreeNode) {
      for (child in parentNode.children) {
        val childFile = child.value as? File ?: continue
        multiSelectedFiles[canonicalOrAbs(childFile)] = childFile
        if (childFile.isDirectory && child.children.isNotEmpty()) {
          markLoadedChildren(child)
        }
      }
    }
    markLoadedChildren(node)

    if (!file.isDirectory) return
    val includeHidden = showHiddenFiles
    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
      val collected = ArrayList<Pair<String, File>>()
      runCatching {
        file.walkTopDown()
            .onEnter { dir ->
              dir == file || (includeHidden || !dir.name.startsWith("."))
            }
            .forEach { entry ->
              if (entry == file) return@forEach
              if (!includeHidden && entry.name.startsWith(".")) return@forEach
              collected.add(canonicalOrAbs(entry) to entry)
            }
      }
      withContext(Dispatchers.Main) {
        if (!isAdded || !isMultiSelectMode || !multiSelectedFiles.containsKey(rootKey)) {
          return@withContext
        }
        for ((k, entry) in collected) {
          multiSelectedFiles[k] = entry
        }
        updateMultiSelectBar()
        refreshAllVisibleNodeStates()
      }
    }
  }

  private fun deselectFileAndDescendants(file: File, rootKey: String) {
    multiSelectedFiles.remove(rootKey)
    if (file.isDirectory) {
      val childPrefix = "$rootKey${File.separator}"
      val it = multiSelectedFiles.keys.iterator()
      while (it.hasNext()) {
        val existingKey = it.next()
        if (existingKey == rootKey || existingKey.startsWith(childPrefix)) {
          it.remove()
        }
      }
    }
    // Also uncheck any selected ancestor directory since its full subtree is no longer selected.
    val itAnc = multiSelectedFiles.entries.iterator()
    while (itAnc.hasNext()) {
      val (existingKey, existingFile) = itAnc.next()
      if (existingFile.isDirectory && rootKey.startsWith("$existingKey${File.separator}")) {
        itAnc.remove()
      }
    }
  }

  private fun deduplicateSelectionRoots(files: Collection<File>): List<File> {
    val valid =
        files
            .filter { it.exists() }
            .map { it to canonicalOrAbs(it) }
            .distinctBy { it.second }
            .sortedBy { it.second.length }
    val roots = ArrayList<File>(valid.size)
    val selectedDirPrefixes = ArrayList<String>()
    for ((file, canon) in valid) {
      val coveredByParent =
          selectedDirPrefixes.any { prefix -> canon == prefix.dropLast(1) || canon.startsWith(prefix) }
      if (!coveredByParent) {
        roots.add(file)
        if (file.isDirectory) {
          selectedDirPrefixes.add("$canon${File.separator}")
        }
      }
    }
    return roots
  }

  private fun exitMultiSelectMode() {
    isMultiSelectMode = false
    multiSelectedFiles.clear()
    updateMultiSelectBar()
    refreshAllVisibleNodeStates()
  }

  private fun updateMultiSelectBar() {
    val b = binding ?: return
    val visible = isMultiSelectMode && multiSelectedFiles.isNotEmpty()
    b.tvMultiSelectCount.text = "${multiSelectedFiles.size} selected"
    if (visible && b.fileTreeMultiSelectBar.visibility != View.VISIBLE) {
      if (!MotionHelper.isReduceMotionEnabled(b.root.context)) {
        TransitionManager.beginDelayedTransition(b.root, ChangeBounds().setDuration(150L))
      }
      b.fileTreeMultiSelectBar.visibility = View.VISIBLE
    } else if (!visible && b.fileTreeMultiSelectBar.visibility == View.VISIBLE) {
      b.fileTreeMultiSelectBar.visibility = View.GONE
    }
  }

  private fun promptInlineRename(file: File) {
    val ctx = context ?: return
    val shell = CursedDialogHelper.createDialogShell(ctx)
    shell.addView(
        CursedDialogHelper.createHeader(
            ctx,
            title = if (file.isDirectory) "Rename Folder" else "Rename File",
            subtitle = file.parentFile?.name,
        )
    )
    val input =
        CursedDialogHelper.createInput(ctx, "Enter new name", file.name).apply {
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 14) }
        }
    shell.addView(input)

    val errView =
        TextView(ctx).apply {
          setTextColor(DesignTokens.error(ctx))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          typeface = DesignTokens.figtreeMedium(ctx)
          visibility = View.GONE
          setPadding(0, DesignTokens.dp(ctx, 6), 0, 0)
        }
    shell.addView(errView)

    var dialog: androidx.appcompat.app.AlertDialog? = null
    val btnRow =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 16) }
        }
    btnRow.addView(
        CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
          dialog?.dismiss()
        }.apply {
          (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8)
        }
    )
    btnRow.addView(
        CursedDialogHelper.createPillButton(ctx, "Rename", CursedDialogHelper.ButtonRole.PRIMARY) {
          val newName = input.text?.toString()?.trim().orEmpty()
          when {
            newName.isEmpty() || newName.contains('/') || newName.contains('\\') -> {
              errView.text = "Enter a valid file or folder name."
              errView.visibility = View.VISIBLE
            }
            newName == file.name -> {
              dialog?.dismiss()
            }
            else -> {
              val dest = File(file.parentFile, newName)
              if (dest.exists() && dest.absolutePath != file.absolutePath) {
                errView.text = "\"$newName\" already exists here."
                errView.visibility = View.VISIBLE
                return@createPillButton
              }
              dialog?.dismiss()
              viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val ok = FileUtils.rename(file, newName)
                withContext(Dispatchers.Main) {
                  if (!isAdded) return@withContext
                  if (ok) {
                    val ev = FileRenameEvent(file, dest)
                    ev.put(Context::class.java, ctx)
                    FileManager.onFileRenamed(ev)
                    EventBus.getDefault().post(ev)
                    cachedFilterFiles = emptyList()
                    listProjectFiles()
                    CursedToast.success(ctx, "Renamed to $newName")
                  } else {
                    CursedToast.error(ctx, "Could not rename ${file.name}")
                  }
                }
              }
            }
          }
        }
    )
    shell.addView(btnRow)
    dialog = CursedDialogHelper.showCustomDialog(ctx, shell, softInputAdjustResize = true)
    input.selectAll()
  }

  private fun confirmAndDeleteMultiple(files: List<File>, totalSelectedCount: Int = files.size) {
    val ctx = context ?: return
    val displayCount = totalSelectedCount.coerceAtLeast(files.size)
    val shell = CursedDialogHelper.createDialogShell(ctx)
    shell.addView(
        CursedDialogHelper.createHeader(
            ctx,
            title = if (files.size == 1 && displayCount == 1) {
              "Delete ${files.first().name}?"
            } else {
              "Delete $displayCount items?"
            },
            subtitle = "You can undo immediately after deleting.",
        )
    )
    var dialog: androidx.appcompat.app.AlertDialog? = null
    val btnRow =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 18) }
        }
    btnRow.addView(
        CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
          dialog?.dismiss()
        }.apply {
          (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8)
        }
    )
    btnRow.addView(
        CursedDialogHelper.createPillButton(ctx, "Delete", CursedDialogHelper.ButtonRole.DANGER) {
          dialog?.dismiss()
          exitMultiSelectMode()
          deleteFilesWithUndo(files)
        }
    )
    shell.addView(btnRow)
    dialog = CursedDialogHelper.showCustomDialog(ctx, shell)
  }

  private fun deleteFilesWithUndo(files: List<File>) {
    val ctx = context ?: return
    val valid = files.filter { it.exists() }
    if (valid.isEmpty()) return

    val host = activity as? EditorHandlerActivity
    val backupRoot = File(ctx.cacheDir, "file_undo_${System.nanoTime()}").apply { mkdirs() }

    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
      val movedPairs = ArrayList<Pair<File, File>>()
      for ((idx, src) in valid.withIndex()) {
        val backup = File(backupRoot, "${idx}_${src.name}")
        val copied =
            runCatching {
                  src.copyRecursively(backup, overwrite = true) && src.deleteRecursively()
                }
                .getOrDefault(false)
        if (copied) {
          movedPairs.add(src to backup)
        }
      }

      withContext(Dispatchers.Main) {
        if (!isAdded) return@withContext
        for ((src, _) in movedPairs) {
          val ev = FileDeletionEvent(src)
          ev.put(Context::class.java, ctx)
          FileManager.onFileDeleted(ev)
          EventBus.getDefault().post(ev)
          host?.getEditorForFile(src)?.let { frag ->
            host.closeFile(host.findIndexOfEditorByFile(frag.file))
          }
        }
        cachedFilterFiles = emptyList()
        listProjectFiles()

        if (movedPairs.isEmpty()) {
          backupRoot.deleteRecursively()
          CursedToast.error(ctx, "Delete failed")
          return@withContext
        }

        val label =
            if (movedPairs.size == 1) "Deleted ${movedPairs.first().first.name}"
            else "Deleted ${movedPairs.size} items"
        CursedToast.undo(ctx, label) {
          viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            for ((orig, backup) in movedPairs) {
              if (backup.exists()) {
                orig.parentFile?.mkdirs()
                runCatching { backup.copyRecursively(orig, overwrite = true) }
              }
            }
            backupRoot.deleteRecursively()
            withContext(Dispatchers.Main) {
              cachedFilterFiles = emptyList()
              listProjectFiles()
              CursedToast.success(ctx, "Restored")
            }
          }
        }
      }
    }
  }

  private fun pickDestinationAndTransfer(files: List<File>, isMove: Boolean) {
    val ctx = context ?: return
    val root = getProjectRootFile() ?: return
    val dirs = ArrayList<File>().apply { add(root) }
    fun collectDirs(dir: File, depth: Int) {
      if (depth > 4 || dirs.size > 80) return
      val kids = dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".git") && it.name != "build" }
          ?.sortedBy { it.name.lowercase() } ?: return
      for (k in kids) {
        dirs.add(k)
        collectDirs(k, depth + 1)
      }
    }
    collectDirs(root, 0)

    val shell = CursedDialogHelper.createDialogShell(ctx)
    shell.addView(
        CursedDialogHelper.createHeader(
            ctx,
            title = if (isMove) "Move ${files.size} item(s) to..." else "Copy ${files.size} item(s) to...",
            subtitle = "Choose target folder",
        )
    )

    lateinit var dialog: androidx.appcompat.app.AlertDialog
    val listView = ScrollView(ctx).apply {
      layoutParams =
          LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  DesignTokens.dp(ctx, 280),
              )
              .apply { topMargin = DesignTokens.dp(ctx, 12) }
    }
    val inner = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    for (dir in dirs) {
      val rel =
          if (dir.absolutePath == root.absolutePath) "/ (${root.name})"
          else dir.absolutePath.removePrefix(root.absolutePath).trimStart(File.separatorChar)
      val row =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = DesignTokens.dp(ctx, 44)
            setPadding(DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 6), DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 6))
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            setOnClickListener {
              dialog.dismiss()
              transferFiles(files, dir, isMove)
            }
          }
      row.addView(
          ImageView(ctx).apply {
            setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_folder)
            imageTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
            layoutParams =
                LinearLayout.LayoutParams(DesignTokens.dp(ctx, 18), DesignTokens.dp(ctx, 18)).apply {
                  marginEnd = DesignTokens.dp(ctx, 10)
                }
          }
      )
      row.addView(
          TextView(ctx).apply {
            text = rel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = DesignTokens.figtreeMedium(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
          }
      )
      inner.addView(row)
    }
    listView.addView(inner)
    shell.addView(listView)
    shell.addView(
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 12) }
          addView(
              CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
                dialog.dismiss()
              }
          )
        }
    )
    dialog = CursedDialogHelper.showCustomDialog(ctx, shell)
  }

  private fun transferFiles(files: List<File>, destDir: File, isMove: Boolean) {
    val ctx = context ?: return
    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
      var count = 0
      val destCanon = canonicalOrAbs(destDir)
      for (src in files) {
        if (!src.exists()) continue
        val srcCanon = canonicalOrAbs(src)
        if (src.isDirectory && (destCanon == srcCanon || destCanon.startsWith("$srcCanon${File.separator}"))) {
          continue
        }
        var target = File(destDir, src.name)
        var suffix = 1
        while (target.exists()) {
          val base = src.nameWithoutExtension
          val ext = if (src.extension.isNotEmpty() && !src.isDirectory) ".${src.extension}" else ""
          val nextName = if (src.isDirectory) "${src.name}_$suffix" else "${base}_$suffix$ext"
          target = File(destDir, nextName)
          suffix++
        }
        val ok =
            runCatching {
                  val copied = src.copyRecursively(target, overwrite = false)
                  if (copied && isMove) src.deleteRecursively() else copied
                }
                .getOrDefault(false)
        if (ok) count++
      }
      withContext(Dispatchers.Main) {
        if (!isAdded) return@withContext
        exitMultiSelectMode()
        cachedFilterFiles = emptyList()
        listProjectFiles()
        if (count > 0) {
          CursedToast.success(ctx, "${if (isMove) "Moved" else "Copied"} $count item(s)")
        } else {
          CursedToast.warning(ctx, "No items transferred")
        }
      }
    }
  }

  private fun shareFiles(files: List<File>) {
    val ctx = context ?: return
    val shareable = files.filter { it.exists() && it.isFile }.distinctBy { canonicalOrAbs(it) }
    if (shareable.isEmpty()) {
      CursedToast.warning(ctx, "Select one or more files to share")
      return
    }
    try {
      val authority = "${ctx.packageName}.providers.fileprovider"
      val uris = ArrayList<Uri>(shareable.size)
      for (f in shareable) {
        uris.add(FileProvider.getUriForFile(ctx, authority, f))
      }
      val intent =
          if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
              type = "*/*"
              putExtra(Intent.EXTRA_STREAM, uris.first())
            }
          } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
              type = "*/*"
              putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
          }
      intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      startActivity(Intent.createChooser(intent, "Share ${shareable.size} file(s)"))
      exitMultiSelectMode()
    } catch (t: Throwable) {
      CursedToast.error(ctx, "Cannot share selected files: ${t.message ?: "error"}")
    }
  }

  private fun importUriIntoTargetDir(uri: Uri) {
    val ctx = context ?: return
    val targetDir = resolveTargetDirectory() ?: getProjectRootFile() ?: return
    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
      val resolver = ctx.contentResolver
      var name =
          resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
          } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported_${System.currentTimeMillis()}"
      name = name.replace('/', '_').replace('\\', '_').ifBlank { "imported_file" }
      var dest = File(targetDir, name)
      var idx = 1
      while (dest.exists()) {
        val base = dest.nameWithoutExtension
        val ext = if (dest.extension.isNotEmpty()) ".${dest.extension}" else ""
        dest = File(targetDir, "${base}_$idx$ext")
        idx++
      }
      val copied =
          runCatching {
                resolver.openInputStream(uri)?.use { input ->
                  dest.outputStream().use { out -> input.copyTo(out) }
                }
                dest.exists()
              }
              .getOrDefault(false)
      withContext(Dispatchers.Main) {
        if (!isAdded) return@withContext
        if (copied) {
          cachedFilterFiles = emptyList()
          listProjectFiles()
          CursedToast.success(ctx, "Imported ${dest.name}")
        } else {
          CursedToast.error(ctx, "Failed to import file")
        }
      }
    }
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onDocumentSelected(event: DocumentSelectedEvent) {
    val f = event.file.toFile()
    activeOpenFilePath = canonicalOrAbs(f)
    if (selectedFile == null) {
      updateSubtitlePath(f)
    }
    refreshAllVisibleNodeStates()
    filterAdapter?.notifyDataSetChanged()
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onDocumentSaved(event: DocumentSaveEvent) {
    refreshGitStatusAsync()
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onFileMutated(event: FileCreationEvent) {
    cachedFilterFiles = emptyList()
    refreshGitStatusAsync()
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onFileDeleted(event: FileDeletionEvent) {
    cachedFilterFiles = emptyList()
    refreshGitStatusAsync()
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onFileRenamed(event: FileRenameEvent) {
    cachedFilterFiles = emptyList()
    refreshGitStatusAsync()
  }

  @Suppress("unused", "UNUSED_PARAMETER")
  @Subscribe(threadMode = MAIN)
  fun onGetListFilesRequested(event: ListProjectFilesRequestEvent?) {
    if (binding == null || context == null) {
      return
    }
    cachedFilterFiles = emptyList()
    saveTreeState()
    val expandDir = event?.expandDir
    val ctx = context
    val pm = IProjectManager.getInstance()
    if (ctx != null && pm.isProjectOpened && expandDir != null) {
      val projectDirPath = runCatching { pm.projectDirPath }.getOrNull()
      if (!projectDirPath.isNullOrBlank()) {
        val current = FolderExpansionStateManager.getExpandedPaths(ctx, projectDirPath).toMutableSet()
        var cursor: File? = expandDir
        val projectRoot = File(projectDirPath)
        while (cursor != null && cursor.absolutePath.startsWith(projectRoot.absolutePath)) {
          current.add(cursor.absolutePath)
          if (cursor.absolutePath == projectRoot.absolutePath) break
          cursor = cursor.parentFile
        }
        FolderExpansionStateManager.saveExpandedPaths(ctx, projectDirPath, current)
      }
    }
    listProjectFiles()
  }

  @Suppress("unused")
  @Subscribe(threadMode = MAIN)
  fun onGetExpandTreeNodeRequest(event: ExpandTreeNodeRequestEvent) {
    if (!isVisible || context == null) {
      return
    }
    expandNode(event.node)
  }

  fun listProjectFiles() {
    if (binding == null) {
      return
    }
    val pm = IProjectManager.getInstance()
    if (!pm.isProjectOpened) return
    val projectDirPath = try { pm.projectDirPath } catch (_: Throwable) { null } ?: return
    val projectDir = File(projectDirPath)
    val rootNode = TreeNode(File(""))
    rootNode.viewHolder = FileTreeViewHolder(requireContext(), rowStateProvider)

    val projectRoot = TreeNode.root(projectDir)
    projectRoot.viewHolder = FileTreeViewHolder(context, rowStateProvider)
    rootNode.addChild(projectRoot, false)

    if (binding?.filteredResultsList?.visibility != View.VISIBLE) {
      binding!!.horizontalCroll.visibility = View.VISIBLE
    }

    val includeHidden = showHiddenFiles
    val mode = sortMode
    executeAsync(FileTreeCallable(context, projectRoot, projectDir, includeHidden, mode, rowStateProvider)) {
      if (binding == null) {
        return@executeAsync
      }
      // Pre-populate direct child counts for root items
      for (c in projectRoot.children) {
        val f = c.value as? File ?: continue
        if (f.isDirectory) {
          val count = f.list()?.size ?: 0
          dirChildCountCache[f.absolutePath] = count
        }
      }
      binding!!.loading.visibility = View.GONE
      binding!!.fileTreeSwipeRefresh.isRefreshing = false
      val isRootEmpty = projectRoot.children.isEmpty()
      val isFiltering =
          !binding?.fileTreeFilterInput?.text?.toString()?.trim().isNullOrEmpty()
      if (isRootEmpty && !isFiltering) {
        binding!!.horizontalCroll.visibility = View.GONE
        binding!!.emptyFolderContainer.visibility = View.VISIBLE
      } else {
        binding!!.emptyFolderContainer.visibility = View.GONE
        if (!isFiltering) {
          binding!!.horizontalCroll.visibility = View.VISIBLE
        }
      }
      val tree = createTreeView(rootNode)
      if (tree != null) {
        tree.setUseAutoToggle(false)
        tree.setDefaultNodeClickListener(this@FileTreeFragment)
        tree.setDefaultNodeLongClickListener(this@FileTreeFragment)
        binding!!.horizontalCroll.removeAllViews()
        val view = tree.view
        if (view is ViewGroup) {
          view.clipToPadding = false
          view.setPadding(
              view.paddingLeft,
              view.paddingTop,
              view.paddingRight,
              DesignTokens.dp(requireContext(), 72),
          )
        }
        binding!!.horizontalCroll.addView(view)
        view.post { tryRestoreState(rootNode) }
      }
      refreshGitStatusAsync()
      val activeFilter = binding?.fileTreeFilterInput?.text?.toString()?.trim().orEmpty()
      if (activeFilter.isNotEmpty()) {
        ensureFilterIndexLoaded()
      }
    }
  }

  private fun showGitCloneBottomSheet() {
    val ctx = context ?: return
    val bottomSheet =
        BottomSheetDialog(ctx, com.tom.rv2ide.resources.R.style.ThemeOverlay_Cursed_BottomSheetDialog)
    val sheetBinding = BottomsheetGitCloneBinding.inflate(layoutInflater)
    bottomSheet.setContentView(sheetBinding.root)
    bottomSheet.behavior.apply {
      state = BottomSheetBehavior.STATE_EXPANDED
      skipCollapsed = true
      isDraggable = true
    }
    bottomSheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    CursedDialogHelper.styleBottomSheetDialog(bottomSheet, sheetBinding.root)

    val options =
        listOf(
            "--depth 1" to "Shallow clone (faster)",
            "--single-branch" to "Single branch only",
            "--recursive" to "Include submodules",
            "--no-tags" to "Skip tags",
        )
    for ((flag, label) in options) {
      val chip =
          Chip(ctx).apply {
            text = label
            isCheckable = true
            isCheckedIconVisible = true
            tag = flag
          }
      sheetBinding.chipGroup.addView(chip)
    }

    sheetBinding.btnCancel.setOnClickListener { bottomSheet.dismiss() }
    sheetBinding.btnClone.setOnClickListener {
      val rawUrl = sheetBinding.etRepoUrl.text?.toString()?.trim().orEmpty()
      if (rawUrl.isBlank()) {
        CursedToast.error(ctx, "Please enter a repository URL")
        return@setOnClickListener
      }
      val branch = sheetBinding.etBranch.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
      val selectedFlags = mutableListOf<String>()
      for (i in 0 until sheetBinding.chipGroup.childCount) {
        val chip = sheetBinding.chipGroup.getChildAt(i) as? Chip
        if (chip?.isChecked == true) {
          (chip.tag as? String)?.let { selectedFlags.add(it) }
        }
      }
      val customOpts = sheetBinding.etCustomOptions.text?.toString()?.trim()
      if (!customOpts.isNullOrEmpty()) {
        selectedFlags.addAll(customOpts.split(Regex("\\s+")).filter { it.isNotBlank() })
      }
      bottomSheet.dismiss()
      performGitClone(rawUrl, branch, selectedFlags)
    }

    bottomSheet.show()
  }

  private fun performGitClone(rawUrl: String, branch: String?, options: List<String>) {
    val ctx = context ?: return
    val repoName =
        rawUrl
            .trimEnd('/')
            .substringAfterLast('/')
            .removeSuffix(".git")
            .ifBlank { "cloned-repo" }
    val destDir = File(Environment.PROJECTS_DIR, repoName)
    if (destDir.exists()) {
      CursedToast.error(ctx, "Directory already exists: ${destDir.name}")
      return
    }

    val allowBackground = GeneralPreferences.backgroundProjectCloning
    val cancelFlag = AtomicBoolean(false)
    var progressDialog: androidx.appcompat.app.AlertDialog? = null
    var stageLabel: TextView? = null

    if (allowBackground) {
      AgentExecutionService.start(ctx, "Cloning $repoName...")
    } else {
      val shell = CursedDialogHelper.createDialogShell(ctx)
      shell.addView(
          CursedDialogHelper.createHeader(
              ctx,
              title = "Cloning $repoName",
              subtitle = rawUrl,
          )
      )
      val bar =
          LinearProgressIndicator(ctx).apply {
            isIndeterminate = true
            setIndicatorColor(DesignTokens.accent(ctx))
            trackColor = DesignTokens.border(ctx)
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = DesignTokens.dp(ctx, 14) }
          }
      shell.addView(bar)
      val statusTv =
          TextView(ctx).apply {
            text = "Connecting to remote..."
            textSize = 12f
            typeface = DesignTokens.jetbrainsMonoRegular(ctx)
            setTextColor(DesignTokens.textSecondary(ctx))
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = DesignTokens.dp(ctx, 10) }
          }
      stageLabel = statusTv
      shell.addView(statusTv)
      val btnRow =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = DesignTokens.dp(ctx, 16) }
          }
      btnRow.addView(
          CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
            cancelFlag.set(true)
            progressDialog?.dismiss()
          }
      )
      shell.addView(btnRow)
      progressDialog =
          CursedDialogHelper.showCustomDialog(ctx, shell, cancelable = false)
    }

    val job =
        CoroutineScope(Dispatchers.IO).launch {
          try {
            val cloneCmd =
                Git.cloneRepository()
                    .setURI(rawUrl)
                    .setDirectory(destDir)
                    .setProgressMonitor(
                        object : ProgressMonitor {
                          override fun start(totalTasks: Int) {}

                          override fun beginTask(title: String?, totalWork: Int) {
                            val msg = title?.takeIf { it.isNotBlank() } ?: return
                            view?.post { stageLabel?.text = msg }
                          }

                          override fun update(completed: Int) {}

                          override fun endTask() {}

                          override fun showDuration(enabled: Boolean) {}

                          override fun isCancelled(): Boolean = cancelFlag.get()
                        }
                    )
            if (!branch.isNullOrBlank()) {
              cloneCmd.setBranch(branch)
            }
            for (flag in options) {
              when (flag) {
                "--depth 1" -> cloneCmd.setDepth(1)
                "--single-branch" -> cloneCmd.setCloneAllBranches(false)
                "--recursive" -> cloneCmd.setCloneSubmodules(true)
                "--no-tags" -> cloneCmd.setNoTags()
              }
            }
            cloneCmd.call()?.close()
            withContext(Dispatchers.Main) {
              if (allowBackground) {
                AgentExecutionService.stop(ctx)
              } else {
                runCatching { progressDialog?.dismiss() }
              }
              CursedToast.success(ctx, "Cloned ${destDir.name}")
              if (isAdded) {
                cachedFilterFiles = emptyList()
                listProjectFiles()
                val shell = CursedDialogHelper.createDialogShell(ctx)
                shell.addView(
                    CursedDialogHelper.createHeader(
                        ctx,
                        title = "Repository Cloned",
                        subtitle = "Saved to '${destDir.name}'. Open project now?",
                    )
                )
                var doneDlg: androidx.appcompat.app.AlertDialog? = null
                val row =
                    LinearLayout(ctx).apply {
                      orientation = LinearLayout.HORIZONTAL
                      gravity = Gravity.END
                      layoutParams =
                          LinearLayout.LayoutParams(
                                  ViewGroup.LayoutParams.MATCH_PARENT,
                                  ViewGroup.LayoutParams.WRAP_CONTENT,
                              )
                              .apply { topMargin = DesignTokens.dp(ctx, 18) }
                    }
                row.addView(
                    CursedDialogHelper.createPillButton(
                        ctx,
                        "Later",
                        CursedDialogHelper.ButtonRole.OUTLINE,
                    ) { doneDlg?.dismiss() }.apply {
                      (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8)
                    }
                )
                row.addView(
                    CursedDialogHelper.createPillButton(
                        ctx,
                        "Open Project",
                        CursedDialogHelper.ButtonRole.PRIMARY,
                    ) {
                      doneDlg?.dismiss()
                      (activity as? BaseEditorActivity)?.openProject(destDir)
                    }
                )
                shell.addView(row)
                doneDlg = CursedDialogHelper.showCustomDialog(ctx, shell)
              }
            }
          } catch (e: Exception) {
            if (cancelFlag.get()) {
              runCatching { destDir.deleteRecursively() }
            }
            withContext(Dispatchers.Main) {
              if (allowBackground) {
                AgentExecutionService.stop(ctx)
              } else {
                runCatching { progressDialog?.dismiss() }
              }
              if (cancelFlag.get()) {
                CursedToast.info(ctx, "Clone cancelled")
              } else {
                CursedToast.error(ctx, "Clone failed: ${e.message ?: "Unknown error"}")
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

  private fun createTreeView(node: TreeNode): AndroidTreeView? {
    currentRootNode = node
    return if (context == null) {
      null
    } else AndroidTreeView(context, node, drawable.bg_ripple).also { fileTreeView = it }
  }

  private fun tryRestoreState(rootNode: TreeNode, state: String? = viewModel.savedState) {
    val ctx = context
    val pm = IProjectManager.getInstance()
    val projectDirPath =
        try {
          if (pm.isProjectOpened) pm.projectDirPath else null
        } catch (_: Throwable) {
          null
        }
    val persistentPaths =
        if (ctx != null && !projectDirPath.isNullOrBlank()) {
          FolderExpansionStateManager.getExpandedPaths(ctx, projectDirPath)
        } else {
          emptySet()
        }

    if (fileTreeView != null && !TextUtils.isEmpty(state)) {
      fileTreeView!!.collapseAll()
      val openNodes =
          state!!.split(AndroidTreeView.NODES_PATH_SEPARATOR.toRegex()).dropLastWhile {
            it.isEmpty()
          }
      restoreNodeState(rootNode, HashSet(openNodes))
    }

    if (rootNode.children.isNotEmpty()) {
      rootNode.childAt(0)?.let { projectRoot ->
        expandNode(projectRoot, false)
        if (persistentPaths.isNotEmpty()) {
          restoreNodeStateByPath(projectRoot, persistentPaths)
        }
      }
    }

    if (ctx != null && !projectDirPath.isNullOrBlank()) {
      val savedScrollY = FolderExpansionStateManager.getScrollY(ctx, projectDirPath)
      if (savedScrollY > 0) {
        val treeScroll = binding?.horizontalCroll?.getChildAt(0) as? ScrollView
        treeScroll?.postDelayed({
          if (binding != null) {
            treeScroll.scrollTo(0, savedScrollY)
          }
        }, 120L)
      }
    }
  }

  private fun restoreNodeStateByPath(parent: TreeNode, expandedPaths: Set<String>) {
    if (expandedPaths.isEmpty()) return
    val children = ArrayList(parent.children)
    for (node in children) {
      val file = node.value as? File ?: continue
      if (file.isDirectory && expandedPaths.contains(file.absolutePath)) {
        listNode(node) {
          expandNode(node, false)
          restoreNodeStateByPath(node, expandedPaths)
        }
      }
    }
  }

  private fun restoreNodeState(root: TreeNode, openNodes: Set<String>) {
    val children = root.children
    var i = 0
    val childrenSize = children.size
    while (i < childrenSize) {
      val node = children[i]
      if (openNodes.contains(node.path)) {
        listNode(node) {
          expandNode(node, false)
          restoreNodeState(node, openNodes)
        }
      }
      i++
    }
  }

  private fun showFileSearchDialog() {
    val pm = IProjectManager.getInstance()
    val projectDirPath =
        try {
          if (pm.isProjectOpened) pm.projectDirPath else null
        } catch (_: Throwable) {
          null
        } ?: return
    val projectDir = File(projectDirPath)
    if (!projectDir.exists() || !projectDir.isDirectory) return

    val ctx = requireContext()
    val dialogBinding = DialogFileSearchBinding.inflate(layoutInflater)
    val shell = CursedDialogHelper.createDialogShell(ctx)
    shell.addView(CursedDialogHelper.createHeader(ctx, "Search Project Files"))
    shell.addView(
        dialogBinding.root.apply {
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 10) }
        }
    )
    lateinit var dialog: androidx.appcompat.app.AlertDialog
    shell.addView(
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(ctx, 10) }
          addView(
              CursedDialogHelper.createPillButton(ctx, "Close", CursedDialogHelper.ButtonRole.OUTLINE) {
                dialog.dismiss()
              }
          )
        }
    )
    dialog = CursedDialogHelper.showCustomDialog(ctx, shell, softInputAdjustResize = true)

    class SearchAdapter(
        private var items: List<File>,
        private val onSelect: (File) -> Unit,
    ) : RecyclerView.Adapter<SearchAdapter.VH>() {
      inner class VH(val b: ItemSearchFileBinding) : RecyclerView.ViewHolder(b.root)

      override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemSearchFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
      }

      override fun getItemCount() = items.size

      override fun onBindViewHolder(holder: VH, position: Int) {
        val file = items[position]
        holder.b.fileName.text = file.name
        val relPath =
            file.absolutePath.removePrefix(projectDir.absolutePath).trimStart(File.separatorChar)
        holder.b.filePath.text = relPath
        holder.b.root.setOnClickListener { onSelect(file) }
      }

      fun submitList(newItems: List<File>) {
        items = newItems
        notifyDataSetChanged()
      }
    }

    val adapter =
        SearchAdapter(emptyList()) { selected ->
          dialog.dismiss()
          val event = FileClickEvent(selected)
          event.put(Context::class.java, requireContext())
          EventBus.getDefault().post(event)
          (activity as? EditorHandlerActivity)?.openFile(selected)
        }

    dialogBinding.searchResultsList.layoutManager = LinearLayoutManager(requireContext())
    dialogBinding.searchResultsList.adapter = adapter

    var allFiles: List<File> = emptyList()
    var searchJob: Job? = null
    val scope = lifecycleScope

    scope.launch(Dispatchers.IO) {
      val files = mutableListOf<File>()
      fun scan(dir: File) {
        val list = dir.listFiles() ?: return
        for (f in list) {
          if (f.name.startsWith(".") || f.name == "build" || f.name == ".gradle" || f.name == ".git") {
            continue
          }
          if (f.isDirectory) {
            scan(f)
          } else {
            files.add(f)
          }
        }
      }
      scan(projectDir)
      allFiles = files
      withContext(Dispatchers.Main) { adapter.submitList(allFiles.take(50)) }
    }

    dialogBinding.searchInput.addTextChangedListener(
        object : TextWatcher {
          override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

          override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

          override fun afterTextChanged(s: Editable?) {
            val q = s?.toString()?.trim().orEmpty()
            searchJob?.cancel()
            searchJob =
                scope.launch(Dispatchers.Default) {
                  val filtered =
                      if (q.isEmpty()) {
                        allFiles.take(50)
                      } else {
                        allFiles
                            .filter {
                              it.name.contains(q, ignoreCase = true) ||
                                  it.path.contains(q, ignoreCase = true)
                            }
                            .take(100)
                      }
                  withContext(Dispatchers.Main) {
                    adapter.submitList(filtered)
                    dialogBinding.noResultsText.visibility =
                        if (filtered.isEmpty() && q.isNotEmpty()) View.VISIBLE else View.GONE
                  }
                }
          }
        }
    )
  }

  private inner class FilteredFilesAdapter(
      private val onItemClick: (File) -> Unit,
      private val onItemMore: (File) -> Unit,
  ) : RecyclerView.Adapter<FilteredFilesAdapter.VH>() {

    private var items: List<File> = emptyList()
    private var projectRoot: File? = null

    inner class VH(
        val container: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val relPath: TextView,
        val gitBadge: TextView,
        val moreBtn: ImageButton,
    ) : RecyclerView.ViewHolder(container)

    fun submit(list: List<File>, root: File?) {
      this.items = list
      this.projectRoot = root
      notifyDataSetChanged()
    }

    fun getFileAt(position: Int): File? = items.getOrNull(position)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
      val ctx = parent.context
      val d = ctx.resources.displayMetrics.density
      fun px(v: Int) = (v * d).toInt()

      val row =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(48)
            setPadding(px(12), px(6), px(6), px(6))
            layoutParams =
                RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            val tv = android.util.TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
          }
      val icon =
          ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
          }
      val textCol =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      val nameTv =
          TextView(ctx).apply {
            textSize = 14f
            typeface = DesignTokens.figtreeMedium(ctx)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(DesignTokens.textPrimary(ctx))
          }
      val pathTv =
          TextView(ctx).apply {
            textSize = 11f
            typeface = DesignTokens.jetbrainsMonoRegular(ctx)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setTextColor(DesignTokens.textSecondary(ctx))
          }
      textCol.addView(nameTv)
      textCol.addView(pathTv)

      val badgeTv =
          TextView(ctx).apply {
            textSize = 11f
            typeface = DesignTokens.jetbrainsMonoMedium(ctx)
            setPadding(px(4), 0, px(4), 0)
            visibility = View.GONE
          }

      val more =
          ImageButton(ctx).apply {
            setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_more_vertical)
            imageTintList = ColorStateList.valueOf(DesignTokens.textSecondary(ctx))
            alpha = 0.75f
            setPadding(px(8), px(8), px(8), px(8))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val tv = android.util.TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
              setBackgroundResource(tv.resourceId)
            } else {
              setBackgroundColor(Color.TRANSPARENT)
            }
            layoutParams = LinearLayout.LayoutParams(px(40), px(40))
          }

      row.addView(icon)
      row.addView(textCol)
      row.addView(badgeTv)
      row.addView(more)
      return VH(row, icon, nameTv, pathTv, badgeTv, more)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
      val ctx = holder.container.context
      val f = items[position]
      val spec = FileIconManager.getIconSpec(f, false)
      holder.icon.setImageResource(spec.iconRes)
      holder.icon.setImageTintList(ColorStateList.valueOf(spec.tintColor))
      holder.name.text = f.name
      val root = projectRoot
      val rel =
          if (root != null) {
            f.parentFile?.absolutePath?.removePrefix(root.absolutePath)?.trimStart(File.separatorChar)
                .orEmpty()
                .ifBlank { root.name }
          } else {
            f.parentFile?.name.orEmpty()
          }
      holder.relPath.text = rel

      val isActive = activeOpenFilePath != null && canonicalOrAbs(f) == activeOpenFilePath
      val badge = gitBadgesMap[canonicalOrAbs(f)]
      holder.container.setBackgroundColor(
          if (isActive) DesignTokens.accentTint(ctx) else Color.TRANSPARENT
      )
      holder.name.setTextColor(
          when {
            isActive -> DesignTokens.textPrimary(ctx)
            badge != null -> badge.color
            else -> DesignTokens.textPrimary(ctx)
          }
      )
      holder.name.typeface =
          if (isActive) DesignTokens.figtreeSemibold(ctx)
          else DesignTokens.figtreeMedium(ctx)
      if (badge != null) {
        holder.gitBadge.text = badge.code
        holder.gitBadge.setTextColor(badge.color)
        holder.gitBadge.visibility = View.VISIBLE
      } else {
        holder.gitBadge.visibility = View.GONE
      }

      holder.container.setOnClickListener { onItemClick(f) }
      holder.container.setOnLongClickListener {
        onItemMore(f)
        true
      }
      holder.moreBtn.setOnClickListener { onItemMore(f) }
    }
  }

  private fun canonicalOrAbs(file: File): String {
    return runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
  }

  companion object {

    const val TAG = "editor.fileTree"
    private const val PREFS_NAME = "file_tree_prefs"
    private const val KEY_SHOW_HIDDEN = "show_hidden_files"
    private const val KEY_SORT_MODE = "sort_mode"

    private const val ID_SHOW_HIDDEN = 1001
    private const val ID_SORT_SUB = 1002
    private const val ID_SORT_NAME = 1003
    private const val ID_SORT_TYPE = 1004
    private const val ID_SORT_MODIFIED = 1005
    private const val ID_SEARCH_ALL = 1006
    private const val ID_OPEN_BROWSER = 1007
    private const val ID_PROJ_SETTINGS = 1008

    @JvmStatic
    fun newInstance(): FileTreeFragment {
      return FileTreeFragment()
    }
  }
}
