package dev.dockside.mcp

import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import dev.dockside.testing.FlowRecorder
import dev.dockside.testing.FlowRecorder.Step
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FlowToolsTest {
    private val ctx = testContext("FlowToolsTest")
    private val recorder = FlowRecorder.getInstance(ctx)

    @After
    fun close() = ctx.close()

    private fun call(tool: String, vararg args: Pair<String, String>): String = runBlocking {
        DocksideTools.call(ctx, tool, buildJsonObject { args.forEach { (k, v) -> put(k, JsonPrimitive(v)) }; put("screen", JsonPrimitive(false)) }).text
    }

    private fun error(tool: String, vararg args: Pair<String, String>): String = try {
        call(tool, *args); fail("expected an error"); ""
    } catch (e: ToolError) {
        e.message!!
    }

    @Test
    fun `saves what was kept, and replaces a flow only when asked`() {
        assertEquals("No flow is being recorded: call with action start first.", error("rn_flow_record", "action" to "save", "name" to "a"))
        recorder.draft = emptyList()
        assertEquals("No step was kept, so there is nothing to save.", error("rn_flow_record", "action" to "save", "name" to "a"))
        recorder.draft = listOf(Step.TapOn("Save"), Step.AssertVisible("Saved"), Step.Back)
        assertEquals("Dropped back. 2 steps left. The app stays as it is now.", call("rn_flow_record", "action" to "undo"))
        assertEquals("Give the flow a name.", error("rn_flow_record", "action" to "save"))
        assertTrue(call("rn_flow_record", "action" to "save", "name" to "save form").contains("save-form.yaml with 2 steps."))
        val file = File(recorder.flowsDir(), "save-form.yaml")
        assertEquals(listOf(Step.TapOn("Save"), Step.AssertVisible("Saved")), recorder.parse(file.readText()))
        assertNull(recorder.draft)

        recorder.draft = listOf(Step.Back)
        assertTrue(error("rn_flow_record", "action" to "save", "name" to "save form").startsWith("save-form.yaml exists already."))
        assertEquals("a refused name keeps the recording", 1, recorder.draft?.size)
        assertTrue(call("rn_flow_record", "action" to "save", "name" to "save form", "overwrite" to "true").contains("\nWarning: It checks nothing"))
        assertEquals(listOf(Step.Back), recorder.parse(file.readText()))
        assertEquals("nothing else is left there", listOf("save-form.yaml"), file.parentFile.list()?.toList())
    }

    @Test
    fun `after undo requests count from the step before`() {
        val acts = listOf(Step.TapOn("A"), Step.TapOn("B")).mapIndexed { i, step -> FlowRecorder.Act(step, i.toLong(), null) }
        recorder.draft = acts.map { it.step }
        recorder.draftActs = acts
        recorder.lastAct = acts[1]
        call("rn_flow_record", "action" to "undo")
        assertEquals(acts[0], recorder.lastAct)
        call("rn_flow_record", "action" to "undo")
        assertNull(recorder.lastAct)
    }

    @Test
    fun `refuses steps it cannot read before it plays any`() {
        recorder.draft = emptyList()
        val message = error("rn_flow_record", "action" to "step", "steps" to "- tapOn: \"Save\"\n- clearState")
        assertTrue(message, message.startsWith("Cannot read \"clearState\" (line 2), so nothing was played."))
        assertTrue(error("rn_flow_record", "action" to "step").startsWith("Give steps"))
        assertTrue(error("rn_flow_record", "action" to "step", "steps" to "- back").startsWith("No device is streaming."))
        assertEquals(0, recorder.draft?.size)
    }

    @Test
    fun `lists the flows, and those it cannot play`() {
        assertTrue(call("rn_flow_run").startsWith("No flows yet in "))
        // Nor does it look at the screen, which there may be none of.
        assertEquals(1, runBlocking { DocksideTools.call(ctx, "rn_flow_run", buildJsonObject {}).text }.lines().size)
        val dir = recorder.flowsDir()!!.also { it.mkdirs() }
        File(dir, "a.yaml").writeText("appId: a\n---\n- back\n")
        File(dir, "b.yml").writeText("appId: a\n---\n- back\n- runFlow: a.yaml\n")
        assertEquals(listOf("a.yaml\t1 step", "b.yml\t2 steps, which Dockside cannot play: line 4"), call("rn_flow_run").lines().drop(1))
        recorder.draft = listOf(Step.PressKey("enter"))
        assertTrue(error("rn_flow_record", "action" to "save", "name" to "b").startsWith("b.yml exists already."))
        call("rn_flow_record", "action" to "save", "name" to "b", "overwrite" to "true")
        assertEquals("the same flow, not a second one", listOf("a.yaml", "b.yml"), recorder.files().map { it.name })
        assertTrue("no made up app", File(dir, "b.yml").readText().contains("appId: \${APP_ID}"))
        assertTrue(error("rn_flow_run", "name" to "../a").endsWith("There are: a.yaml, b.yml."))
        assertTrue(error("rn_flow_run", "name" to "a").startsWith("No device is streaming."))
    }
}
