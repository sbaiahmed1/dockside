package dev.dockside.core.mcp

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A plain log of the tools agents call: one line per call with the time, project, tool, how long it took,
 * whether it worked, and its arguments. It answers "what did the agent actually do?" without a debugger.
 *
 * Arguments named `text` or `value` (typed text, stored values) are logged as their length only, also inside
 * arguments that carry JSON as a string (rn_sequence steps, rn_network_mocks rules), and other strings are cut
 * to [MAX_VALUE] characters, and all the arguments of a call to [MAX_ARGUMENTS]. A call that carries one is logged without its error message, which may quote it.
 * Before it would pass [maxBytes] the whole file moves to `<name>.1`, replacing the one before; when it cannot be moved, only
 * its newer half is kept.
 */
class McpCallLog(private val file: File, private val maxBytes: Long = 1L shl 20) {
    @Synchronized
    fun write(project: String, tool: String, arguments: JsonObject, millis: Long, error: String?) {
        runCatching {
            file.parentFile?.mkdirs()
            val outcome = when {
                error == null -> "ok"
                hidesValue(arguments) -> "error: (message left out: it may quote the text or value)"
                else -> "error: " + error.lineSequence().first().take(MAX_VALUE)
            }
            val given = redact(arguments).toString().let { if (it.length > MAX_ARGUMENTS) it.take(MAX_ARGUMENTS) + "… (${it.length} chars)" else it }
            val line = "${LocalDateTime.now().format(TIME)} [${project.replace(LINE_BREAKS, " ")}] $tool ${millis}ms $outcome $given\n".toByteArray()
            if (file.length() > 0 && file.length() + line.size > maxBytes) {
                val old = File(file.parentFile, file.name + ".1")
                old.delete()
                if (!file.renameTo(old)) keepNewerHalf()
            }
            file.appendBytes(line)
        }
    }

    /** Cuts the file to whole lines within half of [maxBytes]. */
    private fun keepNewerHalf() {
        val bytes = file.readBytes()
        val from = (bytes.size - maxBytes / 2).toInt().coerceAtLeast(0)
        val line = (from until bytes.size).firstOrNull { bytes[it] == '\n'.code.toByte() }?.plus(1) ?: bytes.size
        file.writeBytes(bytes.copyOfRange(line, bytes.size))
    }

    companion object {
        const val FILE_NAME = "dockside-mcp-calls.log"
        const val MAX_VALUE = 200
        const val MAX_ARGUMENTS = 4000
        private val SECRET = setOf("text", "value", "arguments")
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

        private val LINE_BREAKS = Regex("[\\r\\n]+")

        fun redact(element: JsonElement, key: String? = null): JsonElement = when {
            // Whatever its type: a tool reads the number 123456 as the text "123456".
            key in SECRET && element !is JsonNull -> JsonPrimitive("<${length(element)} chars>")
            element is JsonObject -> JsonObject(element.mapValues { (k, v) -> redact(v, k) })
            element is JsonArray -> JsonArray(element.map { redact(it) })
            element is JsonPrimitive && element.isString -> JsonPrimitive(string(element.content).take(MAX_VALUE))
            else -> element
        }

        private fun length(element: JsonElement) = (element as? JsonPrimitive)?.content?.length ?: element.toString().length

        /** [text], redacted when it holds JSON. Broken JSON is left out whole: its keys cannot be told apart. */
        private fun string(text: String): String = when {
            !looksLikeJson(text) -> text
            else -> nested(text)?.let { redact(it).toString() } ?: "<${text.length} chars, not valid JSON>"
        }

        private fun looksLikeJson(text: String) = text.trimStart().let { it.startsWith("[") || it.startsWith("{") }

        /** The JSON object or array [text] holds, or null when it holds none. */
        private fun nested(text: String): JsonElement? =
            if (!looksLikeJson(text)) null else runCatching { Json.parseToJsonElement(text) }.getOrNull()?.takeIf { it !is JsonPrimitive }

        /** Whether [redact] hides something in [element], so that an error about it must not be quoted. */
        private fun hidesValue(element: JsonElement, key: String? = null): Boolean = when {
            key in SECRET && element !is JsonNull -> length(element) > 0
            element is JsonObject -> element.any { (k, v) -> hidesValue(v, k) }
            element is JsonArray -> element.any { hidesValue(it) }
            element is JsonPrimitive && element.isString -> looksLikeJson(element.content) && (nested(element.content)?.let { hidesValue(it) } ?: true)
            else -> false
        }
    }
}
