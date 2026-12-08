package dev.dockside.daemon.events

import dev.dockside.daemon.protocol.LogLevel
import dev.dockside.daemon.protocol.LogLine
import dev.dockside.daemon.protocol.LogProtocol
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.protocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class EventHubTest {
    private val out = ByteArrayOutputStream()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hub = EventHub(RpcConnection(MessageReader(ByteArrayInputStream(ByteArray(0))), MessageWriter(out), scope))

    @After
    fun tearDown() = scope.cancel()

    private fun messages(): List<kotlinx.serialization.json.JsonObject> {
        val reader = MessageReader(ByteArrayInputStream(synchronized(out) { out.toByteArray() }))
        return generateSequence { reader.read() }.map { protocolJson.parseToJsonElement(it).jsonObject }.toList()
    }

    private fun line(i: Int) = LogLine(LogLevel.LOG, "line $i", null, emptyList(), i.toLong())

    @Test
    fun `ten thousand lines in a second arrive in about ten messages, in order`() {
        val send = hub.batch(scope, LogProtocol.entries)
        hub.subscribe(listOf("log/entries"))
        val start = System.nanoTime()
        for (i in 0 until 10_000) {
            send(line(i))
            if (i % 1000 == 999) Thread.sleep(100)
        }
        Thread.sleep(300)
        val batches = messages().filter { it["method"]!!.jsonPrimitive.content == "log/entries" }
        val texts = batches.flatMap { b -> b["params"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content } }
        assertEquals((0 until 10_000).map { "line $it" }, texts)
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue("${batches.size} messages in %.1f s".format(seconds), batches.size <= seconds * 10 + 2)
    }

    @Test
    fun `nothing is sent for a gated event nobody subscribed to`() {
        val send = hub.batch(scope, LogProtocol.entries)
        repeat(100) { send(line(it)) }
        hub.send(LogProtocol.entries, listOf(line(0)))
        Thread.sleep(300)
        assertEquals(emptyList<Any>(), messages())

        hub.subscribe(listOf("log/entries"))
        send(line(1))
        Thread.sleep(300)
        // Lines still pending when the client unsubscribes are dropped with the later ones.
        hub.unsubscribe(listOf("log/entries"))
        send(line(2))
        Thread.sleep(300)
        assertEquals(1, messages().size)
    }
}
