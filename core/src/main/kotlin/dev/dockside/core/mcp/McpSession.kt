package dev.dockside.core.mcp

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Which agent's connection a tool runs for, in the call's coroutine context; absent when the client did not say. */
class McpSession(val id: String) : AbstractCoroutineContextElement(McpSession) {
    companion object Key : CoroutineContext.Key<McpSession>

    override fun toString() = "McpSession($id)"
}
