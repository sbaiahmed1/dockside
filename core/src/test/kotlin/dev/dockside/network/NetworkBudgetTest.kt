package dev.dockside.network

import dev.dockside.core.testContext
import dev.dockside.logs.LogService
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The network inspector keeps the latest traffic within a memory budget. */
class NetworkBudgetTest {
    private val ctx = testContext("NetworkBudgetTest")

    @After
    fun closeContext() = ctx.close()

    private fun event(id: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject { put("requestId", id); block() }

    @Test

    fun testOldBodiesGoPastTheBudgetNewOnesStay() {
        val service = NetworkService.getInstance(ctx)
        service.clear()
        val body = "x".repeat(1024 * 1024)
        val count = (NetworkService.MAX_BODY_CHARS / body.length).toInt() + 20
        for (i in 0 until count) {
            service.handle("Network.requestWillBeSent", event("r$i") {
                put("request", buildJsonObject { put("url", "https://api.example.com/items/$i"); put("method", "GET") })
                put("type", "Fetch")
            }, fromCdp = false)
            service.handle("Network.loadingFinished", event("r$i") { put("body", body) }, fromCdp = false)
        }
        val all = service.all()
        assertEquals(count, all.size)
        assertTrue("kept ${service.kept}", service.kept <= NetworkService.MAX_BODY_CHARS)
        assertEquals(body.length, all.last().responseBody?.length)
        assertTrue(all.first().bodyDropped)
        assertNull(all.first().responseBody)
        assertEquals("https://api.example.com/items/0", all.first().url) // the request itself stays listed
        service.clear()
        assertEquals(0L, service.kept)
    }

    @Test

    fun testWebSocketsKeepTheirLatestMessagesShortened() {
        val service = NetworkService.getInstance(ctx)
        service.clear()
        service.handle("Network.webSocketCreated", event("ws") { put("url", "wss://chat.example.com") }, fromCdp = false)
        repeat(NetworkService.MAX_FRAMES_PER_SOCKET + 500) { i ->
            service.handle("Network.webSocketFrameReceived", event("ws") { put("response", buildJsonObject { put("payloadData", "message $i") }) }, fromCdp = false)
        }
        service.handle("Network.webSocketFrameSent", event("ws") { put("response", buildJsonObject { put("payloadData", "y".repeat(200_000)) }) }, fromCdp = false)
        val socket = service.all().single()
        assertEquals(NetworkService.MAX_FRAMES_PER_SOCKET, socket.frames.size)
        assertEquals("message 501", socket.frames.first().data)
        assertTrue(socket.frames.last().data.length < NetworkService.MAX_FRAME_CHARS + 100)
        assertTrue(socket.bodyDropped)
        service.clear()
    }

    @Test

    fun testLogLinesAreCapped() {
        val long = "z".repeat(LogService.MAX_TEXT * 3)
        val capped = LogService.capped(long)
        assertTrue(capped.length < LogService.MAX_TEXT + 60)
        assertTrue(capped.endsWith("more characters)"))
        assertEquals("short", LogService.capped("short"))
    }

    @Test

    fun testLowMemoryLetsGoOfBodies() {
        val service = NetworkService.getInstance(ctx)
        service.clear()
        service.handle("Network.requestWillBeSent", event("big") {
            put("request", buildJsonObject { put("url", "https://api.example.com/big"); put("method", "GET") })
            put("type", "Fetch")
        }, fromCdp = false)
        service.handle("Network.loadingFinished", event("big") { put("body", "b".repeat(100_000)) }, fromCdp = false)
        assertTrue(service.kept > 0)
        dev.dockside.memory.MemoryRelief.getInstance(ctx).relieve()
        assertEquals(0L, service.kept)
        val request = service.all().single()
        assertNull(request.responseBody)
        assertTrue(request.bodyDropped)
        service.clear()
    }
}
