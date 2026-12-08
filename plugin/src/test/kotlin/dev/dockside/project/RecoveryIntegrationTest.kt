package dev.dockside.project

import dev.dockside.host.getInstance
import dev.dockside.ide.DocksideSettings
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.logs.LogService
import dev.dockside.logs.NativeLogService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Checks that the bundler and the log streams recover by themselves: Dockside's bundler is killed
 * and must come back with the app reconnected and logging; the native log stream is ended and must
 * be started again. Runs on its own port so it never touches a bundler of an open IDE.
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest).
 */
class RecoveryIntegrationTest : BasePlatformTestCase() {
    fun testBundlerAndLogsRecover() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val settings = DocksideSettings.getInstance(project).state
        settings.appRoot = File("../examples/expo-app").canonicalPath
        settings.metroPort = 8095
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }
        DebugService.getInstance(project).autoAttach = false
        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        val bridge = RuntimeBridge.getInstance(project)
        val logs = LogService.getInstance(project)
        val native = NativeLogService.getInstance(project)
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}", runner.state.value is RunState.Launched)
            awaitBridge(bridge)
            assertLogs(bridge, logs, "before")

            // Kill Dockside's own bundler, as a crash would.
            val pid = Regex("""\d+""").find(runBlocking { dev.dockside.util.Cli.run("/usr/sbin/lsof", "-ti", "tcp:8095", "-sTCP:LISTEN") }.stdout)!!.value
            runBlocking { dev.dockside.util.Cli.run("kill", "-9", pid) }
            waitUntil(10_000) { metro.state.value !is MetroState.Running }
            println("Bundler killed: ${metro.state.value}")
            waitUntil(180_000) { metro.state.value is MetroState.Running }
            assertTrue("bundler restarted: ${metro.state.value}", metro.state.value is MetroState.Running)
            awaitBridge(bridge)
            assertLogs(bridge, logs, "after-restart")
            println("Bundler restarted on ${(metro.state.value as MetroState.Running).port}; app reconnected and logging")

            // End the native log stream; it must be started again.
            waitUntil(20_000) { native.process.value != null }
            val first = native.process.value
            assertNotNull("native log stream", first)
            first!!.destroyProcess()
            waitUntil(20_000) { native.process.value.let { it != null && it !== first && !it.isProcessTerminated } }
            assertTrue("native log stream started again", native.process.value.let { it != null && it !== first && !it.isProcessTerminated })
            println("Native log stream restarted")
        } finally {
            metro.stop()
            settings.metroPort = 0
        }
    }

    private fun awaitBridge(bridge: RuntimeBridge) {
        waitUntil(120_000) {
            bridge.state.value is BridgeState.Connected &&
                runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong")
        }
        assertEquals("app connected", JsonPrimitive("pong"), runBlocking { bridge.call("ping") })
    }

    private fun assertLogs(bridge: RuntimeBridge, logs: LogService, tag: String) {
        runBlocking { bridge.evaluate("console.log('dockside-recovery-$tag')") }
        waitUntil(10_000) { logs.snapshot().any { "dockside-recovery-$tag" in it.text } }
        assertTrue("console.log captured ($tag)", logs.snapshot().any { "dockside-recovery-$tag" in it.text })
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
