package dev.dockside.core.mcp

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A plain log of the tools agents call: one line per call with the time, project, tool, how long it took,
 * whether it worked, and its arguments. It answers "what did the agent actually do?" without a debugger.
 *
 * Arguments named `text` or `value` (typed text, stored values) are logged as their length only, also inside
 * arguments that carry JSON as a string (rn_sequence steps, rn_network_mocks rules), and other strings are cut
 * to [MAX_VALUE] characters. The file is cut to [maxBytes]: the older half moves to `<name>.1`.
 */
class McpCallLog(private val file: File, private val maxBytes: Long = 1L shl 20) {
    @Synchronized
    fun write(project: String, tool: String, arguments: JsonObject, millis: Long, error: String?) {
        runCatching {
            file.parentFile?.mkdirs()
            if (file.length() > maxBytes) {
                val old = File(file.parentFile, file.name + ".1")
                old.delete()
                file.renameTo(old)
            }
            val outcome = if (error == null) "ok" else "error: " + error.lineSequence().first().take(MAX_VALUE)
            file.appendText("${LocalDateTime.now().format(TIME)} [$project] $tool ${millis}ms $outcome ${redact(arguments)}\n")
        }
    }

    companion object {
        const val FILE_NAME = "dockside-mcp-calls.log"
        const val MAX_VALUE = 200
        private val SECRET = setOf("text", "value")
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

        fun redact(element: JsonElement, key: String? = null): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { (k, v) -> redact(v, k) })
            is JsonArray -> JsonArray(element.map { redact(it) })
            is JsonPrimitive -> when {
                !element.isString -> element
                key in SECRET -> JsonPrimitive("<${element.content.length} chars>")
                else -> nested(element.content)?.let { JsonPrimitive(it.toString()) } ?: JsonPrimitive(element.content.take(MAX_VALUE))
            }
        }

        /** A string that holds a JSON object or array, redacted, or null when it holds none. */
        private fun nested(text: String): JsonElement? {
            val trimmed = text.trim()
            if (!(trimmed.startsWith("[") || trimmed.startsWith("{"))) return null
            val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return null
            return if (parsed is JsonObject || parsed is JsonArray) redact(parsed) else null
        }
    }
}
