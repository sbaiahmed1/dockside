package dev.dockside.mcp

import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import dev.dockside.mcp.DocksideTools.bool
import dev.dockside.mcp.DocksideTools.int
import dev.dockside.mcp.DocksideTools.str
import dev.dockside.mcp.DocksideTools.tool
import dev.dockside.network.NetworkService
import dev.dockside.network.RequestQuery
import dev.dockside.network.RequestWait
import dev.dockside.screen.ElementCondition
import dev.dockside.screen.ElementQuery
import dev.dockside.screen.ElementWait
import dev.dockside.screen.ScreenReader
import dev.dockside.screen.Waited

/** Waits for agents, instead of a screenshot after a screenshot. One that ends without what it waited for is an error, and says why. */
object WaitTools {
    const val MAX_TIMEOUT_MS = 120_000

    internal fun timeout(args: ToolArgs): Long {
        val ms = args.int("timeout_ms")
        if (ms !in 0..MAX_TIMEOUT_MS) throw ToolError("timeout_ms must be from 0 to $MAX_TIMEOUT_MS.")
        return ms.toLong()
    }

    /** The wait ended without it; the screen that is there instead is told with it. */
    class NotMet(message: String) : ToolError(message)

    private fun Waited.orFail(): String = if (met) why else throw NotMet(why)

    val all: List<DocksideTool> get() = listOf(
        tool("rn_await_element", "Waits until an element on the device's screen is visible, hidden, exists, or holds a text. Give text, id or role; all that are given must match. Fails when the time is up, and says what was there instead.",
            str("text", "Part of its label or value, in any case", ""),
            str("id", "Its test ID", ""),
            str("role", "Part of its role as rn_screen shows it, such as button", ""),
            str("condition", "visible, hidden (also when it was never there), exists (also outside the screen) or text (its first match holds expected)", "visible"),
            str("expected", "With condition text: what its label or value must hold", ""),
            int("timeout_ms", "How long to wait, 0 to $MAX_TIMEOUT_MS", 5_000)) { ctx, args ->
            val query = ElementQuery(args.string("text"), args.string("id"), args.string("role"))
            if (query.isEmpty) throw ToolError("Give text, id or role: which element to wait for.")
            val asked = args.string("condition").trim()
            val condition = ElementCondition.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: throw ToolError("Unknown condition $asked: use visible, hidden, exists or text.")
            val expected = args.string("expected")
            if (condition == ElementCondition.TEXT && expected.isBlank()) throw ToolError("Condition text needs expected: what the element must hold.")
            val timeout = timeout(args)
            DocksideTools.requireSession(ctx)
            ElementWait(ScreenReader.getInstance(ctx)).element(query, condition, expected, timeout).orFail()
        },

        tool("rn_await_idle", "Waits until the device's screen stands still: nothing on it moved or changed, texts included, for ${ElementWait.QUIET_MS} ms. For the end of an animation or a transition. A spinner whose label stays the same does not count as moving.",
            int("timeout_ms", "How long to wait, 0 to $MAX_TIMEOUT_MS", 5_000)) { ctx, args ->
            val timeout = timeout(args)
            DocksideTools.requireSession(ctx)
            ElementWait(ScreenReader.getInstance(ctx)).idle(timeout).orFail()
        },

        tool("rn_await_request", "Waits until the app has sent a request and it was answered, and returns it. Give url, method, status or body; all that are given must match. With absent, checks that no such request is sent in that time. " +
            "Counts requests sent shortly before the call too, so it can follow the tap that sends one.",
            str("url", "Part of the URL, or of a GraphQL operation's name", ""),
            str("method", "HTTP method", ""),
            str("status", "Status such as 201, or 4xx for any of them", ""),
            str("body", "Text in the request's or the response's body", ""),
            bool("absent", "Check that none is sent (url, method and body of the request only)", false),
            int("since_ms", "Count requests sent up to this long before the call", 3_000),
            int("timeout_ms", "How long to wait, 0 to $MAX_TIMEOUT_MS", 10_000)) { ctx, args ->
            val query = RequestQuery(args.string("url"), args.string("method"), args.string("status"), args.string("body"))
            if (query.isEmpty) throw ToolError("Give url, method, status or body: which request to wait for.")
            if (!RequestQuery.isStatus(query.status)) throw ToolError("status must be a code such as 404, or a class such as 4xx.")
            val absent = args.boolean("absent")
            if (absent && query.status.isNotBlank()) throw ToolError("absent looks at what the app sends: leave status out.")
            val timeout = timeout(args)
            DocksideTools.requireApp(ctx)
            RequestWait(NetworkService.getInstance(ctx), ctx.root).request(query, absent, args.int("since_ms").coerceIn(0, MAX_TIMEOUT_MS).toLong(), timeout).orFail()
        },
    )
}
