package dev.dockside.mcp

import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SequenceToolTest {
    private fun run(steps: String, screenshot: Boolean = false, screen: Boolean = false, prepare: (dev.dockside.core.host.DocksideContext) -> Unit = {}): String {
        val ctx = testContext("sequence").also(prepare)
        return runBlocking {
            DocksideTools.call(ctx, "rn_sequence", buildJsonObject {
                put("steps", JsonPrimitive(steps))
                put("screenshot", JsonPrimitive(screenshot))
                put("screen", JsonPrimitive(screen))
            }).text
        }
    }

    private fun error(steps: String, screenshot: Boolean = false): String = try {
        run(steps, screenshot); fail("expected an error"); ""
    } catch (e: ToolError) {
        e.message!!
    }

    @Test
    fun `runs the steps in order and returns each result`() {
        // Three tools whose answers differ without a device, so each line shows which step it came from.
        val text = run("""[{"tool":"rn_crashes","wait_ms":0},{"tool":"rn_logs","args":{"limit":5},"wait_ms":10},{"tool":"rn_native_logs","wait_ms":0}]""")
        assertEquals(
            listOf(
                "1. rn_crashes: No crashes of the app on this device.",
                "2. rn_logs: No log entries.",
                "3. rn_native_logs: No native log yet: run the app with rn_run_app.",
            ),
            text.lines(),
        )
    }

    @Test
    fun `stops at the first failing step and says what did not run`() {
        val text = error("""[{"tool":"rn_logs"},{"tool":"rn_tap","args":{"x":0.5,"y":0.5}},{"tool":"rn_logs"},{"tool":"rn_logs"}]""")
        val lines = text.lines()
        assertTrue(text, lines[0].startsWith("1. rn_logs: "))
        assertTrue(text, lines[1].startsWith("2. rn_tap failed: "))
        assertEquals("Stopped: steps 3 to 4 did not run.", lines[2])
        assertTrue(error("""[{"tool":"rn_tap","args":{"x":0,"y":0}},{"tool":"rn_logs"}]""").endsWith("Stopped: step 2 did not run."))
    }

    @Test
    fun `checks every step before running any`() {
        assertEquals("Step 2: unknown tool rn_fly.", error("""[{"tool":"rn_logs"},{"tool":"rn_fly"}]"""))
        assertEquals("Step 1: a sequence cannot run rn_sequence.", error("""[{"tool":"rn_sequence"}]"""))
        assertEquals("Step 1 has no tool.", error("""[{"args":{}}]"""))
        assertEquals("Step 1: args must be an object.", error("""[{"tool":"rn_logs","args":[1]}]"""))
        assertEquals("Step 1: wait_ms must be a number from 0 to 10000.", error("""[{"tool":"rn_logs","wait_ms":60000}]"""))
        // Out of range before it is made whole, not truncated into it.
        assertEquals("Step 1: wait_ms must be a number from 0 to 10000.", error("""[{"tool":"rn_logs","wait_ms":-0.5}]"""))
        assertEquals("Step 1: wait_ms must be a number from 0 to 10000.", error("""[{"tool":"rn_logs","wait_ms":10000.5}]"""))
        assertTrue(run("""[{"tool":"rn_logs","wait_ms":0.0}]""").startsWith("1. rn_logs: "))
        // A required argument left out stops the sequence before step 1 runs; one with a default may be left out.
        assertEquals("Step 2: rn_press_key needs key.", error("""[{"tool":"rn_logs"},{"tool":"rn_press_key"}]"""))
        assertEquals("Step 1: rn_tap needs x, y.", error("""[{"tool":"rn_tap"}]"""))
        // A value of the wrong type stops it too: here the text would be typed before the tap failed.
        assertEquals("Step 2: rn_tap: x must be a number.", error("""[{"tool":"rn_type_text","args":{"text":"hello"},"wait_ms":0},{"tool":"rn_tap","args":{"x":"oops","y":0.5}}]"""))
        assertEquals("Step 1: rn_logs: limit must be a whole number.", error("""[{"tool":"rn_logs","args":{"limit":"many"}}]"""))
        // So does a position in pixels.
        assertTrue(error("""[{"tool":"rn_type_text","args":{"text":"hello"},"wait_ms":0},{"tool":"rn_tap","args":{"x":540,"y":0.5}}]""")
            .startsWith("Step 2: rn_tap: x is 540.0, but positions are fractions"))
        assertTrue(error("""[{"tool":"rn_logs"},{"tool":"rn_swipe","args":{"fromX":0.5,"fromY":0.8,"toX":0.5,"toY":-1}}]""").startsWith("Step 2: rn_swipe: toY is -1.0"))
        // The coercions the tools accept still pass: a number written as a string.
        assertTrue(run("""[{"tool":"rn_logs","args":{"limit":"5"}}]""").startsWith("1. rn_logs: "))
        assertEquals("steps is empty.", error("[]"))
        assertTrue(error("tap then type").startsWith("steps must be a JSON array"))
        assertEquals("At most 50 steps in one sequence.", error((1..51).joinToString(",", "[", "]") { """{"tool":"rn_logs"}""" }))
    }

    private fun showing(vararg labels: String): (dev.dockside.core.host.DocksideContext) -> Unit = { ctx ->
        val left = ArrayDeque(labels.toList())
        dev.dockside.screen.ScreenReader.getInstance(ctx).source = {
            val label = if (left.size > 1) left.removeFirst() else left.first()
            listOf(dev.dockside.a11y.NativeElement("button", label, "", dev.dockside.inspector.NormalizedRect(0.1, 0.1, 0.2, 0.04), 80.0, 32.0, interactive = true, selected = false))
        }
    }

    @Test
    fun `answers with the screen at the end, unless every step only reads`() {
        // rn_flavors may change something, so the sequence shows where it left the screen.
        val text = run("""[{"tool":"rn_logs"},{"tool":"rn_flavors"}]""", screen = true, prepare = showing("Home"))
        assertTrue(text, text.lines().last() == """button "Home" at 0.200,0.120 size 0.200x0.040""")
        assertTrue(!run("""[{"tool":"rn_logs"},{"tool":"rn_crashes"}]""", screen = true, prepare = showing("Home")).contains("Screen"))
        // Also when it stops half way: that is where the agent goes on from.
        try {
            run("""[{"tool":"rn_logs"},{"tool":"rn_tap","args":{"x":0.5,"y":0.5}},{"tool":"rn_logs"}]""", screen = true, prepare = showing("Login"))
            fail("expected an error")
        } catch (e: ToolError) {
            val lines = e.message!!.lines()
            assertEquals("Stopped: step 3 did not run.", lines[2])
            assertTrue(e.message!!, lines.last().startsWith("button \"Login\""))
        }
    }

    @Test
    fun `the next step waits for the screen to settle, not a fixed time`() {
        fun time(steps: String, prepare: (dev.dockside.core.host.DocksideContext) -> Unit): Long {
            val start = System.nanoTime()
            run(steps, prepare = prepare)
            return (System.nanoTime() - start) / 1_000_000
        }
        // Still at once, but never less than the 300 ms an app needs to take in typed text.
        val still = time("""[{"tool":"rn_flavors"},{"tool":"rn_flavors"}]""", showing("a"))
        assertTrue("$still", still in 300..900)
        // Moving for eight reads, 80 ms apart: longer than that.
        val moving = time("""[{"tool":"rn_flavors"},{"tool":"rn_flavors"}]""", showing("a", "b", "c", "d", "e", "f", "g", "h"))
        assertTrue("$moving", moving in 560..1_500)
        // Steps that only read are not waited for, and a pause that was asked for is kept.
        var reads = 0
        run("""[{"tool":"rn_logs"},{"tool":"rn_logs"},{"tool":"rn_logs"}]""", prepare = { ctx ->
            dev.dockside.screen.ScreenReader.getInstance(ctx).source = { reads++; emptyList() }
        })
        assertEquals("the screen was not looked at", 0, reads)
        assertTrue(time("""[{"tool":"rn_flavors","wait_ms":700}]""", showing("a")) >= 700)
    }

    @Test
    fun `a screenshot that cannot be taken does not hide the steps that ran`() {
        val text = run("""[{"tool":"rn_logs"}]""", screenshot = true)
        assertTrue(text, text.lines()[0].startsWith("1. rn_logs: "))
        assertTrue(text, text.lines()[1].startsWith("No screenshot: "))
    }
}
