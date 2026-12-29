package com.tom.rv2ide.ui.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.resources.R

/**
 * Unified native Dialog, BottomSheet, and Context/Dropdown Menu builder for CURSED ACS.
 * - Dialogs: 16dp corners, ds_surface_raised, max 2 buttons (Primary/Danger + Secondary/Outline),
 *   dimmed backdrop + blur-behind on Android 12+ (API 31+), 200ms fade+scale animation.
 * - Bottom Sheets: 20dp top-only corners, centered pill drag handle, swipe down to dismiss, 280ms spring.
 * - Dropdown / Context Menus: 14dp raised surface, 1dp ds_border.
 */
object CursedDialogHelper {

  private const val PREFS_AGENT = "ai_agent_prefs"
  private const val KEY_DEV_ALLOW_CONFIGURE_ACCOUNT_LOGIN = "dev_allow_configure_account_login"
  private const val KEY_DEV_ENABLE_COPY_API_KEY_BUTTON = "dev_enable_copy_api_key_btn"
  private const val TAG_COPY_SECRET_BTN = "cursed_copy_secret_btn"

  @JvmStatic
  fun isAllowConfigureForAccountLogin(ctx: Context): Boolean =
      ctx.applicationContext.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)
          .getBoolean(KEY_DEV_ALLOW_CONFIGURE_ACCOUNT_LOGIN, false)

  @JvmStatic
  fun setAllowConfigureForAccountLogin(ctx: Context, enabled: Boolean) {
    ctx.applicationContext.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_DEV_ALLOW_CONFIGURE_ACCOUNT_LOGIN, enabled)
        .apply()
  }

  @JvmStatic
  fun isCopyApiKeyButtonEnabled(ctx: Context): Boolean =
      ctx.applicationContext.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)
          .getBoolean(KEY_DEV_ENABLE_COPY_API_KEY_BUTTON, false)

  @JvmStatic
  fun setCopyApiKeyButtonEnabled(ctx: Context, enabled: Boolean) {
    ctx.applicationContext.getSharedPreferences(PREFS_AGENT, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_DEV_ENABLE_COPY_API_KEY_BUTTON, enabled)
        .apply()
  }

  /** Optional host-registered callback to resolve decrypted keys/tokens for dialog copy hooks. */
  @JvmStatic
  var providerKeyLookup: ((ctx: Context, hintOrTitle: String, maskedOrLabel: String?) -> String?)? = null

  @JvmStatic
  fun copySecretToClipboard(ctx: Context, label: String, secret: String?) {
    val value = secret?.trim().orEmpty()
    if (value.isEmpty()) {
      CursedToast.warning(ctx, "No $label stored to copy")
      return
    }
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, value))
    CursedToast.success(ctx, "$label copied")
  }

  @JvmStatic
  fun createCompactCopyIconButton(
      ctx: Context,
      contentDesc: String = "Copy key",
      sizeDp: Int = 32,
      onClick: () -> Unit,
  ): ImageButton {
    val sz = dp(ctx, sizeDp)
    val pad = dp(ctx, 7)
    return ImageButton(ctx).apply {
      tag = TAG_COPY_SECRET_BTN
      setImageResource(R.drawable.ic_lucide_copy)
      imageTintList = ColorStateList.valueOf(DesignTokens.textSecondary(ctx))
      scaleType = ImageView.ScaleType.FIT_CENTER
      setPadding(pad, pad, pad, pad)
      contentDescription = contentDesc
      background =
          DesignTokens.rippleSurface(
              ctx,
              fillColor = DesignTokens.surface(ctx),
              strokeColor = DesignTokens.border(ctx),
              cornerDp = 8,
              strokeDp = 1,
          )
      layoutParams = LinearLayout.LayoutParams(sz, sz)
      isClickable = true
      isFocusable = true
      MotionHelper.attachPressSpring(this)
      setOnClickListener { onClick() }
    }
  }

  private fun isSecretInputHint(hintText: String): Boolean {
    val h = hintText.lowercase()
    return h.contains("api key") ||
        h.contains("api_key") ||
        h.contains("authorization") ||
        h.contains("bearer") ||
        h.contains("token") ||
        h.contains("custom headers") ||
        h.contains("environment variables")
  }

  private fun attachCopyHooksToEditTextIfNeeded(editText: EditText, ctx: Context) {
    val parent = editText.parent as? LinearLayout ?: return
    if (parent.findViewWithTag<View>("$TAG_COPY_SECRET_BTN:${editText.hashCode()}") != null) return
    val hintStr = editText.hint?.toString().orEmpty()
    if (hintStr.contains("add another api key", ignoreCase = true)) return
    val isSecret = isSecretInputHint(hintStr)
    if (!isSecret) return

    val copyBtn =
        createCompactCopyIconButton(ctx, contentDesc = "Copy secret") {
          val entered = editText.text?.toString()?.trim().orEmpty()
          if (entered.isNotEmpty()) {
            copySecretToClipboard(ctx, "Token / Header", entered)
          } else {
            val resolved = providerKeyLookup?.invoke(ctx, hintStr, null)
            copySecretToClipboard(ctx, "API Key", resolved)
          }
        }.apply {
          tag = "$TAG_COPY_SECRET_BTN:${editText.hashCode()}"
          visibility = editText.visibility
        }

    if (parent.orientation == LinearLayout.HORIZONTAL) {
      val idx = parent.indexOfChild(editText)
      (copyBtn.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(ctx, 6)
      parent.addView(copyBtn, (idx + 1).coerceAtMost(parent.childCount))
      return
    }

    val idx = parent.indexOfChild(editText)
    val origLp = editText.layoutParams
    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          layoutParams = origLp
          visibility = editText.visibility
        }
    parent.removeViewAt(idx)
    editText.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    row.addView(editText)
    (copyBtn.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(ctx, 6)
    row.addView(copyBtn)
    parent.addView(row, idx)
    val syncRowVis = {
      val v = editText.visibility
      if (row.visibility != v) row.visibility = v
      if (copyBtn.visibility != v) copyBtn.visibility = v
    }
    editText.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncRowVis() }
  }

  private fun scanAndAttachCopyHooks(root: View, ctx: Context) {
    if (!isCopyApiKeyButtonEnabled(ctx)) return
    val edits = ArrayList<EditText>()
    fun collect(v: View) {
      if (v is EditText) {
        edits.add(v)
      } else if (v is ViewGroup) {
        for (i in 0 until v.childCount) collect(v.getChildAt(i))
      }
    }
    collect(root)
    for (ed in edits) {
      attachCopyHooksToEditTextIfNeeded(ed, ctx)
    }
  }

  private fun attachProviderKeysDialogCopyHooks(bulkInput: EditText) {
    bulkInput.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
          override fun onViewAttachedToWindow(v: View) {
            val ctx = v.context
            if (!isCopyApiKeyButtonEnabled(ctx)) return
            v.post {
              val poolSection = v.parent as? LinearLayout ?: return@post
              val dialogContainer = poolSection.parent as? LinearLayout ?: poolSection
              // 1. Add Copy button into addKeysRow (index 3 in poolSection)
              for (i in 0 until poolSection.childCount) {
                val child = poolSection.getChildAt(i)
                if (child is LinearLayout &&
                    child !== v &&
                    child.orientation == LinearLayout.HORIZONTAL &&
                    child.findViewWithTag<View>(TAG_COPY_SECRET_BTN) == null
                ) {
                  val hasAddBtn =
                      (0 until child.childCount).any { idx ->
                        (child.getChildAt(idx) as? TextView)?.text?.toString()
                            ?.contains("Add Key", ignoreCase = true) == true
                      }
                  if (hasAddBtn) {
                    val baseUrlStr = findBaseUrlInDialog(dialogContainer)
                    val titleHint = findDisplayNameInDialog(dialogContainer)
                    val copyActiveBtn =
                        createCompactCopyIconButton(ctx, contentDesc = "Copy API key") {
                          val pending = bulkInput.text?.toString()?.trim().orEmpty()
                          if (pending.isNotEmpty()) {
                            copySecretToClipboard(ctx, "API Key", pending)
                          } else {
                            val secret =
                                providerKeyLookup?.invoke(ctx, "$titleHint|$baseUrlStr", null)
                            copySecretToClipboard(ctx, "API Key", secret)
                          }
                        }.apply {
                          (layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(ctx, 8)
                        }
                    child.addView(copyActiveBtn, 0)
                  }
                }
              }
              // 2. Attach copy buttons onto existing and future pool key rows
              val keysListContainer =
                  (0 until poolSection.childCount)
                      .map { poolSection.getChildAt(it) }
                      .filterIsInstance<LinearLayout>()
                      .lastOrNull()
              if (keysListContainer != null) {
                val attachRowCopyButtons: () -> Unit = {
                  val baseUrlStr = findBaseUrlInDialog(dialogContainer)
                  val titleHint = findDisplayNameInDialog(dialogContainer)
                  for (rIdx in 0 until keysListContainer.childCount) {
                    val row = keysListContainer.getChildAt(rIdx) as? LinearLayout ?: continue
                    if (row.findViewWithTag<View>(TAG_COPY_SECRET_BTN) != null) continue
                    val rowTexts = ArrayList<String>()
                    fun collectTv(node: View) {
                      if (node is TextView) rowTexts.add(node.text?.toString().orEmpty())
                      else if (node is ViewGroup) {
                        for (c in 0 until node.childCount) collectTv(node.getChildAt(c))
                      }
                    }
                    collectTv(row)
                    val labelLine = rowTexts.firstOrNull { it.contains("·") } ?: continue
                    val copyRowBtn =
                        createCompactCopyIconButton(ctx, contentDesc = "Copy key", sizeDp = 28) {
                          val resolved =
                              providerKeyLookup?.invoke(ctx, "$titleHint|$baseUrlStr", labelLine)
                          copySecretToClipboard(ctx, "API Key", resolved)
                        }.apply {
                          (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(ctx, 6)
                        }
                    val insertPos = (row.childCount - 1).coerceAtLeast(0)
                    row.addView(copyRowBtn, insertPos)
                  }
                }
                attachRowCopyButtons()
                keysListContainer.setOnHierarchyChangeListener(
                    object : ViewGroup.OnHierarchyChangeListener {
                      override fun onChildViewAdded(parent: View?, child: View?) {
                        keysListContainer.post { attachRowCopyButtons() }
                      }
                      override fun onChildViewRemoved(parent: View?, child: View?) {}
                    }
                )
              }
              // 3. Also hook customAuthHeaderInput / customHeadersInput in the same dialog
              scanAndAttachCopyHooks(dialogContainer, ctx)
            }
          }

          override fun onViewDetachedFromWindow(v: View) {}
        }
    )
  }

  private fun findBaseUrlInDialog(container: ViewGroup): String {
    for (i in 0 until container.childCount) {
      val c = container.getChildAt(i)
      if (c is EditText) {
        val txt = c.text?.toString()?.trim().orEmpty()
        if (txt.startsWith("http://", ignoreCase = true) || txt.startsWith("https://", ignoreCase = true)) {
          return txt
        }
      }
    }
    return ""
  }

  private fun findDisplayNameInDialog(container: ViewGroup): String {
    for (i in 0 until container.childCount) {
      val c = container.getChildAt(i)
      if (c is EditText) {
        val txt = c.text?.toString()?.trim().orEmpty()
        if (txt.isNotEmpty() && !txt.startsWith("http")) {
          return txt
        }
      }
    }
    return ""
  }

  @JvmStatic
  fun dp(ctx: Context, value: Int): Int = DesignTokens.dp(ctx, value)

  @JvmStatic
  fun createDialogShell(ctx: Context, paddingDp: Int = 20): LinearLayout {
    val p = dp(ctx, paddingDp)
    return LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(p, p, p, p)
      background =
          DesignTokens.roundedSurface(
              ctx,
              fillColor = DesignTokens.surfaceRaised(ctx),
              strokeColor = DesignTokens.border(ctx),
              cornerDp = DesignTokens.RADIUS_DIALOG_DP,
              strokeDp = 1,
          )
    }
  }

  @JvmStatic
  fun createHeader(
      ctx: Context,
      title: String,
      subtitle: String? = null,
      onClose: (() -> Unit)? = null,
  ): LinearLayout {
    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          layoutParams =
              LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
        }
    val col =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    col.addView(
        TextView(ctx).apply {
          text = title
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
          typeface = DesignTokens.soraMedium(ctx)
          setTextColor(DesignTokens.textPrimary(ctx))
          maxLines = 2
          ellipsize = TextUtils.TruncateAt.END
        }
    )
    if (!subtitle.isNullOrBlank()) {
      col.addView(
          TextView(ctx).apply {
            text = subtitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = DesignTokens.figtreeRegular(ctx)
            setTextColor(DesignTokens.textSecondary(ctx))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(ctx, 2), 0, 0)
          }
      )
    }
    row.addView(col)

    if (onClose != null) {
      val closeBtn =
          ImageView(ctx).apply {
            setImageResource(R.drawable.ic_lucide_x)
            imageTintList = ColorStateList.valueOf(DesignTokens.textSecondary(ctx))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
            background =
                DesignTokens.pillDrawable(
                    ctx,
                    fillColor = DesignTokens.surface(ctx),
                    strokeColor = DesignTokens.border(ctx),
                    strokeDp = 1,
                )
            isClickable = true
            isFocusable = true
            contentDescription = "Close"
            layoutParams =
                LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)).apply {
                  marginStart = dp(ctx, 12)
                }
            setOnClickListener { onClose() }
          }
      MotionHelper.attachPressSpring(closeBtn)
      DesignTokens.ensureMinTapTarget(closeBtn)
      row.addView(closeBtn)
    }
    return row
  }

  @JvmStatic
  fun createInput(
      ctx: Context,
      hintText: String,
      initialText: String = "",
      minLines: Int = 1,
      maxLines: Int = 6,
  ): EditText {
    return EditText(ctx).apply {
      hint = hintText
      setText(initialText)
      if (initialText.isNotEmpty()) setSelection(initialText.length)
      setTextColor(DesignTokens.textPrimary(ctx))
      setHintTextColor(DesignTokens.textSecondary(ctx))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      typeface = DesignTokens.figtreeRegular(ctx)
      this.minLines = minLines
      this.maxLines = maxLines
      minimumHeight = dp(ctx, 48)
      gravity =
          if (minLines > 1) Gravity.TOP or Gravity.START
          else Gravity.CENTER_VERTICAL or Gravity.START
      setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
      background =
          DesignTokens.roundedSurface(
              ctx,
              fillColor = DesignTokens.surface(ctx),
              strokeColor = DesignTokens.border(ctx),
              cornerDp = DesignTokens.RADIUS_INPUT_DP,
              strokeDp = 1,
          )
      if (isSecretInputHint(hintText)) {
        attachProviderKeysDialogCopyHooks(this)
      }
    }
  }

  enum class ButtonRole {
    PRIMARY,
    SECONDARY,
    OUTLINE,
    TEXT,
    DANGER,
  }

  @JvmStatic
  @JvmOverloads
  fun createPillButton(
      ctx: Context,
      label: String,
      role: ButtonRole = ButtonRole.SECONDARY,
      @DrawableRes iconRes: Int = 0,
      heightDp: Int = 40,
      onClick: () -> Unit,
  ): MaterialButton {
    val accent = DesignTokens.accent(ctx)
    val error = DesignTokens.error(ctx)
    val textPrimary = DesignTokens.textPrimary(ctx)
    val bgColor =
        when (role) {
          ButtonRole.PRIMARY -> accent
          ButtonRole.SECONDARY -> DesignTokens.surface(ctx)
          ButtonRole.OUTLINE, ButtonRole.TEXT -> Color.TRANSPARENT
          ButtonRole.DANGER -> DesignTokens.errorTint(ctx)
        }
    val fgColor =
        when (role) {
          ButtonRole.PRIMARY -> DesignTokens.onAccent(ctx)
          ButtonRole.SECONDARY, ButtonRole.OUTLINE -> textPrimary
          ButtonRole.TEXT -> accent
          ButtonRole.DANGER -> error
        }
    val strokeColor =
        when (role) {
          ButtonRole.PRIMARY, ButtonRole.TEXT -> Color.TRANSPARENT
          ButtonRole.SECONDARY, ButtonRole.OUTLINE -> DesignTokens.border(ctx)
          ButtonRole.DANGER -> error
        }
    return MaterialButton(ctx).apply {
      text = label
      isAllCaps = false
      setTextSize(TypedValue.COMPLEX_UNIT_SP, if (heightDp <= 34) 12f else 14f)
      typeface = DesignTokens.figtreeMedium(ctx)
      setTextColor(fgColor)
      backgroundTintList = ColorStateList.valueOf(bgColor)
      this.strokeColor = ColorStateList.valueOf(strokeColor)
      this.strokeWidth =
          if (strokeColor == Color.TRANSPARENT) 0 else dp(ctx, 1).coerceAtLeast(1)
      cornerRadius = dp(ctx, DesignTokens.RADIUS_PILL_DP)
      insetTop = 0
      insetBottom = 0
      minWidth = 0
      minimumWidth = 0
      minHeight = dp(ctx, heightDp)
      minimumHeight = dp(ctx, heightDp)
      elevation = 0f
      stateListAnimator = null
      val hPad = if (heightDp <= 34) dp(ctx, 12) else dp(ctx, 16)
      setPadding(hPad, 0, hPad, 0)
      if (iconRes != 0) {
        setIconResource(iconRes)
        iconSize = dp(ctx, if (heightDp <= 34) 16 else 20)
        iconPadding = dp(ctx, 6)
        iconTint = ColorStateList.valueOf(fgColor)
      }
      layoutParams =
          LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, heightDp))
      MotionHelper.attachPressSpring(this)
      setOnClickListener { onClick() }
    }
  }

  @JvmStatic
  fun applyDialogWindowEffects(dialog: AlertDialog, widthPercent: Float = 0.92f) {
    val ctx = dialog.context
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(if (DesignTokens.isDarkTheme(ctx)) 0.62f else 0.42f)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
          addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
          attributes =
              attributes.apply {
                blurBehindRadius = dp(ctx, 18)
              }
        } catch (_: Throwable) {}
      }
    }
    val widthPx = (ctx.resources.displayMetrics.widthPixels * widthPercent).toInt()
    dialog.window?.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
  }

  @JvmStatic
  @JvmOverloads
  fun showCustomDialog(
      ctx: Context,
      contentView: View,
      widthPercent: Float = 0.92f,
      cancelable: Boolean = true,
      softInputAdjustResize: Boolean = false,
  ): AlertDialog {
    val builder =
        runCatching {
          MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_Cursed_MaterialAlertDialog)
        }.getOrElse {
          MaterialAlertDialogBuilder(ctx)
        }
    val dialog =
        builder
            .setView(contentView)
            .setCancelable(cancelable)
            .create()
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      if (softInputAdjustResize) {
        @Suppress("DEPRECATION")
        setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
      }
    }
    runCatching { scanAndAttachCopyHooks(contentView, ctx) }
    dialog.show()
    runCatching { applyDialogWindowEffects(dialog, widthPercent) }
    runCatching { MotionHelper.animateDialogIn(contentView) }
    return dialog
  }

  /** Applies 20dp top-only surface, dim backdrop (blur-safe on Android 15 / ColorOS), and spring entrance to any BottomSheetDialog. */
  @JvmStatic
  fun styleBottomSheetDialog(dialog: BottomSheetDialog, contentRoot: View? = null) {
    val ctx = dialog.context
    dialog.window?.apply {
      setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(if (DesignTokens.isDarkTheme(ctx)) 0.60f else 0.38f)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
          clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        } catch (_: Throwable) {}
      }
      @Suppress("DEPRECATION")
      setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
    try {
      dialog.behavior.apply {
        state = BottomSheetBehavior.STATE_EXPANDED
        skipCollapsed = true
        isDraggable = true
      }
    } catch (_: Throwable) {}
    dialog.setOnShowListener {
      val sheet =
          dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
      sheet?.let {
        it.setBackgroundColor(Color.TRANSPARENT)
        it.visibility = View.VISIBLE
        it.layoutParams?.let { lp ->
          lp.width = ViewGroup.LayoutParams.MATCH_PARENT
          lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
          it.layoutParams = lp
        }
        BottomSheetBehavior.from(it).apply {
          state = BottomSheetBehavior.STATE_EXPANDED
          skipCollapsed = true
          isDraggable = true
        }
      }
      contentRoot?.let {
        it.visibility = View.VISIBLE
        it.alpha = 1f
        it.background = DesignTokens.topRoundedSheet(ctx)
        it.requestLayout()
        MotionHelper.animateBottomSheetSpring(it)
      }
    }
  }

  @JvmStatic
  fun createDragHandle(ctx: Context): View {
    return View(ctx).apply {
      background =
          DesignTokens.roundedSurface(
              ctx,
              fillColor =
                  androidx.core.content.ContextCompat.getColor(ctx, R.color.ds_drag_handle),
              strokeColor = Color.TRANSPARENT,
              cornerDp = 999,
              strokeDp = 0,
          )
      layoutParams =
          LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(ctx, 8)
            bottomMargin = dp(ctx, 10)
          }
    }
  }
}
