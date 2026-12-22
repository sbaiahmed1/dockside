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
    private fun dockside(pid: Long) = DeviceLeases(dir, { now }, DeviceLeases.Program(pid, 5), { it !in dead }, retryMs = 20)

    private val holds = ArrayDeque<Triple<DeviceLeases, String, DeviceLeases.Hold>>()

    /** Null when [session] has it now, else the lease of who does. */
    private fun DeviceLeases.begin(device: String, session: String, name: String): DeviceLeases.Lease? = try {
        holds += Triple(this, session, begin(listOf(device), session, name)); null
    } catch (e: DeviceLeases.InUse) {
        assertEquals(device, e.device)
        e.lease
    }

    /** Ends the last tool that [session] began. */
    private fun DeviceLeases.end(session: String, vararg free: String) {
        val last = holds.last { it.first === this && it.second == session }
        holds.remove(last)
        last.third.end(free.toSet())
    }

    private fun file(device: String) = File(dir, "$device.json")

    /** Puts a folder where the file goes, so that it cannot be written, or takes it away. */
    private fun block(device: String) { file(device).delete(); File(file(device), "kept").mkdirs() }
    private fun unblock(device: String) { file(device).deleteRecursively() }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!check()) { assertTrue(what, System.nanoTime() < until); Thread.sleep(5) }
    }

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
        webstorm.end("a")
        now += 17_500
        assertEquals(43L, webstorm.begin("iPhone", "b", "cursor")!!.secondsLeft(now))
        // Its own agent goes on, and starts the minute again.
        assertNull(webstorm.begin("iPhone", "a", "claude-code"))
        webstorm.end("a")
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
        val late = webstorm.begin(listOf("iPhone"), "a", "claude-code")
        now += 1
        late.end()
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.end("a")
        now += DeviceLeases.IDLE_MS + 1
        assertNotNull(webstorm.begin("iPhone", "b", "cursor"))
        webstorm.end("a")
        now += DeviceLeases.IDLE_MS
        assertNull(webstorm.begin("iPhone", "b", "cursor"))
        // A tool that ends when its agent no longer has it does not touch the new lease.
        late.end()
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
        webstorm.end("a")
        val select = webstorm.begin(listOf("Pixel", "iPhone"), "a", "claude-code")
        assertNotNull("not free while the picture still shows it", vscode.begin("iPhone", "b", "cursor"))
        select.end(setOf("iPhone"))
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        assertNotNull(vscode.begin("Pixel", "b", "cursor"))
        // One of them is another's: neither is taken.
        val refused = runCatching { webstorm.begin(listOf("iPad", "iPhone"), "a", "claude-code") }.exceptionOrNull() as DeviceLeases.InUse
        assertEquals("iPhone", refused.device)
        assertNull(vscode.begin("iPad", "b", "cursor"))
    }

    @Test
    fun `a sequence that goes on to another device holds that one until it ends`() {
        val sequence = webstorm.begin(listOf("iPhone"), "a", "claude-code")
        val select = webstorm.begin(listOf("Pixel", "iPhone"), "a", "claude-code")
        sequence.moveTo("Pixel")
        select.end(setOf("iPhone"))
        assertNull("the old one is free", vscode.begin("iPhone", "b", "cursor"))
        now += 10 * DeviceLeases.IDLE_MS
        assertEquals("the new one is not, however long it takes", 1, vscode.begin("Pixel", "b", "cursor")!!.running)
        sequence.end()
        now += DeviceLeases.IDLE_MS
        assertNull(vscode.begin("Pixel", "b", "cursor"))
    }

    @Test
    fun `it is not given back while another of its tools runs`() {
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.end("a", "iPhone")
        assertEquals(1, vscode.begin("iPhone", "b", "cursor")!!.running)
        webstorm.end("a", "iPhone")
        assertNull(vscode.begin("iPhone", "b", "cursor"))
    }

    @Test
    fun `an agent in two editors has it while a tool runs in either`() {
        // Those that do not say who they are share one name.
        webstorm.begin("iPhone", "unnamed", "x")
        assertNull(vscode.begin("iPhone", "unnamed", "x"))
        assertEquals(2, dockside(3).heldByOther("iPhone", "b")!!.running)
        vscode.end("unnamed", "iPhone")
        now += 2 * DeviceLeases.IDLE_MS
        assertEquals("the first one's still runs", 1, vscode.begin("iPhone", "b", "cursor")!!.running)
        vscode.begin("iPhone", "unnamed", "x")
        dead += DeviceLeases.Program(2, 5)
        assertEquals("also when the other program ends", 1, dockside(3).begin("iPhone", "b", "cursor")!!.running)
    }

    @Test
    fun `a file that cannot be written is written once it can`() {
        // As the tool begins: held in this editor at once, and in the others when the file is there.
        block("iPhone")
        webstorm.begin("iPhone", "a", "claude-code")
        assertNotNull(webstorm.begin("iPhone", "b", "cursor"))
        assertNull(vscode.heldByOther("iPhone", "b"))
        unblock("iPhone")
        eventually("told the others") { vscode.heldByOther("iPhone", "b") != null }
        // As it ends: not held for ever, with no other tool to put it right.
        val before = file("iPhone").readText()
        block("iPhone")
        webstorm.end("a", "iPhone")
        unblock("iPhone")
        file("iPhone").writeText(before)
        eventually("freed for the others") { vscode.heldByOther("iPhone", "b") == null }
    }

    @Test
    fun `an agent that took it while the file could not be written keeps it`() {
        block("iPhone")
        webstorm.begin("iPhone", "a", "claude-code")
        unblock("iPhone")
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        Thread.sleep(60)
        assertEquals("cursor", webstorm.heldByOther("iPhone", "a")!!.name)
        webstorm.end("a")
        assertEquals("cursor", webstorm.heldByOther("iPhone", "a")!!.name)
    }

    @Test
    fun `two devices never share a file`() {
        webstorm.begin("phone:ABC123", "a", "claude-code")
        assertNull(webstorm.begin("phone_ABC123", "b", "cursor"))
        assertNotNull(vscode.begin("phone:ABC123", "b", "cursor"))
    }

    @Test
    fun `a program that got the number of one that ended does not keep its lease`() {
        val me = DeviceLeases.Program.of(ProcessHandle.current())
        DeviceLeases(dir, { now }, me.copy(started = me.started - 60_000)).begin("iPhone", "a", "claude-code")
        // Another editor, asking the system which programs run.
        val other = DeviceLeases(dir, { now }, DeviceLeases.Program(2, 5))
        assertNull(other.heldByOther("iPhone", "b"))
        DeviceLeases(dir, { now }).begin("iPhone", "b", "cursor")
        assertNotNull(other.heldByOther("iPhone", "a"))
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
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        val file = File(dir, "file").apply { writeText("not a folder") }
        assertNull(DeviceLeases(File(file, "leases"), { now }).begin("iPhone", "a", "x"))
        // A device's name is no path.
        assertNull(webstorm.begin("../../etc/x y", "a", "x"))
        assertTrue(dir.listFiles()!!.any { it.name == "..%2F..%2Fetc%2Fx+y.json" })
    }
}

/** A program of its own that waits for the file `go`, asks for the device, and says whether it got it. */
object LeaseRacer {
    @JvmStatic
    fun main(args: Array<String>) {
        val leases = DeviceLeases(File(args[0]))
        println("ready")
        while (!File(args[0], "go").exists()) Thread.onSpinWait()
        println(if (runCatching { leases.begin(listOf("iPhone"), args[1], args[1]) }.isSuccess) "got" else "held")
        Thread.sleep(60_000)
    }
}
