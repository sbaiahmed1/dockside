package dev.dockside.components

import dev.dockside.cdp.CdpClient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComponentParsingTest {
    @Test
    fun `reads typed values as JSON, or as text for strings`() {
        assertEquals(JsonPrimitive(5), ComponentTreeService.parseInput("5", "number"))
        assertEquals(JsonPrimitive(true), ComponentTreeService.parseInput(" true ", "boolean"))
        assertEquals(CdpClient.json.parseToJsonElement("""{"a":1}"""), ComponentTreeService.parseInput("""{"a":1}""", "number"))
        // A string stays a string unless what is typed is clearly another literal.
        assertEquals(JsonPrimitive("hello world"), ComponentTreeService.parseInput("hello world", "string"))
        assertEquals(JsonPrimitive("quoted"), ComponentTreeService.parseInput("\"quoted\"", "string"))
        assertEquals(JsonPrimitive(42), ComponentTreeService.parseInput("42", "string"))
        // Not JSON, and the value was not a string: rejected.
        assertNull(ComponentTreeService.parseInput("not json", "number"))
    }

    @Test
    fun `parses the component tree`() {
        val raw = CdpClient.json.parseToJsonElement(
            """{"roots":[{"id":1,"name":"App","host":false,"children":[{"id":2,"name":"Row","key":"a","host":false,"children":[]}]}],"truncated":false}""",
        ).jsonObject
        val tree = ComponentTreeService.parseTree(raw)
        assertEquals(ComponentNode(1, "App", null, false, listOf(ComponentNode(2, "Row", "a", false, emptyList()))), tree.roots.single())
    }
}
