package dev.dockside.mcp

import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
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

    /**
     * `dockside-mcp` ships this list, to offer the tools while the IDE is closed. When a tool
     * changes, run the tests once with DOCKSIDE_UPDATE_SNAPSHOTS=1 to write it again.
     */
    @Test
    fun `the tool list shipped with @dockside-mcp is up to date`() {
        val expected = Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("protocol", DocksideTools.PROTOCOL)
            putJsonArray("tools") {
                for (t in DocksideTools.all) addJsonObject {
                    put("name", t.name)
                    put("description", t.description)
                    put("inputSchema", t.inputSchema())
                }
            }
        }) + "\n"
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "packages").isDirectory }
        val file = File(root, "packages/mcp/tools.json")
        if (System.getenv("DOCKSIDE_UPDATE_SNAPSHOTS") == "1") file.writeText(expected)
        assertEquals("packages/mcp/tools.json is out of date: run the tests with DOCKSIDE_UPDATE_SNAPSHOTS=1", expected, file.takeIf { it.exists() }?.readText())
    }
}
