package com.tom.rv2ide.crash

import android.content.Context
import com.tom.rv2ide.artificial.secrets.LocalSecretRedactor

/**
 * Scrubs API keys, Bearer/OAuth tokens, private keys, email addresses, IP addresses,
 * URL hosts, and local usernames/device paths from crash reports, breadcrumbs, and diagnostics
 * before anything is rendered or copied to the clipboard.
 */
object CrashReportScrubber {

    private val ipv4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val ipv6 = Regex("""\b(?:[0-9a-fA-F]{1,4}:){3,7}[0-9a-fA-F]{1,4}\b""")
    private val email = Regex("""\b[\w.+-]+@[\w-]+(?:\.[\w-]+)+\b""")
    private val urlHost = Regex("""\b([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^/\s@]+@)?[^/\s:"'?#]+""")
    private val unixHome = Regex("""(/home/|/Users/)([^/\s]+)""")
    private val winUser = Regex("""([A-Za-z]:\\Users\\)([^\\\s]+)""")
    private val keyValue = Regex(
        """(?i)\b(token|access_token|refresh_token|id_token|api_key|apikey|secret|password|passwd|pass|auth|authorization|signature|session|cookie|csrf)(\s*[=:]\s*)([^\s&,;"']+)"""
    )
    private val bearer = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val longToken = Regex("""\b[A-Za-z0-9_\-+/=]{36,}\b""")

    fun scrub(context: Context?, report: String): String {
        val pkg = runCatching { context?.packageName }.getOrNull() ?: "com.tom.rv2ide"
        return scrub(pkg, report)
    }

    fun scrub(packageName: String, report: String): String {
        if (report.isEmpty()) return ""
        // 1. Run high-precision API key & PEM private key redactor first
        var s = LocalSecretRedactor.redactText(report, null).text

        // 2. Scrub device / app paths and local usernames
        val pkg = Regex.escape(packageName)
        s = s.replace(Regex("""/data/(?:data|user/\d+)/$pkg/files/home"""), "~")
        s = s.replace(Regex("""/data/(?:data|user/\d+|user_de/\d+)/$pkg"""), "<app>")
        s = s.replace(Regex("""/storage/emulated/\d+"""), "/sdcard")
        s = unixHome.replace(s) { "${it.groupValues[1]}<user>" }
        s = winUser.replace(s) { "${it.groupValues[1]}<user>" }

        // 3. Scrub auth headers, key/value secrets, emails, URL hosts, and IP addresses
        s = bearer.replace(s) { "${it.groupValues[1]} <hidden>" }
        s = keyValue.replace(s) { "${it.groupValues[1]}${it.groupValues[2]}<hidden>" }
        s = email.replace(s, "<email>")
        s = urlHost.replace(s) { m ->
            val scheme = m.groupValues[1]
            // Preserve localhost/127.0.0.1 indicator for local proxy diagnostics without leaking remote hosts
            if (m.value.contains("127.0.0.1") || m.value.contains("localhost")) m.value else "$scheme<host>"
        }
        s = ipv4.replace(s) { m -> if (m.value == "127.0.0.1") m.value else "<ip>" }
        s = ipv6.replace(s, "<ip>")
        s = longToken.replace(s) { match ->
            // Keep Java/Kotlin class/exception identifiers intact
            if (match.value.contains('.') || match.value.endsWith("Exception") || match.value.endsWith("Error")) {
                match.value
            } else {
                "<hidden>"
            }
        }
        return s
    }
}
