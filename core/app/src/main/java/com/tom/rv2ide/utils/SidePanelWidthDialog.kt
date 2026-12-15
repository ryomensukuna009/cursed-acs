/*
 *  This file is part of AndroidCodeStudio (CURSED-ACS).
 *  Dialog for adjusting side panel drawer width with live preview and app restart.
 */

package com.tom.rv2ide.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.databinding.DialogSidePanelWidthBinding
import com.tom.rv2ide.preferences.internal.GeneralPreferences

object SidePanelWidthDialog {

    fun show(context: Context, onApplied: ((Int) -> Unit)? = null) {
        val binding = DialogSidePanelWidthBinding.inflate(LayoutInflater.from(context))
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(binding.root)
            .setCancelable(true)
            .create()

        var currentPercent = GeneralPreferences.sidePanelWidthPercent

        fun updateUI(percent: Int) {
            val label = when (percent) {
                100 -> "100% (Full Screen)"
                85 -> "85% (Default)"
                95 -> "95% (Large)"
                60 -> "60% (Compact)"
                50 -> "50% (Half Screen)"
                else -> "$percent%"
            }
            binding.tvWidthPercentBadge.text = label
            binding.tvMockPanelLabel.text = "CURSED Drawer ($percent%)"

            val pLeft = binding.previewSidePanel.layoutParams as LinearLayout.LayoutParams
            val pRight = binding.previewEditorArea.layoutParams as LinearLayout.LayoutParams
            pLeft.weight = percent / 100f
            pRight.weight = (100f - percent).coerceAtLeast(0f) / 100f
            binding.previewSidePanel.layoutParams = pLeft
            binding.previewEditorArea.layoutParams = pRight
        }

        binding.sliderSidePanelWidth.value = currentPercent.toFloat().coerceIn(50f, 100f)
        updateUI(currentPercent)

        binding.sliderSidePanelWidth.addOnChangeListener { _, value, _ ->
            currentPercent = value.toInt()
            updateUI(currentPercent)
        }

        binding.btnCancelWidth.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnApplyRestartWidth.setOnClickListener {
            GeneralPreferences.sidePanelWidthPercent = currentPercent
            onApplied?.invoke(currentPercent)
            dialog.dismiss()
            Toast.makeText(context, "Restarting CURSED ACS...", Toast.LENGTH_SHORT).show()
            Handler(Looper.getMainLooper()).postDelayed({
                AppRestartDialog.restartApp(context)
            }, 600)
        }

        dialog.show()
    }
}
