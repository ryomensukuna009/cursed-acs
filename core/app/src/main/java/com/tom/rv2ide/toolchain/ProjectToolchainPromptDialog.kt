/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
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
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.toolchain

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.preferences.internal.BuildPreferences
import java.io.File

/**
 * Crisp 8dp Obsidian resolution dialog shown when a project requires a Gradle, JDK, or Online NDK
 * version that is not currently installed locally.
 */
object ProjectToolchainPromptDialog {

  fun show(
      context: Context,
      projectDir: File,
      mismatches: List<ToolchainMismatch>,
      onUseActiveProceed: () -> Unit,
      onCancel: () -> Unit = {},
  ) {
    if (mismatches.isEmpty()) {
      onUseActiveProceed()
      return
    }

    val primary = mismatches.first()
    val density = context.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density).toInt()

    val root = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(18), dp(20), dp(16))
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#16191F"))
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), Color.parseColor("#282E3A"))
      }
    }

    val titleView = TextView(context).apply {
      text = "Project Toolchain Mismatch"
      textSize = 16f
      typeface = Typeface.DEFAULT_BOLD
      setTextColor(Color.parseColor("#F1F3F5"))
    }
    root.addView(titleView)

    val subtitleView = TextView(context).apply {
      text = "${projectDir.name} specifies version(s) not installed locally:"
      textSize = 13f
      setTextColor(Color.parseColor("#9AA3B2"))
      setPadding(0, dp(4), 0, dp(12))
    }
    root.addView(subtitleView)

    for (m in mismatches) {
      val row = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
          setColor(Color.parseColor("#1D212A"))
          cornerRadius = dp(6).toFloat()
          setStroke(dp(1), Color.parseColor("#282E3A"))
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        lp.bottomMargin = dp(8)
        layoutParams = lp
      }

      row.addView(TextView(context).apply {
        text = "Project requires ${m.kind.displayName} ${m.requiredVersion}"
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#D29922"))
      })

      row.addView(TextView(context).apply {
        text = "Currently active: ${m.activeVersion}"
        textSize = 12.5f
        setTextColor(Color.parseColor("#9AA3B2"))
        setPadding(0, dp(2), 0, 0)
      })

      root.addView(row)
    }

    val rememberBox = MaterialCheckBox(context).apply {
      text = "Remember for this project"
      textSize = 13f
      setTextColor(Color.parseColor("#9AA3B2"))
      buttonTintList = ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
      setPadding(0, dp(2), 0, dp(10))
    }
    root.addView(rememberBox)

    val btnDownload = MaterialButton(context).apply {
      text = "Download & Use ${primary.requiredVersion}"
      isAllCaps = false
      textSize = 13.5f
      setTextColor(Color.parseColor("#0D0F12"))
      backgroundTintList = ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
      cornerRadius = dp(6)
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          dp(44),
      ).apply {
        bottomMargin = dp(8)
      }
    }
    root.addView(btnDownload)

    val bottomRow = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }

    val btnUseActive = MaterialButton(context).apply {
      text = "Build With ${primary.activeVersion}"
      isAllCaps = false
      textSize = 13f
      setTextColor(Color.parseColor("#F1F3F5"))
      backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1D212A"))
      strokeColor = ColorStateList.valueOf(Color.parseColor("#282E3A"))
      strokeWidth = dp(1)
      cornerRadius = dp(6)
      layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
        marginEnd = dp(6)
      }
    }
    bottomRow.addView(btnUseActive)

    val btnCancel = MaterialButton(context).apply {
      text = "Cancel"
      isAllCaps = false
      textSize = 13f
      setTextColor(Color.parseColor("#9AA3B2"))
      backgroundTintList = ColorStateList.valueOf(Color.parseColor("#16191F"))
      strokeColor = ColorStateList.valueOf(Color.parseColor("#282E3A"))
      strokeWidth = dp(1)
      cornerRadius = dp(6)
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42))
    }
    bottomRow.addView(btnCancel)
    root.addView(bottomRow)

    val dialog = AlertDialog.Builder(context)
        .setView(root)
        .setCancelable(true)
        .create()

    dialog.window?.apply {
      setBackgroundDrawableResource(android.R.color.transparent)
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(0.72f)
    }
    dialog.setOnCancelListener { onCancel() }

    btnDownload.setOnClickListener {
      dialog.dismiss()
      val intent = Intent(context, IDEConfigurations::class.java).apply {
        putExtra(IDEConfigurations.EXTRA_TARGET_TOOLCHAIN_KIND, primary.kind.name)
        putExtra(IDEConfigurations.EXTRA_TARGET_TOOLCHAIN_VERSION, primary.requiredVersion)
        putExtra(IDEConfigurations.EXTRA_AUTO_START_DOWNLOAD, true)
      }
      context.startActivity(intent)
    }

    btnUseActive.setOnClickListener {
      if (rememberBox.isChecked) {
        BuildPreferences.setProjectForcedGlobalActive(projectDir.absolutePath, true)
      }
      dialog.dismiss()
      onUseActiveProceed()
    }

    btnCancel.setOnClickListener {
      dialog.dismiss()
      onCancel()
    }

    dialog.show()
  }
}
