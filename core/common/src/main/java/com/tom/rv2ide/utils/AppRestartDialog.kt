/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.utils

import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.DesignTokens

/*
 * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */

class AppRestartDialog private constructor() {

  companion object {
    fun show(
        context: Context,
        callback: ((isRestartBtnClicked: Boolean) -> Unit)? = null
    ) {
      val activity = context as? android.app.Activity
          ?: com.blankj.utilcode.util.ActivityUtils.getTopActivity()
      if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
        return
      }
      val targetContext = activity ?: context
      try {
        var dialogRef: AlertDialog? = null
        val shell = CursedDialogHelper.createDialogShell(targetContext, 20)
        shell.addView(
            CursedDialogHelper.createHeader(
                targetContext,
                title = targetContext.getString(R.string.restart_app_title),
            )
        )
        shell.addView(
            TextView(targetContext).apply {
              text = targetContext.getString(R.string.restart_app_message)
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
              typeface = DesignTokens.figtreeRegular(targetContext)
              setTextColor(DesignTokens.textSecondary(targetContext))
              setPadding(0, DesignTokens.dp(targetContext, 10), 0, DesignTokens.dp(targetContext, 20))
            }
        )
        val actions =
            LinearLayout(targetContext).apply {
              orientation = LinearLayout.HORIZONTAL
              gravity = Gravity.END
              layoutParams =
                  LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
            }
        actions.addView(
            CursedDialogHelper.createPillButton(
                targetContext,
                label = targetContext.getString(R.string.cancel_action),
                role = CursedDialogHelper.ButtonRole.OUTLINE,
            ) {
              dialogRef?.dismiss()
              callback?.invoke(false)
            }.apply {
              (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(targetContext, 8)
            }
        )
        actions.addView(
            CursedDialogHelper.createPillButton(
                targetContext,
                label = targetContext.getString(R.string.restart_action),
                role = CursedDialogHelper.ButtonRole.PRIMARY,
            ) {
              dialogRef?.dismiss()
              callback?.invoke(true)
            }
        )
        shell.addView(actions)
        dialogRef = CursedDialogHelper.showCustomDialog(targetContext, shell, cancelable = false)
      } catch (e: Throwable) {
        e.printStackTrace()
      }
    }

    fun restartApp(context: Context) {
      val packageManager = context.packageManager
      val intent = packageManager.getLaunchIntentForPackage(context.packageName)
      val componentName = intent?.component
      val mainIntent = Intent.makeRestartActivityTask(componentName)
      context.startActivity(mainIntent)

      // If the context is an Activity, finish it
      if (context is AppCompatActivity) {
        context.finishAffinity()
      }

      // Add fade transition if it's an Activity
      if (context is AppCompatActivity) {
        context.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
      }

      // Force kill the process to ensure clean restart
      Runtime.getRuntime().exit(0)
    }
  }
}
