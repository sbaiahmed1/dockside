package dev.dockside.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A GraphQL operation a request carries: [type] query, mutation or subscription; [name] its operation name. */
data class GraphQlOperation(val type: String?, val name: String?, val variables: String?) {
    /** `query GetUser`, `mutation (anonymous)`, or the name alone when the type is unknown (a persisted query). */
    val label: String get() = listOfNotNull(type, name ?: "(anonymous)").joinToString(" ")
}

/**
 * Reads GraphQL from requests and responses: a POST body `{query, operationName, variables}` (or an array of
 * them, a batch), a GET with `query` / `operationName` in the URL, and Apollo persisted queries (an
 * operationName and `extensions.persistedQuery`, no query text).
 */
object GraphQl {
    private val json = Json { ignoreUnknownKeys = true }
    private val DEFINITION = Regex("""^\s*(?:#[^\n]*\n\s*)*(query|mutation|subscription)\b\s*([_A-Za-z][_0-9A-Za-z]*)?""")

    fun operations(url: String, body: String?): List<GraphQlOperation> {
        val fromBody = body?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }?.let { text ->
            when (val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()) {
                is JsonObject -> listOfNotNull(operation(parsed))
                is JsonArray -> parsed.mapNotNull { (it as? JsonObject)?.let(::operation) }
                else -> emptyList()
            }
        }.orEmpty()
        if (fromBody.isNotEmpty()) return fromBody
        val query = url.substringAfter('?', "").substringBefore('#').split('&').filter { it.isNotEmpty() }.associate {
            decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
        }
        val text = query["query"]
        val name = query["operationName"]?.takeIf { it.isNotBlank() }
        if (text == null && (name == null || "extensions" !in query)) return emptyList()
        return listOf(of(text, name, query["variables"]))
    }

    private fun operation(o: JsonObject): GraphQlOperation? {
        val text = (o["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val name = (o["operationName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        val persisted = (o["extensions"] as? JsonObject)?.containsKey("persistedQuery") == true
        if (text == null && !(name != null && persisted)) return null
        val variables = o["variables"]?.takeUnless { it is JsonNull }?.toString()
        return of(text, name, variables)
    }

    private fun of(text: String?, name: String?, variables: String?): GraphQlOperation {
        val definition = text?.let { DEFINITION.find(it) }
        val type = definition?.groupValues?.get(1) ?: if (text?.trimStart()?.startsWith("{") == true) "query" else null
        return GraphQlOperation(type, name ?: definition?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }, variables)
    }

    /** The `errors` of a GraphQL response (or of each in a batch): the first message, and how many more. */
    fun errors(body: String?): String? {
        val text = body?.trim()?.takeIf { (it.startsWith("{") || it.startsWith("[")) && it.contains("\"errors\"") } ?: return null
        val responses = when (val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()) {
            is JsonObject -> listOf(parsed)
            is JsonArray -> parsed.filterIsInstance<JsonObject>()
            else -> return null
        }
        val errors = responses.flatMap { (it["errors"] as? JsonArray).orEmpty() }
        if (errors.isEmpty()) return null
        val first = errors.first().let { e -> ((e as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull ?: e.toString() }
        return if (errors.size == 1) first else "$first (and ${errors.size - 1} more)"
    }

    private fun decode(s: String) = runCatching { java.net.URLDecoder.decode(s, Charsets.UTF_8) }.getOrDefault(s)
}
