package dev.dockside.core.mcp

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Which agent's connection a tool runs for, in the call's coroutine context; absent when the client did not say. [client] is the program's name, such as claude-code. */
class McpSession(val id: String, client: String? = null) : AbstractCoroutineContextElement(McpSession) {
    companion object Key : CoroutineContext.Key<McpSession>

    /** Told to other agents and in the IDE, so kept to one short line. */
    val client: String? = client?.replace(Regex("[^\\p{L}\\p{N} ._/()-]"), " ")?.trim()?.take(60)?.dropLastWhile(Char::isHighSurrogate)?.ifEmpty { null }

    override fun toString() = "McpSession($id)"
}
