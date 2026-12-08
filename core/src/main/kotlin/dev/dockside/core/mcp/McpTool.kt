package dev.dockside.core.mcp

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** A tool's answer that the agent should see as a mistake to correct, not a failure of the tool. */
class ToolError(message: String) : Exception(message)

class ToolParam(val name: String, val type: Type, val description: String?, val default: Any?) {
    enum class Type(val json: String) { STRING("string"), NUMBER("number"), INTEGER("integer"), BOOLEAN("boolean") }

    val required: Boolean get() = default == null
}

/** What a tool returns: text, and for a screenshot the picture itself. */
class ToolOutput(val text: String, val image: File? = null)

/** A tool, run in the project [P] it is called for (an IDE project in the plugin, a workspace in the daemon). */
class McpTool<P>(
    val name: String,
    val description: String,
    val params: List<ToolParam>,
    val run: suspend (P, ToolArgs) -> ToolOutput,
) {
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
class ToolArgs(private val values: JsonObject, private val params: List<ToolParam>) {
    private fun raw(name: String): JsonPrimitive? = (values[name] as? JsonPrimitive)?.takeUnless { it is JsonNull }

    private fun default(name: String): Any =
        params.firstOrNull { it.name == name }?.default ?: throw ToolError("Missing argument $name.")

    fun string(name: String): String = raw(name)?.content ?: default(name) as String

    fun double(name: String): Double = raw(name)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() ?: throw ToolError("$name must be a number.") }
        ?: (default(name) as Number).toDouble()

    fun int(name: String): Int = raw(name)?.let { (it.longOrNull ?: it.content.toDoubleOrNull()?.toLong())?.toInt() ?: throw ToolError("$name must be a whole number.") }
        ?: (default(name) as Number).toInt()

    fun boolean(name: String): Boolean = raw(name)?.let { it.booleanOrNull ?: it.content.toBooleanStrictOrNull() ?: throw ToolError("$name must be true or false.") }
        ?: default(name) as Boolean
}
