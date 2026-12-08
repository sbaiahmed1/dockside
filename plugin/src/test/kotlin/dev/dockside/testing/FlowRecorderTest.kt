package dev.dockside.testing

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.device.TouchPoint
import dev.dockside.host.getInstance
import dev.dockside.testing.FlowRecorder.Step

class FlowRecorderTest : BasePlatformTestCase() {
    fun testWritesAndReadsMaestroFlows() {
        val recorder = FlowRecorder.getInstance(project)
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

    fun testMergesTyping() {
        val recorder = FlowRecorder.getInstance(project)
        recorder.start()
        recorder.onKey(dev.dockside.device.KeyInput.Text("A"))
        recorder.onKey(dev.dockside.device.KeyInput.Text("da"))
        recorder.onKey(dev.dockside.device.KeyInput.Special(dev.dockside.device.SpecialKey.BACKSPACE))
        recorder.onKey(dev.dockside.device.KeyInput.Special(dev.dockside.device.SpecialKey.BACKSPACE))
        recorder.stop()
        assertEquals(listOf(Step.InputText("Ada"), Step.EraseText(2)), recorder.steps.value)
    }
}
