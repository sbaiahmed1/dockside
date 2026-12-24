package dev.dockside.mcp

import dev.dockside.core.mcp.ToolError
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class InputToolsTest {
    private val ctx = testContext("typing")
    private val phone = DeviceDescriptor("one", "Phone", DevicePlatform.IOS, "27.3", running = true)
    private val done = CopyOnWriteArrayList<String>()
    private val at = CopyOnWriteArrayList<Long>()
    private var clears = true
    private var interactive = true
    private var most: Int? = null
    private val folds = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)

    @After
    fun close() = ctx.close()

    private val host = object : dev.dockside.settings.DeviceSettingsService.HostClipboard {
        override suspend fun read(): String { done += "read"; return "" }
        override suspend fun write(text: String) {}
    }

    private inner class FakeSession(device: DeviceDescriptor, scope: CoroutineScope) : BaseDeviceSession(device, scope) {
        override val capabilities get() = SessionCapabilities(interactive, false, false, emptySet(), "fake")
        override suspend fun start() { publish(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)) }
        override suspend fun captureFull(): dev.dockside.device.Frame? { delay(2_000); return null }
        override suspend fun touch(event: TouchEvent) { done += "${event.phase}"; at += System.nanoTime() }
        override suspend fun key(input: KeyInput) { done += when (input) { is KeyInput.Text -> input.text; is KeyInput.Special -> input.key.domKey } }
        override suspend fun clearField(text: String): Int? { if (clears) done += "clear, $text" else super.clearField(text); return most }
        override suspend fun edit(key: dev.dockside.device.EditKey) { if (clears) done += "$key" else super.edit(key) }
        override suspend fun phone(event: dev.dockside.device.PhoneEvent) { if (clears) done += "$event" else super.phone(event) }
        override suspend fun button(button: HardwareButton) {}
        override suspend fun rotate(orientation: Orientation) {}
        override val unfolded get() = folds
        override suspend fun fold(angle: Int) { if (angle == 1) throw IllegalStateException("It is stuck."); done += "fold $angle"; folds.value = angle >= 90 }
    }

    init {
        val devices = ctx.service(DeviceManager) { DeviceManager(it, listOf(object : DeviceProvider {
            override val platform = DevicePlatform.IOS
            override suspend fun unavailableReason(): String? = null
            override suspend fun list() = listOf(phone)
            override suspend fun boot(device: DeviceDescriptor) = device
            override suspend fun shutdown(device: DeviceDescriptor) {}
            override fun openSession(device: DeviceDescriptor, scope: CoroutineScope) = FakeSession(device, scope)
        })) }
        runBlocking { devices.show(phone, 20.seconds) }
    }

    private fun call(tool: String, args: String): String = runBlocking { DocksideTools.call(ctx, tool, Json.parseToJsonElement(args).jsonObject).text }

    @Test
    fun `empties the field before typing, only when asked`() {
        assertEquals("Typed 2 characters.", call("rn_type_text", """{"text":"ab","screen":false}"""))
        assertEquals("Cleared the field. Typed 2 characters.", call("rn_type_text", """{"text":"cd","clear":true,"screen":false}"""))
        assertEquals("Cleared the field.", call("rn_type_text", """{"text":"","clear":true,"screen":false}"""))
        assertEquals(listOf("ab", "clear, cd", "clear, "), done)
        most = 300
        assertTrue("says what it may have left", "300" in call("rn_type_text", """{"text":"","clear":true,"screen":false}"""))
        val events = runBlocking { dev.dockside.timeline.TimelineService.getInstance(ctx).events(0) }.map { it.title }
        assertEquals(listOf("Typed \"ab\"", "Cleared the field", "Typed \"cd\"", "Cleared the field", "Cleared the field"), events)
    }

    @Test
    fun `leaves the field alone when what to type is not known, and types nothing where it cannot be emptied`() {
        assertThrows(ToolError::class.java) { call("rn_type_text", """{"text":"{{secret:NOT_THERE}}","clear":true,"screen":false}""") }
        clears = false
        assertThrows(ToolError::class.java) { call("rn_type_text", """{"text":"ab","clear":true,"screen":false}""") }
        assertTrue("$done", done.isEmpty())
    }

    @Test
    fun `holds the finger as long as asked, and always lifts it`() {
        assertEquals("Held (0.5, 0.5) for 300 ms.", call("rn_tap", """{"x":0.5,"y":0.5,"hold_ms":300,"screen":false}"""))
        assertEquals(listOf("DOWN", "UP"), done)
        assertTrue("held", at[1] - at[0] >= 290_000_000)
        for (hold in listOf("-1", "3001", "-0.5", "0.5")) assertThrows(ToolError::class.java) { call("rn_tap", """{"x":0.5,"y":0.5,"hold_ms":$hold,"screen":false}""") }
        assertEquals(2, done.size)
        runBlocking {
            val press = launch { DocksideTools.call(ctx, "rn_tap", Json.parseToJsonElement("""{"x":0.5,"y":0.5,"hold_ms":3000,"screen":false}""").jsonObject) }
            withTimeout(20.seconds) { while (done.size < 3) delay(5) }
            withTimeout(2.seconds) { press.cancelAndJoin() }
        }
        assertEquals("also when it is stopped", listOf("DOWN", "UP", "DOWN", "UP"), done)
    }

    @Test
    fun `takes a picture of the press without making it longer`() {
        val home = System.getProperty("user.home")
        val folder = java.nio.file.Files.createTempDirectory("home").toFile()
        System.setProperty("user.home", folder.path)
        try {
            val answer = call("rn_tap", """{"x":0.5,"y":0.5,"screenshot":true,"screen":false}""")
            assertTrue(answer, answer.startsWith("Tapped (0.5, 0.5). While pressed: ${folder.path}") && answer.endsWith(".png (1x1)"))
            // A capture takes this device 2 seconds.
            assertTrue("did not wait for a capture: ${at[1] - at[0]}", at[1] - at[0] in 290_000_000..1_900_000_000)
        } finally {
            System.setProperty("user.home", home)
            folder.deleteRecursively()
        }
    }

    @Test
    fun `presses one after the other`() = runBlocking {
        val press = Json.parseToJsonElement("""{"x":0.5,"y":0.5,"hold_ms":100,"screen":false}""").jsonObject
        val swipe = Json.parseToJsonElement("""{"fromX":0.5,"fromY":0.5,"toX":0.5,"toY":0.1,"durationMs":64,"screen":false}""").jsonObject
        listOf("rn_tap" to press, "rn_swipe" to swipe, "rn_tap" to press).map { (tool, args) -> launch { DocksideTools.call(ctx, tool, args) } }.forEach { it.join() }
        assertEquals("$done", List(3) { listOf("DOWN", "UP") }.flatten(), done.filter { it != "MOVE" })
    }

    @Test
    fun `copies a frame again when the stream drew over it`() {
        val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)
        fun frame(seq: Long) = dev.dockside.device.Frame(image, seq, 0)
        // Read before and after each copy: the first copy took too long, the second did not.
        val reads = ArrayDeque(listOf(1L, 3L, 4L, 5L))
        val state = MutableStateFlow<dev.dockside.device.Frame?>(null)
        val frames = object : StateFlow<dev.dockside.device.Frame?> by state { override val value get() = frame(reads.removeFirst()) }
        assertEquals(4L, dev.dockside.recording.RecordingService.copyOfLatest(frames)?.seq)
        assertTrue(reads.isEmpty())
        // A stream too fast to copy from does not keep the finger down.
        var seq = 0L
        val fast = object : StateFlow<dev.dockside.device.Frame?> by state { override val value get() = frame(seq).also { seq += 3 } }
        var now = 0L
        assertEquals(null, dev.dockside.recording.RecordingService.copyOfLatest(fast) { now.also { now += 40_000_000 } })
        assertEquals("three tries of 40 ms", 6 * 3L, seq)
    }

    @Test
    fun `keeps a short hold on a phone, where a tap has no length`() {
        val press = dev.dockside.device.android.AdbSession.Companion::press
        assertEquals("input tap 5 6", press(5, 6, 5, 6, 300, false))
        assertEquals("input swipe 5 6 5 6 300", press(5, 6, 5, 6, 300, true))
        assertEquals("input swipe 5 6 5 6 500", press(5, 6, 5, 6, 500, false))
        assertEquals("input swipe 5 6 5 60 100", press(5, 6, 5, 60, 100, false))
    }

    @Test
    fun `selects all in the app, after what was typed before`() {
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        fun edit(key: dev.dockside.device.EditKey) = runBlocking { settings.edit(key, host) }
        ctx.service(DeviceManager) { error("made above") }.input { it.key(KeyInput.Text("ab")) }
        assertEquals(null, edit(dev.dockside.device.EditKey.SELECT_ALL).problem)
        assertEquals(listOf("ab", "SELECT_ALL"), done)
        clears = false
        assertEquals("Dockside cannot use the clipboard shortcuts on Phone.", edit(dev.dockside.device.EditKey.SELECT_ALL).problem)
        assertEquals("nothing more was pressed", 2, done.size)
    }

    @Test
    fun `sends calls and texts from a number`() {
        assertEquals("Sent a text from +33612345678.", call("rn_phone", """{"action":"text","number":"+33 (6) 12-34-56-78","text":"Your code is 1234"}"""))
        assertEquals("5551234 is calling.", call("rn_phone", """{"action":"call"}"""))
        assertEquals("No call from 5551234 is open now.", call("rn_phone", """{"action":"hang_up"}"""))
        assertTrue(call("rn_phone", """{"action":"text","text":"\uD83C\uDF89"}""").contains("Not as written"))
        assertEquals("one that arrives", "Sent a text from 5551234.", call("rn_phone", """{"action":"text","text":"\u263A\uFE0F"}"""))
        repeat(2) { done.removeLast() }
        assertEquals(listOf("Text(from=+33612345678, text=Your code is 1234)", "Call(from=5551234)", "HangUp(from=5551234)"), done)
        for (args in listOf("""{"action":"text"}""", """{"action":"ring"}""", """{"action":"call","number":"Ada"}""")) assertThrows(args, ToolError::class.java) { call("rn_phone", args) }
        clears = false
        assertThrows("a device that has none", ToolError::class.java) { call("rn_phone", """{"action":"call"}""") }
        assertEquals(3, done.size)
    }

    @Test
    fun `folds a phone that does`() {
        assertThrows("it does not", ToolError::class.java) { call("rn_fold", """{"to":"open"}""") }
        folds.value = false
        assertEquals("The hinge of Phone is at 180°. It shows its inner screen.", call("rn_fold", """{"to":"open"}"""))
        assertEquals("The hinge of Phone is at 0°. It shows its outer screen.", call("rn_fold", """{"to":"Closed"}"""))
        call("rn_fold", """{"to":"half-open"}""")
        call("rn_fold", """{"to":"120"}""")
        assertEquals(listOf("fold 180", "fold 0", "fold 90", "fold 120"), done)
        for (to in listOf("", "181", "-1", "ajar")) assertThrows(to, ToolError::class.java) { call("rn_fold", """{"to":"$to"}""") }
        runBlocking {
            val before = done.size
            val finger = DeviceManager.getInstance(ctx).finger
            finger.lock()
            val fold = async(kotlinx.coroutines.Dispatchers.IO) { call("rn_fold", """{"to":"open"}""") }
            kotlinx.coroutines.delay(300)
            assertEquals("a finger is down", before, done.size)
            finger.unlock()
            fold.await()
            assertEquals("fold 180", done.last())
        }
        assertEquals("Could not fold Phone: It is stuck.", assertThrows(ToolError::class.java) { call("rn_fold", """{"to":"1"}""") }.message)
    }

    @Test
    fun `stops waiting for a fold when another device is shown`() = runBlocking {
        val devices = DeviceManager.getInstance(ctx)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        devices.input { held.await() }
        val shown = devices.session.value!!
        val fold = devices.fold(shown, 180)
        devices.show(phone.copy(id = "two", name = "Other"), 20.seconds)
        assertEquals("Phone is no longer shown.", runCatching { kotlinx.coroutines.withTimeout(5_000) { fold.await() } }.exceptionOrNull()?.message)
        held.complete(Unit)
        assertEquals("asked for the one that was shown", "Phone is no longer shown.", runCatching { devices.fold(shown, 90).await() }.exceptionOrNull()?.message)
        devices.fold(devices.session.value!!, 0).await()
        assertEquals("the other one was not unfolded", listOf("fold 0"), done)
    }

    @Test
    fun `presses a key as often as asked, up to 100`() {
        call("rn_press_key", """{"key":"Backspace","screen":false}""")
        assertTrue(call("rn_press_key", """{"key":"Tab","times":3,"screen":false}""").contains("3 times"))
        assertEquals(listOf("Backspace", "Tab", "Tab", "Tab"), done)
        for (times in listOf("0", "101", "100.9", "100.00000000000000001", "1e999999999", "1e-999999999")) assertThrows(ToolError::class.java) { call("rn_press_key", """{"key":"Tab","times":$times,"screen":false}""") }
        assertEquals(4, done.size)
    }

    @Test
    fun `a shortcut has its turn among the keys, and reads the clipboard only then`() = runBlocking {
        val devices = DeviceManager.getInstance(ctx)
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        devices.input { delay(200); it.key(KeyInput.Text("a")) }
        val pasted = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { settings.edit(dev.dockside.device.EditKey.PASTE, host) }
        devices.input { it.key(KeyInput.Text("b")) }
        assertEquals("The clipboard holds no text.", pasted.await().problem)
        settings.edit(dev.dockside.device.EditKey.SELECT_ALL, host)
        assertEquals(listOf("a", "read", "b", "SELECT_ALL"), done)
        // Given up while it waited: it does not act later.
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        devices.input { held.await() }
        val gone = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { settings.edit(dev.dockside.device.EditKey.SELECT_ALL, host) }
        gone.cancel()
        gone.join()
        held.complete(Unit)
        settings.edit(dev.dockside.device.EditKey.PASTE, host)
        assertEquals(listOf("a", "read", "b", "SELECT_ALL", "read"), done)
    }

    @Test
    fun `a shortcut that nobody waits for any more ends, and lets the input go on`() = runBlocking {
        val devices = DeviceManager.getInstance(ctx)
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val never = object : dev.dockside.settings.DeviceSettingsService.HostClipboard by host {
            override suspend fun read(): String { asked.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        }
        val gone = async { settings.edit(dev.dockside.device.EditKey.PASTE, never) }
        asked.await()
        gone.cancel()
        gone.join()
        // One that runs into a time limit of its own.
        val slow = object : dev.dockside.settings.DeviceSettingsService.HostClipboard by host {
            override suspend fun read(): String = kotlinx.coroutines.withTimeout(10) { kotlinx.coroutines.awaitCancellation() }
        }
        assertEquals("The device did not answer.", settings.edit(dev.dockside.device.EditKey.PASTE, slow).problem)
        val typed = kotlinx.coroutines.CompletableDeferred<Unit>()
        devices.input { it.key(KeyInput.Text("a")); typed.complete(Unit) }
        kotlinx.coroutines.withTimeout(5_000) { typed.await() }
        assertEquals(listOf("a"), done)
    }

    @Test
    fun `a simulator that takes no input is not said to have pasted`() = runBlocking {
        clears = false
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        val text = object : dev.dockside.settings.DeviceSettingsService.HostClipboard by host { override suspend fun read() = "a" }
        assertTrue(settings.edit(dev.dockside.device.EditKey.PASTE, text).problem != null)
        assertEquals("nothing is typed", emptyList<String>(), done)
    }

    @Test
    fun `a screen that is only shown is not given the clipboard`() = runBlocking {
        interactive = false
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        assertEquals("Phone does not take input from Dockside now.", settings.edit(dev.dockside.device.EditKey.PASTE, host).problem)
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun `finds the selected text, also when the clipboard held it already`() = runBlocking {
        var clipboard = "old"
        suspend fun selected(selection: String?) = dev.dockside.settings.DeviceSettingsService.selected({ clipboard }, { clipboard = it; true }, 150.milliseconds) { selection?.let { clipboard = it } }
        assertEquals("new", selected("new"))
        assertEquals("the same again", "new", selected("new"))
        assertEquals("new", clipboard)
        assertEquals("nothing is selected", null, selected(null))
        assertEquals("and what was there is back", "new", clipboard)
        clipboard = ""
        assertEquals(null, selected(null))
        assertEquals("an image, for example, is not written over", "", clipboard)
    }

    @Test
    fun `a shortcut is not given to a device selected later`() = runBlocking {
        val devices = DeviceManager.getInstance(ctx)
        val settings = dev.dockside.settings.DeviceSettingsService.getInstance(ctx)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        devices.input { held.await() }
        val pasted = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { settings.edit(dev.dockside.device.EditKey.PASTE, host) }
        val first = devices.session.value
        devices.show(phone.copy(id = "other", name = "Other"), 20.seconds)
        assertTrue(devices.session.value !== first)
        held.complete(Unit)
        assertEquals("Phone is not shown any more.", pasted.await().problem)
        assertEquals(emptyList<String>(), done)
    }
}
