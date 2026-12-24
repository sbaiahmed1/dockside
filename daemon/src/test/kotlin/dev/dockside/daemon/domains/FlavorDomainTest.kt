package dev.dockside.daemon.domains

import dev.dockside.daemon.TestPipe
import dev.dockside.daemon.DaemonHost
import dev.dockside.daemon.DaemonOptions
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.protocolJson
import dev.dockside.daemon.serve
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** `flavor.…` through the whole daemon, on an app whose package.json scripts set APP_ENV. */
class FlavorDomainTest {
    private val root: File = Files.createTempDirectory("app").toFile().also {
        File(it, "package.json").writeText(
            """{"name":"app","dependencies":{"react-native":"0.80.0","expo":"55.0.0"},
               "scripts":{"ios:int":"APP_ENV=int expo run:ios","ios:prd":"APP_ENV=prd expo run:ios"}}""",
        )
    }
    private val options = DaemonOptions(stdio = true, dataDir = Files.createTempDirectory("daemon-data").toFile())
    private val toDaemonPipe = TestPipe()
    private val fromDaemonPipe = TestPipe()
    private val toDaemon = toDaemonPipe.output
    private val fromDaemon = fromDaemonPipe.input
    private val client = MessageWriter(toDaemon)
    private val messages = LinkedBlockingQueue<JsonObject>()

    @Before
    fun start() {
        DaemonHost.configure(options)
        val input = toDaemonPipe.input
        val output = fromDaemonPipe.output
        thread(isDaemon = true) { serve(input, output, options) {} }
        thread(isDaemon = true) {
            val reader = MessageReader(fromDaemon)
            while (true) messages.put(protocolJson.parseToJsonElement(reader.read() ?: break).jsonObject)
        }
    }

    @After
    fun tearDown() {
        runCatching { toDaemon.close() }
    }

    private fun answer(id: Int): JsonObject {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val m = messages.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (m["id"]?.jsonPrimitive?.content == "$id") return m
            if (m["method"]?.jsonPrimitive?.content == "flavor/changed") events += m["params"]!!.jsonObject
        }
        error("no answer to $id")
    }

    private val events = mutableListOf<JsonObject>()

    private fun request(id: Int, method: String, params: String) =
        client.write("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""").let { answer(id) }

    private fun JsonObject.selected() = this["selected"]?.jsonPrimitive?.content

    @Test
    fun `lists the flavours, keeps the choice from hello, and selects another`() {
        request(1, "daemon.hello", """{"protocol":1,"client":{"name":"test"},"root":"${root.path}","settings":{"flavor":"prd"}}""")
        val listed = request(2, "flavor.list", """{"refresh":true}""")["result"]!!.jsonObject
        assertEquals("APP_ENV", listed["variable"]!!.jsonPrimitive.content)
        assertEquals(listOf("int", "prd"), listed["flavors"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.sorted())
        assertTrue(listed["sources"].toString(), "package.json" in listed["sources"].toString())
        assertEquals("prd", listed.selected())

        assertEquals("int", request(3, "flavor.select", """{"name":"int"}""")["result"]!!.jsonObject.selected())
        assertNotNull(request(4, "flavor.select", """{"name":"nope"}""")["error"])
        // The event is sent on its own, so it may come after an answer or two.
        val deadline = System.currentTimeMillis() + 20_000
        var id = 5
        do request(id++, "flavor.list", "{}") while (events.lastOrNull()?.selected() != "int" && System.currentTimeMillis() < deadline && run { Thread.sleep(20); true })
        assertEquals("int", events.last().selected())
    }

    @Test
    fun `an app without flavours lists none`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.80.0"}}""")
        request(1, "daemon.hello", """{"protocol":1,"client":{"name":"test"},"root":"${root.path}","settings":{}}""")
        val listed = request(2, "flavor.list", """{"refresh":true}""")["result"]!!.jsonObject
        assertEquals(0, listed["flavors"]!!.jsonArray.size)
        assertEquals(null, listed.selected())
    }
}
