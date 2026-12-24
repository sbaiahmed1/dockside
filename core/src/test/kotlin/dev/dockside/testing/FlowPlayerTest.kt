package dev.dockside.testing

import dev.dockside.a11y.NativeElement
import dev.dockside.core.testContext
import dev.dockside.device.BaseDeviceSession
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceProvider
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.NormalizedRect
import dev.dockside.network.RequestQuery
import dev.dockside.screen.ElementQuery
import dev.dockside.screen.ScreenReader
import dev.dockside.testing.FlowRecorder.Step
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FlowPlayerTest {
    private val ctx = testContext("FlowPlayerTest")
    private val phone = DeviceDescriptor("one", "Phone", DevicePlatform.IOS, "27.3", running = true)
    private val input = CopyOnWriteArrayList<String>()
    /** Thrown by the device for a key press. */
    @Volatile private var broken: Exception? = null

    private inner class FakeSession(device: DeviceDescriptor, scope: CoroutineScope) : BaseDeviceSession(device, scope) {
        override val capabilities = SessionCapabilities(true, false, false, setOf(HardwareButton.HOME), "fake")
        override suspend fun start() { publish(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)) }
        override suspend fun touch(event: TouchEvent) { input += "${event.phase} ${event.points.single().let { "%.2f,%.2f".format(java.util.Locale.ROOT, it.x, it.y) }}" }
        override suspend fun key(input: KeyInput) { broken?.let { throw it }; this@FlowPlayerTest.input += "$input" }
        override suspend fun button(button: HardwareButton) { input += "$button" }
        override suspend fun rotate(orientation: Orientation) {}
    }

    private val devices = DeviceManager(ctx, listOf(object : DeviceProvider {
        override val platform = DevicePlatform.IOS
        override suspend fun unavailableReason(): String? = null
        override suspend fun list() = listOf(phone)
        override suspend fun boot(device: DeviceDescriptor) = device
        override suspend fun shutdown(device: DeviceDescriptor) {}
        override fun openSession(device: DeviceDescriptor, scope: CoroutineScope) = FakeSession(device, scope)
    }))

    private fun shows(vararg elements: NativeElement) {
        ScreenReader.getInstance(ctx).source = { elements.toList() }
        runBlocking { devices.show(phone, 20.seconds) }
    }

    private fun element(label: String, value: String = "", id: String = "", y: Double = 0.1, interactive: Boolean = true) =
        NativeElement("button", label, value, NormalizedRect(0.1, y, 0.2, 0.04), 80.0, 32.0, interactive, false, identifier = id)

    private fun play(step: Step, strict: Boolean = false): String? = runBlocking { FlowPlayer(ctx, devices).play(step, strict) }

    private fun failure(step: Step, strict: Boolean = false): String = try {
        play(step, strict); fail("expected a failure"); ""
    } catch (e: FlowPlayer.Failed) {
        e.message!!
    }

    @After
    fun close() {
        devices.close()
        ctx.close()
    }

    @Test
    fun `taps the middle of what has the text, what can be tapped first`() {
        shows(element("Save", y = 0.3, interactive = false), element("Save", y = 0.5), element("Save all", y = 0.7))
        assertNull(play(Step.TapOn("Save")))
        assertEquals(listOf("DOWN 0.20,0.52", "UP 0.20,0.52"), input)
    }

    @Test
    fun `a text inside a joined label is found, and not while recording`() {
        shows(element("Forward, Android, iOS, and web support"))
        assertEquals("Maestro only finds it as \"Forward, Android, iOS, and web support\"", play(Step.TapOn("Android, iOS, and web support")))
        input.clear()
        assertTrue(failure(Step.TapOn("Android, iOS, and web support"), strict = true).startsWith("no element is called just \"Android, iOS, and web support\". There is button \"Forward, "))
        assertTrue("nothing was tapped", input.isEmpty())
    }

    @Test
    fun `lifts the finger when it is stopped`() {
        shows(element("Save"))
        runBlocking {
            val press = launch { FlowPlayer(ctx, devices).play(Step.TapOn("Save", long = true)) }
            withTimeout(20.seconds) { while (input.isEmpty()) delay(10) }
            press.cancelAndJoin()
        }
        assertEquals(listOf("DOWN 0.20,0.12", "UP 0.20,0.12"), input)
        input.clear()
        runBlocking {
            val swipe = launch { FlowPlayer(ctx, devices).play(Step.Swipe(TouchPoint(0.5, 0.9), TouchPoint(0.5, 0.1), 3_000)) }
            withTimeout(20.seconds) { while (input.size < 20) delay(5) }
            swipe.cancelAndJoin()
        }
        // Stopped just before a move is sent, it goes up where that move was going: one frame on.
        val moved = input.dropLast(1).last()
        assertTrue("$moved, then ${input.last()}", moved.startsWith("MOVE 0.50,") && input.last().startsWith("UP 0.50,"))
        val ahead = moved.substringAfter(',').toDouble() - input.last().substringAfter(',').toDouble()
        assertTrue("where it had got to: $moved, then ${input.last()}", ahead > -0.001 && ahead < 0.011)
    }

    @Test
    fun `a secret on the screen is found by its name, and is no proof of its absence`() {
        File(ctx.root!!, ".env.local").writeText("DOCKSIDE_SECRET_FLOW_TEST_CITY=Grenoble\nDOCKSIDE_SECRET_FLOW_TEST_PIN=42\nDOCKSIDE_SECRET_FLOW_TEST_ROW=r.1\n")
        shows(element("x", id = "rX1"), element("y", id = "r.1", y = 0.3))
        play(Step.TapOn(id = "\${FLOW_TEST_ROW}"))
        assertEquals("the value is no expression", "DOWN 0.20,0.32", input.first())
        shows(element("Hello Grenoble (38)"), element("42", y = 0.3))
        assertNull(play(Step.AssertVisible("Hello \${FLOW_TEST_CITY} (38)")))
        assertNull(play(Step.AssertVisible("Hello \${FLOW_TEST_CITY}.*")))
        assertNull("too short to be hidden", play(Step.AssertVisible("\${FLOW_TEST_PIN}")))
        val message = failure(Step.WaitUntil(false, ".*\${FLOW_TEST_CITY}.*", null, 200))
        assertTrue(message, message.startsWith("Still on the screen") && "Grenoble" !in message)
    }

    @Test
    fun `a long swipe takes as long as asked`() {
        shows(element("Save"))
        val start = System.nanoTime()
        play(Step.Swipe(TouchPoint(0.5, 0.9), TouchPoint(0.5, 0.1), 4_000))
        assertTrue((System.nanoTime() - start) / 1_000_000 >= 4_000)
        assertTrue(input.count { it.startsWith("MOVE") } <= 200)
    }

    @Test
    fun `input that waits when its step is stopped is not done later`() {
        shows(element("Save"))
        val gate = CompletableDeferred<Unit>()
        devices.input { gate.await() }
        runBlocking {
            val typing = launch { FlowPlayer(ctx, devices).play(Step.InputText("late")) }
            delay(200)
            typing.cancelAndJoin()
            gate.complete(Unit)
            val after = CompletableDeferred<Unit>()
            devices.input { after.complete(Unit) }
            withTimeout(20.seconds) { after.await() }
        }
        assertTrue("$input", input.isEmpty())
    }

    @Test
    fun `a flow without steps does not pass`() {
        assertEquals(FlowPlayer.Result(false, listOf("The flow has no steps.")), runBlocking { FlowPlayer(ctx).run(FlowYaml.read("appId: a\n---\n")) })
    }

    @Test
    fun `a name that several elements have is refused while recording`() {
        shows(element("Delete", id = "row", y = 0.2), element("Delete", id = "row", y = 0.4), element("Delete", id = "last", y = 0.6))
        val message = failure(Step.TapOn("Delete"), strict = true)
        assertTrue(message, message.startsWith("3 elements match text \"Delete\", so it is not certain which one is tapped:\n  button \"Delete\" #row at 0.200,0.220"))
        assertTrue(failure(Step.TapOn(id = "row"), strict = true).startsWith("2 elements match id row"))
        assertTrue(input.isEmpty())
        play(Step.TapOn("Delete", "last"), strict = true)
        // A flow that was saved plays as in Maestro, on the first.
        play(Step.TapOn("Delete"))
        assertEquals(listOf("DOWN 0.20,0.62", "DOWN 0.20,0.22"), input.filter { it.startsWith("DOWN") })
    }

    @Test
    fun `a button and the text in it are one`() {
        shows(element("Save"), element("Save", interactive = false).let { it.copy(frame = NormalizedRect(0.15, 0.11, 0.05, 0.02)) })
        assertNull(play(Step.TapOn("Save"), strict = true))
        // What holds two buttons does not make them one, wherever it is in the list.
        val holder = element("Save", interactive = false).let { it.copy(frame = NormalizedRect(0.0, 0.0, 0.9, 0.9)) }
        shows(holder, element("Save"), element("Save", y = 0.3))
        assertTrue(failure(Step.TapOn("Save"), strict = true).startsWith("2 elements match"))
        // Two buttons that overlap are two.
        shows(element("Save"), element("Save").let { it.copy(frame = NormalizedRect(0.12, 0.11, 0.2, 0.04)) })
        assertTrue(failure(Step.TapOn("Save"), strict = true).startsWith("2 elements match"))
    }

    @Test
    fun `two that show only while the screen changes are no reason to refuse`() {
        shows(element("Save"))
        var reads = 0
        ScreenReader.getInstance(ctx).source = { if (reads++ == 0) listOf(element("Save"), element("Save", y = 0.6)) else listOf(element("Save", y = 0.6)) }
        assertNull(play(Step.TapOn("Save"), strict = true))
        assertEquals("DOWN 0.20,0.62", input.first())
    }

    @Test
    fun `a flow does not count from what another one did`() {
        val recorder = FlowRecorder.getInstance(ctx)
        recorder.lastAct = FlowRecorder.Act(Step.LaunchApp(), 0, null)
        runBlocking { FlowPlayer(ctx).run(Flow(null, listOf(Step.AssertVisible("a")))) }
        assertNull(recorder.lastAct)
    }

    @Test
    fun `requests count from the last step that did something`() {
        val recorder = FlowRecorder.getInstance(ctx)
        shows(element("Save"))
        play(Step.TapOn("Save"))
        val tap = recorder.lastAct
        assertEquals(Step.TapOn("Save"), tap?.step)
        play(Step.EraseText(0))
        play(Step.AssertVisible("Save"))
        assertSame("nothing was sent to the device", tap, recorder.lastAct)
        failure(Step.TapOn("Pay"))
        assertSame("nothing was tapped", tap, recorder.lastAct)
        val gate = CompletableDeferred<Unit>()
        devices.input { gate.await() }
        runBlocking {
            val erasing = launch(Dispatchers.IO) { FlowPlayer(ctx, devices).play(Step.EraseText(1)) }
            delay(300)
            assertSame("it still waits for its turn", tap, recorder.lastAct)
            gate.complete(Unit)
            erasing.join()
        }
        assertEquals(Step.EraseText(1), recorder.lastAct?.step)
    }

    @Test
    fun `requests cannot be checked without the app`() {
        assertEquals("the app is not connected, so its requests are not known.", failure(Step.AssertRequest(RequestQuery("/a"), absent = true)))
    }

    @Test
    fun `says why a step failed`() {
        shows(element("Terms", y = 1.4), element("Total"))
        assertEquals("not found: text \"Pay\".", failure(Step.TapOn("Pay")))
        assertTrue(failure(Step.TapOn("Terms")).startsWith("There, but outside the screen: "))
        assertTrue(failure(Step.WaitUntil(false, "Total", null, 200)).startsWith("Still on the screen after 0.2 s"))
        assertEquals("Phone has no back button.", failure(Step.Back))
        assertEquals("Phone has no lock button.", failure(Step.PressKey("lock")))
        assertTrue(failure(Step.InputText("\${NOBODY_DEFINED_THIS}")).startsWith("There is no secret NOBODY_DEFINED_THIS."))
        broken = IllegalStateException("gone")
        assertEquals("the device did not take the input: gone", failure(Step.InputText("a")))
    }

    @Test
    fun `plays nothing when there is a step it cannot play`() {
        val played = mutableListOf<String>()
        val result = runBlocking { FlowPlayer(ctx).run(Flow(null, listOf(Step.Back, Step.Unsupported("runFlow: a.yaml", 7)))) { played += it } }
        assertFalse(result.passed)
        assertEquals("Nothing was played, because Dockside cannot play \"runFlow: a.yaml\" (line 7). Maestro can: maestro test <the file>", result.log.single())
        assertTrue(played.isEmpty())
    }

    @Test
    fun `fails without a device instead of passing`() {
        for (step in listOf(Step.Back, Step.TapOn("Go"), Step.InputText("a"), Step.AssertNotVisible("Go"), Step.LaunchApp(), Step.WaitForStill(100))) {
            val result = runBlocking { FlowPlayer(ctx).run(Flow(null, listOf(step))) }
            assertFalse(result.passed)
            assertEquals("1. ${FlowYaml.line(step)}: no device is running.", result.log.single())
        }
    }

    @Test
    fun `an element is named as in Maestro`() {
        fun matches(text: String = "", id: String = "", e: NativeElement) = ElementQuery(text, id, whole = true).matches(e)
        assertTrue(matches("save", e = element("Save")))
        assertFalse("not a part of it", matches("Save", e = element("Save all")))
        assertTrue(matches("Save.*", e = element("Save all")))
        assertTrue(matches("Total (2)", e = element("Total (2)")))
        assertTrue(matches("One Two", e = element("One\nTwo")))
        assertTrue(matches("Ada", e = element("Name", value = "Ada")))
        assertTrue(matches(id = "row-.*", e = element("x", id = "row-1")))
        assertFalse("an ID is only an expression", matches(id = "row[1]", e = element("x", id = "row[1]")))
        assertFalse(matches(".*", "save", element("Save")))
        assertFalse(matches("*", e = element("Save")))
        assertTrue(matches("total (2)", e = element("Total (2)")))
        assertFalse(ElementQuery("Save", role = "link", whole = true).matches(element("Save")))
    }
}
