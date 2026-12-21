package dev.dockside.mcp

import dev.dockside.core.mcp.McpCallLog
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import dev.dockside.logs.NativeLogService
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ToolEdgesTest {
    private fun call(tool: String, args: String) = runBlocking {
        DocksideTools.call(testContext("edges"), tool, Json.parseToJsonElement(args).jsonObject)
    }

    private fun error(tool: String, args: String): String = try {
        call(tool, args); fail("expected an error"); ""
    } catch (e: ToolError) {
        e.message!!
    }

    @Test
    fun `positions outside 0 to 1 are refused before anything is pressed`() {
        // Checked before the device: no session here, so a valid position would fail on "select a device" instead.
        assertTrue(error("rn_tap", """{"x":540,"y":0.5}""").startsWith("x is 540.0, but positions are fractions of the screen from 0 to 1"))
        assertTrue(error("rn_tap", """{"x":0.5,"y":-0.1}""").startsWith("y is -0.1"))
        assertTrue(error("rn_swipe", """{"fromX":0.5,"fromY":0.8,"toX":0.5,"toY":1200}""").startsWith("toY is 1200.0"))
        assertTrue(error("rn_inspect_at", """{"x":2,"y":0.5}""").startsWith("x is 2.0"))
        val inRange = error("rn_tap", """{"x":1,"y":0}""")
        assertTrue(inRange, !inRange.contains("fractions"))
    }

    @Test
    fun `native log lines are numbered so an agent reads only new ones`() {
        val service = NativeLogService.getInstance(testContext("native-cursor"))
        service.keepForTest("one\ntwo\nthree\n")
        service.linesAfter(0).let { assertEquals(listOf("one", "two", "three"), it.lines); assertEquals(3, it.last); assertEquals(0, it.missed) }
        service.keepForTest("four\nfi")
        service.linesAfter(3).let { assertEquals(listOf("four"), it.lines); assertEquals(4, it.last) }
        service.keepForTest("ve\n")
        assertEquals(listOf("five"), service.linesAfter(4).lines)
        assertEquals(emptyList<String>(), service.linesAfter(5).lines)
        // Lines that went before they were read are counted, not silently skipped.
        service.keepForTest((1..NativeLogService.MAX_LINES).joinToString("") { "x$it\n" })
        service.linesAfter(5).let { assertEquals(NativeLogService.MAX_LINES, it.lines.size); assertEquals(0, it.missed) }
        service.linesAfter(3).let { assertEquals("x1", it.lines.first()); assertEquals(2, it.missed) }
    }

    @Test
    fun `the call log keeps typed text and stored values out`() {
        val redacted = McpCallLog.redact(Json.parseToJsonElement(
            """{"text":"hunter2","key":"token","value":"abc","steps":"[{\"tool\":\"rn_type_text\",\"args\":{\"text\":\"secret\"}}]","x":0.5}"""))
        assertEquals("""{"text":"<7 chars>","key":"token","value":"<3 chars>","steps":"[{\"tool\":\"rn_type_text\",\"args\":{\"text\":\"<6 chars>\"}}]","x":0.5}""", redacted.toString())
        val long = McpCallLog.redact(Json.parseToJsonElement("""{"expression":"${"a".repeat(500)}"}""")) as JsonObject
        assertEquals(McpCallLog.MAX_VALUE, long["expression"].toString().length - 2)
    }

    @Test
    fun `the call log writes one line per call and rolls over when full`() {
        val dir = Files.createTempDirectory("calls").toFile()
        val log = McpCallLog(java.io.File(dir, McpCallLog.FILE_NAME), maxBytes = 300)
        log.write("app", "rn_tap", Json.parseToJsonElement("""{"x":0.5,"y":0.4}""").jsonObject, 61, null)
        log.write("app", "rn_tap", Json.parseToJsonElement("""{"x":540,"y":0.4}""").jsonObject, 0, "x is 540.0, but positions are fractions\nmore")
        val lines = java.io.File(dir, McpCallLog.FILE_NAME).readLines()
        assertTrue(lines[0], lines[0].endsWith(""" [app] rn_tap 61ms ok {"x":0.5,"y":0.4}"""))
        assertTrue(lines[1], lines[1].contains(""" [app] rn_tap 0ms error: x is 540.0, but positions are fractions {"x":540,"y":0.4}"""))
        repeat(5) { log.write("app", "rn_logs", JsonObject(emptyMap()), 1, null) }
        assertTrue(java.io.File(dir, McpCallLog.FILE_NAME + ".1").exists())
        assertTrue(java.io.File(dir, McpCallLog.FILE_NAME).length() < 300 + 200)
    }

    @Test
    fun `every tool call is written to the call log, failed ones too`() {
        val file = DocksideTools.callLog.let { java.io.File(dev.dockside.core.host.Dockside.host.logDir, McpCallLog.FILE_NAME) }
        val before = if (file.exists()) file.readLines().size else 0
        error("rn_tap", """{"x":540,"y":0.5}""")
        val added = file.readLines().drop(before)
        assertTrue(added.toString(), added.any { it.contains("rn_tap") && it.contains("error: x is 540.0") })
    }
}
