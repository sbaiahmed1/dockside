package dev.dockside.mcp

import dev.dockside.core.mcp.McpCallLog
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import dev.dockside.logs.NativeLogService
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ToolEdgesTest {
    private fun call(tool: String, args: String, project: String = "edges") = testContext(project).let { ctx ->
        try {
            runBlocking { DocksideTools.call(ctx, tool, Json.parseToJsonElement(args).jsonObject) }
        } finally {
            ctx.close()
        }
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
        val ctx = testContext("native-cursor")
        try {
            cursors(NativeLogService.getInstance(ctx))
        } finally {
            ctx.close()
        }
    }

    private fun cursors(service: NativeLogService) {
        val start = service.start
        assertEquals("no line, no cursor", 0, service.linesAfter(0).last)
        service.keepForTest("one\ntwo\nthree\n")
        service.linesAfter(0).let { assertEquals(listOf("one", "two", "three"), it.lines); assertEquals(start + 3, it.last); assertEquals(0, it.missed) }
        service.keepForTest("four\nfi")
        service.linesAfter(start + 3).let { assertEquals(listOf("four"), it.lines); assertEquals(start + 4, it.last) }
        service.keepForTest("ve\n")
        assertEquals(listOf("five"), service.linesAfter(start + 4).lines)
        service.linesAfter(start + 5).let { assertEquals(emptyList<String>(), it.lines); assertTrue(!it.restarted) }
        // Cursors from before the IDE restarted, however many lines there were: everything since, not "nothing new".
        for (old in listOf(3L, start - 60_000 + 3, start + 9_999)) {
            service.linesAfter(old).let { assertEquals("$old", 5, it.lines.size); assertTrue("$old", it.restarted); assertEquals(0, it.missed) }
        }
        // Lines that went before they were read are counted, not silently skipped.
        service.keepForTest((1..NativeLogService.MAX_LINES).joinToString("") { "x$it\n" })
        service.linesAfter(start + 5).let { assertEquals(NativeLogService.MAX_LINES, it.lines.size); assertEquals(0, it.missed) }
        service.linesAfter(start + 3).let { assertEquals("x1", it.lines.first()); assertEquals(2, it.missed) }
        // The first read says so too: the 5 lines before these are gone.
        assertEquals(5, service.linesAfter(0).missed)
    }

    @Test
    fun `the call log keeps typed text and stored values out`() {
        val redacted = McpCallLog.redact(Json.parseToJsonElement(
            """{"text":"hunter2","key":"token","value":"abc","steps":"[{\"tool\":\"rn_type_text\",\"args\":{\"text\":\"secret\"}}]","x":0.5}"""))
        assertEquals("""{"text":"<7 chars>","key":"token","value":"<3 chars>","steps":"[{\"tool\":\"rn_type_text\",\"args\":{\"text\":\"<6 chars>\"}}]","x":0.5}""", redacted.toString())
        val long = McpCallLog.redact(Json.parseToJsonElement("""{"expression":"${"a".repeat(500)}"}""")) as JsonObject
        assertEquals(McpCallLog.MAX_VALUE, long["expression"].toString().length - 2)
        // Whatever the type under a hidden name: a tool reads 123456 as the text "123456".
        assertEquals("""{"text":"<6 chars>","value":"<13 chars>"}""",
            McpCallLog.redact(Json.parseToJsonElement("""{"text":123456,"value":{"pin":[1,2]}}""")).toString())
        // JSON in a string is cut too, and broken JSON is not written as it is.
        val rules = McpCallLog.redact(Json.parseToJsonElement("""{"rules":"[${"1,".repeat(300)}1]"}""")) as JsonObject
        assertEquals(McpCallLog.MAX_VALUE, (rules["rules"] as JsonPrimitive).content.length)
        assertEquals("""{"steps":"<28 chars, not valid JSON>"}""", McpCallLog.redact(Json.parseToJsonElement("""{"steps":"{\"t\\u0065xt\":\"hunter2\",\"a\":1"}""")).toString())
        assertEquals("""{"steps":"<18 chars, not valid JSON>"}""", McpCallLog.redact(Json.parseToJsonElement("""{"steps":"[{\"text\":\"hunter2\""}""")).toString())
    }

    @Test
    fun `the call log leaves out an error that may quote a hidden value`() {
        val file = java.io.File(Files.createTempDirectory("calls").toFile(), McpCallLog.FILE_NAME)
        val log = McpCallLog(file)
        log.write("my\napp", "rn_device_settings", Json.parseToJsonElement("""{"setting":"permission","value":"private:grant"}""").jsonObject, 3, "Unknown permission private.")
        log.write("app", "rn_sequence", Json.parseToJsonElement("""{"steps":"[{\"tool\":\"rn_type_text\",\"args\":{\"text\":\"hunter2\"}}]"}""").jsonObject, 3, "1. rn_type_text failed: hunter2")
        log.write("app", "rn_sequence", Json.parseToJsonElement("""{"steps":"[{\"t\\u0065xt\":\"hunter2\",]"}""").jsonObject, 3, "bad JSON near hunter2")
        val lines = file.readLines()
        assertEquals(lines.toString(), 3, lines.size)
        assertTrue(lines[2], "hunter2" !in lines[2])
        assertTrue(lines[0], lines[0].contains("[my app] rn_device_settings 3ms error: (message left out") && "private" !in lines[0])
        assertTrue(lines[1], "hunter2" !in lines[1])
    }

    @Test
    fun `the call log keeps its newer half when it cannot roll over`() {
        val dir = Files.createTempDirectory("calls").toFile()
        val file = java.io.File(dir, McpCallLog.FILE_NAME)
        // A folder with something in it, where the old log should go: neither deleted nor replaced.
        java.io.File(dir, McpCallLog.FILE_NAME + ".1/kept").mkdirs()
        val log = McpCallLog(file, maxBytes = 300)
        repeat(20) { log.write("app", "rn_logs", JsonObject(emptyMap()), it.toLong(), null) }
        assertTrue("${file.length()}", file.length() <= 300)
        val lines = file.readLines()
        assertTrue(lines.last(), lines.last().endsWith("rn_logs 19ms ok {}"))
        assertTrue(lines.toString(), lines.all { "[app] rn_logs" in it })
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
        for (name in listOf(McpCallLog.FILE_NAME, McpCallLog.FILE_NAME + ".1")) assertTrue(name, java.io.File(dir, name).length() in 1..300)
    }

    @Test
    fun `one call with very large arguments does not outgrow the call log`() {
        val file = java.io.File(Files.createTempDirectory("calls").toFile(), McpCallLog.FILE_NAME)
        val log = McpCallLog(file, maxBytes = 10_000)
        val list = Json.parseToJsonElement("""{"ids":[${(1..50_000).joinToString(",")}]}""").jsonObject
        repeat(3) { log.write("app", "rn_logs", list, 1, null) }
        assertTrue("${file.length()}", file.length() in 1..10_000)
        assertTrue(java.io.File(file.path + ".1").length() in 1..10_000)
        assertTrue(file.readLines().all { it.contains("rn_logs 1ms ok {\"ids\":[1,2,") && it.endsWith(" chars)") })
    }

    @Test
    fun `every tool call is written to the call log, failed ones too`() {
        val file = DocksideTools.callLog.let { java.io.File(dev.dockside.core.host.Dockside.host.logDir, McpCallLog.FILE_NAME) }
        // Found by a name of its own, so it does not matter whether the shared file rolls over meanwhile.
        val name = "edges-${java.util.UUID.randomUUID()}"
        for (args in listOf("""{"x":540,"y":0.5}""", """{"x":0.5}""")) {
            runCatching { call("rn_tap", args, name) }.exceptionOrNull().let { assertTrue("$it", it is ToolError) }
        }
        val added = file.readLines().filter { "[$name]" in it }
        assertEquals(added.toString(), 2, added.size)
        assertTrue(added[0], added[0].contains("rn_tap") && added[0].contains("error: x is 540.0"))
        // Refused before the tool ran, and logged all the same.
        assertTrue(added[1], added[1].contains("error: Missing argument y."))
    }
}
