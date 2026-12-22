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
    private val dead = mutableSetOf<Long>()

    /** Dockside in the program [pid]: WebStorm and VS Code read the same folder. */
    private fun dockside(pid: Long) = DeviceLeases(dir, { now }, pid) { it !in dead }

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
        dead += 1
        assertNull(vscode.begin("iPhone", "b", "cursor"))
        // The same agent in both editors is one agent.
        assertNull(dockside(3).begin("iPhone", "b", "cursor"))
    }

    @Test
    fun `it can be given back, and only by its agent`() {
        webstorm.begin("iPhone", "a", "claude-code")
        webstorm.release("iPhone", "b")
        assertNotNull(webstorm.begin("iPhone", "b", "cursor"))
        webstorm.release("iPhone", "a")
        assertNull(webstorm.begin("iPhone", "b", "cursor"))
    }

    @Test
    fun `of many agents at once, one gets it`() {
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
        assertNull(DeviceLeases(File(file, "leases"), { now }, 1) { true }.begin("iPhone", "a", "x"))
        // A device's name is no path.
        assertNull(webstorm.begin("../../etc/x y", "a", "x"))
        assertTrue(dir.listFiles()!!.any { it.name == ".._.._etc_x_y.json" })
    }
}
