package dev.dockside.cdp

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** A JS stack frame. [line] is 1-based, [column] 0-based. */
data class StackFrame(val functionName: String, val file: String, val line: Int, val column: Int) {
    val isProjectSource: Boolean
        get() = file.startsWith("/") && !file.contains("/node_modules/")
}

/** Maps bundle locations to source files through Metro's `/symbolicate` endpoint. */
class Symbolicator(private val port: Int) {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build()
    /** Mapped frames, the least recently used going past [MAX_CACHED] (a long session maps many). */
    private val cache = object : LinkedHashMap<StackFrame, StackFrame>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<StackFrame, StackFrame>?) = size > MAX_CACHED
    }

    suspend fun symbolicate(frames: List<StackFrame>): List<StackFrame> {
        val missing = synchronized(cache) { frames.filter { !cache.containsKey(it) && it.file.startsWith("http") }.distinct() }
        if (missing.isNotEmpty()) {
            val mapped = runCatching { request(missing) }.getOrNull()
            if (mapped != null && mapped.size == missing.size) {
                synchronized(cache) { missing.zip(mapped).forEach { (from, to) -> cache[from] = to } }
            }
        }
        return synchronized(cache) { frames.map { cache[it] ?: it } }
    }

    /** Forgets mapped frames (memory running low); they are asked again when needed. */
    fun clear() = synchronized(cache) { cache.clear() }

    private suspend fun request(frames: List<StackFrame>): List<StackFrame> {
        val body = buildJsonObject {
            put("stack", buildJsonArray {
                frames.forEach { f ->
                    add(buildJsonObject {
                        put("file", f.file)
                        put("lineNumber", f.line)
                        put("column", f.column)
                        put("methodName", f.functionName)
                    })
                }
            })
        }.toString()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/symbolicate"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        return parse(response.body())
    }

    companion object {
        const val MAX_CACHED = 20_000
        fun parse(body: String): List<StackFrame> {
            val stack = CdpClient.json.parseToJsonElement(body).jsonObject["stack"] as? JsonArray ?: return emptyList()
            return stack.map { element ->
                val o = element.jsonObject
                StackFrame(
                    functionName = o["methodName"].str() ?: "<anonymous>",
                    file = o["file"].str().orEmpty(),
                    line = runCatching { o["lineNumber"]!!.jsonPrimitive.int }.getOrDefault(0),
                    column = runCatching { o["column"]!!.jsonPrimitive.int }.getOrDefault(0),
                )
            }
        }

        /** Frames from a CDP `StackTrace` (0-based lines). */
        fun fromCdp(stackTrace: JsonObject?): List<StackFrame> {
            val frames = stackTrace?.get("callFrames")?.jsonArray ?: return emptyList()
            return frames.map { element ->
                val o = element.jsonObject
                StackFrame(
                    functionName = o["functionName"].str().orEmpty().ifEmpty { "<anonymous>" },
                    file = o["url"].str().orEmpty(),
                    line = (runCatching { o["lineNumber"]!!.jsonPrimitive.int }.getOrDefault(0)) + 1,
                    column = runCatching { o["columnNumber"]!!.jsonPrimitive.int }.getOrDefault(0),
                )
            }
        }
    }
}
