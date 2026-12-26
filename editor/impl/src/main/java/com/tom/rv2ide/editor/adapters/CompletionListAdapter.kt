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
package com.tom.rv2ide.editor.adapters

import android.content.res.Resources
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.tom.rv2ide.editor.R
import com.tom.rv2ide.editor.databinding.LayoutCompletionItemBinding
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.lsp.java.utils.JavaType
import com.tom.rv2ide.lsp.models.ClassCompletionData
import com.tom.rv2ide.lsp.models.CompletionItem as LspCompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind.ANNOTATION_TYPE
import com.tom.rv2ide.lsp.models.CompletionItemKind.CLASS
import com.tom.rv2ide.lsp.models.CompletionItemKind.CONSTRUCTOR
import com.tom.rv2ide.lsp.models.CompletionItemKind.ENUM
import com.tom.rv2ide.lsp.models.CompletionItemKind.ENUM_MEMBER
import com.tom.rv2ide.lsp.models.CompletionItemKind.FIELD
import com.tom.rv2ide.lsp.models.CompletionItemKind.FUNCTION
import com.tom.rv2ide.lsp.models.CompletionItemKind.INTERFACE
import com.tom.rv2ide.lsp.models.CompletionItemKind.KEYWORD
import com.tom.rv2ide.lsp.models.CompletionItemKind.METHOD
import com.tom.rv2ide.lsp.models.CompletionItemKind.MODULE
import com.tom.rv2ide.lsp.models.CompletionItemKind.NONE
import com.tom.rv2ide.lsp.models.CompletionItemKind.PROPERTY
import com.tom.rv2ide.lsp.models.CompletionItemKind.SNIPPET
import com.tom.rv2ide.lsp.models.CompletionItemKind.TYPE_PARAMETER
import com.tom.rv2ide.lsp.models.CompletionItemKind.VALUE
import com.tom.rv2ide.lsp.models.CompletionItemKind.VARIABLE
import com.tom.rv2ide.lsp.models.MemberCompletionData
import com.tom.rv2ide.lsp.models.MethodCompletionData
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.resources.R.string.msg_api_info_deprecated
import com.tom.rv2ide.resources.R.string.msg_api_info_removed
import com.tom.rv2ide.resources.R.string.msg_api_info_since
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE.COMPLETION_WND_TEXT_API
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE.COMPLETION_WND_TEXT_DETAIL
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE.COMPLETION_WND_TEXT_LABEL
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE.COMPLETION_WND_TEXT_TYPE
import com.tom.rv2ide.tasks.executeAsync
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.xml.versions.ApiVersions
import io.github.rosemoe.sora.widget.component.EditorCompletionAdapter
import org.eclipse.jdt.core.Signature

class CompletionListAdapter : EditorCompletionAdapter() {

  @Volatile
  var currentPrefix: String = ""

