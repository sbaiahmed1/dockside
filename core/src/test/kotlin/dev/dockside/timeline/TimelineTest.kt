package dev.dockside.timeline

import dev.dockside.cdp.StackFrame
import dev.dockside.recording.RecordingService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineTest {
    private val start = 1_000_000L
    private val events = listOf(
        TimelineEvent(start + 1000, Lane.INPUT, "Tap (0.50, 0.80)"),
        TimelineEvent(start + 1200, Lane.NETWORK, "GET user → 500 (300 ms)", detail = "GET https://api/user", end = start + 1500, warning = true, requestId = "7"),
        TimelineEvent(start + 2000, Lane.ERROR, "error: </script><b>boom", location = StackFrame("f", "/app/src/User.tsx", 12, 3), warning = true),
    )
    private val capture = TimelineCapture(
        capturedAt = start + 3000, start = start, end = start + 3000,
        frames = listOf(RecordingService.ReplayFrame(start, byteArrayOf(1, 2)), RecordingService.ReplayFrame(start + 50, byteArrayOf(3)), RecordingService.ReplayFrame(start + 400, byteArrayOf(4))),
        events = events, app = "Shop", device = "iPhone 17 (IOS 26.0)",
    )

    @Test
    fun `events read as seconds before the end, with warnings and code`() {
        val text = TimelineService.describe(events, start + 3000, details = true)
        val lines = text.lines()
        assertEquals("-2.0s\tInput\tTap (0.50, 0.80)", lines[0])
        assertTrue(lines[1], lines[1].startsWith("-1.8s\tNetwork ⚠\tGET user → 500"))
        assertEquals("    GET https://api/user", lines[2])
        assertTrue(text, text.contains("(/app/src/User.tsx:12)"))
    }

    @Test
    fun `request details hide credentials and cut long bodies`() {
        val r = dev.dockside.network.NetworkRequest("7", "https://api/user", "GET").apply {
            requestHeaders = mapOf("Authorization" to "Bearer secret", "Cookie" to "sid=1", "Accept" to "application/json")
            responseHeaders = mapOf("Set-Cookie" to "sid=2", "Content-Type" to "application/json")
            responseBody = "x".repeat(9000)
        }
        r.initiator = listOf(dev.dockside.cdp.StackFrame("loadUser", "/Users/me/shop/src/api/user.ts", 42, 10))
        val text = BugReport.requestDetail(r, java.io.File("/Users/me/shop"))
        assertTrue("paths are relative to the project: $text", text.startsWith("Initiator:\n  at loadUser (src/api/user.ts:42:10)\n"))
        assertTrue(text, text.contains("Authorization: (hidden)") && text.contains("Cookie: (hidden)") && text.contains("Set-Cookie: (hidden)"))
        assertTrue(text, text.contains("Accept: application/json"))
        assertFalse(text, text.contains("secret") || text.contains("sid="))
        assertEquals(8000, text.substringAfter("Response body:\n").length)
        // The export finds a request by its id.
        val file = java.io.File.createTempFile("report", ".html").apply { deleteOnExit() }
        BugReport.export(capture, file, listOf(r))
        assertTrue(file.readText().contains("Authorization: (hidden)"))
    }

    @Test
    fun `the report holds the frames and events, and no text can close its script`() {
        val html = BugReport.html(capture, note = "Profile screen crashes") { id -> if (id == "7") "Response body:\n{\"error\":1}" else null }
        assertFalse("an event closed the script tag", html.contains("</script><b>boom"))
        val json = html.substringAfter("const D = ").substringBefore(";\nconst ").replace("<\\/", "</")
        val data = Json.parseToJsonElement(json) as JsonObject
        // Frames closer than 1/5 s apart are dropped.
        assertEquals(2, (data["frames"] as JsonArray).size)
        val list = data["events"] as JsonArray
        assertEquals(3, list.size)
        val request = list[1] as JsonObject
        assertEquals("1200", request["t"]!!.jsonPrimitive.content)
        assertEquals("1500", request["end"]!!.jsonPrimitive.content)
        assertTrue(request["detail"]!!.jsonPrimitive.content.contains("{\"error\":1}"))
        assertEquals("/app/src/User.tsx:12", (list[2] as JsonObject)["where"]!!.jsonPrimitive.content)
        assertEquals("Profile screen crashes", data["note"]!!.jsonPrimitive.content)
        assertTrue(BugReport.defaultName(capture).startsWith("Bug report Shop "))
    }
}
