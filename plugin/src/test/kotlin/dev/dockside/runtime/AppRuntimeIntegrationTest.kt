package dev.dockside.runtime

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.InspectorService
import dev.dockside.logs.LogService
import dev.dockside.network.NetworkService
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.RunState
import dev.dockside.project.DocksideSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Runs `examples/expo-app` and exercises the features that talk to the running JavaScript:
 * runtime bridge, logs, element inspector, network, render outlines, router, previews and
 * device settings. The debugger has its own test (DebuggerIntegrationTest).
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest for the other variables).
 */
class AppRuntimeIntegrationTest : BasePlatformTestCase() {
    fun testRuntimeFeaturesAgainstRunningApp() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        DocksideSettings.getInstance(project).state.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        DocksideSettings.getInstance(project).state.metroPort = 8096

        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }

        val debug = DebugService.getInstance(project)
        debug.autoAttach = false
        val logs = LogService.getInstance(project)
        val network = NetworkService.getInstance(project)
        val bridge = RuntimeBridge.getInstance(project)
        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}\n${runner.lastBuildOutput}", runner.state.value is RunState.Launched)

            // Runtime bridge.
            waitUntil(120_000) { bridge.state.value is BridgeState.Connected }
            assertTrue("bridge: ${bridge.state.value}\nMetro:\n${metro.outputTail()}", bridge.state.value is BridgeState.Connected)
            waitUntil(30_000) { runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            assertEquals(JsonPrimitive("pong"), runBlocking { bridge.call("ping") })
            println("Connected to ${(bridge.state.value as BridgeState.Connected).target}")

            // Logs.
            runBlocking { bridge.evaluate("console.warn('dockside-log-check', 42, {a: 1})") }
            waitUntil(10_000) { logs.snapshot().any { it.text.contains("dockside-log-check") } }
            val entry = logs.snapshot().firstOrNull { it.text.contains("dockside-log-check") }
            assertNotNull("console message captured", entry)
            println("Log entry: ${entry!!.level} ${entry.text}")

            // Network.
            val port = metro.port!!
            // The Android emulator reaches this machine as 10.0.2.2.
            val host = if (platform == DevicePlatform.ANDROID) "10.0.2.2" else "127.0.0.1"
            runBlocking { bridge.evaluate("fetch('http://$host:$port/status?dockside-network-check=1').then(r => r.text())") }
            waitUntil(30_000) { network.all().any { it.url.contains("dockside-network-check") && it.finished } }
            var request = network.all().firstOrNull { it.url.contains("dockside-network-check") }
            if (request?.error?.contains("Failed to connect") == true) {
                // adb's reverse tunnel dropped (the adb server restarts on this host); Dockside restores
                // it within seconds, so retry once.
                println("Network: first request failed (${request.error}); retrying after the tunnel is restored")
                waitUntil(6_000) { false }
                runBlocking { bridge.evaluate("fetch('http://$host:$port/status?dockside-network-check=2').then(r => r.text())") }
                waitUntil(30_000) { network.all().any { it.url.contains("dockside-network-check=2") && it.finished } }
                request = network.all().firstOrNull { it.url.contains("dockside-network-check=2") }
            }
            assertNotNull("request captured via ${network.source}", request)
            assertEquals("status (error: ${request!!.error}, finished: ${request.finished})", 200, request.status)
            println("Network (${network.source}): ${request.method} ${request.url} -> ${request.status}, body=${runBlocking { network.loadBody(request) }}")

            // Element inspector: the title in the middle of the welcome screen.
            val inspection = runBlocking { InspectorService.getInstance(project).inspectAt(TouchPoint(0.5, 0.45)) }
            assertNotNull("inspection", inspection)
            println("Inspection: highlight=${inspection!!.highlight} components=${inspection.components.take(6)}")
            val primary = inspection.primary
            assertNotNull("a component with a source location", primary)
            assertTrue("source in the project: ${primary!!.location}", primary.location!!.file.contains("/examples/expo-app/src/"))

            // Render outlines: switch tabs to cause renders.
            assertEquals(JsonPrimitive(true), runBlocking { bridge.call("setRenderOutlines", JsonPrimitive(true)) })
            val renders = runBlocking {
                val first = async { withTimeoutOrNull(15.seconds) { bridge.messages.first { it.type == "renders" } } }
                kotlinx.coroutines.delay(300)
                // Navigating to another tab re-renders the tree; a deep link works on both platforms.
                val selected = devices.selected.value!!
                if (selected.platform == DevicePlatform.IOS) {
                    dev.dockside.device.ios.Simctl.openUrl(selected.id, "expoapp://explore")
                } else {
                    devices.android.adbFor(selected)!!.openUrl("expoapp://explore")
                }
                first.await()
            }
            assertNotNull("renders reported", renders)
            println("Renders: ${renders!!.payload.toString().take(300)}")
            runBlocking { bridge.call("setRenderOutlines", JsonPrimitive(false)) }

            // Router: the deep link above opened /explore; read it back, then navigate home.
            val router = dev.dockside.router.RouterService.getInstance(project)
            router.refresh()
            waitUntil(10_000) { router.current.value?.display == "/explore" }
            println("Route: ${router.current.value}, routes: ${router.routes.value}")
            assertEquals("/explore", router.current.value?.display)
            assertTrue(router.routes.value.containsAll(listOf("/", "/explore")))
            router.open("/")
            waitUntil(10_000) { router.current.value?.display == "/" }
            assertEquals("/", router.current.value?.display)

            // Component preview registered in src/components/hint-row.tsx.
            val previews = dev.dockside.preview.PreviewService.getInstance(project)
            val hintRow = File("../examples/expo-app/src/components/hint-row.tsx").canonicalPath
            val previewLine = File(hintRow).readLines().indexOfFirst { it.startsWith("preview(") } + 1
            val listed = runBlocking { previews.list() }
            println("Previews: $listed")
            val shown = runBlocking { previews.showAt(hintRow, previewLine) }
            assertEquals(dev.dockside.preview.PreviewResult.Shown, shown)
            waitUntil(2_000) { false }
            devices.session.value?.frames?.value?.let {
                javax.imageio.ImageIO.write(it.image, "png", File(File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }, "preview-${platform.name.lowercase()}.png"))
            }
            runBlocking { previews.close() }

            // Device settings: dark mode and back.
            val settings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
            runBlocking { settings.setAppearance(dev.dockside.settings.Appearance.DARK) }
            waitUntil(2_000) { false }
            devices.session.value?.frames?.value?.let {
                javax.imageio.ImageIO.write(it.image, "png", File(File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }, "dark-${platform.name.lowercase()}.png"))
            }
            runBlocking { settings.setAppearance(dev.dockside.settings.Appearance.LIGHT) }
            // Every device setting is checked by DeviceSettingsIntegrationTest.

        } finally {
            debug.autoAttach = false
            debug.detach()
            val sessions = com.intellij.xdebugger.XDebuggerManager.getInstance(project).debugSessions.toList()
            sessions.forEach { it.stop() }
            metro.stop()
            waitUntil(3_000) { com.intellij.xdebugger.XDebuggerManager.getInstance(project).debugSessions.isEmpty() }
            // Close the debug tabs so their consoles are released before the project is disposed.
            val contents = com.intellij.execution.ui.RunContentManager.getInstance(project)
            val executor = com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance()
            contents.allDescriptors.forEach { contents.removeRunContent(executor, it) }
            waitUntil(1_000) { false }
            // Stopped sessions keep their console until the user closes the tab; release them here.
            val editors = com.intellij.openapi.editor.EditorFactory.getInstance()
            val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            editors.allEditors
                .filter { documents.getFile(it.document)?.name == "JavaScript Console" }
                .forEach { editors.releaseEditor(it) }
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