  override fun getItemHeight(): Int {
    return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            40f,
            Resources.getSystem().displayMetrics,
        )
        .toInt()
  }

  override fun getView(
      position: Int,
      convertView: View?,
      parent: ViewGroup?,
      isCurrentCursorPosition: Boolean,
  ): View {
    val binding =
        convertView?.let { LayoutCompletionItemBinding.bind(it) }
            ?: LayoutCompletionItemBinding.inflate(LayoutInflater.from(context), parent, false)
    val item = getItem(position) as LspCompletionItem
    val label = item.ideLabel
    val rawDesc = item.detail.orEmpty()
    val tagMatch = Regex("""^\[(AI|SNIP|IMGUI|JNI|HOOK|GL|NDK|FN|VAR|MAC|XML|KTS|JSON|JS|TS)\]\s*(.*)$""").find(rawDesc)
    val badgeTag = tagMatch?.groupValues?.get(1)
    val desc = (tagMatch?.groupValues?.get(2) ?: rawDesc).trim()
    val isAi = item.isAiPrediction || badgeTag == "AI"

    val kind = item.completionKind
    val header = if (isAi) "AI" else badgeTag ?: kindBadgeLetter(kind)
    val rightTypePreview = resolveRightTypePreview(item, desc)

    binding.completionIconText.text = header
    binding.completionLabel.text = highlightMatchedLabel(label, currentPrefix, isAi)
    binding.completionType.text = rightTypePreview
    binding.completionType.visibility = if (rightTypePreview.isEmpty()) View.GONE else View.VISIBLE
    binding.completionDetail.text = desc
    binding.completionIconText.typeface = DesignTokens.jetbrainsMonoMedium(context)
    binding.completionLabel.typeface = DesignTokens.jetbrainsMonoMedium(context)
    binding.completionType.typeface = DesignTokens.jetbrainsMonoRegular(context)
    binding.completionDetail.typeface = DesignTokens.figtreeRegular(context)
    binding.completionDetail.visibility = if (desc.isEmpty()) View.GONE else View.VISIBLE

    binding.completionApiInfo.visibility = View.GONE

    applyColorScheme(binding, isCurrentCursorPosition, badgeTag, kind, isAi)
    showApiInfoIfNeeded(item, binding.completionApiInfo)
    return binding.root
  }

  private fun kindBadgeLetter(kind: com.tom.rv2ide.lsp.models.CompletionItemKind): String {
    return when (kind) {
      FUNCTION, METHOD, CONSTRUCTOR -> "F"
      CLASS -> "C"
      INTERFACE -> "I"
      ENUM, ENUM_MEMBER -> "E"
      ANNOTATION_TYPE -> "@"
      TYPE_PARAMETER -> "T"
      MODULE -> "M"
      VARIABLE, VALUE -> "V"
      PROPERTY, FIELD -> "P"
      KEYWORD -> "K"
      SNIPPET -> "S"
      NONE -> "•"
    }
  }

  private fun resolveRightTypePreview(item: LspCompletionItem, desc: String): String {
    val override = item.overrideTypeText?.trim()
    if (!override.isNullOrEmpty()) return override

    if (desc.startsWith("From package '") && desc.endsWith("'")) {
      return desc.removePrefix("From package '").removeSuffix("'")
    }
    if (desc.contains("->")) {
      val ret = desc.substringAfterLast("->").trim()
      if (ret.isNotEmpty() && ret.length <= 28) return ret
    }
    if (desc.startsWith("fun ") || desc.contains("): ")) {
      val colonRet = desc.substringAfterLast("): ", "").trim()
      if (colonRet.isNotEmpty() && colonRet.length <= 28) return colonRet
    }

    return when (item.completionKind) {
      FUNCTION, METHOD -> "fn"
      CONSTRUCTOR -> "init"
      CLASS -> "class"
      INTERFACE -> "iface"
      ENUM, ENUM_MEMBER -> "enum"
      ANNOTATION_TYPE -> "anno"
      VARIABLE, VALUE -> "var"
      PROPERTY, FIELD -> "prop"
      KEYWORD -> "kw"
      SNIPPET -> "snip"
      MODULE -> "pkg"
      TYPE_PARAMETER -> "type"
      NONE -> ""
    }
  }

  private fun highlightMatchedLabel(
      label: String,
      query: String,
      isAiPrediction: Boolean = false,
  ): CharSequence {
    val cleanQuery = query.trim().substringAfterLast('.').substringAfterLast("::").substringAfterLast("->")
      .removePrefix("<").removePrefix("@").removePrefix("\"")
    if (cleanQuery.isEmpty() || label.isEmpty()) return label

    val highlightColor =
        if (isAiPrediction) DesignTokens.accent(context) else DesignTokens.info(context)
    val ssb = SpannableStringBuilder(label)
    val lowerLabel = label.lowercase()
    val lowerQuery = cleanQuery.lowercase()

    val subIdx = lowerLabel.indexOf(lowerQuery)
    if (subIdx >= 0) {
      val end = (subIdx + lowerQuery.length).coerceAtMost(label.length)
      ssb.setSpan(ForegroundColorSpan(highlightColor), subIdx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      ssb.setSpan(StyleSpan(Typeface.BOLD), subIdx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      return ssb
    }

    // Ordered CamelCase / subsequence match highlighting
    val matchedIndices = ArrayList<Int>(lowerQuery.length)
    var li = 0
    var qi = 0
    while (li < lowerLabel.length && qi < lowerQuery.length) {
      if (lowerLabel[li] == lowerQuery[qi]) {
        matchedIndices.add(li)
        qi++
      }
      li++
    }
    if (qi == lowerQuery.length) {
      for (idx in matchedIndices) {
        ssb.setSpan(ForegroundColorSpan(highlightColor), idx, idx + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }
    return ssb
  }

  private fun applyColorScheme(
      binding: LayoutCompletionItemBinding,
      isCurrent: Boolean,
      badgeTag: String? = null,
      kind: com.tom.rv2ide.lsp.models.CompletionItemKind = NONE,
      isAiPrediction: Boolean = false,
  ) {
    val ctx = binding.root.context
    setItemBackground(binding, isCurrent, isAiPrediction)
    if (isAiPrediction) {
      val accent = DesignTokens.accent(ctx)
      binding.completionLabel.setTextColor(DesignTokens.textPrimary(ctx))
      binding.completionDetail.setTextColor(accent)
      binding.completionApiInfo.setTextColor(DesignTokens.textSecondary(ctx))
      binding.completionType.setTextColor(accent)
      binding.divider.setBackgroundColor(DesignTokens.border(ctx))
      binding.completionIconCard.setCardBackgroundColor(DesignTokens.accentTint(ctx))
      binding.completionIconText.setTextColor(accent)
      return
    }

    binding.completionLabel.setTextColor(DesignTokens.textPrimary(ctx))
    binding.completionDetail.setTextColor(DesignTokens.textSecondary(ctx))
    binding.completionApiInfo.setTextColor(DesignTokens.textSecondary(ctx))
    binding.completionType.setTextColor(DesignTokens.textSecondary(ctx))
    binding.divider.setBackgroundColor(DesignTokens.border(ctx))

    val accentColor = when (badgeTag) {
      "SNIP" -> DesignTokens.success(ctx)
      "IMGUI" -> DesignTokens.info(ctx)
      "JNI" -> DesignTokens.warning(ctx)
      "HOOK" -> DesignTokens.error(ctx)
      "GL" -> DesignTokens.accent(ctx)
      "NDK" -> DesignTokens.info(ctx)
      "MAC" -> DesignTokens.accentSecondary(ctx)
      "FN" -> DesignTokens.info(ctx)
      "VAR" -> DesignTokens.success(ctx)
      "XML" -> DesignTokens.accentSecondary(ctx)
      "KTS" -> DesignTokens.warning(ctx)
      "JSON" -> DesignTokens.warning(ctx)
      "JS", "TS" -> DesignTokens.info(ctx)
      else -> when (kind) {
        FUNCTION, METHOD, CONSTRUCTOR -> DesignTokens.info(ctx)
        CLASS, INTERFACE, ENUM, ENUM_MEMBER, ANNOTATION_TYPE, TYPE_PARAMETER -> DesignTokens.accentSecondary(ctx)
        VARIABLE, VALUE -> DesignTokens.success(ctx)
        PROPERTY, FIELD -> DesignTokens.info(ctx)
        KEYWORD -> DesignTokens.accent(ctx)
        SNIPPET -> DesignTokens.success(ctx)
        MODULE -> DesignTokens.warning(ctx)
        NONE -> DesignTokens.textSecondary(ctx)
      }
    }
    val fillBg = Color.argb(38, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
    binding.completionIconCard.setCardBackgroundColor(fillBg)
    binding.completionIconText.setTextColor(accentColor)
  }

  private fun setItemBackground(
      binding: LayoutCompletionItemBinding,
      isCurrent: Boolean,
      isAiPrediction: Boolean = false,
  ) {
    val ctx = binding.root.context
    val color =
        when {
          isCurrent && isAiPrediction -> DesignTokens.accentTint(ctx)
          isCurrent -> DesignTokens.surface(ctx)
          isAiPrediction -> DesignTokens.infoTint(ctx)
          else -> Color.TRANSPARENT
        }
    binding.completionActiveAccent.setBackgroundColor(
        if (isAiPrediction) DesignTokens.accent(ctx) else DesignTokens.info(ctx)
    )
    binding.completionActiveAccent.visibility =
        if (isCurrent || isAiPrediction) View.VISIBLE else View.INVISIBLE

    val cornerRadius =
        ctx.resources
            .getDimensionPixelSize(R.dimen.completion_window_corner_radius)
            .toFloat()

    val gd =
        GradientDrawable().apply {
          setColor(color)
          setCornerRadius(cornerRadius)
        }

    binding.root.background = gd
  }

  private fun showApiInfoIfNeeded(item: LspCompletionItem, textView: TextView) {
    executeAsync({
      if (!isValidForApiVersion(item)) {
        return@executeAsync null
      }

      val data = item.data
      val versions =
          Lookup.getDefault().lookup(ApiVersions.COMPLETION_LOOKUP_KEY) ?: return@executeAsync null
      val info =
          when (data) {
            is ClassCompletionData -> versions.classInfo(data.className)
            is MemberCompletionData -> {
              if (data is MethodCompletionData) {
                // if the member is a method
                // build the method identifier by joining the method name and the erased parameter
                // types
                // for method 'int some(String)', the identifier becomes 'some(Ljava/lang/String;)'
                // return type of the method is ignored
                versions.memberInfo(
                    data.classInfo.flatName,
                    methodIdentifier(data.memberName, data.erasedParameterTypes),
                )
              } else {
                versions.memberInfo(data.classInfo.flatName, data.memberName)
              }
            }

            else -> return@executeAsync null
          }

      val sb = StringBuilder()
      if (info!!.since > 1) {
        sb.append(textView.context.getString(msg_api_info_since, info.since))
        sb.append("\n")
      }

      if (info.removedIn > 0) {
        sb.append(textView.context.getString(msg_api_info_removed, info.removedIn))
        sb.append("\n")
      }

      if (info.deprecatedIn > 0) {
        sb.append(textView.context.getString(msg_api_info_deprecated, info.deprecatedIn))
        sb.append("\n")
      }

      return@executeAsync sb
    }) {
      if (it.isNullOrBlank()) {
        textView.visibility = View.GONE
        return@executeAsync
      }

      textView.text = it
      textView.visibility = View.VISIBLE
    }
  }

  private fun methodIdentifier(memberName: String, erasedParameterTypes: List<String>): String {
    val sb = StringBuilder()
    sb.append(memberName)
    sb.append('(')
    for (type in erasedParameterTypes) {
      if (type.length == 1 && JavaType.primitiveFor(type[0]) != null) {
        sb.append(type)
      } else {
        sb.append(Signature.createTypeSignature(type, true))
      }
    }
    sb.append(')')
    return sb.toString()
  }

  private fun isValidForApiVersion(item: LspCompletionItem?): Boolean {
    if (item == null) {
      return false
    }
    val type = item.completionKind
    val data = item.data
    return if ( // These represent a class type
        (type === CLASS ||
            type === INTERFACE ||
            type === ENUM ||

            // These represent a method type
            type === METHOD ||
            type === CONSTRUCTOR ||

            // A field type
            type === FIELD) && data != null
    ) {
      val className =
          when (data) {
            is ClassCompletionData -> data.className
            is MemberCompletionData -> data.classInfo.className
            else -> null
          }
      !className.isNullOrBlank()
    } else false
  }
}
