package com.tom.rv2ide.crash

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CrashDiagnosis(
    val title: String,
    val hint: String,
    val errorSummary: String
)

/**
 * Lightweight fixed-size ring buffer (max 25 entries, zero per-event object churn)
 * recording key user actions prior to a crash.
 */
object CrashBreadcrumbs {

    private const val SIZE = 25

    private val times = LongArray(SIZE)
    private val events = arrayOfNulls<String>(SIZE)
    private var next = 0
    private var count = 0

    @Volatile
    private var started = 0

    @Volatile
    var activeEngine: String? = null

    fun add(event: String) {
        val clean = event.replace('\n', ' ').replace('\r', ' ').trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(this) {
            times[next] = now
            events[next] = clean.take(120)
            next = (next + 1) % SIZE
            if (count < SIZE) count++
        }
    }

    val isInForeground: Boolean
        get() = started > 0

    fun lines(): List<String> {
        val copyTimes = LongArray(SIZE)
        val copyEvents = arrayOfNulls<String>(SIZE)
        val n: Int
        val start: Int
        synchronized(this) {
            times.copyInto(copyTimes)
            events.copyInto(copyEvents)
            n = count
            start = (next - count + SIZE) % SIZE
        }
        if (n == 0) return emptyList()
        val format = SimpleDateFormat("HH:mm:ss", Locale.US)
        return (0 until n).map { i ->
            val at = (start + i) % SIZE
            "${format.format(Date(copyTimes[at]))}  ${copyEvents[at]}"
        }
    }

    fun diagnose(trace: String): CrashDiagnosis {
        val lower = trace.lowercase(Locale.US)
        val firstLine = trace.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().take(180)
        return when {
            lower.contains("outofmemoryerror") -> CrashDiagnosis(
                title = "Out of Memory",
                hint = "Close unused editor tabs or heavy project files, then tap Restart App.",
                errorSummary = firstLine
            )
            lower.contains("foregroundservicestartnotallowedexception") -> CrashDiagnosis(
                title = "Background Service Blocked by Android",
                hint = "Keep CURSED ACS on screen briefly when starting long agent or Gradle builds.",
                errorSummary = firstLine
            )
            lower.contains("nosuchmethoderror") || lower.contains("noclassdeffounderror") -> CrashDiagnosis(
                title = "Dependency / Binary Mismatch",
                hint = "Perform a clean build or reinstall the matching APK build.",
                errorSummary = firstLine
            )
            lower.contains("enospc") || lower.contains("no space left on device") ||
                (lower.contains("errnoexception") && (lower.contains("space") || lower.contains("eacces"))) -> CrashDiagnosis(
                title = "Storage Full or File Permission Denied",
                hint = "Free internal storage space (clean caches in Packages Configurations) and verify storage access.",
                errorSummary = firstLine
            )
            lower.contains("unsatisfiedlinkerror") -> CrashDiagnosis(
                title = "Native Library Load Error",
                hint = "Ensure you installed the arm64-v8a APK matching this device's CPU architecture.",
                errorSummary = firstLine
            )
            lower.contains("networkonmainthreadexception") -> CrashDiagnosis(
                title = "Network Call on UI Thread",
                hint = "Please copy this scrubbed report and open a GitHub issue so we can move it off the main thread.",
                errorSummary = firstLine
            )
            lower.contains("securityexception") || lower.contains("permission denial") -> CrashDiagnosis(
                title = "Missing Android Permission",
                hint = "Grant All Files Access or required permissions in Android App Settings.",
                errorSummary = firstLine
            )
            lower.contains("sqlite") || lower.contains("cursorwindow") -> CrashDiagnosis(
                title = "Local Database / Storage Error",
                hint = "Restart the app; if persistent, clear app cache in Android Settings.",
                errorSummary = firstLine
            )
            else -> CrashDiagnosis(
                title = "Unexpected App Error",
                hint = "Tap Restart App to recover cleanly, or copy the scrubbed report below to file an issue.",
                errorSummary = firstLine.ifBlank { "Unhandled exception captured by CrashBuddy." }
            )
        }
    }

    val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            started++
        }

        override fun onActivityResumed(activity: Activity) {
            add("Opened ${activity.javaClass.simpleName}")
        }

        override fun onActivityStopped(activity: Activity) {
            started = maxOf(0, started - 1)
            if (started == 0 && !activity.isChangingConfigurations) {
                add("App moved to background")
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
