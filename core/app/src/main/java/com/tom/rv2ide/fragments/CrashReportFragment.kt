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
package com.tom.rv2ide.fragments

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.blankj.utilcode.util.ClipboardUtils
import com.tom.rv2ide.buildinfo.BuildInfo
import com.tom.rv2ide.crash.CrashBreadcrumbs
import com.tom.rv2ide.crash.CrashReportScrubber
import com.tom.rv2ide.databinding.LayoutCrashReportBinding
import com.tom.rv2ide.utils.BuildInfoUtils

class CrashReportFragment : Fragment() {

  private var binding: LayoutCrashReportBinding? = null
  private var closeAppOnClick = true
  private var breadcrumbsExpanded = false
  private var stacktraceExpanded = true

  companion object {

    const val KEY_TITLE = "crash_title"
    const val KEY_MESSAGE = "crash_message"
    const val KEY_TRACE = "crash_trace"
    const val KEY_BREADCRUMBS = "crash_breadcrumbs"
    const val KEY_CLOSE_APP_ON_CLICK = "close_on_app_click"

    @JvmStatic
    fun newInstance(trace: String): CrashReportFragment {
      return newInstance(null, null, trace, "", true)
    }

    @JvmStatic
    fun newInstance(
        title: String?,
        message: String?,
        trace: String,
        closeAppOnClick: Boolean,
    ): CrashReportFragment {
      return newInstance(title, message, trace, "", closeAppOnClick)
    }

    @JvmStatic
    fun newInstance(
        title: String?,
        message: String?,
        trace: String,
        breadcrumbs: String?,
        closeAppOnClick: Boolean,
    ): CrashReportFragment {
      val frag = CrashReportFragment()
      val args =
          Bundle().apply {
            putString(KEY_TRACE, trace)
            putString(KEY_BREADCRUMBS, breadcrumbs.orEmpty())
            putBoolean(KEY_CLOSE_APP_ON_CLICK, closeAppOnClick)
            title?.let { putString(KEY_TITLE, it) }
            message?.let { putString(KEY_MESSAGE, it) }
          }
      frag.arguments = args
      return frag
    }
  }

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    return LayoutCrashReportBinding.inflate(inflater, container, false).also { binding = it }.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    val ctx = requireContext()
    val args = requireArguments()
    closeAppOnClick = args.getBoolean(KEY_CLOSE_APP_ON_CLICK, true)

    val rawTrace = args.getString(KEY_TRACE).orEmpty().ifBlank { "No stacktrace was provided." }
    val scrubbedTrace = CrashReportScrubber.scrub(ctx, rawTrace)

    val rawBreadcrumbs = args.getString(KEY_BREADCRUMBS).orEmpty().ifBlank {
      val lines = CrashBreadcrumbs.lines()
      if (lines.isEmpty()) "No recent user actions recorded." else lines.joinToString("\n")
    }
    val scrubbedBreadcrumbs = CrashReportScrubber.scrub(ctx, rawBreadcrumbs)
    val diagnosis = CrashBreadcrumbs.diagnose(scrubbedTrace)
    val fullReport = CrashReportScrubber.scrub(ctx, buildReportText(scrubbedTrace, scrubbedBreadcrumbs))

    binding!!.apply {
      args.getString(KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { crashTitle.text = it }
      args.getString(KEY_MESSAGE)?.takeIf { it.isNotBlank() }?.let { crashSubtitle.text = it }

      tvDiagnosisTitle.text = diagnosis.title
      tvDiagnosisHint.text = diagnosis.hint
      tvDiagnosisError.text = diagnosis.errorSummary
      tvBreadcrumbs.text = scrubbedBreadcrumbs
      logText.text = fullReport

      headerBreadcrumbs.setOnClickListener {
        breadcrumbsExpanded = !breadcrumbsExpanded
        breadcrumbsContainer.visibility = if (breadcrumbsExpanded) View.VISIBLE else View.GONE
        tvBreadcrumbsToggle.text = if (breadcrumbsExpanded) "Hide" else "Show"
      }

      headerStacktrace.setOnClickListener {
        stacktraceExpanded = !stacktraceExpanded
        logTextWrapper.visibility = if (stacktraceExpanded) View.VISIBLE else View.GONE
        tvStacktraceToggle.text = if (stacktraceExpanded) "Hide" else "Show"
      }

      closeButton.setOnClickListener {
        if (closeAppOnClick) {
          requireActivity().finishAffinity()
        } else {
          requireActivity().finish()
        }
      }

      restartButton.setOnClickListener { restartApp() }

      copyButton.setOnClickListener {
        ClipboardUtils.copyText("CURSED ACS Scrubbed Crash Report", fullReport)
        Toast.makeText(ctx, "Scrubbed crash report copied", Toast.LENGTH_SHORT).show()
      }

      reportButton.setOnClickListener { reportTrace(fullReport, diagnosis.title) }
    }
  }

  private fun restartApp() {
    val act = activity ?: return
    val launch = act.packageManager.getLaunchIntentForPackage(act.packageName)
    if (launch != null) {
      launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
      startActivity(launch)
    }
    act.finishAndRemoveTask()
  }

  private fun reportTrace(report: String, diagnosisTitle: String) {
    ClipboardUtils.copyText("CURSED ACS Scrubbed Crash Report", report)
    val base = BuildInfo.REPO_URL.trimEnd('/') + "/issues/new"
    val issueTitle = Uri.encode("Crash: $diagnosisTitle")
    val bodySnippet = Uri.encode("```\n${report.take(3500)}\n```")
    val fullUrl = "$base?title=$issueTitle&body=$bodySnippet"
    val targetUrl = if (fullUrl.length <= 7000) fullUrl else "${BuildInfo.REPO_URL.trimEnd('/')}/issues"
    runCatching {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      startActivity(intent)
      Toast.makeText(requireContext(), "Scrubbed report copied — paste into issue", Toast.LENGTH_LONG).show()
    }.onFailure {
      Toast.makeText(requireContext(), "Report copied (no browser found)", Toast.LENGTH_SHORT).show()
    }
  }

  private fun buildReportText(scrubbedTrace: String, scrubbedBreadcrumbs: String): String {
    return buildString {
      appendLine("AndroidCodeStudio Scrubbed Crash Report")
      appendLine(BuildInfoUtils.getBuildInfoHeader())
      appendLine()
      appendLine("Last User Actions:")
      appendLine(scrubbedBreadcrumbs)
      appendLine()
      appendLine("Stacktrace:")
      append(scrubbedTrace)
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    binding = null
  }
}
