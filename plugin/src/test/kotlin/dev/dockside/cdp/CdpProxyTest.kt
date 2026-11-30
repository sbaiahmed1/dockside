package dev.dockside.cdp

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.time.Duration.Companion.seconds

class CdpProxyTest {
    /** A fake app: answers every command with `{echo: method}` and emits an event on `Debugger.enable`. */
    private fun fakeApp() = MiniWebSocketServer({ null }) { connection ->
        connection.onMessage = { text ->
            val message = CdpClient.json.parseToJsonElement(text).jsonObject
            val id = message["id"]!!.jsonPrimitive.int
            val method = message["method"]!!.jsonPrimitive.content
            connection.send(buildJsonObject {
                put("id", id)
                put("result", buildJsonObject {
                    put("echo", method)
                    message["params"]?.let { put("params", it) }
                })
            }.toString())
            if (method == "Dockside.emitScript") {
                connection.send(buildJsonObject {
                    put("method", "Debugger.scriptParsed")
                    put("params", message["params"]!!)
                }.toString())
            }
            if (method == "Debugger.enable") {
                connection.send(buildJsonObject {
                    put("method", "Debugger.scriptParsed")
                    put("params", buildJsonObject { put("url", "http://localhost:8081/index.bundle") })
                }.toString())
            }
        }
    }

    @Test
    fun `serves discovery and a websocket upgrade on the same connection`() {
        var connected = false
        MiniWebSocketServer({ path -> if (path == "/json") 200 to "[]" else null }) { connected = true }.use { server ->
            java.net.Socket("127.0.0.1", server.port).use { socket ->
                val out = socket.getOutputStream()
                val input = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream()))
                out.write("GET /json HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                out.flush()
                assertEquals("HTTP/1.1 200 OK", input.readLine())
                generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                assertEquals("[]", CharArray(2).also { input.read(it) }.concatToString())
                // Same socket, now upgraded (as WebStorm's debugger does after reading /json).
                out.write(
                    ("GET /devtools/page/x HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(),
                )
                out.flush()
                assertEquals("HTTP/1.1 101 Switching Protocols", input.readLine())
                val deadline = System.currentTimeMillis() + 2000
                while (!connected && System.currentTimeMillis() < deadline) Thread.sleep(10)
                assertTrue(connected)
            }
        }
    }

    @Test
    fun `forwards commands with remapped ids and broadcasts events`() = runBlocking {
        val scope = this
        fakeApp().use { app ->
            val upstream = CdpClient.connect("ws://127.0.0.1:${app.port}/inspector/debug")
            CdpProxy(upstream, "My App", "http://localhost:8081/index.bundle").use { proxy ->
                // Discovery.
                val list = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI("http://127.0.0.1:${proxy.port}/json/list")).build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).body()
                val target = CdpClient.json.parseToJsonElement(list).jsonArray.single().jsonObject
                assertEquals(proxy.webSocketUrl, target["webSocketDebuggerUrl"]!!.jsonPrimitive.content)

                // The plugin's own client keeps working alongside a frontend.
                assertEquals(JsonPrimitive("Runtime.enable"), upstream.send("Runtime.enable")["echo"])

                val frontend = CdpClient.connect(proxy.webSocketUrl)
                val event = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    withTimeout(5.seconds) { frontend.events.first() }
                }
                val result = frontend.send("Debugger.enable")
                assertEquals(JsonPrimitive("Debugger.enable"), result["echo"])
                assertEquals("Debugger.scriptParsed", event.await().method)

                // Blackbox patterns that would hide the whole Expo bundle are dropped; others are kept.
                val forwarded = frontend.send("Debugger.setBlackboxPatterns", buildJsonObject {
                    put("patterns", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("^(.+/)?node_modules\\/"))
                        add(JsonPrimitive("^node:.*"))
                    })
                })
                assertEquals(
                    listOf("^node:.*"),
                    forwarded["params"]!!.jsonObject["patterns"]!!.jsonArray.map { it.jsonPrimitive.content },
                )

                // Breakpoints: decoded URLs are mapped back to the reported script URL; urlRegex is
                // resolved against loaded scripts (Hermes accepts exact URLs only).
                val bundle = "http://localhost:8081/node_modules/expo-router/entry.bundle?platform=ios&transform.routerRoot=src%2Fapp"
                upstream.send("Dockside.emitScript", buildJsonObject { put("url", bundle) })
                kotlinx.coroutines.delay(200)
                val decoded = frontend.send("Debugger.setBreakpointByUrl", buildJsonObject {
                    put("url", bundle.replace("%2F", "/"))
                    put("lineNumber", 10)
                })
                assertEquals(bundle, decoded["params"]!!.jsonObject["url"]!!.jsonPrimitive.content)
                val regex = frontend.send("Debugger.setBreakpointByUrl", buildJsonObject {
                    put("urlRegex", "entry\\.bundle")
                    put("lineNumber", 3)
                })
                assertEquals(bundle, regex["params"]!!.jsonObject["url"]!!.jsonPrimitive.content)
                val unmatched = frontend.send("Debugger.setBreakpointByUrl", buildJsonObject {
                    put("urlRegex", "nothing-matches")
                    put("lineNumber", 0)
                })
                assertTrue(unmatched["breakpointId"]!!.jsonPrimitive.content.startsWith("dockside-unresolved"))

                // Source maps requested by the app with url-server paths are switched to absolute paths.
                val parsed = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    withTimeout(5.seconds) { frontend.events.first { it.method == "Debugger.scriptParsed" && "absolute" in it.params.toString() } }
                }
                upstream.send("Dockside.emitScript", buildJsonObject {
                    put("url", bundle)
                    put("sourceMapURL", "http://localhost:8081/entry.map?excludeSource=true&sourcePaths=url-server")
                })
                assertEquals(
                    "http://localhost:8081/entry.map?excludeSource=true&sourcePaths=absolute",
                    parsed.await().params["sourceMapURL"]!!.jsonPrimitive.content,
                )

                // Disabling domains the plugin needs is answered locally.
                assertEquals(0, frontend.send("Runtime.disable").size)
                frontend.close()
                upstream.close()
            }
        }
    }
}
