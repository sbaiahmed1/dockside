package dev.dockside.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
import kotlinx.coroutines.runBlocking
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Renders the real device panel with a live device into a PNG. Opt in with `DOCKSIDE_DEVICE_TESTS=1`;
 * pick the platform with `DOCKSIDE_TEST_PLATFORM=ios|android` (default ios).
 */
class DevicePanelRenderTest : BasePlatformTestCase() {
    fun testRendersLiveDevice() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        val helper = File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absoluteFile
        System.setProperty("dockside.simHelper", helper.path)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }

        val manager = DeviceManager.getInstance(project)
        runBlocking { manager.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = manager.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }

        val panel = DevicePanel(project, testRootDisposable)
        // The light test project is shared between test classes: wait for a session opened now.
        val previous = manager.session.value
        manager.select(device)
        waitUntil(240_000) {
            val session = manager.session.value
            session != null && session !== previous &&
                (session.frames.value != null || session.status.value is SessionStatus.Failed)
        }
        val status = manager.session.value?.status?.value
        assertTrue("session: $status", status is SessionStatus.Streaming)

        panel.setSize(420, 900)
        layoutRecursively(panel)
        waitUntil(5_000) { panel.screen.frame != null }
        // Let a frame sized for the viewport arrive.
        val start = System.currentTimeMillis()
        waitUntil(3_000) { System.currentTimeMillis() - start > 2_000 }
        layoutRecursively(panel)

        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        panel.paint(g)
        g.dispose()
        ImageIO.write(image, "png", File(out, "panel-${platform.name.lowercase()}.png"))

        // Instant replay of the frames streamed so far, encoded by the helper.
        val recordings = dev.dockside.recording.RecordingService.getInstance(project)
        val swipe = System.currentTimeMillis()
        waitUntil(3_000) { System.currentTimeMillis() - swipe > 2_500 }
        val replay = runBlocking { recordings.saveReplay() }
        try {
            assertTrue("replay file ${replay.length()} bytes", replay.length() > 1000)
            println("Replay: ${replay.name} (${replay.length()} bytes)")
        } finally {
            replay.copyTo(File(out, "replay-${platform.name.lowercase()}.mp4"), overwrite = true)
            replay.delete()
        }

        // Manual recording: frames are streamed to the encoder while recording.
        recordings.startRecording()
        val recordStart = System.currentTimeMillis()
        waitUntil(4_000) { System.currentTimeMillis() - recordStart > 3_000 }
        val recording = runBlocking { recordings.stopRecording() }
        try {
            assertTrue("recording file ${recording.length()} bytes", recording.length() > 1000)
            println("Recording: ${recording.name} (${recording.length()} bytes)")
        } finally {
            recording.copyTo(File(out, "recording-${platform.name.lowercase()}.mp4"), overwrite = true)
            recording.delete()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    private fun layoutRecursively(component: Component) {
        component.doLayout()
        if (component is Container) component.components.forEach(::layoutRecursively)
    }
}
