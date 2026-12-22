package dev.dockside.network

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
