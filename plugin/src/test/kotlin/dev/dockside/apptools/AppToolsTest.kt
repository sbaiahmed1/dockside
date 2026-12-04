package dev.dockside.apptools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppToolsTest {
    @Test
    fun `the app's list becomes commands with typed arguments, and panels`() {
        val raw = Json.parseToJsonElement(
            """{"commands":[{"name":"Log in","description":"As a test user","callSite":null,
                "args":[{"name":"email","type":"string","default":"a@b.c","choices":["a@b.c","x@y.z"]},{"name":"count","type":"number","default":3},{"name":"odd","type":"date"}]}],
               "panels":[{"name":"Cart","description":"","callSite":null}]}""",
        ) as JsonObject
        val (commands, panels) = AppToolsService.parse(raw)
        val login = commands.single()
        assertEquals("As a test user", login.description)
        assertEquals(listOf("email", "count", "odd"), login.args.map { it.name })
        assertEquals(listOf("a@b.c", "x@y.z"), login.args[0].choices)
        assertEquals(JsonPrimitive(3), login.args[1].default)
        // A type the form has no field for is edited as text.
        assertEquals("string", login.args[2].type)
        assertEquals("Cart", panels.single().name)
    }

    @Test
    fun `an answer is its value or its error`() {
        val ok = AppToolsService.answer("""{"ok":true,"result":{"user":"a@b.c"}}""", "result")
        assertTrue(ok.ok)
        assertEquals("""{"user":"a@b.c"}""", ok.value.toString())
        // A command that returns nothing still worked.
        assertTrue(AppToolsService.answer("""{"ok":true}""", "result").ok)
        assertEquals("No such user", AppToolsService.answer("""{"ok":false,"error":"No such user"}""", "result").error)
        assertEquals(false, AppToolsService.answer("not json", "result").ok)
    }

    @Test
    fun `form text becomes the argument's type`() {
        fun arg(type: String) = AppArg("a", type, null, "", emptyList())
        assertEquals(JsonPrimitive(3L), AppToolsService.value(arg("number"), " 3 "))
        assertEquals(JsonPrimitive(4.5), AppToolsService.value(arg("number"), "4.5"))
        assertNull(AppToolsService.value(arg("number"), "three"))
        assertEquals(JsonPrimitive(true), AppToolsService.value(arg("boolean"), "TRUE"))
        assertNull(AppToolsService.value(arg("boolean"), "yes"))
        assertEquals(JsonPrimitive("3"), AppToolsService.value(arg("string"), "3"))
    }
}
