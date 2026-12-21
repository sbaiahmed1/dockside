package dev.dockside.network

import dev.dockside.core.testContext
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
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

    /** Metro's `/symbolicate`: maps every frame to src/api/users.ts, counting the requests; [hold] keeps them waiting. */
    private class FakeMetro : AutoCloseable {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val hold = java.util.concurrent.CountDownLatch(1)
        private val workers = java.util.concurrent.Executors.newCachedThreadPool()
        private val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = workers
            createContext("/symbolicate") { x ->
                asked.incrementAndGet()
                hold.await()
                val body = """{"stack":[{"methodName":"loadUsers","file":"/work/app/src/api/users.ts","lineNumber":42,"column":10}]}""".toByteArray()
                x.sendResponseHeaders(200, body.size.toLong())
                x.responseBody.use { it.write(body) }
            }
            start()
        }
        val symbolicator = dev.dockside.cdp.Symbolicator(server.address.port)
        override fun close() { hold.countDown(); server.stop(0); workers.shutdownNow() }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) org.junit.Assert.fail("timed out: $what")
            Thread.sleep(10)
        }
    }

    private val bundleFrame = """{"functionName":"a","url":"http://127.0.0.1:8081/index.bundle","lineNumber":99,"columnNumber":3}"""

    @Test
    fun `a burst from one place asks Metro once`() = FakeMetro().use { metro ->
        NetworkService.getInstance(ctx).symbolicator = { metro.symbolicator }
        val all = (1..5).map { request("burst-$it", bundleFrame) }
        waitFor("Metro is asked") { metro.asked.get() > 0 }
        metro.hold.countDown()
        waitFor("every stack is mapped") { all.all { it.initiatorInProject != null } }
        assertEquals(1, metro.asked.get())
    }

    @Test
    fun `redirects do not push another request's stack out of the queue`() = FakeMetro().use { metro ->
        NetworkService.getInstance(ctx).symbolicator = { metro.symbolicator }
        val first = request("first", bundleFrame)
        waitFor("Metro is asked") { metro.asked.get() > 0 }
        // Waiting behind the first, then more hops of one other request than the list holds.
        val waiting = request("waiting", bundleFrame)
        repeat(NetworkService.MAX_REQUESTS + 5) { request("hops", bundleFrame) }
        val lastHop = NetworkService.getInstance(ctx).all().single { it.id == "hops" }
        metro.hold.countDown()
        waitFor("each listed request is mapped") { listOf(first, waiting, lastHop).all { it.initiatorInProject != null } }
    }

    @Test
    fun `a stack mapped after the list was cleared does not bring its request back`() = FakeMetro().use { metro ->
        val service = NetworkService.getInstance(ctx)
        service.symbolicator = { metro.symbolicator }
        val cleared = request("gone", bundleFrame)
        waitFor("Metro is asked") { metro.asked.get() > 0 }
        val shown = java.util.concurrent.CopyOnWriteArrayList<NetworkRequest?>()
        val collecting = ctx.scope.launch(start = CoroutineStart.UNDISPATCHED) { service.changes.collect { shown += it } }
        service.clear()
        val next = request("next", """{"functionName":"b","url":"http://127.0.0.1:8081/index.bundle","lineNumber":7,"columnNumber":1}""")
        metro.hold.countDown()
        // The queue is in order: once the later request is mapped, the cleared one was dealt with.
        waitFor("the later request is mapped") { next.initiatorInProject != null && shown.count { it === next } >= 2 }
        collecting.cancel()
        assertEquals(emptyList<Any>(), shown.filter { it === cleared })
        assertNull(cleared.initiatorInProject)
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
