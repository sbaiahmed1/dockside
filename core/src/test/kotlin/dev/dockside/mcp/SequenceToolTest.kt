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
    private fun run(steps: String, screenshot: Boolean = false): String {
        val ctx = testContext("sequence")
        return runBlocking {
            DocksideTools.call(ctx, "rn_sequence", buildJsonObject {
                put("steps", JsonPrimitive(steps))
                put("screenshot", JsonPrimitive(screenshot))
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

    @Test
    fun `a screenshot that cannot be taken does not hide the steps that ran`() {
        val text = run("""[{"tool":"rn_logs"}]""", screenshot = true)
        assertTrue(text, text.lines()[0].startsWith("1. rn_logs: "))
        assertTrue(text, text.lines()[1].startsWith("No screenshot: "))
    }
}
