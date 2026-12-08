package dev.dockside.release

import java.io.File

/** One result of the store or security checks. */
data class Finding(
    val severity: Severity,
    /** The group it is listed under: "Privacy manifest", "Permission texts"… */
    val area: String,
    val platform: Platform,
    val title: String,
    val detail: String = "",
    val file: File? = null,
    /** 1-based; 0 when unknown. */
    val line: Int = 0,
) {
    enum class Severity(val label: String) {
        /** The store refuses the build, or a real leak. */
        ERROR("Error"),
        /** Likely a problem, or a reviewer will ask. */
        WARNING("Warning"),
        INFO("Note"),
        OK("Passed"),
    }

    enum class Platform(val label: String) { IOS("iOS"), ANDROID("Android"), BOTH("iOS and Android") }

    companion object {
        /** The 1-based line of the first occurrence of [text] in [file], or 0. */
        fun lineOf(file: File?, text: String): Int {
            if (file == null || !file.isFile) return 0
            val index = file.readLines().indexOfFirst { text in it }
            return index + 1
        }
    }
}

/** Results in the order they are shown: worst first, then by area. */
fun List<Finding>.sortedForDisplay(): List<Finding> = sortedWith(compareBy({ it.severity.ordinal }, { it.area }, { it.title }))

/** "3 errors, 2 warnings, 5 passed". */
fun List<Finding>.summary(): String {
    fun n(count: Int, one: String, many: String) = if (count == 1) "1 $one" else "$count $many"
    val parts = listOf(
        n(count { it.severity == Finding.Severity.ERROR }, "error", "errors"),
        n(count { it.severity == Finding.Severity.WARNING }, "warning", "warnings"),
        n(count { it.severity == Finding.Severity.INFO }, "note", "notes"),
        n(count { it.severity == Finding.Severity.OK }, "passed", "passed"),
    )
    return parts.joinToString(", ")
}
