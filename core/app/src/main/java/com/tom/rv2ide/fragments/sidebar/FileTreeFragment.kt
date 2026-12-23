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
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.WindowInsetsCompat.Type.statusBars
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.blankj.utilcode.util.SizeUtils
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.tom.rv2ide.adapters.viewholders.FileTreeViewHolder
import com.tom.rv2ide.databinding.LayoutEditorFileTreeBinding
import com.tom.rv2ide.eventbus.events.filetree.FileClickEvent
import com.tom.rv2ide.eventbus.events.filetree.FileLongClickEvent
import com.tom.rv2ide.events.ExpandTreeNodeRequestEvent
import com.tom.rv2ide.events.ListProjectFilesRequestEvent
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.tasks.TaskExecutor.executeAsync
import com.tom.rv2ide.tasks.callables.FileTreeCallable
import com.tom.rv2ide.tasks.callables.FileTreeCallable.SortFileName
import com.tom.rv2ide.tasks.callables.FileTreeCallable.SortFolder
import com.tom.rv2ide.utils.doOnApplyWindowInsets
import com.tom.rv2ide.viewmodel.FileTreeViewModel
import com.unnamed.b.atv.model.TreeNode
import com.unnamed.b.atv.model.TreeNode.TreeNodeClickListener
import com.unnamed.b.atv.model.TreeNode.TreeNodeLongClickListener
import com.unnamed.b.atv.view.AndroidTreeView
import java.io.File
import java.util.Arrays
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode.MAIN
import com.tom.rv2ide.utils.FolderExpansionStateManager
import com.tom.rv2ide.activities.FileBrowserActivity
import com.tom.rv2ide.fragments.sidebar.utils.FileTree.DialogProjectSettings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.ActionItem.Location.EDITOR_FILE_TREE
import com.tom.rv2ide.actions.ActionsRegistry
import com.tom.rv2ide.actions.filetree.FileClipboardManager
import com.tom.rv2ide.actions.internal.DefaultActionsRegistry
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.databinding.DialogFileSearchBinding
import com.tom.rv2ide.databinding.ItemSearchFileBinding
import com.tom.rv2ide.utils.flashInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FileTreeFragment :
    BottomSheetDialogFragment(), TreeNodeClickListener, TreeNodeLongClickListener {

  private var binding: LayoutEditorFileTreeBinding? = null
  private var fileTreeView: AndroidTreeView? = null
  private var currentRootNode: TreeNode? = null
  private var selectedFile: File? = null
  private var selectedNode: TreeNode? = null

  private val viewModel by viewModels<FileTreeViewModel>(ownerProducer = { requireActivity() })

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
      insets.getInsets(statusBars()).apply { view.updatePadding(top = top + SizeUtils.dp2px(8f)) }
    }
    return binding!!.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    listProjectFiles()
    
    try {
      val pm = IProjectManager.getInstance()
      if (pm.isProjectOpened) {
        binding?.fileTreeLabel?.text = File(pm.projectDirPath).name.toString()
      }
    } catch (_: Throwable) {}
    
    binding?.folderBrowser?.setOnClickListener {
        val intent = Intent(requireContext(), FileBrowserActivity::class.java)
        startActivity(intent)
    }
    binding?.projectSettings?.setOnClickListener {
        DialogProjectSettings(requireContext()).show()
    }
    binding?.fileSearchBtn?.setOnClickListener {
        showFileSearchDialog()
    }
    binding?.refreshFilesBtn?.setOnClickListener {
        saveTreeState()
        binding?.loading?.visibility = View.VISIBLE
        listProjectFiles()
    }

    setupFileTreeToolbar()
  }

  private fun setupFileTreeToolbar() {
    binding?.btnTreeNewFile?.setOnClickListener {
      val targetDir = resolveTargetDirectory() ?: return@setOnClickListener
      val targetNode = resolveNodeForFile(targetDir)
      dispatchTreeToolbarAction("ide.editor.fileTree.newFile", targetDir, targetNode)
    }

    binding?.btnTreeNewFolder?.setOnClickListener {
      val targetDir = resolveTargetDirectory() ?: return@setOnClickListener
      val targetNode = resolveNodeForFile(targetDir)
      dispatchTreeToolbarAction("ide.editor.fileTree.newFolder", targetDir, targetNode)
    }

    binding?.btnTreeRename?.setOnClickListener {
      val target = resolveSelectedItemForMutation() ?: return@setOnClickListener
      dispatchTreeToolbarAction("ide.editor.fileTree.rename", target, resolveNodeForFile(target))
    }

    binding?.btnTreeCopy?.setOnClickListener {
      val target = resolveSelectedItemForMutation(allowProjectRoot = true) ?: return@setOnClickListener
      dispatchTreeToolbarAction("ide.editor.fileTree.copyFile", target, resolveNodeForFile(target))
    }

    binding?.btnTreeCut?.setOnClickListener {
      val target = resolveSelectedItemForMutation() ?: return@setOnClickListener
      dispatchTreeToolbarAction("ide.editor.fileTree.cutFile", target, resolveNodeForFile(target))
    }

    binding?.btnTreePaste?.setOnClickListener {
      if (!FileClipboardManager.hasEntry()) {
        flashInfo("Clipboard is empty — Copy or Cut a file first")
        return@setOnClickListener
      }
      val targetDir = resolveTargetDirectory() ?: return@setOnClickListener
      val targetNode = resolveNodeForFile(targetDir)
      dispatchTreeToolbarAction("ide.editor.fileTree.pasteFile", targetDir, targetNode)
    }

    binding?.btnTreeDelete?.setOnClickListener {
      val target = resolveSelectedItemForMutation() ?: return@setOnClickListener
      dispatchTreeToolbarAction("ide.editor.fileTree.delete", target, resolveNodeForFile(target))
    }

    viewLifecycleOwner.lifecycleScope.launch {
      viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        FileClipboardManager.clipboardState.collectLatest { entry ->
          val hasEntry = entry != null && entry.file.exists()
          binding?.btnTreePaste?.let { btn ->
            btn.isEnabled = hasEntry
            btn.alpha = if (hasEntry) 1.0f else 0.35f
            btn.contentDescription =
                if (hasEntry) "Paste '${entry!!.file.name}'" else "Paste"
          }
        }
      }
    }
    updateToolbarSelectionState()
  }

  private fun updateToolbarSelectionState() {
    val activeSelection = selectedFile?.takeIf { it.exists() }
    val projectDir = getProjectRootFile()
    val isProjectRoot =
        activeSelection != null &&
            projectDir != null &&
            runCatching { activeSelection.canonicalPath == projectDir.canonicalPath }.getOrDefault(false)
    val canMutate = activeSelection != null && !isProjectRoot
    val canCopy = activeSelection != null
    binding?.btnTreeRename?.alpha = if (canMutate) 1.0f else 0.45f
    binding?.btnTreeCut?.alpha = if (canMutate) 1.0f else 0.45f
    binding?.btnTreeDelete?.alpha = if (canMutate) 1.0f else 0.45f
    binding?.btnTreeCopy?.alpha = if (canCopy) 1.0f else 0.45f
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

  private fun resolveSelectedItemForMutation(allowProjectRoot: Boolean = false): File? {
    val sel = selectedFile?.takeIf { it.exists() }
    if (sel == null) {
      flashInfo("Tap a file or folder in the tree first")
      return null
    }
    val projectDir = getProjectRootFile()
    if (!allowProjectRoot && projectDir != null &&
        runCatching { sel.canonicalPath == projectDir.canonicalPath }.getOrDefault(false)) {
      flashInfo("Select a file or subfolder inside the project")
      return null
    }
    return sel
  }

  private fun resolveNodeForFile(file: File): TreeNode? {
    val selNode = selectedNode
    val selVal = selNode?.value as? File
    if (selNode != null && selVal != null && selVal.absolutePath == file.absolutePath) {
      return selNode
    }
    val root = currentRootNode ?: return null
    fun find(node: TreeNode): TreeNode? {
      val f = node.value as? File
      if (f != null && f.absolutePath == file.absolutePath) return node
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
    val data = ActionData().apply {
      put(Context::class.java, ctx)
      put(File::class.java, targetFile)
      put(TreeNode::class.java, targetNode ?: currentRootNode?.children?.firstOrNull())
    }
    action.prepare(data)
    if (action.enabled && action.visible) {
      registry.executeAction(action, data)
    }
  }

  override fun onPause() {
    super.onPause()
    try {
      saveCurrentExpandedState()
    } catch (_: Throwable) {}
  }

  override fun onDestroyView() {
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
        com.tom.rv2ide.utils.EditorSidebarActions.removeFragmentFromCache("ide.editor.sidebar.fileTree")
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
      FolderExpansionStateManager.saveExpandedPaths(ctx, projectDirPath, set)
    } catch (_: Throwable) {}
  }

  override fun onClick(node: TreeNode, p2: Any) {
    val file = p2 as File
    if (!file.exists()) {
      return
    }
    selectedFile = file
    selectedNode = node
    updateToolbarSelectionState()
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

  private fun updateChevron(node: TreeNode) {
    if (node.viewHolder is FileTreeViewHolder) {
      (node.viewHolder as FileTreeViewHolder).updateChevron(node.isExpanded)
    }
  }

  private fun expandNode(node: TreeNode, animate: Boolean = true) {
    if (fileTreeView == null) {
      return
    }
    if (animate) {
      TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds())
    }
    fileTreeView!!.expandNode(node)
    updateChevron(node)
  }

  private fun collapseNode(node: TreeNode, animate: Boolean = true) {
    if (fileTreeView == null) {
      return
    }
    if (animate) {
      TransitionManager.beginDelayedTransition(binding!!.root, ChangeBounds())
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
    executeAsync({
      listFilesForNode(node.value.listFiles() ?: return@executeAsync null, node)
      var temp = node
      while (temp.size() == 1) {
        temp = temp.childAt(0)
        if (!temp.value.isDirectory) {
          break
        }
        listFilesForNode(temp.value.listFiles() ?: continue, temp)
        temp.isExpanded = true
      }
      null
    }) {
      whenDone.run()
    }
  }

  private fun listFilesForNode(files: Array<File>, parent: TreeNode) {
    Arrays.sort(files, SortFileName())
    Arrays.sort(files, SortFolder())
    for (file in files) {
      val node = TreeNode(file)
      node.viewHolder = FileTreeViewHolder(context)
      parent.addChild(node, false)
    }
  }

  override fun onLongClick(node: TreeNode, value: Any): Boolean {
    val file = value as File
    selectedFile = file
    selectedNode = node
    updateToolbarSelectionState()
    val event = FileLongClickEvent(file)
    event.put(Context::class.java, requireContext())
    event.put(TreeNode::class.java, node)
    EventBus.getDefault().post(event)
    return true
  }

  @Suppress("unused", "UNUSED_PARAMETER")
  @Subscribe(threadMode = MAIN)
  fun onGetListFilesRequested(event: ListProjectFilesRequestEvent?) {
    if (binding == null || context == null) {
      return
    }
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
    } else {
      event.node
    }
    expandNode(event.node)
  }

  fun listProjectFiles() {
    if (binding == null) {
      // Fragment has been destroyed
      return
    }
    val pm = IProjectManager.getInstance()
    if (!pm.isProjectOpened) return
    val projectDirPath = try { pm.projectDirPath } catch (_: Throwable) { null } ?: return
    val projectDir = File(projectDirPath)
    val rootNode = TreeNode(File(""))
    rootNode.viewHolder = FileTreeViewHolder(requireContext())

    val projectRoot = TreeNode.root(projectDir)
    projectRoot.viewHolder = FileTreeViewHolder(context)
    rootNode.addChild(projectRoot, false)

    binding!!.horizontalCroll.visibility = View.GONE
    binding!!.horizontalCroll.visibility = View.VISIBLE
    executeAsync(FileTreeCallable(context, projectRoot, projectDir)) {
      if (binding == null) {
        // Fragment has been destroyed
        return@executeAsync
      }
      binding!!.horizontalCroll.visibility = View.VISIBLE
      binding!!.loading.visibility = View.GONE
      val tree = createTreeView(rootNode)
      if (tree != null) {
        tree.setUseAutoToggle(false)
        tree.setDefaultNodeClickListener(this@FileTreeFragment)
        tree.setDefaultNodeLongClickListener(this@FileTreeFragment)
        binding!!.horizontalCroll.removeAllViews()
        val view = tree.view
        binding!!.horizontalCroll.addView(view)
        view.post { tryRestoreState(rootNode) }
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
    val projectDirPath = try { if (pm.isProjectOpened) pm.projectDirPath else null } catch (_: Throwable) { null }
    val persistentPaths = if (ctx != null && !projectDirPath.isNullOrBlank()) {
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
    val projectDirPath = try { if (pm.isProjectOpened) pm.projectDirPath else null } catch (_: Throwable) { null } ?: return
    val projectDir = File(projectDirPath)
    if (!projectDir.exists() || !projectDir.isDirectory) return

    val dialogBinding = DialogFileSearchBinding.inflate(layoutInflater)
    val dialog = MaterialAlertDialogBuilder(requireContext())
        .setTitle("Search Project Files")
        .setView(dialogBinding.root)
        .setNegativeButton(android.R.string.cancel, null)
        .create()

    class SearchAdapter(
        private var items: List<File>,
        private val onSelect: (File) -> Unit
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
            val relPath = file.absolutePath.removePrefix(projectDir.absolutePath).trimStart(File.separatorChar)
            holder.b.filePath.text = relPath
            holder.b.root.setOnClickListener { onSelect(file) }
        }

        fun submitList(newItems: List<File>) {
            items = newItems
            notifyDataSetChanged()
        }
    }

    val adapter = SearchAdapter(emptyList()) { selectedFile ->
        dialog.dismiss()
        val event = FileClickEvent(selectedFile)
        event.put(Context::class.java, requireContext())
        EventBus.getDefault().post(event)
        (activity as? EditorHandlerActivity)?.openFile(selectedFile)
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
                if (f.name.startsWith(".") || f.name == "build" || f.name == ".gradle" || f.name == ".git") continue
                if (f.isDirectory) {
                    scan(f)
                } else {
                    files.add(f)
                }
            }
        }
        scan(projectDir)
        allFiles = files
        withContext(Dispatchers.Main) {
            adapter.submitList(allFiles.take(50))
        }
    }

    dialogBinding.searchInput.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) {
            val q = s?.toString()?.trim() ?: ""
            searchJob?.cancel()
            searchJob = scope.launch(Dispatchers.Default) {
                val filtered = if (q.isEmpty()) {
                    allFiles.take(50)
                } else {
                    allFiles.filter { it.name.contains(q, ignoreCase = true) || it.path.contains(q, ignoreCase = true) }.take(100)
                }
                withContext(Dispatchers.Main) {
                    adapter.submitList(filtered)
                    dialogBinding.noResultsText.visibility = if (filtered.isEmpty() && q.isNotEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    })

    dialog.show()
  }

  companion object {

    // Should be same as defined in layout/activity_editor.xml
    const val TAG = "editor.fileTree"

    @JvmStatic
    fun newInstance(): FileTreeFragment {
      return FileTreeFragment()
    }
  }
}
