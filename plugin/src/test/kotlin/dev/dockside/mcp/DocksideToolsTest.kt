package dev.dockside.mcp

import dev.dockside.core.mcp.ToolParam
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import dev.dockside.ide.mcp.DocksideMcpToolset
import kotlin.reflect.KParameter
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.findAnnotation
import org.junit.Assert.assertEquals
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
}
