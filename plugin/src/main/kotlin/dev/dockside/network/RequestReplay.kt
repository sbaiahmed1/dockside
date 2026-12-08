package dev.dockside.network

import dev.dockside.core.host.DocksideContext
import dev.dockside.host.getInstance
import dev.dockside.runtime.RuntimeBridge
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A captured request as a cURL command, and sent again from the app itself (changed or not): the
 * app's own networking sends it, so it goes through the same cookies, certificates, proxies and
 * mocks, and shows up in the Network tab like any other request.
 */
object RequestReplay {
    /** What to send: a captured request's values, possibly edited. */
    data class Draft(val method: String, val url: String, val headers: List<Pair<String, String>>, val body: String?) {
        /** "Name: value" lines, as the dialog edits them. */
        val headerText: String get() = headers.joinToString("\n") { "${it.first}: ${it.second}" }

        fun withHeaderText(text: String) = copy(headers = parseHeaders(text))
    }

    fun draft(r: NetworkRequest) = Draft(r.method.uppercase(), r.url, r.requestHeaders.toList(), r.requestBody)

    fun parseHeaders(text: String): List<Pair<String, String>> =
        text.lines().mapNotNull { line ->
            val at = line.indexOf(':')
            if (at <= 0) null else (line.substring(0, at).trim() to line.substring(at + 1).trim()).takeIf { it.first.isNotEmpty() }
        }

    private fun hasBody(d: Draft) = !d.body.isNullOrEmpty() && d.method.uppercase() !in setOf("GET", "HEAD")

    /** The request as a cURL command for a POSIX shell. */
    fun curl(d: Draft): String = buildString {
        fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
        append("curl")
        if (d.method.uppercase() != "GET" || hasBody(d)) append(" -X ").append(d.method.uppercase())
        append(' ').append(quote(d.url))
        d.headers.filter { !it.first.equals("content-length", true) }.forEach { (k, v) -> append(" \\\n  -H ").append(quote("$k: $v")) }
        if (hasBody(d)) append(" \\\n  --data-raw ").append(quote(d.body!!))
    }

    fun curl(r: NetworkRequest): String = curl(draft(r))

    /** The headers fetch may not set itself, or that the networking layer sets on its own. */
    private val managed = setOf("content-length", "host", "connection", "accept-encoding", "transfer-encoding")

    /** The JavaScript that sends [d] with the app's fetch (the answer is not waited for). */
    fun script(d: Draft): String {
        val options: JsonObject = buildJsonObject {
            put("method", d.method.uppercase())
            put("headers", JsonObject(d.headers.filter { it.first.lowercase() !in managed }.associate { it.first to JsonPrimitive(it.second) }))
            if (hasBody(d)) put("body", d.body)
        }
        return "(function(){ try { fetch(${JsonPrimitive(d.url)}, $options).catch(function(){}); return true } catch (e) { return String(e && e.message || e) } })()"
    }

    /** Sends [d] from the running app. Null when sent; otherwise why not. */
    suspend fun send(ctx: DocksideContext, d: Draft): String? {
        if (!d.url.startsWith("http://") && !d.url.startsWith("https://")) return "The URL must start with http:// or https://."
        val bridge = RuntimeBridge.getInstance(ctx)
        if (bridge.client == null) return "The app is not connected. Run it first."
        val result = runCatching { bridge.evaluate(script(d)) }.getOrElse { return it.message ?: "The app did not send it." }
        return (result as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
