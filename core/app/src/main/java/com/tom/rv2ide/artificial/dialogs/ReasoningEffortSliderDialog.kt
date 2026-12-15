package com.tom.rv2ide.artificial.dialogs

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.models.ReasoningEffort
import com.tom.rv2ide.artificial.preferences.AIAgentPreferences

object ReasoningEffortSliderDialog {

    fun show(
        context: Context,
        currentEffort: ReasoningEffort = AIAgentPreferences.getReasoningEffort(),
        onEffortChanged: (ReasoningEffort) -> Unit
    ) {
        val inflater = LayoutInflater.from(context)
        val view = inflater.inflate(R.layout.dialog_reasoning_effort_slider, null)

        val tvSelectedBadge: MaterialTextView = view.findViewById(R.id.tvEffortSelectedBadge)
        val tvDescription: MaterialTextView = view.findViewById(R.id.tvEffortDescription)
        val slider: Slider = view.findViewById(R.id.effortSlider)
        val btnClose: TextView = view.findViewById(R.id.btnCloseEffortDialog)
        val btnCancel: MaterialButton = view.findViewById(R.id.btnEffortCancel)
        val btnApply: MaterialButton = view.findViewById(R.id.btnEffortApply)

        val chips = listOf<TextView>(
            view.findViewById(R.id.chipEffortAuto),
            view.findViewById(R.id.chipEffortOff),
            view.findViewById(R.id.chipEffortLow),
            view.findViewById(R.id.chipEffortMed),
            view.findViewById(R.id.chipEffortHigh),
            view.findViewById(R.id.chipEffortMax)
        )

        val effortLevels = listOf(
            ReasoningEffort.AUTO,
            ReasoningEffort.OFF,
            ReasoningEffort.LOW,
            ReasoningEffort.MEDIUM,
            ReasoningEffort.HIGH,
            ReasoningEffort.MAXIMUM
        )

        val descriptions = listOf(
            "Model dynamically adjusts internal thinking budget based on prompt complexity.",
            "Thinking disabled (0 reasoning tokens). Fastest latency and lowest token usage.",
            "Minimal thinking budget (~1,024 tokens). Ideal for quick edits and lookups.",
            "Balanced thinking budget (~4,096 tokens). Recommended for general coding.",
            "Deep step-by-step thinking (~16,384 tokens). Best for multi-file bugs and refactors.",
            "Maximum thinking budget (~32,768 tokens). Exhaustive architectural & NDK root-cause analysis."
        )

        var selectedIdx = effortLevels.indexOf(currentEffort).let { if (it >= 0) it else 0 }

        fun updateUI(index: Int, syncSlider: Boolean = false) {
            val clamped = index.coerceIn(0, effortLevels.size - 1)
            selectedIdx = clamped
            val effort = effortLevels[clamped]
            tvSelectedBadge.text = "${effort.name} · ${effort.displayName}"
            tvDescription.text = descriptions[clamped]

            if (syncSlider && slider.value.toInt() != clamped) {
                slider.value = clamped.toFloat()
            }

            chips.forEachIndexed { i, chip ->
                if (i == clamped) {
                    chip.setBackgroundResource(R.drawable.bg_ai_chip_indigo_6dp)
                    chip.setTextColor(ObsidianDialogHelper.ACCENT_INDIGO)
                } else {
                    chip.setBackgroundResource(R.drawable.bg_ai_chip_6dp)
                    chip.setTextColor(ObsidianDialogHelper.TEXT_SECONDARY)
                }
            }
        }

        slider.value = selectedIdx.toFloat()
        updateUI(selectedIdx, syncSlider = false)

        chips.forEachIndexed { idx, chip ->
            chip.setOnClickListener {
                try {
                    chip.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } catch (_: Exception) {}
                updateUI(idx, syncSlider = true)
            }
        }

        slider.addOnChangeListener { s, value, fromUser ->
            val idx = value.toInt()
            updateUI(idx, syncSlider = false)
            if (fromUser) {
                try {
                    s.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } catch (_: Exception) {}
            }
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setView(view)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        btnClose.setOnClickListener { dialog.dismiss() }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnApply.setOnClickListener {
            val chosenEffort = effortLevels[selectedIdx]
            AIAgentPreferences.setReasoningEffort(context, chosenEffort)
            onEffortChanged(chosenEffort)
            dialog.dismiss()
        }

        dialog.show()
        val widthPx = (context.resources.displayMetrics.widthPixels * 0.92f).toInt()
        dialog.window?.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}
