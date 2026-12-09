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
    private val calls = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** A fake app: answers every command with `{echo: method}` and emits an event on `Debugger.enable`. */
    private fun fakeApp() = MiniWebSocketServer({ null }) { connection ->
        connection.onMessage = reply@{ text ->
            val message = CdpClient.json.parseToJsonElement(text).jsonObject
            val id = message["id"]!!.jsonPrimitive.int
            val method = message["method"]!!.jsonPrimitive.content
            val params = message["params"]?.jsonObject
            // Like Hermes: breakpoints in app.bundle resolve from line 12 on, and do not slide.
            if (method == "Debugger.setBreakpointByUrl" && params?.get("url")?.jsonPrimitive?.content == "http://localhost:8081/app.bundle") {
                val line = params["lineNumber"]!!.jsonPrimitive.int
                calls += "set $line"
                connection.send(buildJsonObject {
                    put("id", id)
                    put("result", buildJsonObject {
                        put("breakpointId", "bp$line")
                        put("locations", kotlinx.serialization.json.buildJsonArray {
                            if (line >= 12) add(buildJsonObject { put("scriptId", "7"); put("lineNumber", line); put("columnNumber", 4) })
                        })
                    })
                }.toString())
                return@reply
            }
            if (method == "Debugger.removeBreakpoint") calls += "remove ${params!!["breakpointId"]!!.jsonPrimitive.content}"
            if (method == "Dockside.pause") {
                connection.send(buildJsonObject { put("id", id); put("result", buildJsonObject {}) }.toString())
                connection.send(buildJsonObject {
                    put("method", "Debugger.paused")
                    put("params", buildJsonObject {
                        put("reason", "other")
                        put("callFrames", kotlinx.serialization.json.buildJsonArray {
                            add(buildJsonObject { put("callFrameId", "0"); put("url", "x"); put("location", buildJsonObject { put("scriptId", "7"); put("lineNumber", 12); put("columnNumber", 4) }) })
                        })
                    })
                }.toString())
                return@reply
            }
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
    fun `tries a breakpoint that does not resolve on the next lines, and reports it as hit`() = runBlocking {
        val scope = this
        fakeApp().use { app ->
            val upstream = CdpClient.connect("ws://127.0.0.1:${app.port}/inspector/debug")
            CdpProxy(upstream, "My App", "http://localhost:8081/app.bundle").use { proxy ->
                val frontend = CdpClient.connect(proxy.webSocketUrl)
                val bp = frontend.send("Debugger.setBreakpointByUrl", buildJsonObject {
                    put("url", "http://localhost:8081/app.bundle")
                    put("lineNumber", 10)
                    put("columnNumber", 2)
                })
                assertEquals("bp12", bp["breakpointId"]!!.jsonPrimitive.content)
                assertEquals(12, bp["locations"]!!.jsonArray.single().jsonObject["lineNumber"]!!.jsonPrimitive.int)
                kotlinx.coroutines.delay(200)
                assertEquals(listOf("set 10", "remove bp10", "set 11", "remove bp11", "set 12"), calls.toList())

                // Too far: after MAX_SLIDE more lines the frontend gets the last answer, with no location.
                calls.clear()
                val none = frontend.send("Debugger.setBreakpointByUrl", buildJsonObject {
                    put("url", "http://localhost:8081/app.bundle")
                    put("lineNumber", 1)
                })
                assertEquals("bp4", none["breakpointId"]!!.jsonPrimitive.content)
                assertTrue(none["locations"]!!.jsonArray.isEmpty())

                val paused = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    withTimeout(5.seconds) { frontend.events.first { it.method == "Debugger.paused" } }
                }
                upstream.send("Dockside.pause")
                assertEquals(listOf("bp12"), paused.await().params["hitBreakpoints"]!!.jsonArray.map { it.jsonPrimitive.content })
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
                // Removing it is answered here: Hermes aborts the app on a breakpoint id that is not a number.
                calls.clear()
                frontend.send("Debugger.removeBreakpoint", buildJsonObject { put("breakpointId", unmatched["breakpointId"]!!) })
                frontend.send("Debugger.removeBreakpoint", buildJsonObject { put("breakpointId", "12") })
                assertEquals(listOf("remove 12"), calls.toList())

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
