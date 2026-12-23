package dev.dockside.network

import dev.dockside.screen.ElementWait.Companion.seconds
import dev.dockside.screen.Waited
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Which request: every part that is given must match. */
data class RequestQuery(val url: String = "", val method: String = "", val status: String = "", val body: String = "") {
    val isEmpty: Boolean get() = url.isBlank() && method.isBlank() && status.isBlank() && body.isBlank()

    /** Whether it is the one asked for, as far as what was sent tells. */
    fun matchesSent(r: NetworkRequest): Boolean =
        (url.isBlank() || r.url.contains(url.trim(), ignoreCase = true) || r.graphql.any { it.name?.contains(url.trim(), ignoreCase = true) == true }) &&
            (method.isBlank() || r.method.equals(method.trim(), ignoreCase = true))

    /** Whether it was also answered as asked, its body aside: one that failed on the way was not answered. */
    fun matchesAnswer(r: NetworkRequest): Boolean = matchesSent(r) && r.finished && r.error == null && r.status != null && matchesStatus(r.status)

    /** Whether [text], a request's or a response's body, holds what is asked. */
    fun matchesBody(text: String?): Boolean = body.isBlank() || text?.contains(body, ignoreCase = true) == true

    /** [status] as a number, or a class such as 4xx. */
    private fun matchesStatus(actual: Int?): Boolean {
        val asked = status.trim().lowercase()
        if (asked.isEmpty()) return true
        val code = actual?.toString() ?: return false
        return asked.length == code.length && asked.zip(code).all { (a, c) -> a == 'x' || a == c }
    }

    override fun toString() = listOfNotNull(
        method.takeIf { it.isNotBlank() }?.uppercase(), url.takeIf { it.isNotBlank() }?.let { "URL or operation \"$it\"" },
        status.takeIf { it.isNotBlank() }?.let { "status $it" }, body.takeIf { it.isNotBlank() }?.let { "body holding \"$it\"" },
    ).joinToString(", ")

    companion object {
        private val STATUS = Regex("[1-5xX][0-9xX]{2}")

        fun isStatus(text: String) = text.isBlank() || STATUS.matches(text.trim())
    }
}

/** A request in one line, as agents are told it. */
fun NetworkRequest.line(root: java.io.File? = null): String =
    "$id\t$method\t${status ?: error ?: "pending"}\t${durationMillis?.let { "${it}ms" } ?: ""}\t$url" +
        initiatorShort(root)?.let { "\tfrom $it" }.orEmpty() +
        graphql.takeIf { it.isNotEmpty() }?.let { ops -> "\tGraphQL ${ops.joinToString(", ") { it.label }}" }.orEmpty() +
        graphqlErrors?.let { "\tGraphQL errors: $it" }.orEmpty()

/** Waits for a request of the app; [root] is the project's, to name the code that sent it. */
class RequestWait(private val service: NetworkService, private val root: java.io.File?) {
    /**
     * Until one with [query] was answered, or with [absent] for the whole time, that none is sent. Those sent up to
     * [sinceMs] before now count too.
     */
    suspend fun request(query: RequestQuery, absent: Boolean, sinceMs: Long, timeoutMs: Long): Waited {
        val started = System.currentTimeMillis()
        fun recent() = service.all().filter { !it.isWebSocket && it.wallTimeMillis >= started - sinceMs }
        val window = seconds(sinceMs + timeoutMs)
        // The response body of a request seen over the DevTools protocol is asked for once, also when there is none.
        val loaded = mutableMapOf<String, String?>()
        suspend fun load(r: NetworkRequest): String? {
            val left = started + maxOf(timeoutMs, LEAST_LOAD_MS) - System.currentTimeMillis()
            if (r.id !in loaded && left > 0) loaded[r.id] = withTimeoutOrNull(left) { service.loadBody(r) }
            return loaded[r.id]
        }
        suspend fun holds(r: NetworkRequest) = query.matchesBody(r.requestBody) || query.matchesBody(r.responseBody) || (r.bodyFromCdp && query.matchesBody(load(r)))
        while (true) {
            val requests = recent()
            if (absent) {
                requests.firstOrNull { query.matchesSent(it) && query.matchesBody(it.requestBody) }
                    ?.let { return Waited(false, "It was sent: ${it.line(root)}") }
                // Bodies are dropped, oldest first, when they take too much memory.
                if (query.body.isNotBlank()) requests.firstOrNull { query.matchesSent(it) && it.bodyDropped && it.requestBody == null }
                    ?.let { return Waited(false, "It may have been sent: the body of this one was too much to keep, so it cannot be checked: ${it.line(root)}") }
            } else {
                requests.firstOrNull { query.matchesAnswer(it) && holds(it) }?.let { return Waited(true, "Answered: ${it.line(root)}") }
            }
            val waited = System.currentTimeMillis() - started
            if (waited >= timeoutMs) break
            delay(minOf(EVERY_MS, timeoutMs - waited))
        }
        if (absent) return Waited(true, "None was sent in $window: $query. The app sent ${recent().size} other request${if (recent().size == 1) "" else "s"} in that time.")
        // The closest first: sent as asked but answered otherwise, or not yet.
        val others = recent().sortedByDescending { query.matchesSent(it) }
        return Waited(false, "No request with $query was answered in $window." +
            if (others.isEmpty()) " The app sent none." else " Sent in that time:\n" + others.take(MAX_NEAR).joinToString("\n") { it.line(root) } +
                if (others.size > MAX_NEAR) "\n(${others.size - MAX_NEAR} more: rn_network_requests)" else "")
    }

    private companion object {
        const val EVERY_MS = 100L
        const val MAX_NEAR = 8
        /** All bodies together get this long at least, so that one look with no time to wait can read them. */
        const val LEAST_LOAD_MS = 1_000L
    }
}
