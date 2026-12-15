package com.tom.rv2ide.utils

/**
 * Systematic build output formatter that decorates build logs, compiler outputs,
 * and stage transitions with high-visibility emojis:
 * - ❌❌ for errors and build failures
 * - ✅✅ for successful builds and passing tasks
 * - ⚠️⚠️ for warnings
 * - ⚙️ for task execution stages
 */
object BuildOutputFormatter {

    fun formatLine(line: String?): String {
        if (line == null) return ""
        if (line.contains("\n")) {
            return line.split("\n").joinToString("\n") { formatSingleLine(it) }
        }
        return formatSingleLine(line)
    }

    private fun formatSingleLine(line: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return line

        // 1. Successes
        if (trimmed.contains("BUILD SUCCESSFUL", ignoreCase = true)) {
            if (!line.contains("✅✅")) {
                val banner = "════════════════════════════════════════"
                return "$banner\n✅✅ $trimmed\n$banner"
            }
            return line
        }

        // 2. Failures & Errors
        if (trimmed.contains("BUILD FAILED", ignoreCase = true)) {
            if (!line.contains("❌❌")) {
                val banner = "════════════════════════════════════════"
                return "$banner\n❌❌ $trimmed ❌❌\n$banner"
            }
            return line
        }

        if ((trimmed.startsWith("> Task") || trimmed.startsWith("Task ")) && trimmed.contains("FAILED", ignoreCase = true)) {
            if (!line.contains("❌❌")) {
                val clean = trimmed.removePrefix(">").trim()
                return "❌❌ $clean"
            }
            return line
        }

        if (trimmed.startsWith("* What went wrong:", ignoreCase = true)) {
            if (!line.contains("❌❌")) {
                val divider = "────────────────────────────────────────"
                return "$divider\n❌❌ What went wrong:\n$divider"
            }
            return line
        }

        // Compiler / Runtime Error patterns
        val isCompilerError = trimmed.startsWith("e: ") ||
                trimmed.startsWith("e: [") ||
                trimmed.startsWith("error:", ignoreCase = true) ||
                trimmed.startsWith("[ERROR]", ignoreCase = true) ||
                trimmed.startsWith("ERROR:", ignoreCase = true) ||
                trimmed.startsWith("CMake Error", ignoreCase = true) ||
                trimmed.contains(": error:", ignoreCase = true) ||
                trimmed.startsWith("FAILURE: Build failed", ignoreCase = true) ||
                trimmed.startsWith("Execution failed for task", ignoreCase = true) ||
                trimmed.startsWith("A problem occurred", ignoreCase = true)

        if (isCompilerError) {
            if (!line.contains("❌❌")) {
                return when {
                    trimmed.startsWith("e: ") -> line.replaceFirst("e: ", "❌❌ [ERROR] ")
                    trimmed.startsWith("[ERROR]", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)\[ERROR\]"""), "❌❌ [ERROR]")
                    trimmed.startsWith("ERROR:", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)ERROR:"""), "❌❌ ERROR:")
                    trimmed.startsWith("error:", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)error:"""), "❌❌ ERROR:")
                    trimmed.startsWith("CMake Error", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)CMake Error"""), "❌❌ [ERROR] CMake Error")
                    trimmed.contains(": error:", ignoreCase = true) -> "❌❌ [ERROR] $trimmed"
                    else -> "❌❌ $line"
                }
            }
            return line
        }

        // 3. Warnings
        val isCompilerWarning = trimmed.startsWith("w: ") ||
                trimmed.startsWith("w: [") ||
                trimmed.startsWith("warning:", ignoreCase = true) ||
                trimmed.startsWith("[WARNING]", ignoreCase = true) ||
                trimmed.startsWith("WARNING:", ignoreCase = true) ||
                trimmed.startsWith("CMake Warning", ignoreCase = true) ||
                trimmed.contains(": warning:", ignoreCase = true)

        if (isCompilerWarning) {
            if (!line.contains("⚠️⚠️")) {
                return when {
                    trimmed.startsWith("w: ") -> line.replaceFirst("w: ", "⚠️⚠️ [WARNING] ")
                    trimmed.startsWith("[WARNING]", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)\[WARNING\]"""), "⚠️⚠️ [WARNING]")
                    trimmed.startsWith("WARNING:", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)WARNING:"""), "⚠️⚠️ WARNING:")
                    trimmed.startsWith("warning:", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)warning:"""), "⚠️⚠️ WARNING:")
                    trimmed.startsWith("CMake Warning", ignoreCase = true) -> line.replaceFirst(Regex("""(?i)CMake Warning"""), "⚠️⚠️ [WARNING] CMake Warning")
                    trimmed.contains(": warning:", ignoreCase = true) -> "⚠️⚠️ [WARNING] $trimmed"
                    else -> "⚠️⚠️ $line"
                }
            }
            return line
        }

        return line
    }
}
