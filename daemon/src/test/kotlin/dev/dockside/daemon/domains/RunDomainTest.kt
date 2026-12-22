package dev.dockside.daemon.domains

import dev.dockside.core.process.ManagedProcess
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.ProcessKind
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.daemon.rpc.protocolJson
import dev.dockside.project.MetroState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RunDomainTest {
    private val out = ByteArrayOutputStream()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hub = EventHub(RpcConnection(MessageReader(ByteArrayInputStream(ByteArray(0))), MessageWriter(out), scope))
    private val domain = RunDomain { error("no project in this test") }

    @After
    fun tearDown() = scope.cancel()

    private fun messages(): List<JsonObject> {
        val reader = MessageReader(ByteArrayInputStream(synchronized(out) { out.toByteArray() }))
        return generateSequence { reader.read() }.map { protocolJson.parseToJsonElement(it).jsonObject }.toList()
    }

    private fun JsonObject.method() = this["method"]!!.jsonPrimitive.content
    private fun JsonObject.param(name: String) = this["params"]!!.jsonObject[name]?.jsonPrimitive?.content

    private fun waitFor(method: String) = waitUntil(method) { messages().any { it.method() == method } }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            assertTrue("no $what after 30 s", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
        }
    }

    private fun sh(script: String) = ManagedProcess(listOf("sh", "-c", script))

    @Test
    fun `a process shown after it started still sends all of its output, between started and exited`() {
        hub.subscribe(listOf("process/output"))
        val flow = MutableStateFlow<ManagedProcess?>(null)
        domain.follow(scope, hub, flow, ProcessKind.BUILD) { "/logs/build.log" }
        // Started before the flow shows it, as AppRunner does.
        val process = sh("i=1; while [ \$i -le 2000 ]; do echo \$i; i=\$((i+1)); done; echo oops >&2; exit 3").start()
        Thread.sleep(50)
        flow.value = process
        waitFor("process/exited")

        val all = messages()
        assertEquals("process/started", all.first().method())
        assertEquals("build-1", all.first().param("id"))
        assertEquals("/logs/build.log", all.first().param("logFile"))
        assertEquals("process/exited", all.last().method())
        assertEquals("3", all.last().param("exitCode"))
        val output = all.filter { it.method() == "process/output" }
        // What it wrote before the flow showed it comes as one stdout piece (the tail does not keep the streams apart).
        val text = output.filter { it.param("stream") != "system" }.joinToString("") { it.param("text")!! }
        // Every line, in order, and the stderr line once. Where the stderr line lands depends on how far the process
        // got before it was shown: written after that, stdout and stderr are read apart and either may come first.
        assertEquals(1, Regex("oops\n").findAll(text).count())
        assertEquals((1..2000).joinToString("") { "$it\n" }, text.replace("oops\n", ""))
    }

    @Test
    fun `output that comes in a burst goes out in few messages`() {
        hub.subscribe(listOf("process/output"))
        val flow = MutableStateFlow<ManagedProcess?>(null)
        domain.follow(scope, hub, flow, ProcessKind.BUILD) { "/logs/build.log" }
        // seq writes its lines in blocks. A shell loop writes them one by one, and a busy machine then sends each on its own.
        val process = sh("seq 1 2000")
        flow.value = process
        waitFor("process/started")
        process.start()
        waitFor("process/exited")
        val output = messages().filter { it.method() == "process/output" && it.param("stream") != "system" }
        assertEquals((1..2000).joinToString("") { "$it\n" }, output.joinToString("") { it.param("text")!! })
        assertTrue("${output.size} messages for 2000 lines", output.size < 200)
    }

    @Test
    fun `a process shown while it tells its listeners that it ended still sends its exit`() {
        val flow = MutableStateFlow<ManagedProcess?>(null)
        domain.follow(scope, hub, flow, ProcessKind.BUILD) { "/logs/build.log" }
        val process = sh("exit 4")
        process.addListener(object : ManagedProcess.Listener {
            override fun onExit(exitCode: Int) {
                // Shown now, it is too late for its listeners, and the process does not count as ended yet.
                flow.value = process
                waitFor("process/started")
            }
        })
        process.start()
        waitFor("process/exited")
        assertEquals(listOf("process/started", "process/exited"), messages().map { it.method() })
        assertEquals("4", messages().last().param("exitCode"))
    }

    @Test
    fun `output keeps its stream when the process is followed from its start`() {
        hub.subscribe(listOf("process/output"))
        val flow = MutableStateFlow<ManagedProcess?>(null)
        domain.follow(scope, hub, flow, ProcessKind.BUILD) { "/logs/build.log" }
        val process = sh("echo out; echo err >&2")
        flow.value = process
        waitFor("process/started")
        process.start()
        waitFor("process/exited")
        val output = messages().filter { it.method() == "process/output" && it.param("stream") != "system" }
        // Read apart, so either may come first.
        assertEquals(setOf("stdout" to "out\n", "stderr" to "err\n"), output.map { it.param("stream") to it.param("text") }.toSet())
        assertEquals(2, output.size)
    }

    @Test
    fun `a process that ended before it was shown is sent with its exit code, once`() {
        val flow = MutableStateFlow<ManagedProcess?>(null)
        domain.follow(scope, hub, flow, ProcessKind.METRO) { "/logs/metro.log" }
        val process = sh("exit 7").start()
        assertEquals(7, process.waitFor(30_000))
        flow.value = process
        waitFor("process/exited")
        flow.value = null
        flow.value = process
        Thread.sleep(200)

        // Output is gated: without a subscription only the start and the end go out.
        assertEquals(listOf("process/started", "process/exited"), messages().map { it.method() })
        assertEquals("7", messages().last().param("exitCode"))
    }

    @Test
    fun `a bundler without a process of ours is external, with the note`() {
        val running = RunDomain.metroStatus(MetroState.Running(8082), null, "Reusing the bundler on port 8082")
        assertTrue(running.external)
        assertEquals("Reusing the bundler on port 8082", running.note)
        val ours = RunDomain.metroStatus(MetroState.Running(8081), sh("true"), "stale note")
        assertEquals(false, ours.external)
        assertEquals(null, ours.note)
    }
}
