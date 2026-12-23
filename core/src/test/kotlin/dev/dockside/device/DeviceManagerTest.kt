package dev.dockside.device

import dev.dockside.core.testContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DeviceManagerTest {
    private val ctx = testContext("devices")
    private val phone = DeviceDescriptor("one", "Phone", DevicePlatform.IOS, "26.0", running = true)
    private val tablet = DeviceDescriptor("two", "Tablet", DevicePlatform.IOS, "26.0", running = true)
    private val opened = CopyOnWriteArrayList<FakeSession>()
    /** What the next sessions do when they start. */
    @Volatile private var onStart: suspend (FakeSession) -> Unit = { it.stream() }

    private inner class FakeSession(device: DeviceDescriptor, scope: CoroutineScope) : BaseDeviceSession(device, scope) {
        override val capabilities = SessionCapabilities(true, false, false, emptySet(), "fake")
        fun stream() = publish(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB))
        fun refuse(message: String) = fail(message)
        /** Its first frame comes a moment after it started, as a device's does. */
        override suspend fun start() { scope.launch { delay(200); onStart(this@FakeSession) } }
        override suspend fun touch(event: TouchEvent) {}
        override suspend fun key(input: KeyInput) {}
        override suspend fun button(button: HardwareButton) {}
        override suspend fun rotate(orientation: Orientation) {}
    }

    private val providers = listOf(object : DeviceProvider {
        override val platform = DevicePlatform.IOS
        override suspend fun unavailableReason(): String? = null
        override suspend fun list() = listOf(phone, tablet)
        override suspend fun boot(device: DeviceDescriptor): DeviceDescriptor { delay(200); return device }
        override suspend fun shutdown(device: DeviceDescriptor) {}
        override fun openSession(device: DeviceDescriptor, scope: CoroutineScope) = FakeSession(device, scope).also { opened += it }
    })
    private val manager = DeviceManager(ctx, providers)

    @After
    fun tearDown() {
        manager.close()
        ctx.close()
    }

    @Test
    fun `finds a device that nobody listed, without selecting the one used last`() = runBlocking {
        manager.show(phone, 20.seconds)
        val again = DeviceManager(ctx, providers)
        try {
            assertEquals(tablet, again.find("two"))
            assertEquals(null, again.find("three"))
            delay(300)
            assertEquals(null, again.selected.value)
            // It would have been selected by a refresh.
            again.refresh().join()
            withTimeout(20.seconds) { while (again.selected.value == null) delay(10) }
            assertEquals(phone, again.selected.value)
        } finally {
            again.close()
        }
    }

    @Test
    fun `a problem that was solved goes away when checked again, and its devices are listed`() = runBlocking {
        var reason: String? = "no SDK"
        val again = DeviceManager(ctx, listOf(object : DeviceProvider by providers.single() {
            override suspend fun unavailableReason() = reason
        }))
        try {
            // Nobody listed the devices before.
            assertEquals(listOf("no SDK"), again.currentProblems())
            assertEquals(emptyList<DeviceDescriptor>(), again.devices.value)
            reason = null
            assertEquals(emptyList<String>(), again.currentProblems())
            assertEquals(listOf(phone, tablet), again.devices.value)
            assertEquals(null, again.selected.value)
        } finally {
            again.close()
        }
    }

    @Test
    fun `a check that takes too long says so instead of repeating old problems`() = runBlocking {
        var wait = 0L
        val again = DeviceManager(ctx, listOf(object : DeviceProvider by providers.single() {
            override suspend fun unavailableReason(): String { delay(wait); return "no SDK" }
        }))
        try {
            assertEquals(listOf("no SDK"), again.currentProblems())
            wait = 60_000
            val problem = again.currentProblems(200.milliseconds).single()
            assertTrue(problem, problem.startsWith("the devices could not be listed within 200ms"))
        } finally {
            again.close()
        }
    }

    @Test
    fun `showing the device that is shown already waits for its new session`() = runBlocking {
        assertEquals(SessionStatus.Streaming, manager.show(phone, 20.seconds))
        val first = manager.session.value
        assertEquals(SessionStatus.Streaming, manager.show(phone, 20.seconds))
        val second = manager.session.value
        assertNotSame(first, second)
        assertSame(opened.last(), second)
        assertEquals(SessionStatus.Streaming, second!!.status.value)
    }

    @Test
    fun `showing the same device twice at once ends with one session for both`() = runBlocking {
        manager.show(phone, 20.seconds)
        val shown = List(2) { CopyOnWriteArrayList<DeviceSession?>() }
        val both = shown.map { launch { manager.show(phone, 20.seconds); it += manager.session.value } }
        both.forEach { it.join() }
        assertSame(shown[0].single(), shown[1].single())
        assertSame(opened.last(), manager.session.value)
        assertEquals(SessionStatus.Streaming, manager.session.value!!.status.value)
    }

    @Test
    fun `a selection made while waiting for the first frame is waited for too`() = runBlocking {
        // The first session never streams; selecting again opens one that does.
        onStart = {}
        val shown = async { manager.show(phone, 20.seconds) }
        withTimeout(20.seconds) { while (opened.isEmpty()) delay(10) }
        delay(300)
        onStart = { it.stream() }
        manager.select(phone)
        assertEquals(SessionStatus.Streaming, shown.await())
        assertEquals(2, opened.size)
        assertSame(opened.last(), manager.session.value)
        assertEquals(SessionStatus.Streaming, manager.session.value!!.status.value)
    }

    @Test
    fun `a device that cannot be shown says why, also when another one was streaming`() = runBlocking {
        manager.show(phone, 20.seconds)
        onStart = { it.refuse("no screen") }
        assertEquals(SessionStatus.Failed("no screen"), manager.show(tablet, 20.seconds))
    }

    @Test
    fun `a device that does not stream in time is neither shown nor failed`() = runBlocking {
        onStart = {}
        assertEquals(null, manager.show(phone, 800.milliseconds))
        assertTrue(opened.isNotEmpty())
    }
}
