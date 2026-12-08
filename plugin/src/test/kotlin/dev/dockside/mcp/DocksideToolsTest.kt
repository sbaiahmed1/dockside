package dev.dockside.mcp

import dev.dockside.core.mcp.ToolArgs
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.mcp.ToolParam
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import dev.dockside.ide.mcp.DocksideMcpToolset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import java.io.File
import kotlin.reflect.KParameter
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.findAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DocksideToolsTest {
    @Test
    fun `the IDE's MCP toolset offers the same tools, descriptions and parameters`() {
        val methods = DocksideMcpToolset::class.declaredMemberFunctions.mapNotNull { f -> f.findAnnotation<McpTool>()?.let { it.name to f } }.toMap()
        assertEquals(DocksideTools.all.map { it.name }.sorted(), methods.keys.sorted())
        for (tool in DocksideTools.all) {
            val f = methods.getValue(tool.name)
            assertEquals(tool.name, tool.description, f.findAnnotation<McpDescription>()?.description)
            val params = f.parameters.filter { it.kind == KParameter.Kind.VALUE }
            assertEquals(tool.name, tool.params.map { it.name }, params.map { it.name })
            for ((p, kp) in tool.params.zip(params)) {
                assertEquals("${tool.name}.${p.name}", p.description, kp.findAnnotation<McpDescription>()?.description)
                assertEquals("${tool.name}.${p.name} optional", !p.required, kp.isOptional)
                val type = when (kp.type.classifier) {
                    String::class -> ToolParam.Type.STRING
                    Double::class -> ToolParam.Type.NUMBER
                    Int::class -> ToolParam.Type.INTEGER
                    Boolean::class -> ToolParam.Type.BOOLEAN
                    else -> null
                }
                assertEquals("${tool.name}.${p.name} type", p.type, type)
            }
        }
    }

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
