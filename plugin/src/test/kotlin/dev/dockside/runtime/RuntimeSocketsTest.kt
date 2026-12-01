package dev.dockside.runtime

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class RuntimeSocketsTest {
    @Test
    fun `talks both ways with a runtime that connects with its key, closes others`() {
        val sockets = RuntimeSockets()
        try {
            val received = LinkedBlockingQueue<String>()
            val opened = CompletableFuture<RuntimeSockets.Connection>()
            val closed = CompletableFuture<Unit>()
            sockets.expect("abc-1", RuntimeSockets.Listener(opened::complete, received::add) { closed.complete(Unit) })

            val fromIde = LinkedBlockingQueue<String>()
            val client = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI("ws://127.0.0.1:${sockets.port}/?key=abc-1"), object : WebSocket.Listener {
                    private val parts = StringBuilder()
                    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                        parts.append(data)
                        if (last) {
                            fromIde.add(parts.toString())
                            parts.setLength(0)
                        }
                        webSocket.request(1)
                        return null
                    }
                }).get(5, TimeUnit.SECONDS)
            val connection = opened.get(5, TimeUnit.SECONDS)

            client.sendText("""{"type":"hello"}""", true).get(5, TimeUnit.SECONDS)
            assertEquals("""{"type":"hello"}""", received.poll(5, TimeUnit.SECONDS))
            // A long message (two-byte and eight-byte lengths).
            val long = "x".repeat(70_000)
            client.sendText(long, true).get(5, TimeUnit.SECONDS)
            assertEquals(long, received.poll(5, TimeUnit.SECONDS))
            connection.send("""{"id":1}""")
            assertEquals("""{"id":1}""", fromIde.poll(5, TimeUnit.SECONDS))
            connection.send("y".repeat(300))
            assertEquals(300, fromIde.poll(5, TimeUnit.SECONDS)?.length)

            client.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
            closed.get(5, TimeUnit.SECONDS)

            // Unknown key: refused.
            val refused = runCatching {
                HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI("ws://127.0.0.1:${sockets.port}/?key=nope"), object : WebSocket.Listener {}).get(5, TimeUnit.SECONDS)
            }
            assertTrue(refused.isFailure)
        } finally {
            sockets.dispose()
        }
    }
}
