package dev.dockside.mcp

import dev.dockside.core.mcp.ToolParam
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpToolHintValue
import com.intellij.mcpserver.annotations.McpToolHints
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
        // The IDE lists all of them (its settings choose), so nothing is left for rn_more_tools to describe.
        val offered = DocksideTools.all.filter { it.name != "rn_more_tools" }
        assertEquals(offered.map { it.name }.sorted(), methods.keys.sorted())
        for (tool in offered) {
            val f = methods.getValue(tool.name)
            assertEquals(tool.name, tool.description, f.findAnnotation<McpDescription>()?.description)
            val hints = f.findAnnotation<McpToolHints>()
            fun value(b: Boolean?) = when (b) { true -> McpToolHintValue.TRUE; false -> McpToolHintValue.FALSE; null -> McpToolHintValue.UNSPECIFIED }
            assertEquals("${tool.name} readOnlyHint", value(tool.hints.readOnly), hints?.readOnlyHint)
            assertEquals("${tool.name} destructiveHint", value(tool.hints.destructive), hints?.destructiveHint)
            assertEquals("${tool.name} idempotentHint", value(tool.hints.idempotent), hints?.idempotentHint)
            assertEquals("${tool.name} openWorldHint", value(tool.hints.openWorld), hints?.openWorldHint)
            val params = f.parameters.filter { it.kind == KParameter.Kind.VALUE }
            assertEquals(tool.name, tool.params.map { it.name }, params.map { it.name })
            for ((p, kp) in tool.params.zip(params)) {
                assertEquals("${tool.name}.${p.name}", p.description, kp.findAnnotation<McpDescription>()?.description)
                assertEquals("${tool.name}.${p.name} optional", !p.required, kp.isOptional)
                val type = when (kp.type.classifier) {
                    String::class -> ToolParam.Type.STRING
                    Double::class -> ToolParam.Type.NUMBER
                    Int::class, Long::class -> ToolParam.Type.INTEGER
                    Boolean::class -> ToolParam.Type.BOOLEAN
                    else -> null
                }
                assertEquals("${tool.name}.${p.name} type", p.type, type)
            }
        }
    }
}
