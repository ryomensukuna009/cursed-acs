package com.tom.rv2ide.artificial.auth

import android.content.Context
import androidx.preference.PreferenceManager

object EmailMasker {
    const val PREF_KEY_HIDE_EMAIL = "pref_hide_email_in_ui"

    fun isEmailHidden(context: Context): Boolean {
        return try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            prefs.getBoolean(PREF_KEY_HIDE_EMAIL, false)
        } catch (_: Exception) {
            false
        }
    }

    fun setEmailHidden(context: Context, hidden: Boolean) {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            prefs.edit().putBoolean(PREF_KEY_HIDE_EMAIL, hidden).apply()
        } catch (_: Exception) {}
    }

    fun maskEmail(email: String, hidden: Boolean): String {
        if (!hidden || email.isBlank()) return email
        val trimmed = email.trim()
        val atIdx = trimmed.indexOf('@')
        if (atIdx > 0) {
            val local = trimmed.substring(0, atIdx)
            val domain = trimmed.substring(atIdx + 1)
            val prefix = if (local.length >= 3) local.take(3) else local
            val suffix = if (domain.length >= 3) domain.takeLast(3) else domain
            return "$prefix•••$suffix"
        }
        if (trimmed.length <= 6) return "•••"
        return "${trimmed.take(3)}•••${trimmed.takeLast(3)}"
    }

    fun formatEmailForDisplay(context: Context, email: String): String {
        return maskEmail(email, isEmailHidden(context))
    }
}
