package dev.dockside.device

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLeasesTest {
    private val dir: File = Files.createTempDirectory("leases").toFile()
    private var now = 1_000_000L
    private val dead = mutableSetOf<DeviceLeases.Program>()

    /** Dockside in the program [pid]: WebStorm and VS Code read the same folder. */
    private fun dockside(pid: Long) = DeviceLeases(dir, { now }, DeviceLeases.Program(pid, 5)) { it !in dead }

    private fun DeviceLeases.begin(device: String, session: String, name: String) = begin(listOf(device), session, name)?.lease

    private val webstorm = dockside(1)
    private val vscode = dockside(2)

    @Test
    fun `a device is one agent's until a minute after its last tool`() {
        assertNull(webstorm.begin("iPhone", "a", "claude-code"))
        val running = webstorm.begin("iPhone", "b", "cursor")!!
        assertEquals("claude-code", running.name)
        assertNull("a tool runs, so nobody can say for how long", running.secondsLeft(now))
        // However long it runs, such as a build.
        now += 10 * 60_000
        assertNotNull(webstorm.begin("iPhone", "b", "cursor"))
        webstorm.end("iPhone", "a")
        now += 17_500
        assertEquals(43L, webstorm.begin("iPhone", "b", "cursor")!!.secondsLeft(now))
        // Its own agent goes on, and starts the minute again.
        assertNull(webstorm.begin("iPhone", "a", "claude-code"))
        webstorm.end("iPhone", "a")
        now += DeviceLeases.IDLE_MS - 1
        assertEquals(1L, webstorm.begin("iPhone", "b", "cursor")!!.secondsLeft(now))
        now += 1
        assertNull(webstorm.begin("iPhone", "b", "cursor"))
        assertEquals("cursor", webstorm.heldByOther("iPhone", "a")!!.name)
        assertNull(webstorm.heldByOther("iPhone", "b"))
        assertNull("another device is free", webstorm.begin("Pixel", "a", "claude-code"))
    }

    @Test
    fun `a sequence holds it until its last step has ended`() {
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.end("iPhone", "a")
        now += DeviceLeases.IDLE_MS + 1
        assertNotNull(webstorm.begin("iPhone", "b", "cursor"))
        webstorm.end("iPhone", "a")
        now += DeviceLeases.IDLE_MS
        assertNull(webstorm.begin("iPhone", "b", "cursor"))
        // What an agent that no longer has it ends does not touch the new lease.
        webstorm.end("iPhone", "a")
        assertEquals(1, webstorm.heldByOther("iPhone", "a")!!.running)
    }

    @Test
    fun `it holds in another editor too, and ends with the program`() {
        webstorm.begin("iPhone", "a", "claude-code")
        assertEquals("claude-code", vscode.begin("iPhone", "b", "cursor")!!.name)
        dead += DeviceLeases.Program(1, 5)
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        // The same agent in both editors is one agent.
        assertNull(dockside(3).begin("iPhone", "b", "cursor"))
    }

    @Test
    fun `going on to another device takes both, then frees the first`() {
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.end("iPhone", "a")
        assertNull(webstorm.begin(listOf("Pixel", "iPhone"), "a", "claude-code"))
        assertNotNull("not free while the picture still shows it", vscode.begin("iPhone", "b", "cursor"))
        webstorm.end("Pixel", "a")
        webstorm.end("iPhone", "a", keep = false)
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        assertNotNull(vscode.begin("Pixel", "b", "cursor"))
        // One of them is another's: neither is taken.
        assertEquals("iPhone", webstorm.begin(listOf("iPad", "iPhone"), "a", "claude-code")!!.device)
        assertNull(vscode.begin("iPad", "b", "cursor"))
    }

    @Test
    fun `when one of two cannot be written, neither is taken`() {
        // A folder with something in it, where the second lease would go.
        File(dir, "Pixel.json/kept").mkdirs()
        assertNull("a lease that cannot be kept holds nobody back", webstorm.begin(listOf("iPhone", "Pixel"), "a", "claude-code"))
        assertNull(vscode.heldByOther("iPhone", "b"))
        // What was there before is there again.
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.begin(listOf("iPhone", "Pixel"), "a", "claude-code")
        assertEquals(1, vscode.heldByOther("iPhone", "b")!!.running)
    }

    @Test
    fun `it is not given back while another of its tools runs`() {
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.end("iPhone", "a", keep = false)
        assertEquals(1, vscode.begin("iPhone", "b", "cursor")!!.running)
        webstorm.end("iPhone", "b", keep = false)
        assertNotNull("only by its own agent", vscode.begin("iPhone", "b", "cursor"))
        webstorm.end("iPhone", "a", keep = false)
        assertNull(vscode.begin("iPhone", "b", "cursor"))
    }

    @Test
    fun `a program that got the number of one that ended does not keep its lease`() {
        val me = DeviceLeases.Program.of(ProcessHandle.current())
        DeviceLeases(dir, { now }, me.copy(started = me.started - 60_000)).begin("iPhone", "a", "claude-code")
        assertNull(DeviceLeases(dir, { now }).begin("iPhone", "b", "cursor"))
        assertNotNull(DeviceLeases(dir, { now }).begin("iPhone", "a", "claude-code"))
    }

    @Test
    fun `of many programs at once, one gets it`() {
        val go = File(dir, "go")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val racers = (1..5).map { i ->
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LeaseRacer::class.java.name, dir.path, "agent-$i").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        }
        try {
            val lines = racers.map { it.inputStream.bufferedReader() }
            lines.forEach { assertEquals("ready", it.readLine()) }
            go.writeText("")
            // Each stays until it is told to end, so that the winner is alive while the others ask.
            assertEquals(listOf("got", "held", "held", "held", "held"), lines.map { it.readLine() }.sorted())
        } finally {
            racers.forEach { it.destroyForcibly() }
        }
    }

    @Test
    fun `of many agents in one program, one gets it`() {
        val pool = Executors.newFixedThreadPool(16)
        val got = java.util.concurrent.atomic.AtomicInteger()
        repeat(64) { i -> pool.execute { if ((if (i % 2 == 0) webstorm else vscode).begin("iPhone", "agent-$i", "a") == null) got.incrementAndGet() } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))
        assertEquals(1, got.get())
    }

    @Test
    fun `a lease that cannot be read or written holds nobody back`() {
        webstorm.begin("iPhone", "a", "claude-code")
        dir.listFiles()!!.single { it.name.endsWith(".json") }.writeText("{ half a fi")
        assertNull(webstorm.begin("iPhone", "b", "cursor"))
        val file = File(dir, "file").apply { writeText("not a folder") }
        assertNull(DeviceLeases(File(file, "leases"), { now }) { true }.begin("iPhone", "a", "x"))
        // A device's name is no path.
        assertNull(webstorm.begin("../../etc/x y", "a", "x"))
        assertTrue(dir.listFiles()!!.any { it.name == ".._.._etc_x_y.json" })
    }
}

/** A program of its own that waits for the file `go`, asks for the device, and says whether it got it. */
object LeaseRacer {
    @JvmStatic
    fun main(args: Array<String>) {
        val leases = DeviceLeases(File(args[0]))
        println("ready")
        while (!File(args[0], "go").exists()) Thread.onSpinWait()
        println(if (leases.begin(listOf("iPhone"), args[1], args[1]) == null) "got" else "held")
        Thread.sleep(60_000)
    }
}
