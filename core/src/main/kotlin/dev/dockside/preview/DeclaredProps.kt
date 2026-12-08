package dev.dockside.preview

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reading a props type as the preview's props form needs it: default values of a destructured parameter and the
 * form's type for a TypeScript type. Finding the component and its props type is the IDE's part (the
 * CodeModel of the core; PsiCodeModel in the JetBrains plugin).
 */
object DeclaredProps {
    /** The default values a destructured props parameter gives (`{ flag = false, size = 'md' }`). */
    fun defaults(parameter: String): Map<String, JsonElement> {
        val pattern = parameter.substringBefore("}: ").substringBefore("}:")
        return Regex("""(\w+)\s*=\s*('[^']*'|"[^"]*"|-?\d+(?:\.\d+)?|true|false)""").findAll(pattern).associate { m ->
            val raw = m.groupValues[2]
            m.groupValues[1] to when {
                raw.startsWith("'") || raw.startsWith("\"") -> JsonPrimitive(raw.substring(1, raw.length - 1))
                raw == "true" || raw == "false" -> JsonPrimitive(raw.toBoolean())
                else -> JsonPrimitive(raw.toDouble())
            }
        }
    }

    /** The form's type for a TypeScript type, and the strings of a union of string literals. */
    fun classify(typeText: String): Pair<String, List<String>> {
        val parts = splitUnion(typeText).filter { it != "undefined" && it != "null" }
        return when {
            parts.isEmpty() -> "string" to emptyList()
            parts.all { it == "boolean" || it == "true" || it == "false" } -> "boolean" to emptyList()
            parts.all { it == "number" || it.toDoubleOrNull() != null } -> "number" to emptyList()
            parts.all { it.length >= 2 && (it.first() == '"' || it.first() == '\'') && it.last() == it.first() } ->
                "string" to parts.map { it.substring(1, it.length - 1) }
            parts.all { it == "string" } -> "string" to emptyList()
            parts.any { "=>" in it || it.startsWith("Function") } -> "function" to emptyList()
            else -> "object" to emptyList()
        }
    }

    /** `a | (b | c) | "x|y"` split on the top-level bars. */
    private fun splitUnion(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        val current = StringBuilder()
        for (c in text) {
            when {
                quote != null -> { if (c == quote) quote = null }
                c == '"' || c == '\'' -> quote = c
                c in "(<[{" -> depth++
                c in ")>]}" -> depth--
                c == '|' && depth == 0 -> { out += current.toString().trim(); current.clear(); continue }
            }
            current.append(c)
        }
        out += current.toString().trim()
        return out.filter { it.isNotEmpty() }
    }
}
