package dev.dockside.mcp

import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The tools every host serves: WebStorm's own endpoint, its MCP toolset and the VS Code daemon. */
class DocksideToolsTest {
    @Test
    fun `arguments are read by type, with defaults, and missing ones are named`() {
        val tool = DocksideTools.find("rn_swipe")!!
        val args = ToolArgs(Json.parseToJsonElement("""{"fromX":0.5,"fromY":"0.8","toX":1,"toY":0}""") as JsonObject, tool.params)
        assertEquals(0.8, args.double("fromY"), 0.0)
        assertEquals(1.0, args.double("toX"), 0.0)
        assertEquals(300, args.int("durationMs"))
        val schema = tool.inputSchema()
        assertEquals("""["fromX","fromY","toX","toY"]""", schema["required"].toString())
        assertEquals(JsonPrimitive(300), (schema["properties"] as JsonObject)["durationMs"].let { (it as JsonObject)["default"] })
        try {
            ToolArgs(JsonObject(emptyMap()), tool.params).double("fromX")
            fail()
        } catch (e: ToolError) {
            assertTrue(e.message!!.contains("fromX"))
        }
    }

    @Test
    fun `every tool says what it may do, and the hints agree with each other`() {
        for (t in DocksideTools.all) {
            val h = t.hints
            assertTrue("${t.name} has no readOnly hint", h.readOnly != null)
            assertTrue("${t.name} has no openWorld hint", h.openWorld != null)
            if (h.readOnly == true) assertTrue("${t.name} is read-only, so not destructive", h.destructive != true)
            else assertTrue("${t.name} changes things, so it must say whether destructively", h.destructive != null)
        }
        assertEquals(listOf("rn_await_element", "rn_list_devices", "rn_press_key", "rn_screen", "rn_screenshot", "rn_select_device", "rn_swipe", "rn_tap", "rn_type_text"),
            DocksideTools.all.filter { it.hints.alwaysLoad }.map { it.name }.sorted())
        val tap = DocksideTools.find("rn_tap")!!.listing()
        assertEquals("""{"readOnlyHint":false,"destructiveHint":false,"openWorldHint":false}""", tap["annotations"].toString())
        assertEquals("""{"anthropic/alwaysLoad":true}""", tap["_meta"].toString())
        assertEquals(null, DocksideTools.find("rn_logs")!!.listing()["_meta"])
        assertTrue(DocksideTools.INSTRUCTIONS.length < 4096)
    }

    @Test
    fun `an unlisted tool is described by rn_more_tools and runs in a sequence, without a device`() {
        val ctx = testContext("unlisted")
        try {
            val more = runBlocking { DocksideTools.call(ctx, "rn_more_tools", JsonObject(emptyMap())).text }
            val unlisted = DocksideTools.all.filter { it.hints.unlisted }
            assertTrue(unlisted.isNotEmpty())
            for (t in unlisted) {
                assertTrue(t.name, more.contains("\n${t.name}: ${t.description}"))
                for (p in t.params) assertTrue("${t.name}.${p.name}", more.contains("\n  ${p.name} (${p.type.json}"))
                assertTrue("${t.name} is loaded up front and unlisted", !t.hints.alwaysLoad)
            }
            val steps = buildJsonObject { put("steps", "[{\"tool\":\"rn_app_size\",\"args\":{\"path\":\"/no/such.apk\"}}]") }
            try {
                runBlocking { DocksideTools.call(ctx, "rn_sequence", steps) }
                fail()
            } catch (e: ToolError) {
                assertEquals("1. rn_app_size failed: /no/such.apk does not exist.", e.message)
            }
        } finally {
            ctx.close()
        }
    }

    /**
     * `dockside-mcp` ships this list, to offer the tools while the IDE is closed. When a tool
     * changes, run the tests once with DOCKSIDE_UPDATE_SNAPSHOTS=1 to write it again.
     */
    @Test
    fun `the tool list shipped with @dockside-mcp is up to date`() {
        val expected = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("protocol", DocksideTools.PROTOCOL)
            put("instructions", DocksideTools.INSTRUCTIONS)
            putJsonArray("tools") {
                for (t in DocksideTools.all) if (!t.hints.unlisted) add(t.listing())
            }
        }) + "\n"
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "packages").isDirectory }
        val file = File(root, "packages/mcp/tools.json")
        if (System.getenv("DOCKSIDE_UPDATE_SNAPSHOTS") == "1") file.writeText(expected)
        assertEquals("packages/mcp/tools.json is out of date: run the tests with DOCKSIDE_UPDATE_SNAPSHOTS=1", expected, file.takeIf { it.exists() }?.readText())
    }
}
