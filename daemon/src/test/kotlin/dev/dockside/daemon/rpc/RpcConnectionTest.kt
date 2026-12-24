package dev.dockside.daemon.rpc

import dev.dockside.daemon.TestPipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RpcConnectionTest {
    @Serializable
    data class Sum(val a: Int, val b: Int)

    private val add = Method("test.add", Sum.serializer(), INT)
    private val ask = Method("editor.ask", STRING, STRING)

    private val toDaemonPipe = TestPipe()
    private val fromDaemonPipe = TestPipe()
    private val toDaemon = toDaemonPipe.output
    private val fromDaemon = fromDaemonPipe.input
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connection = RpcConnection(
        MessageReader(toDaemonPipe.input),
        MessageWriter(fromDaemonPipe.output),
        scope,
    )
    private val client = MessageWriter(toDaemon)
    private val replies = MessageReader(fromDaemon)
    private val ended = CountDownLatch(1)
    private val keys = java.util.Collections.synchronizedList(ArrayList<Int>())
    /** Held by the `after` of test.start until a test releases it. */
    private val afterGate = CountDownLatch(1)

    init {
        connection.handle(add) { it.a + it.b }
        connection.handle(Method("test.forever", EMPTY, EMPTY)) { awaitCancellation() }
        connection.handle(Method("test.start", EMPTY, EMPTY), after = { afterGate.await(10, TimeUnit.SECONDS) }) { Empty }
        connection.handle(Method("test.startFails", EMPTY, EMPTY), after = { }) { throw RpcException(RpcErrors.INTERNAL_ERROR, "no") }
        connection.handle(Method("test.key", INT, EMPTY), inOrder = true) { keys += it; Empty }
        thread(isDaemon = true) { connection.run(); ended.countDown() }
    }

    @After
    fun tearDown() {
        runCatching { toDaemon.close() }
        scope.cancel()
    }

    private fun next(): JsonObject = protocolJson.parseToJsonElement(replies.read()!!).jsonObject
    private fun errorCode(message: JsonObject) = message["error"]!!.jsonObject["code"]!!.jsonPrimitive.int

    @Test
    fun `a request is answered with its result`() {
        client.write("""{"jsonrpc":"2.0","id":1,"method":"test.add","params":{"a":2,"b":3}}""")
        val reply = next()
        assertEquals(1, reply["id"]!!.jsonPrimitive.int)
        assertEquals(5, reply["result"]!!.jsonPrimitive.int)
    }

    @Test
    fun `an unknown method, bad parameters and malformed JSON get their errors and the connection goes on`() {
        client.write("""{"jsonrpc":"2.0","id":1,"method":"test.nothing"}""")
        assertEquals(RpcErrors.METHOD_NOT_FOUND, errorCode(next()))
        client.write("""{"jsonrpc":"2.0","id":2,"method":"test.add","params":{"a":"two"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, errorCode(next()))
        client.write("""{"jsonrpc":"2.0","id":3,"method":""")
        next().let { assertEquals(RpcErrors.PARSE_ERROR, errorCode(it)); assertEquals("null", it["id"].toString()) }
        client.write("""{"jsonrpc":"2.0","id":4}""")
        assertEquals(RpcErrors.INVALID_REQUEST, errorCode(next()))
        client.write("""{"jsonrpc":"2.0","id":5,"method":"test.add","params":{"a":1,"b":1}}""")
        assertEquals(2, next()["result"]!!.jsonPrimitive.int)
    }

    @Test
    fun `keys arrive in the order they were typed`() {
        val typed = (1..500).toList()
        typed.forEach { client.write("""{"jsonrpc":"2.0","id":$it,"method":"test.key","params":$it}""") }
        repeat(typed.size) { next() }
        assertEquals(typed, keys.toList())
    }

    @Test
    fun `a request sent after one with an after step waits until that step has run`() {
        client.write("""{"jsonrpc":"2.0","id":1,"method":"test.start"}""")
        client.write("""{"jsonrpc":"2.0","id":2,"method":"test.add","params":{"a":1,"b":2}}""")
        assertEquals(1, next()["id"]!!.jsonPrimitive.int)
        val later = java.util.concurrent.LinkedBlockingQueue<JsonObject>()
        thread(isDaemon = true) { later.put(next()) }
        assertNull("answered while the after step still ran", later.poll(300, TimeUnit.MILLISECONDS))
        afterGate.countDown()
        val reply = later.poll(5, TimeUnit.SECONDS)!!
        assertEquals(2, reply["id"]!!.jsonPrimitive.int)
        assertEquals(3, reply["result"]!!.jsonPrimitive.int)
    }

    @Test
    fun `keys sent during an after step keep their order, also when one is cancelled`() {
        val typed = (2..200).toList()
        client.write("""{"jsonrpc":"2.0","id":1,"method":"test.start"}""")
        for (id in typed) client.write("""{"jsonrpc":"2.0","id":$id,"method":"test.key","params":$id}""")
        // The first one waits for the step, and those after it for the first one.
        client.write("""{"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":100}}""")
        // Answered by the reading thread itself, so the cancellation is read by then.
        client.write("""{"jsonrpc":"2.0","id":0,"method":"test.nothing"}""")
        while (next()["id"]!!.jsonPrimitive.int != 0) Unit
        thread(isDaemon = true) { while (runCatching { replies.read() }.getOrNull() != null) Unit }
        afterGate.countDown()
        // More arrive while the first ones are let go.
        val later = (201..400).toList()
        for (id in later) client.write("""{"jsonrpc":"2.0","id":$id,"method":"test.key","params":$id}""")
        val end = System.nanoTime() + 5_000_000_000
        while (keys.size < typed.size - 1 + later.size && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(typed - 100 + later, keys.toList())
    }

    @Test
    fun `a request with an after step that fails does not hold back the next one`() {
        client.write("""{"jsonrpc":"2.0","id":1,"method":"test.startFails"}""")
        client.write("""{"jsonrpc":"2.0","id":2,"method":"test.add","params":{"a":2,"b":2}}""")
        assertEquals(RpcErrors.INTERNAL_ERROR, errorCode(next()))
        assertEquals(4, next()["result"]!!.jsonPrimitive.int)
    }

    @Test
    fun `a cancelled request is answered as cancelled`() {
        client.write("""{"jsonrpc":"2.0","id":7,"method":"test.forever"}""")
        Thread.sleep(100)
        client.write("""{"jsonrpc":"2.0","method":"${'$'}/cancelRequest","params":{"id":7}}""")
        val reply = next()
        assertEquals(7, reply["id"]!!.jsonPrimitive.int)
        assertEquals(RpcErrors.REQUEST_CANCELLED, errorCode(reply))
    }

    @Test
    fun `the daemon asks the client and gets its answer or its error`() = runBlocking {
        val asked = async(Dispatchers.Default) { connection.request(ask, "unsaved?") }
        val request = next()
        assertEquals("editor.ask", request["method"]!!.jsonPrimitive.content)
        val id = request["id"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":"$id","result":"none"}""")
        assertEquals("none", withTimeout(5000) { asked.await() })

        val refused = async(Dispatchers.Default) { runCatching { connection.request(ask, "again") }.exceptionOrNull() }
        val second = next()["id"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":"$second","error":{"code":-32003,"message":"no editor"}}""")
        val error = withTimeout(5000) { refused.await() } as RpcException
        assertEquals(RpcErrors.NOT_AVAILABLE, error.code)
        assertEquals("no editor", error.message)
    }

    @Test
    fun `a broken frame ends the connection after a parse error`() {
        toDaemon.write("Content-Length: nope\r\n\r\n{}".toByteArray())
        toDaemon.flush()
        assertEquals(RpcErrors.PARSE_ERROR, errorCode(next()))
        assertTrue("run() returned", ended.await(5, TimeUnit.SECONDS))
        assertTrue(connection.closed)
    }

    @Test
    fun `the end of the stream ends the connection and fails waiting requests`() = runBlocking {
        val asked = async(Dispatchers.Default) { runCatching { connection.request(ask, "?") }.exceptionOrNull() }
        next()
        toDaemon.close()
        assertTrue("run() returned", ended.await(5, TimeUnit.SECONDS))
        assertTrue(withTimeout(5000) { asked.await() } is java.io.IOException)
    }

    @Test
    fun `messages are framed with their byte length`() {
        val out = java.io.ByteArrayOutputStream()
        MessageWriter(out).write("""{"text":"héllo"}""")
        val framed = out.toString(Charsets.UTF_8)
        assertTrue(framed, framed.startsWith("Content-Length: 17\r\n\r\n"))
        val reader = MessageReader(java.io.ByteArrayInputStream(out.toByteArray()))
        assertEquals("""{"text":"héllo"}""", reader.read())
        assertNull(reader.read())
        assertFalse(connection.closed)
    }
}

private val INT = Int.serializer()
