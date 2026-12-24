package dev.dockside.recording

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
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.seconds

class RecordingTouchesTest {
    private val ctx = testContext("recording-touches")
    private val phone = DeviceDescriptor("one", "Phone", DevicePlatform.IOS, "27.3", running = true)
    private lateinit var session: FakeSession

    @After
    fun close() = ctx.close()

    /** Sends one blue frame and then only what [show] is told, as a simulator whose screen stays the same. */
    private inner class FakeSession(device: DeviceDescriptor, scope: CoroutineScope) : BaseDeviceSession(device, scope) {
        override val capabilities = SessionCapabilities(true, false, false, emptySet(), "fake")
        override suspend fun start() = show(Color.BLUE)
        fun show(color: Color) = publish(BufferedImage(200, 400, BufferedImage.TYPE_INT_RGB).apply { createGraphics().apply { this.color = color; fillRect(0, 0, 200, 400); dispose() } })
        override suspend fun touch(event: TouchEvent) = touched(event)
        override suspend fun key(input: KeyInput) {}
        override suspend fun button(button: HardwareButton) {}
        override suspend fun rotate(orientation: Orientation) {}
    }

    init {
        val devices = ctx.service(DeviceManager) { DeviceManager(it, listOf(object : DeviceProvider {
            override val platform = DevicePlatform.IOS
            override suspend fun unavailableReason(): String? = null
            override suspend fun list() = listOf(phone)
            override suspend fun boot(device: DeviceDescriptor) = device
            override suspend fun shutdown(device: DeviceDescriptor) {}
            override fun openSession(device: DeviceDescriptor, scope: CoroutineScope) = FakeSession(device, scope).also { session = it }
        })) }
        runBlocking { devices.show(phone, 20.seconds) }
    }

    private suspend fun tap(x: Double, y: Double) {
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(x, y))))
        delay(30)
        session.touch(TouchEvent(TouchPhase.UP, listOf(TouchPoint(x, y))))
    }

    private fun marked(jpeg: ByteArray, x: Int = 50, y: Int = 100) = Color(ImageIO.read(ByteArrayInputStream(jpeg)).getRGB(x, y)).red > 50

    /** What a recording holds while [act] runs. */
    private fun recorded(shorten: Boolean = false, act: suspend () -> Unit): List<RecordingService.Encoded> = runBlocking {
        val out = CopyOnWriteArrayList<RecordingService.Encoded>()
        val job = launch(Dispatchers.Default) { RecordingService.getInstance(ctx).record(shorten) { out += it } }
        withTimeout(5_000) { while (out.isEmpty()) delay(5) }
        delay(100)
        act()
        job.cancelAndJoin()
        out
    }

    @Test
    fun `a recording shows a tap that changes nothing on the screen, then its end`() {
        val frames = recorded { tap(0.25, 0.25); delay(700) }
        assertEquals(listOf(false, true, false), frames.map { marked(it.jpeg) }.fold(listOf<Boolean>()) { all, now -> if (all.lastOrNull() == now) all else all + now })
        assertTrue("only there", frames.none { marked(it.jpeg, x = 150, y = 300) })
        // Until it was stopped, though the screen had not changed for a while.
        assertTrue(frames.last().timestampMicros - frames.first().timestampMicros > 750_000)
    }

    @Test
    fun `without the setting it does not`() {
        ctx.settings.state.showTouchesInRecordings = false
        assertTrue(recorded { tap(0.25, 0.25); delay(300) }.none { marked(it.jpeg) })
    }

    @Test
    fun `a recording ends with the screen the app settles on`() {
        val frames = recorded { session.show(Color.GREEN); session.show(Color.RED); delay(200) }
        assertTrue(Color(ImageIO.read(ByteArrayInputStream(frames.last().jpeg)).getRGB(50, 50)).red > 200)
    }

    @Test
    fun `a change just before the stop is the end of it, also with still parts cut`() {
        for (shorten in listOf(false, true)) repeat(5) {
            runBlocking { session.show(Color.BLUE) }
            val frames = recorded(shorten) { session.show(Color.RED) }
            assertTrue(Color(ImageIO.read(ByteArrayInputStream(frames.last().jpeg)).getRGB(50, 50)).red > 200)
            // The encoder leaves out a picture that comes sooner.
            val times = frames.map { it.timestampMicros }
            assertTrue("$times", times.zipWithNext().all { (a, b) -> b - a >= 50_000 })
        }
    }

    @Test
    fun `the instant replay shows the tap too`() = runBlocking {
        val recording = RecordingService.getInstance(ctx)
        withTimeout(5_000) { while (recording.replayFrames().none { marked(it.jpeg) }) { tap(0.25, 0.25); delay(150) } }
        withTimeout(5_000) { while (marked(recording.replayFrames().last().jpeg)) delay(20) }
    }

    @Test
    fun `still parts are cut to a second, and a blinking cursor is still`() {
        val time = VideoTime(shorten = true)
        val width = 200
        val screen = IntArray(width * 400)
        fun with(vararg at: Int) = screen.copyOf().also { for (i in at) it[i] = 0x202020 }
        assertEquals(0L, time.of(screen, width, 0))
        assertNull(time.of(screen, width, 500_000))
        // As measured on a simulator, for a screen 200 wide: a tall thin line, and the blur of its JPEG around it.
        val cursor = with(*IntArray(18) { (100 + it) * width + 25 }).also { for (y in 98 until 120) for (x in 22..28) if (it[y * width + x] == 0) it[y * width + x] = 0x0C0C0C }
        assertNull("a cursor", time.of(cursor, width, 2_000_000))
        assertNull("the noise of a JPEG", time.of(IntArray(screen.size) { 0x0A0A0A }, width, 3_000_000))
        assertEquals("ten seconds as one", 1_000_000L, time.of(with(5, 100), width, 10_000_000))
        assertEquals("then at its own pace", 1_300_000L, time.of(screen, width, 10_300_000))
        assertEquals(2_300_000L, time.end(60_000_000))

        // In landscape a cursor takes twice as much of the height.
        val turned = VideoTime(shorten = true)
        val wide = IntArray(400 * 200)
        fun line(x: IntRange, y: IntRange) = wide.copyOf().also { for (i in y) for (j in x) it[i * 400 + j] = 0x202020 }
        turned.of(wide, 400, 0)
        assertNull("a cursor in large text", turned.of(line(50..51, 40..65), 400, 2_000_000))
        assertEquals("a wider change", 1_000_000L, turned.of(line(50..56, 40..65), 400, 3_000_000))

        val early = VideoTime(shorten = true)
        assertEquals("a clock below 0", -20_000_000L, early.of(screen, width, -20_000_000))
        assertEquals(-19_000_000L, early.of(with(5, 100), width, -10_000_000))
        assertEquals(-18_000_000L, early.end(-1_000_000))

        val whole = VideoTime(shorten = false)
        assertEquals(0L, whole.of(screen, width, 0))
        assertEquals(10_000_000L, whole.of(screen, width, 10_000_000))
        assertEquals(60_000_000L, whole.end(60_000_000))
    }
}
