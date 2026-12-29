/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Universal Searchable Command Palette with Fuzzy Matching and Shortcuts.
 */

package com.tom.rv2ide.utils

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.ActionItem
import com.tom.rv2ide.actions.ActionsRegistry
import com.tom.rv2ide.actions.internal.DefaultActionsRegistry
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.editor.ui.IDEEditor

data class IdeCommand(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: String,           // "Editor", "Search", "Project", "AI"
    val shortcut: String? = null,
    val iconEmoji: String = "CMD",
    val action: (EditorHandlerActivity) -> Unit
)

class CommandPaletteDialog(private val activity: EditorHandlerActivity) {

    private val allCommands: List<IdeCommand> = listOf(
        // Editor category
        IdeCommand(
            id = "cmd_goto_line",
            title = "Go to Line",
            subtitle = "Jump cursor directly to line number",
            category = "Editor",
            shortcut = "Ctrl+G",
            iconEmoji = "GT",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> GoToLineDialog.show(ed) } }
        ),
        IdeCommand(
            id = "cmd_format_code",
            title = "Format Document",
            subtitle = "Format current buffer via LSP or indentation",
            category = "Editor",
            shortcut = "Ctrl+Shift+F",
            iconEmoji = "FMT",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.formatCodeAsync() }
        ),
        IdeCommand(
            id = "cmd_dup_line",
            title = "Duplicate Line",
            subtitle = "Duplicate the current line downward",
            category = "Editor",
            shortcut = "Ctrl+D",
            iconEmoji = "DUP",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.duplicateLine(ed) } }
        ),
        IdeCommand(
            id = "cmd_del_line",
            title = "Delete Line",
            subtitle = "Delete the current active line completely",
            category = "Editor",
            shortcut = "Ctrl+Y",
            iconEmoji = "DEL",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.deleteLine(ed) } }
        ),
        IdeCommand(
            id = "cmd_move_line_up",
            title = "Move Line Up",
            subtitle = "Shift current line or block upwards",
            category = "Editor",
            shortcut = "Alt+Up",
            iconEmoji = "UP",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.moveLineUp(ed) } }
        ),
        IdeCommand(
            id = "cmd_move_line_down",
            title = "Move Line Down",
            subtitle = "Shift current line or block downwards",
            category = "Editor",
            shortcut = "Alt+Down",
            iconEmoji = "DN",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.moveLineDown(ed) } }
        ),
        IdeCommand(
            id = "cmd_toggle_comment",
            title = "Toggle Line Comment",
            subtitle = "Comment or uncomment current line",
            category = "Editor",
            shortcut = "Ctrl+/",
            iconEmoji = "//",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.commentLine(ed) } }
        ),
        IdeCommand(
            id = "cmd_select_next_match",
            title = "Select Next Occurrence",
            subtitle = "Expand selection to next matching occurrence",
            category = "Editor",
            shortcut = "Ctrl+Alt+N",
            iconEmoji = "SEL",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers.selectNextOccurrence(ed) } }
        ),
        IdeCommand(
            id = "cmd_trim_trailing_whitespace",
            title = "Trim Trailing Whitespace",
            subtitle = "Remove extra trailing spaces from lines",
            category = "Editor",
            shortcut = null,
            iconEmoji = "WS",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).trimTrailingWhitespace() } }
        ),
        IdeCommand(
            id = "cmd_uppercase",
            title = "Convert to Uppercase",
            subtitle = "Transform selected text or line to uppercase",
            category = "Editor",
            shortcut = "Ctrl+Shift+U",
            iconEmoji = "AA",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).lineToUppercase() } }
        ),
        IdeCommand(
            id = "cmd_lowercase",
            title = "Convert to Lowercase",
            subtitle = "Transform selected text or line to lowercase",
            category = "Editor",
            shortcut = "Ctrl+Shift+L",
            iconEmoji = "aa",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).lineToLowercase() } }
        ),
        IdeCommand(
            id = "cmd_join_lines",
            title = "Join Lines",
            subtitle = "Merge current line with the next line",
            category = "Editor",
            shortcut = "Ctrl+J",
            iconEmoji = "JN",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).joinLines() } }
        ),
        IdeCommand(
            id = "cmd_insert_line_above",
            title = "Insert Line Above",
            subtitle = "Insert a new blank line above cursor",
            category = "Editor",
            shortcut = "Ctrl+Alt+Enter",
            iconEmoji = "LA",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).insertLineAbove() } }
        ),
        IdeCommand(
            id = "cmd_insert_line_below",
            title = "Insert Line Below",
            subtitle = "Insert a new blank line below cursor",
            category = "Editor",
            shortcut = "Shift+Enter",
            iconEmoji = "LB",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.editor?.let { ed: IDEEditor -> TextTransformers(ed).insertLineBelow() } }
        ),
        IdeCommand(
            id = "cmd_toggle_sticky_scroll",
            title = "Toggle Sticky Scroll",
            subtitle = "Enable or disable sticky enclosing scope header",
            category = "Editor",
            shortcut = null,
            iconEmoji = "PIN",
            action = { act: EditorHandlerActivity ->
                val coordinator = act.stickyScrollCoordinator
                if (coordinator != null) {
                    coordinator.isEnabled = !coordinator.isEnabled
                    act.flashInfo("Sticky Scroll: ${if (coordinator.isEnabled) "Enabled" else "Disabled"}")
                }
            }
        ),
        IdeCommand(
            id = "cmd_toggle_bookmark",
            title = "Toggle Bookmark",
            subtitle = "Add or remove bookmark on current line",
            category = "Editor",
            shortcut = "Ctrl+B",
            iconEmoji = "BM",
            action = { act: EditorHandlerActivity -> BookmarkManager.toggleBookmark(act) }
        ),
        IdeCommand(
            id = "cmd_next_bookmark",
            title = "Go to Next Bookmark",
            subtitle = "Navigate to next bookmark in project",
            category = "Editor",
            shortcut = "F2",
            iconEmoji = "NXT",
            action = { act: EditorHandlerActivity -> BookmarkManager.nextBookmark(act) }
        ),
        IdeCommand(
            id = "cmd_prev_bookmark",
            title = "Go to Previous Bookmark",
            subtitle = "Navigate to previous bookmark in project",
            category = "Editor",
            shortcut = "Shift+F2",
            iconEmoji = "PRV",
            action = { act: EditorHandlerActivity -> BookmarkManager.previousBookmark(act) }
        ),
        IdeCommand(
            id = "cmd_list_bookmarks",
            title = "Show All Bookmarks",
            subtitle = "View and jump to bookmarked lines",
            category = "Editor",
            shortcut = "Alt+B",
            iconEmoji = "BKM",
            action = { act: EditorHandlerActivity -> BookmarkManager.showBookmarksDialog(act) }
        ),

        // Search category
        IdeCommand(
            id = "cmd_find_file",
            title = "Find in File",
            subtitle = "Open in-editor text search bar",
            category = "Search",
            shortcut = "Ctrl+F",
            iconEmoji = "FND",
            action = { act: EditorHandlerActivity -> act.getCurrentEditor()?.beginSearch() }
        ),
        IdeCommand(
            id = "cmd_find_project",
            title = "Find in Project",
            subtitle = "Search for text or regex across workspace files",
            category = "Search",
            shortcut = "Ctrl+Shift+F",
            iconEmoji = "PRJ",
            action = { act: EditorHandlerActivity -> act.findInProjectDialog.show() }
        ),
        IdeCommand(
            id = "cmd_safe_replace_project",
            title = "Safe Project-Wide Replace",
            subtitle = "Batch replace across project with rollback safeguards",
            category = "Search",
            shortcut = "Ctrl+Shift+R",
            iconEmoji = "RPL",
            action = { act: EditorHandlerActivity -> ProjectSearchReplaceDialog.show(act) }
        ),

        // Project category
        IdeCommand(
            id = "cmd_quick_run",
            title = "Quick Run Application",
            subtitle = "Assemble and launch debug APK on device",
            category = "Project",
            shortcut = "Ctrl+R",
            iconEmoji = "RUN",
            action = { act: EditorHandlerActivity ->
                val data = ActionData()
                data.put(android.content.Context::class.java, act)
                val registry = ActionsRegistry.getInstance() as? DefaultActionsRegistry
                val action = registry?.findAction(ActionItem.Location.EDITOR_TOOLBAR, "ide.editor.build.quickRun")
                if (action != null) {
                    registry.executeAction(action, data)
                } else {
                    act.flashInfo("Quick Run action not found")
                }
            }
        ),
        IdeCommand(
            id = "cmd_git_client",
            title = "Git Version Control",
            subtitle = "Commit, branch, push, or clone repositories",
            category = "Project",
            shortcut = "Ctrl+K",
            iconEmoji = "GIT",
            action = { EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.git") }
        ),
        IdeCommand(
            id = "cmd_build_variants",
            title = "Build Variants",
            subtitle = "Select debug, release, or custom flavors",
            category = "Project",
            shortcut = "Ctrl+V",
            iconEmoji = "VAR",
            action = { EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.buildVariants") }
        ),
        IdeCommand(
            id = "cmd_toggle_build_mode",
            title = "Toggle Build Mode (NDK / Gradle)",
            subtitle = "Switch between Offline NDK builder and Gradle daemon",
            category = "Project",
            shortcut = null,
            iconEmoji = "BLD",
            action = {
                val current = com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild
                if (!current && !com.tom.rv2ide.ndk.NdkResolver.isOfflineNdkInstalled()) {
                    val offlineDir = com.tom.rv2ide.ndk.NdkResolver.getOfflineNdkBaseDir().absolutePath
                    it.flashError("Offline NDK is not installed in $offlineDir. Install Offline NDK first.")
                } else {
                    val nextMode = if (current) com.tom.rv2ide.preferences.internal.BuildPreferences.BUILD_MODE_GRADLE else com.tom.rv2ide.preferences.internal.BuildPreferences.BUILD_MODE_OFFLINE_NDK
                    com.tom.rv2ide.preferences.internal.BuildPreferences.buildMode = nextMode
                    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onBuildModeChanged(it)
                    val label = if (!current) "Offline NDK Builder" else "Standard Gradle"
                    it.flashInfo("Switched build pipeline to: $label")
                }
            }
        ),
        IdeCommand(
            id = "cmd_split_editor",
            title = "Toggle Split Editor View",
            subtitle = "Display dual editor panes side-by-side or stacked",
            category = "Editor",
            shortcut = "Ctrl+\\",
            iconEmoji = "SPL",
            action = { SplitEditorCoordinator.toggleSplit(it) }
        ),

        // AI & Tools category
        IdeCommand(
            id = "cmd_open_ai",
            title = "AI Coding Assistant",
            subtitle = "Open Antigravity multi-agent coding chat",
            category = "AI",
            shortcut = "Ctrl+I",
            iconEmoji = "AI",
            action = { EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.artificial") }
        ),
        IdeCommand(
            id = "cmd_problems_panel",
            title = "Problems & Diagnostics Panel",
            subtitle = "Inspect compiler errors, warnings, and linter issues",
            category = "AI",
            shortcut = "Alt+6",
            iconEmoji = "ERR",
            action = { EditorSidebarActions.switchToSecondaryAction("ide.editor.sidebar.problems") }
        ),
        IdeCommand(
            id = "cmd_side_panel_width",
            title = "Side Panel Width Customization",
            subtitle = "Adjust sidebar navigation width from 60% to 95%",
            category = "AI",
            shortcut = null,
            iconEmoji = "WDT",
            action = { SidePanelWidthDialog.show(it) }
        ),
        IdeCommand(
            id = "cmd_settings",
            title = "IDE Preferences & Editor Settings",
            subtitle = "Configure fonts, colors, keybindings, and AI profiles",
            category = "AI",
            shortcut = "Ctrl+,",
            iconEmoji = "CFG",
            action = { it.startActivity(android.content.Intent(it, com.tom.rv2ide.activities.PreferencesActivity::class.java)) }
        )
    )

    fun show() {
        val dialog = BottomSheetDialog(activity)
        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_command_palette, null)
        dialog.setContentView(dialogView)
        com.tom.rv2ide.ui.design.CursedDialogHelper.styleBottomSheetDialog(dialog)

        val input = dialogView.findViewById<TextInputEditText>(R.id.paletteSearchInput)
        val chipGroup = dialogView.findViewById<ChipGroup>(R.id.paletteChipGroup)
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.paletteRecyclerView)

        recyclerView.layoutManager = LinearLayoutManager(activity)

        var selectedCategory: String = "All"
        var currentQuery: String = ""

        fun filterList(): List<IdeCommand> {
            return allCommands.filter { cmd ->
                val categoryMatch = selectedCategory == "All" || cmd.category.equals(selectedCategory, ignoreCase = true)
                val queryMatch = currentQuery.isBlank() ||
                        cmd.title.contains(currentQuery, ignoreCase = true) ||
                        cmd.subtitle.contains(currentQuery, ignoreCase = true) ||
                        cmd.category.contains(currentQuery, ignoreCase = true) ||
                        (cmd.shortcut?.contains(currentQuery, ignoreCase = true) == true)
                categoryMatch && queryMatch
            }
        }

        lateinit var adapter: CommandAdapter
        adapter = CommandAdapter(filterList()) { cmd ->
            dialog.dismiss()
            cmd.action(activity)
        }
        recyclerView.adapter = adapter

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString()?.trim().orEmpty()
                adapter.updateItems(filterList())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        input.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ENTER) {
                val current = adapter.getCurrentItems()
                if (current.isNotEmpty()) {
                    dialog.dismiss()
                    current[0].action(activity)
                    return@setOnKeyListener true
                }
            }
            false
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedCategory = when {
                checkedIds.contains(R.id.chipEditor) -> "Editor"
                checkedIds.contains(R.id.chipSearch) -> "Search"
                checkedIds.contains(R.id.chipProject) -> "Project"
                checkedIds.contains(R.id.chipAi) -> "AI"
                else -> "All"
            }
            adapter.updateItems(filterList())
        }

        dialog.show()
        input.requestFocus()
    }

    private class CommandAdapter(
        private var items: List<IdeCommand>,
        private val onSelect: (IdeCommand) -> Unit
    ) : RecyclerView.Adapter<CommandAdapter.ViewHolder>() {

        fun updateItems(newItems: List<IdeCommand>) {
            this.items = newItems
            notifyDataSetChanged()
        }

        fun getCurrentItems(): List<IdeCommand> = items

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_command_palette, parent, false)
            return ViewHolder(v)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val cmd = items[position]
            holder.title.text = cmd.title
            holder.subtitle.text = "${cmd.category} • ${cmd.subtitle}"
            holder.icon.text = cmd.iconEmoji
            if (!cmd.shortcut.isNullOrBlank()) {
                holder.shortcut.visibility = View.VISIBLE
                holder.shortcut.text = cmd.shortcut
            } else {
                holder.shortcut.visibility = View.GONE
            }
            holder.itemView.setOnClickListener { onSelect(cmd) }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.paletteItemTitle)
            val subtitle: TextView = view.findViewById(R.id.paletteItemSubtitle)
            val icon: TextView = view.findViewById(R.id.paletteItemIcon)
            val shortcut: TextView = view.findViewById(R.id.paletteItemShortcut)
        }
    }
}
