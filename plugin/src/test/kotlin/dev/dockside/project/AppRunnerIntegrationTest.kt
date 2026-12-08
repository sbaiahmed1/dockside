package dev.dockside.project

import dev.dockside.host.getInstance
import dev.dockside.ide.DocksideSettings
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO

/**
 * Builds, installs and launches `examples/expo-app` on a real device, then runs again and expects
 * the fingerprint cache to skip the build. Opt in with `DOCKSIDE_DEVICE_TESTS=1`;
 * `DOCKSIDE_TEST_PLATFORM=ios|android`, `DOCKSIDE_TEST_DEVICE=<udid|avd>`.
 */
class AppRunnerIntegrationTest : BasePlatformTestCase() {
    fun testBuildsInstallsAndLaunchesExpoApp() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }
        DocksideSettings.getInstance(project).state.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        DocksideSettings.getInstance(project).state.metroPort = 8094
        // This test covers building and launching; the debugger is covered by AppRuntimeIntegrationTest.
        dev.dockside.debugger.DebugService.getInstance(project).autoAttach = false

        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }

        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        try {
            val first = System.currentTimeMillis()
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue(
                "first run: ${runner.state.value}\nMetro output:\n${metro.outputTail()}\nBuild output:\n${runner.lastBuildOutput}",
                runner.state.value is RunState.Launched,
            )
            println("First run took ${(System.currentTimeMillis() - first) / 1000}s")

            waitUntil(20_000) { false }
            devices.session.value?.frames?.value?.let { ImageIO.write(it.image, "png", File(out, "app-${platform.name.lowercase()}-first.png")) }

            val second = System.currentTimeMillis()
            runner.run()
            waitUntil(10 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            val secondSeconds = (System.currentTimeMillis() - second) / 1000
            println("Second run took ${secondSeconds}s")
            assertTrue("second run: ${runner.state.value}", runner.state.value is RunState.Launched)
            assertTrue("second run should skip the native build, took ${secondSeconds}s", secondSeconds < 90)

            waitUntil(15_000) { false }
            devices.session.value?.frames?.value?.let { ImageIO.write(it.image, "png", File(out, "app-${platform.name.lowercase()}-second.png")) }
            assertTrue("reload broadcast", runBlocking { metro.broadcast("reload") })
        } finally {
            metro.stop()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
