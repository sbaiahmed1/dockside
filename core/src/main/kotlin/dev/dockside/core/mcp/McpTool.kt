package dev.dockside.core.mcp

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** A tool's answer that the agent should see as a mistake to correct, not a failure of the tool. */
open class ToolError(message: String) : Exception(message)

class ToolParam(val name: String, val type: Type, val description: String?, val default: Any?) {
    enum class Type(val json: String) { STRING("string"), NUMBER("number"), INTEGER("integer"), BOOLEAN("boolean") }

    val required: Boolean get() = default == null
}

/** What a tool returns: text, and for a screenshot the picture itself. */
class ToolOutput(val text: String, val image: File? = null)

/**
 * What a client may assume about a tool, sent as MCP `annotations` (and [alwaysLoad] as Claude Code's
 * `anthropic/alwaysLoad`). A null hint is left out, so the client keeps its own default: MCP assumes a
 * tool may change things, destructively, and reach outside the machine.
 */
data class ToolHints(
    /** Changes nothing: the device, the app and the project stay as they were. */
    val readOnly: Boolean? = null,
    /** May delete or overwrite data (storage, databases, source files, app state). */
    val destructive: Boolean? = null,
    /** Calling it again with the same arguments changes nothing more. */
    val idempotent: Boolean? = null,
    /** Reaches beyond the device and the project (the network, or code that may). */
    val openWorld: Boolean? = null,
    /** Offered to the agent up front instead of behind tool search. */
    val alwaysLoad: Boolean = false,
    /** Left out of `tools/list`, since every listed tool costs the agent context. It still runs when called by name. */
    val unlisted: Boolean = false,
) {
    /** The MCP `annotations` object, or null when no hint is set. */
    fun annotations(): JsonObject? = buildJsonObject {
        readOnly?.let { put("readOnlyHint", it) }
        destructive?.let { put("destructiveHint", it) }
        idempotent?.let { put("idempotentHint", it) }
        openWorld?.let { put("openWorldHint", it) }
    }.takeIf { it.isNotEmpty() }

    /** The tool's `_meta`, or null when it has none. */
    fun meta(): JsonObject? = if (alwaysLoad) buildJsonObject { put("anthropic/alwaysLoad", true) } else null
}

/** A tool, run in the project [P] it is called for (an IDE project in the plugin, a workspace in the daemon). */
class McpTool<P>(
    val name: String,
    val description: String,
    val params: List<ToolParam>,
    val hints: ToolHints = ToolHints(),
    /** Told of a call refused before [run], for a required argument left out. */
    private val refused: (P, JsonObject, ToolError) -> Unit = { _, _, _ -> },
    val run: suspend (P, ToolArgs) -> ToolOutput,
) {
    /** The same tool with [hints]. */
    fun withHints(hints: ToolHints) = McpTool(name, description, params, hints, refused, run)

    /** The required parameters that [arguments] leaves out; one with a default may be left out. */
    fun missing(arguments: JsonObject): List<String> =
        params.filter { it.required && (arguments[it.name] == null || arguments[it.name] is JsonNull) }.map { it.name }

    /** Runs the tool once every required argument is there. */
    suspend fun call(project: P, arguments: JsonObject): ToolOutput {
        missing(arguments).takeIf { it.isNotEmpty() }?.let {
            throw ToolError("Missing argument ${it.joinToString()}.").also { e -> refused(project, arguments, e) }
        }
        return run(project, ToolArgs(arguments, params))
    }

    /** How `tools/list` describes the tool. */
    fun listing(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", inputSchema())
        hints.annotations()?.let { put("annotations", it) }
        hints.meta()?.let { put("_meta", it) }
    }

    /** The tool's arguments as a JSON schema, as MCP lists them. */
    fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            for (p in params) putJsonObject(p.name) {
                put("type", p.type.json)
                p.description?.let { put("description", it) }
                when (val d = p.default) {
                    is String -> put("default", d)
                    is Number -> put("default", d)
                    is Boolean -> put("default", d)
                }
            }
        }
        put("required", buildJsonArray { params.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } })
    }
}

/** A call's arguments, read by the tool's own parameters (their types and defaults). */
class ToolArgs(internal val values: JsonObject, private val params: List<ToolParam>) {
    private fun raw(name: String): JsonPrimitive? = (values[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }

    private fun default(name: String): Any =
        params.firstOrNull { it.name == name }?.default ?: throw ToolError("Missing argument $name.")

    fun string(name: String): String = raw(name)?.content ?: default(name) as String

    fun double(name: String): Double = raw(name)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() ?: throw ToolError("$name must be a number.") }
        ?: (default(name) as Number).toDouble()

    fun int(name: String): Int = raw(name)?.let { whole(it.content)
        // Not wrapped into another number that would pass a check of its range.
        ?.let { n -> if (n in Int.MIN_VALUE..Int.MAX_VALUE) n.toInt() else throw ToolError("$name is out of range.") } ?: throw ToolError("$name must be a whole number.") }
        ?: (default(name) as Number).toInt()

    /** Also `3.0` and `3e2`; null for a fraction, however small, and for what no Long holds. */
    private fun whole(number: String): Long? = number.toLongOrNull() ?: number.toBigDecimalOrNull()
        ?.takeIf { it.abs() < LONG_LIMIT && (it.signum() == 0 || it.stripTrailingZeros().scale() <= 0) }?.toLong()

    /** A whole number that may pass 2^31, such as a cursor. */
    fun long(name: String): Long = raw(name)?.let { whole(it.content) ?: throw ToolError("$name must be a whole number.") }
        ?: (default(name) as Number).toLong()

    fun boolean(name: String): Boolean = raw(name)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() ?: throw ToolError("$name must be true or false.") }
        ?: default(name) as Boolean

    /** Why a value given is not of its parameter's type, read the way the tool will read it; null when all are. */
    fun invalid(): String? = params.filter { raw(it.name) != null }.firstNotNullOfOrNull { p ->
        try {
            when (p.type) {
                ToolParam.Type.NUMBER -> double(p.name)
                ToolParam.Type.INTEGER -> int(p.name)
                ToolParam.Type.BOOLEAN -> boolean(p.name)
                ToolParam.Type.STRING -> string(p.name)
            }
            null
        } catch (e: ToolError) {
            e.message
        }
    }
}

private val LONG_LIMIT = java.math.BigDecimal(Long.MAX_VALUE)
