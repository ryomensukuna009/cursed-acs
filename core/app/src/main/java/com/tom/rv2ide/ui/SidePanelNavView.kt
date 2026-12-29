package com.tom.rv2ide.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.tom.rv2ide.R
import com.tom.rv2ide.toolchain.AutoFixLiveState
import com.tom.rv2ide.toolchain.AutoFixPhase
import com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator
import com.tom.rv2ide.ui.design.DesignTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Custom [FrameLayout] that wraps the entire side panel drawer.
 * Does not use MaterialBackOrchestrator, preventing aggressive back callbacks
 * from closing the drawer while the software keyboard is active in ANY side panel tab.
 *
 * Ensures that pressing Back first dismisses the software keyboard before closing the drawer.
 */
class SidePanelNavView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val targetDrawerWidthPx: Int
        get() {
            val dm = context.resources.displayMetrics
            val swDp = context.resources.configuration.screenWidthDp
            val screenWidthPx = dm.widthPixels

            // Adaptive width that scales gracefully across all screen densities and custom DPIs:
            // - On phones (<600dp): 85% of screen width, bounded by [290dp, screenWidth - 48dp].
            // - On small tablets / foldables (600dp..840dp): 380dp.
            // - On large tablets / desktop (>840dp): 420dp.
            val density = dm.density
            val widthRatio = (com.tom.rv2ide.preferences.internal.GeneralPreferences.sidePanelWidthPercent / 100f).coerceIn(0.50f, 1.00f)
            val minPhonePx = (screenWidthPx * 0.50f).toInt()
            val maxPhonePx = if (widthRatio >= 0.99f) screenWidthPx else (screenWidthPx - (24 * density + 0.5f).toInt()).coerceAtLeast(minPhonePx)

            return when {
                swDp < 600 -> ((screenWidthPx * widthRatio) + 0.5f).toInt().coerceIn(minPhonePx, maxPhonePx)
                swDp < 840 -> if (widthRatio >= 0.99f) screenWidthPx else ((380 * (widthRatio / 0.85f)) * density + 0.5f).toInt().coerceAtMost(screenWidthPx)
                else -> if (widthRatio >= 0.99f) screenWidthPx else ((420 * (widthRatio / 0.85f)) * density + 0.5f).toInt().coerceAtMost(screenWidthPx)
            }
        }
    private var lastDismissTimestamp = 0L
    private var autoConfigObserverScope: CoroutineScope? = null
    private var autoConfigObserverJob: Job? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        autoConfigObserverJob?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        autoConfigObserverScope = scope
        autoConfigObserverJob = scope.launch {
            ProjectAutoFixOrchestrator.liveState.collectLatest { state ->
                refreshAutoConfigStatusDot(state)
            }
        }
    }

    override fun onDetachedFromWindow() {
        autoConfigObserverJob?.cancel()
        autoConfigObserverJob = null
        autoConfigObserverScope = null
        super.onDetachedFromWindow()
    }

    fun refreshAutoConfigStatusDot(state: AutoFixLiveState = ProjectAutoFixOrchestrator.liveState.value) {
        val btn = findViewById<MaterialButton>(R.id.btn_sidebar_auto_config) ?: return
        val dot = findViewById<View>(R.id.view_auto_config_status_dot)

        if (state.isRunning) {
            btn.backgroundTintList = ColorStateList.valueOf(DesignTokens.accentTint(context))
            btn.iconTint = ColorStateList.valueOf(DesignTokens.accent(context))
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btn.iconTint = ColorStateList.valueOf(DesignTokens.textSecondary(context))
        }

        if (dot != null) {
            val dotColor = when {
                state.isRunning -> DesignTokens.accent(context)
                state.phase == AutoFixPhase.FAILED -> DesignTokens.error(context)
                state.needsAttention -> DesignTokens.warning(context)
                else -> null
            }
            if (dotColor != null) {
                dot.visibility = View.VISIBLE
                dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                    setStroke(DesignTokens.dp(context, 1).coerceAtLeast(1), DesignTokens.surface(context))
                }
            } else {
                dot.visibility = View.GONE
            }
        }
    }

    override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
        // ContentTranslatingDrawerLayout (fitsSystemWindows=true) already offsets startNav above the
        // system navigation bar via bottomMargin. Strip bottom system/nav bar insets before forwarding
        // to EditorSidebarFragment so its bottom navigation bar never receives double bottom padding.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val compat = WindowInsetsCompat.toWindowInsetsCompat(insets, this)
            val ime = compat.getInsets(WindowInsetsCompat.Type.ime())
            val sys = compat.getInsets(WindowInsetsCompat.Type.systemBars())
            val nav = compat.getInsets(WindowInsetsCompat.Type.navigationBars())
            val stripped = WindowInsetsCompat.Builder(compat)
                .setInsets(
                    WindowInsetsCompat.Type.systemBars(),
                    Insets.of(sys.left, sys.top, sys.right, 0)
                )
                .setInsets(
                    WindowInsetsCompat.Type.navigationBars(),
                    Insets.of(nav.left, nav.top, nav.right, 0)
                )
                .setInsets(
                    WindowInsetsCompat.Type.ime(),
                    Insets.of(ime.left, ime.top, ime.right, ime.bottom)
                )
                .build()
                .toWindowInsets()
            if (stripped != null) {
                return super.dispatchApplyWindowInsets(stripped)
            }
        }
        return super.dispatchApplyWindowInsets(insets)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        ensureAutoConfigInspectOnlyClick()
        val navBar = findViewById<View>(R.id.navigation) ?: return
        val rootInsets = ViewCompat.getRootWindowInsets(this)
        val navBottomInset = rootInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        val marginBottom = (layoutParams as? MarginLayoutParams)?.bottomMargin ?: 0
        val rootH = rootView?.height ?: 0
        val loc = IntArray(2)
        getLocationInWindow(loc)
        val viewWindowBottom = loc[1] + height
        val alreadyClearedNavBar = marginBottom >= navBarMinThreshold(navBottomInset) ||
            (rootH > 0 && navBottomInset > 0 && viewWindowBottom <= rootH - navBottomInset + 4)
        val desiredBottomPad = if (alreadyClearedNavBar) 0 else navBottomInset
        if (navBar.paddingBottom != desiredBottomPad) {
            navBar.setPadding(navBar.paddingLeft, navBar.paddingTop, navBar.paddingRight, desiredBottomPad)
        }
    }

    private fun ensureAutoConfigInspectOnlyClick() {
        val btn = findViewById<MaterialButton>(R.id.btn_sidebar_auto_config) ?: return
        if (btn.getTag(R.id.btn_sidebar_auto_config) == "inspect_only_v420e") return
        btn.setTag(R.id.btn_sidebar_auto_config, "inspect_only_v420e")
        btn.post {
            btn.setOnClickListener {
                var ctx: Context? = context
                while (ctx is android.content.ContextWrapper && ctx !is com.tom.rv2ide.activities.editor.BaseEditorActivity) {
                    ctx = ctx.baseContext
                }
                (ctx as? com.tom.rv2ide.activities.editor.BaseEditorActivity)?.openAutoFixConfigSheet(autoStart = false)
            }
        }
    }

    private fun navBarMinThreshold(navInset: Int): Int = if (navInset > 0) navInset - 4 else 1

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val targetWidth = targetDrawerWidthPx
        // Enforce EXACTLY so child fragments (editor sidebar, file tree, artificial) expand
        // fully across the designated drawer panel and never collapse when display DPI is increased.
        val newWidthSpec = MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY)
        super.onMeasure(newWidthSpec, heightMeasureSpec)
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (isKeyboardActive()) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    Log.e("ACS_KEYBOARD_DEBUG", "SidePanelNavView.dispatchKeyEventPreIme: Dismissing keyboard first!")
                    dismissKeyboard()
                    return true
                }
            }
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (isKeyboardActive()) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    Log.e("ACS_KEYBOARD_DEBUG", "SidePanelNavView.dispatchKeyEvent: Dismissing keyboard first!")
                    dismissKeyboard()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    fun isKeyboardActive(): Boolean {
        val act = context as? Activity
        val decor = act?.window?.decorView ?: rootView
        val insets = ViewCompat.getRootWindowInsets(this) ?: ViewCompat.getRootWindowInsets(decor)
        if (insets != null) {
            if (insets.isVisible(WindowInsetsCompat.Type.ime())) {
                return true
            }
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val sysBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            if (imeBottom > sysBottom + 80) {
                return true
            }
        }

        val r = android.graphics.Rect()
        decor.getWindowVisibleDisplayFrame(r)
        val screenHeight = decor.rootView.height.coerceAtLeast(decor.height)
        if (screenHeight > 0) {
            val keypadHeight = screenHeight - r.bottom
            if (keypadHeight > (screenHeight * 0.12)) {
                return true
            }
        }

        return false
    }

    private fun hasAnyFocusedTextEditor(root: View?): Boolean {
        if (root == null) return false
        if ((root.isFocused || root.hasFocus()) && (root is EditText || root.onCheckIsTextEditor())) {
            return true
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (hasAnyFocusedTextEditor(root.getChildAt(i))) {
                    return true
                }
            }
        }
        return false
    }

    fun dismissKeyboard(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastDismissTimestamp < 200) {
            return true
        }
        lastDismissTimestamp = now

        val act = context as? Activity
        val decor = act?.window?.decorView ?: rootView
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val focused = findFocus() ?: decor.findFocus() ?: act?.currentFocus

        if (imm != null) {
            val token = focused?.windowToken ?: decor.windowToken ?: windowToken
            if (token != null) {
                imm.hideSoftInputFromWindow(token, 0)
            }
            if (decor.windowToken != null && decor.windowToken != token) {
                imm.hideSoftInputFromWindow(decor.windowToken, 0)
            }
        }

        if (act != null) {
            try {
                WindowCompat.getInsetsController(act.window, decor).hide(WindowInsetsCompat.Type.ime())
            } catch (_: Throwable) {}
        }

        focused?.clearFocus()
        decor.clearFocus()
        clearFocus()
        return true
    }
}
