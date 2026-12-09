package dev.dockside.timeline

import dev.dockside.core.testContext
import dev.dockside.device.KeyInput
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineRecordingTest {
    private val ctx = testContext("TimelineRecordingTest")

    @After
    fun closeContext() = ctx.close()

    private fun touch(phase: TouchPhase, x: Double, y: Double) = TouchEvent(phase, listOf(TouchPoint(x, y)))

    @Test
    fun `a touch that stays is a tap, one that moves a swipe, and typing is kept, oldest first`() = runBlocking {
        val timeline = TimelineService.getInstance(ctx)
        val from = System.currentTimeMillis()
        timeline.onTouch(touch(TouchPhase.DOWN, 0.5, 0.8))
        timeline.onTouch(touch(TouchPhase.UP, 0.5, 0.8))
        timeline.onTouch(touch(TouchPhase.DOWN, 0.8, 0.5))
        timeline.onTouch(touch(TouchPhase.MOVE, 0.5, 0.5))
        timeline.onTouch(touch(TouchPhase.UP, 0.2, 0.5), source = "agent")
        timeline.onKey(KeyInput.Text("hello"))
        // An UP without a DOWN is not a gesture.
        timeline.onTouch(touch(TouchPhase.UP, 0.1, 0.1))
        val input = timeline.events(from).filter { it.lane == Lane.INPUT }
        assertEquals(listOf("Tap (0.50, 0.80)", "Swipe (0.80, 0.50) → (0.20, 0.50)", "Typed \"hello\""), input.map { it.title })
        assertEquals("agent", input[1].detail)
        assertTrue(input.zipWithNext().all { (a, b) -> a.time <= b.time })
    }

    @Test
    fun `a capture without a replay covers the last seconds and is kept`() = runBlocking {
        val timeline = TimelineService.getInstance(ctx)
        timeline.note(Lane.APP, "Command: Reset")
        val capture = timeline.capture(seconds = 5)
        assertEquals(5000L, capture.end - capture.start)
        assertTrue(capture.frames.isEmpty())
        assertEquals(listOf("Command: Reset"), capture.events.filter { it.lane == Lane.APP }.map { it.title })
        assertEquals(capture, timeline.capture.value)
    }
}
