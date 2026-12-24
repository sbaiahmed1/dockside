package dev.dockside.daemon.frames

import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.device.DeviceSession
import dev.dockside.device.Frame
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.Orientation
import dev.dockside.device.SessionCapabilities
import dev.dockside.device.SessionStatus
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class FrameServerTest {
    private class FakeSession : DeviceSession {
        override val device = DeviceDescriptor("fake", "Fake", DevicePlatform.IOS, "1", true)
        override val capabilities = SessionCapabilities(true, true, true, emptySet<HardwareButton>(), "fake")
        val frameFlow = MutableStateFlow<Frame?>(null)
        override val frames: StateFlow<Frame?> = frameFlow
        override val status: StateFlow<SessionStatus> = MutableStateFlow(SessionStatus.Streaming)
        val received = LinkedBlockingQueue<TouchEvent>()
        override suspend fun start() {}
        override suspend fun touch(event: TouchEvent) { received += event }
        override suspend fun key(input: KeyInput) {}
        override suspend fun button(button: HardwareButton) {}
        override suspend fun rotate(orientation: Orientation) {}
        override fun close() {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val session = FakeSession()
    private val viewports = LinkedBlockingQueue<Pair<Int, Int>>()
    private val server = FrameServer(
        scope,
        sessions = { MutableStateFlow(session) },
        input = { _, action -> scope.launch { action(session) } },
        setViewport = { w, h -> viewports += w to h },
    )
    private val http = HttpClient.newHttpClient()

    @After
    fun tearDown() {
        server.close()
        scope.cancel()
    }

    private class Received : WebSocket.Listener {
        val binary = LinkedBlockingQueue<ByteArray>()
        private val part = ByteArrayOutputStream()
        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            val bytes = ByteArray(data.remaining()).also { data.get(it) }
            part.write(bytes)
            if (last) {
                binary += part.toByteArray()
                part.reset()
            }
            webSocket.request(1)
            return null
        }
    }

    private fun connect(path: String = "/frames/main", key: String = server.key, origin: String = "vscode-webview://abc"): Pair<WebSocket, Received> {
        val listener = Received()
        val socket = http.newWebSocketBuilder().header("Origin", origin)
            .buildAsync(URI("ws://127.0.0.1:${server.port}$path?key=$key"), listener).join()
        return socket to listener
    }

    private fun jpeg(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR), "jpeg", it) }.toByteArray()

    private fun header(message: ByteArray) = ByteBuffer.wrap(message, 0, FrameServer.HEADER_SIZE)

    @Test
    fun `frames arrive with their header and the simulator's JPEG as it came`() {
        val (_, received) = connect()
        val bytes = jpeg(40, 80)
        for (seq in 1L..3L) {
            session.frameFlow.value = Frame(BufferedImage(40, 80, BufferedImage.TYPE_INT_RGB), seq, 1_000_000L * seq * 16, rotation = 1, jpeg = bytes)
            Thread.sleep(50)
        }
        val messages = (1..3).map { received.binary.poll(5, TimeUnit.SECONDS) ?: fail("no frame $it") as ByteArray }
        messages.forEachIndexed { i, message ->
            val h = header(message)
            assertEquals(1, h.get().toInt())
            assertEquals(1, h.get().toInt())
            assertEquals(0, h.getShort().toInt())
            assertEquals(i + 1, h.getInt())
            assertEquals(40, h.getInt())
            assertEquals(80, h.getInt())
            assertEquals(i * 16, h.getInt())
            assertArrayEquals(bytes, message.copyOfRange(FrameServer.HEADER_SIZE, message.size))
        }
    }

    @Test
    fun `a frame without a JPEG is encoded`() {
        val (_, received) = connect()
        session.frameFlow.value = Frame(BufferedImage(120, 260, BufferedImage.TYPE_INT_ARGB), 7, 0)
        val message = received.binary.poll(5, TimeUnit.SECONDS)!!
        val image = ImageIO.read(message.inputStream(FrameServer.HEADER_SIZE, message.size - FrameServer.HEADER_SIZE))
        assertEquals(120, image.width)
        assertEquals(260, image.height)
    }

    @Test
    fun `a wrong key, origin or path is refused`() {
        fun refused(block: () -> Unit) = try {
            block()
            fail("connected")
        } catch (e: CompletionException) {
            assertTrue(e.cause.toString(), e.cause is java.net.http.WebSocketHandshakeException)
        }
        refused { connect(key = "nope") }
        refused { connect(origin = "http://evil.example") }
        refused { connect(path = "/frames/other") }
    }

    @Test
    fun `received, the viewport and visibility come back on the socket`() {
        val (socket, _) = connect()
        socket.sendText("""{"t":"touch","phase":"down","points":[{"x":0.25,"y":1.5}]}""", true).join()
        val touch = session.received.poll(5, TimeUnit.SECONDS)!!
        assertEquals(TouchPhase.DOWN, touch.phase)
        assertEquals(0.25, touch.points.single().x, 0.0)
        assertEquals(1.0, touch.points.single().y, 0.0)
        socket.sendText("""{"t":"viewport","w":600,"h":1300}""", true).join()
        assertEquals(600 to 1300, viewports.poll(5, TimeUnit.SECONDS))
        socket.sendText("""{"t":"visible","v":false}""", true).join()
    }

    @Test
    fun `a socket shows the device only while the panel is shown and its page says it is visible`() {
        fun counted(expected: Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (server.countedAsShown() != listOf(expected) && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(listOf(expected), server.countedAsShown())
        }
        val (socket, _) = connect()
        counted(true)
        // The extension says the panel is hidden: the page cannot keep it at full rate, whatever it says.
        server.setPanelVisible(false)
        counted(false)
        socket.sendText("""{"t":"visible","v":true}""", true).join()
        Thread.sleep(100)
        counted(false)
        server.setPanelVisible(true)
        counted(true)
        // Shown, but its page hidden (another window in front).
        socket.sendText("""{"t":"visible","v":false}""", true).join()
        counted(false)
    }

    @Test
    fun `encoding a panel-sized frame is fast`() {
        val image = BufferedImage(600, 1300, BufferedImage.TYPE_3BYTE_BGR)
        val g = image.createGraphics()
        for (i in 0 until 200) {
            g.color = java.awt.Color((i * 37) and 0xFFFFFF)
            g.fillRect((i * 13) % 600, (i * 29) % 1300, 80, 40)
        }
        g.dispose()
        FrameEncoder().use { encoder ->
            repeat(20) { encoder.encode(image) }
            val runs = 50
            val start = System.nanoTime()
            repeat(runs) { encoder.encode(image) }
            val ms = (System.nanoTime() - start) / 1e6 / runs
            println("JPEG encode of 600x1300: %.2f ms".format(ms))
            // The budget on a developer's Mac; shared CI runners are several times slower, so there it only catches a
            // pathological encoder (a frame several times over budget).
            val budget = if (System.getenv("CI") == "true") 100 else 25
            assertTrue("%.2f ms per frame (budget %d ms)".format(ms, budget), ms < budget)
        }
    }
}
