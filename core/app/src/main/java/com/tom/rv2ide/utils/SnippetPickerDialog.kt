/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Mobile Snippet Picker and Placeholder Navigation Dialog.
 */

package com.tom.rv2ide.utils

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.editor.ui.IDEEditor
import io.github.rosemoe.sora.widget.CodeEditor

data class IdeSnippet(
    val prefix: String,
    val description: String,
    val body: String,
    val language: String
)

object SnippetPickerDialog {

    private val BUILTIN_SNIPPETS = listOf(
        // Kotlin snippets
        IdeSnippet("fun", "Function declaration", "fun \${1:name}(\${2:params}): \${3:Unit} {\n    \$0\n}", "kt"),
        IdeSnippet("class", "Class declaration", "class \${1:Name} {\n    \$0\n}", "kt"),
        IdeSnippet("if", "If condition block", "if (\${1:condition}) {\n    \$0\n}", "kt"),
        IdeSnippet("ife", "If-else block", "if (\${1:condition}) {\n    \$1\n} else {\n    \$0\n}", "kt"),
        IdeSnippet("tryc", "Try-catch block", "try {\n    \$0\n} catch (e: Exception) {\n    e.printStackTrace()\n}", "kt"),
        IdeSnippet("println", "Print to standard output", "println(\"\${1:message}\")\$0", "kt"),

        // Java snippets
        IdeSnippet("psvm", "Public static void main", "public static void main(String[] args) {\n    \$0\n}", "java"),
        IdeSnippet("sout", "Print to stdout", "System.out.println(\"\${1:message}\");\$0", "java"),
        IdeSnippet("fori", "Standard for-loop with index", "for (int \${1:i} = 0; \${1:i} < \${2:10}; \${1:i}++) {\n    \$0\n}", "java"),
        IdeSnippet("class", "Class declaration", "public class \${1:Name} {\n    \$0\n}", "java"),
        IdeSnippet("tryc", "Try-catch statement", "try {\n    \$0\n} catch (\${1:Exception} e) {\n    e.printStackTrace();\n}", "java"),

        // XML snippets
        IdeSnippet("btn", "MaterialButton", "<com.google.android.material.button.MaterialButton\n    android:id=\"@+id/\${1:button}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\"\n    android:text=\"\${2:Button}\" />\$0", "xml"),
        IdeSnippet("tv", "TextView", "<TextView\n    android:id=\"@+id/\${1:text_view}\"\n    android:layout_width=\"wrap_content\"\n    android:layout_height=\"wrap_content\"\n    android:text=\"\${2:Text}\" />\$0", "xml"),
        IdeSnippet("ll", "LinearLayout vertical", "<LinearLayout\n    android:layout_width=\"match_parent\"\n    android:layout_height=\"wrap_content\"\n    android:orientation=\"vertical\">\n    \$0\n</LinearLayout>", "xml")
    )

    fun show(editor: CodeEditor) {
        val context = editor.context
        val ext = (editor as? IDEEditor)?.file?.extension?.lowercase() ?: "kt"

        val availableSnippets = BUILTIN_SNIPPETS.filter { it.language == ext || it.language == "kt" }

        val dialogView = LayoutInflater.from(context).inflate(R.layout.dialog_command_palette, null)
        dialogView.findViewById<View>(R.id.paletteInputLayout).visibility = View.GONE
        dialogView.findViewById<View>(R.id.paletteChipGroup).visibility = View.GONE
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.paletteRecyclerView)
        recyclerView.layoutManager = LinearLayoutManager(context)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Code Snippets (${ext.uppercase()})")
            .setView(dialogView)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        recyclerView.adapter = SnippetAdapter(availableSnippets) { snippet ->
            dialog.dismiss()
            insertSnippet(editor, snippet)
        }

        dialog.show()
        com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)
    }

    private fun insertSnippet(editor: CodeEditor, snippet: IdeSnippet) {
        // Strip ${1:default} placeholders for simple clean insertion or expand via snippet engine
        val cleanText = snippet.body.replace(Regex("\\$\\{(\\d+):([^}]+)\\}")) { it.groupValues[2] }
            .replace(Regex("\\$\\d+"), "")

        editor.commitText(cleanText)
    }

    private class SnippetAdapter(
        private val items: List<IdeSnippet>,
        private val onSelect: (IdeSnippet) -> Unit
    ) : RecyclerView.Adapter<SnippetAdapter.ViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_command_palette, parent, false)
            return ViewHolder(v)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val s = items[position]
            holder.title.text = s.prefix
            holder.subtitle.text = s.description
            holder.icon.text = "SNP"
            holder.shortcut.visibility = View.VISIBLE
            holder.shortcut.text = s.language.uppercase()
            holder.itemView.setOnClickListener { onSelect(s) }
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
