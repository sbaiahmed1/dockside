package dev.dockside.network

import dev.dockside.core.testContext
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The JavaScript stack that made a request, as the app's runtime reports it (a CDP initiator). */
class NetworkInitiatorTest {
    private val ctx = testContext("NetworkInitiatorTest")

    @After
    fun closeContext() = ctx.close()

    private fun request(id: String, frames: String) = NetworkService.getInstance(ctx).run {
        handle("Network.requestWillBeSent", Json.parseToJsonElement("""
            {"requestId":"$id","type":"Fetch","request":{"url":"https://api.example.com/users","method":"GET"},
             "initiator":{"type":"script","stack":{"callFrames":[$frames]}}}""").jsonObject, fromCdp = false)
        all().single { it.id == id }
    }

    @Test
    fun `keeps the stack and finds the project's own frame`() {
        val r = request("a", """
            {"functionName":"fetchJson","url":"/work/app/node_modules/ky/index.js","lineNumber":9,"columnNumber":2},
            {"functionName":"loadUsers","url":"/work/app/src/api/users.ts","lineNumber":41,"columnNumber":10},
            {"functionName":"UsersScreen","url":"/work/app/src/screens/Users.tsx","lineNumber":11,"columnNumber":4}""")
        assertEquals(3, r.initiator.size)
        assertEquals("loadUsers", r.initiatorInProject!!.functionName)
        assertEquals(42, r.initiatorInProject!!.line)
        assertEquals("src/api/users.ts:42", r.initiatorShort(File("/work/app")))
        assertEquals("users.ts:42", r.initiatorShort())
        assertEquals("  at loadUsers (src/api/users.ts:42:10)\n  at UsersScreen (src/screens/Users.tsx:12:4)", r.initiatorText(File("/work/app")))
    }

    @Test
    fun `says when no frame is in the project`() {
        val r = request("b", """{"functionName":"","url":"http://127.0.0.1:8081/index.bundle?platform=ios","lineNumber":99,"columnNumber":3}""")
        assertNull(r.initiatorInProject)
        assertNull(r.initiatorShort())
        assertEquals("  at <anonymous> (http://127.0.0.1:8081/index.bundle?platform=ios:100:3)\n  (no frame in the project's source: not mapped yet, or made by a library)", r.initiatorText())
    }

    @Test
    fun `a request without an initiator has none`() {
        val r = NetworkService.getInstance(ctx).run {
            handle("Network.requestWillBeSent", Json.parseToJsonElement("""{"requestId":"c","request":{"url":"https://x","method":"GET"}}""").jsonObject, fromCdp = false)
            all().single { it.id == "c" }
        }
        assertEquals(emptyList<Any>(), r.initiator)
        assertNull(r.initiatorText())
    }
}
