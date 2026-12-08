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
 * Runs one flavour of a real app with flavours and checks that flavour's app is built, installed
 * and launched. Opt in with `DOCKSIDE_FLAVOR_APP=<app folder>` and `DOCKSIDE_FLAVOR=<name>`;
 * `DOCKSIDE_TEST_PLATFORM=ios|android`, `DOCKSIDE_TEST_DEVICE=<udid|serial>`.
 */
class FlavorRunIntegrationTest : BasePlatformTestCase() {
    fun testRunsTheChosenFlavour() {
        val appPath = System.getenv("DOCKSIDE_FLAVOR_APP") ?: return
        val flavorName = System.getenv("DOCKSIDE_FLAVOR") ?: return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }
        val settings = DocksideSettings.getInstance(project).state
        settings.appRoot = File(appPath).canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        settings.metroPort = 8095
        dev.dockside.debugger.DebugService.getInstance(project).autoAttach = false

        val flavors = FlavorService.getInstance(project)
        val found = runBlocking { flavors.refresh() }
        assertNotNull("flavours of $appPath", found)
        assertNotNull("flavour $flavorName in ${found!!.flavors}", found.named(flavorName))
        flavors.select(flavorName)
        assertEquals(flavorName, flavors.current()!!.name)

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
            val started = System.currentTimeMillis()
            runner.run()
            waitUntil(60 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            val state = runner.state.value
            assertTrue("run: $state\nMetro output:\n${metro.outputTail()}\nBuild output:\n${runner.lastBuildOutput}", state is RunState.Launched)
            val appId = (state as RunState.Launched).appId
            println("FLAVOR RUN $flavorName launched $appId in ${(System.currentTimeMillis() - started) / 1000}s")
            println("FLAVOR IDENTITY ${runner.identity}")
            waitUntil(25_000) { false }
            devices.session.value?.frames?.value?.let { ImageIO.write(it.image, "png", File(out, "flavor-$flavorName-${platform.name.lowercase()}.png")) }

            // Same flavour, nothing native changed: no build (version numbers made from the clock do not count).
            val again = System.currentTimeMillis()
            val before = runner.state.value
            runner.run()
            // A new state object: not the first run's Launched (equal by value when the same app is launched).
            waitUntil(30 * 60_000L) { runner.state.value.let { it !== before && (it is RunState.Launched || it is RunState.Failed) } }
            val seconds = (System.currentTimeMillis() - again) / 1000
            println("FLAVOR SECOND RUN ${runner.state.value} in ${seconds}s; ${runner.buildNote.value}")
            assertEquals(appId, (runner.state.value as? RunState.Launched)?.appId)
            assertTrue("the second run should skip the native build, took ${seconds}s", seconds < 90)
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
