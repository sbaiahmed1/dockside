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
    private val OPERATIONS = setOf("query", "mutation", "subscription")

    /**
     * The operations a GraphQL document defines, as type and name, in order; fragments may come before, between
     * or after them. Empty when [text] is not a document with an operation, such as the words of a search.
     */
    private fun definitions(text: String): List<Pair<String, String?>> {
        val found = mutableListOf<Pair<String, String?>>()
        var depth = 0
        // The definition being read, outside its brackets: its keyword, then its name.
        var keyword: String? = null
        var name: String? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '#' -> i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                c == '"' -> i = endOfString(text, i)
                c == '{' || c == '(' || c == '[' -> {
                    if (depth == 0 && c == '{') {
                        (keyword ?: "query").takeIf { it in OPERATIONS }?.let { found += it to name }
                        // The selection set ends the definition's head.
                        keyword = null
                        name = null
                    }
                    depth++
                    i++
                }
                c == '}' || c == ')' || c == ']' -> {
                    if (--depth < 0) return emptyList()
                    i++
                }
                c == '_' || c.isLetter() -> {
                    val start = i
                    while (i < text.length && (text[i] == '_' || text[i].isLetterOrDigit())) i++
                    val word = text.substring(start, i)
                    if (depth == 0) when {
                        keyword == null -> if (word in OPERATIONS || word == "fragment") keyword = word else return emptyList()
                        // Later words are a fragment's `on Type`.
                        name == null -> name = word
                    }
                }
                // A directive on the operation is not its name.
                c == '@' -> { i++; while (i < text.length && (text[i] == '_' || text[i].isLetterOrDigit())) i++ }
                else -> i++
            }
        }
        return if (depth == 0) found else emptyList()
    }

    /** Where the string that starts at [start] ends: `"…"` with escapes, or a block string. */
    private fun endOfString(text: String, start: Int): Int {
        if (text.startsWith("\"\"\"", start)) return text.indexOf("\"\"\"", start + 3).let { if (it < 0) text.length else it + 3 }
        var i = start + 1
        while (i < text.length && text[i] != '"') i += if (text[i] == '\\') 2 else 1
        return minOf(i + 1, text.length)
    }

    fun operations(url: String, body: String?): List<GraphQlOperation> {
        // Looked for in the text first: other JSON, which is most of it, is never parsed.
        val fromBody = body?.takeIf { "\"query\"" in it || "\"persistedQuery\"" in it }?.trim()?.takeIf { it.startsWith("{") || it.startsWith("[") }?.let { text ->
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
        val name = query["operationName"]?.takeIf { it.isNotBlank() }
        return listOfNotNull(of(query["query"], name, persisted = "extensions" in query, query["variables"]))
    }

    private fun operation(o: JsonObject): GraphQlOperation? {
        val text = (o["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val name = (o["operationName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        val persisted = (o["extensions"] as? JsonObject)?.containsKey("persistedQuery") == true
        return of(text, name, persisted, o["variables"]?.takeUnless { it is JsonNull }?.toString())
    }

    /** The operation [name] of the document [text], or its first; null when neither text nor a persisted query makes it GraphQL. */
    private fun of(text: String?, name: String?, persisted: Boolean, variables: String?): GraphQlOperation? {
        val defined = text?.let(::definitions).orEmpty()
        val chosen = defined.firstOrNull { name != null && it.second == name } ?: defined.firstOrNull()
        if (chosen == null && !(name != null && persisted)) return null
        return GraphQlOperation(chosen?.first, name ?: chosen?.second, variables)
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
