package dev.dockside.testing

import dev.dockside.a11y.NativeElement
import dev.dockside.core.testContext
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.NormalizedRect
import dev.dockside.screen.ScreenReader
import dev.dockside.testing.FlowRecorder.Step
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowRecorderTest {
    private val ctx = testContext("FlowRecorderTest")

    @After
    fun closeContext() = ctx.close()

    @Test

    fun testWritesAndReadsMaestroFlows() {
        val recorder = FlowRecorder.getInstance(ctx)
        val steps = listOf(
            Step.TapOn(id = "name-field"), Step.InputText("Ada \"Lovelace\""), Step.EraseText(2), Step.TapOn(text = "Save"),
            Step.TapOn(point = TouchPoint(0.5, 0.25), long = true), Step.Swipe(TouchPoint(0.8, 0.5), TouchPoint(0.2, 0.5)),
            Step.PressKey("Enter"), Step.Back, Step.AssertVisible("Saved: Ada"),
        )
        val yaml = recorder.yaml("dev.example", steps)
        assertTrue(yaml, yaml.contains("appId: dev.example\n---\n- tapOn:\n    id: \"name-field\"\n- inputText: \"Ada \\\"Lovelace\\\"\""))
        assertTrue(yaml, yaml.contains("- longPressOn:\n    point: \"50%,25%\""))
        assertEquals(steps, recorder.parse(yaml))
    }

    @Test

    fun testMergesTyping() {
        val recorder = FlowRecorder.getInstance(ctx)
        recorder.start()
        recorder.onKey(dev.dockside.device.KeyInput.Text("A"))
        recorder.onKey(dev.dockside.device.KeyInput.Text("da"))
        recorder.onKey(dev.dockside.device.KeyInput.Special(dev.dockside.device.SpecialKey.BACKSPACE))
        recorder.onKey(dev.dockside.device.KeyInput.Special(dev.dockside.device.SpecialKey.BACKSPACE))
        recorder.stop()
        assertEquals(listOf(Step.InputText("Ada"), Step.EraseText(2)), recorder.steps.value)
    }

    private fun element(label: String, id: String = "", y: Double = 0.1, height: Double = 0.04, interactive: Boolean = true) =
        NativeElement("button", label, "", NormalizedRect(0.1, y, 0.2, height), 80.0, 32.0, interactive, false, identifier = id)

    @Test
    fun `a tap is named by what only that element has`() {
        val recorder = FlowRecorder.getInstance(ctx)
        val screen = listOf(
            element("", y = 0.0, height = 1.0).copy(frame = NormalizedRect(0.0, 0.0, 1.0, 1.0), identifier = "backdrop"),
            element("Save", id = "save[1]", y = 0.1), element("Delete", id = "row", y = 0.2), element("Delete", id = "row", y = 0.3),
            element("Edit\nname", id = "row", y = 0.4), element("Cart", y = 0.5), element("3", y = 0.51, height = 0.01, interactive = false),
        )
        fun at(y: Double) = recorder.name(TouchPoint(0.2, y), screen.drop(1))
        assertEquals("save\\[1\\]" to null, at(0.12))
        assertEquals("nothing tells the two apart", null, at(0.22))
        assertEquals(null to "Edit name", at(0.42))
        assertEquals("the button, not its badge", null to "Cart", at(0.515))
        assertEquals(null, at(0.9))
        assertEquals("a secret as Maestro takes it", null to "Hi \${CITY}", recorder.name(TouchPoint(0.2, 0.12), listOf(element("Hi {{secret:CITY}}"))))
        assertEquals("the button, not what lies behind it", null to "Cart", recorder.name(TouchPoint(0.2, 0.53), screen))
    }

    @Test
    fun `names a tap from the screen as it was before it`() {
        val recorder = FlowRecorder.getInstance(ctx)
        var label = "Next"
        ScreenReader.getInstance(ctx).source = { listOf(element(label)) }
        fun touch(phase: TouchPhase) = recorder.onTouch(TouchEvent(phase, listOf(TouchPoint(0.2, 0.12))))
        recorder.start()
        try {
            Thread.sleep(900)
            touch(TouchPhase.DOWN)
            label = "Other"
            Thread.sleep(500)
            touch(TouchPhase.UP)
            val end = System.currentTimeMillis() + 5_000
            while (recorder.steps.value.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertEquals(listOf(Step.TapOn(text = "Next")), recorder.steps.value)
        } finally {
            recorder.stop()
        }
    }
}
