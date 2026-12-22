package dev.dockside.mcp

import dev.dockside.core.testContext
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.device.android.AndroidSdk
import dev.dockside.project.RunState
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusToolTest {
    private val phone = DeviceDescriptor("id", "iPhone 17", DevicePlatform.IOS, "iOS 27.2", running = true)

    @Test
    fun `an empty project says what is missing and what to do`() {
        val ctx = testContext("status")
        try {
            val text = runBlocking { DocksideTools.call(ctx, "rn_status", JsonObject(emptyMap())).text }
            assertTrue(text, text.startsWith("App: no React Native or Expo app found in this project. Open the app's own folder in the editor.\nDevice: none selected. Pick one with rn_list_devices"))
            assertTrue(text, "Running app: not connected. Start it with rn_run_app." in text)
            assertTrue(text, "\nAndroid SDK: " in text)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `the device says whether it is shown`() {
        assertEquals("Device: iPhone 17 (iOS 27.2), shown.", StatusTool.device(phone, SessionStatus.Streaming))
        assertEquals("Device: iPhone 17 (iOS 27.2), not shown: no helper", StatusTool.device(phone, SessionStatus.Failed("no helper")))
        assertEquals("Device: iPhone 17 (iOS 27.2), not shown. Show it with rn_select_device.", StatusTool.device(phone, null))
    }

    @Test
    fun `the app may be connected though Dockside did not start it, or its last run failed`() {
        assertEquals("Running app: connected.", StatusTool.running(RunState.Idle, true))
        assertEquals("Running app: connected.", StatusTool.running(RunState.Failed("old"), true))
        assertEquals("Running app: the last run failed: no scheme", StatusTool.running(RunState.Failed("no scheme"), false))
        assertEquals("Running app: being started (Building).", StatusTool.running(RunState.Working("Building"), true))
        assertTrue(StatusTool.running(RunState.Launched(phone, "a.b"), false).startsWith("Running app: launched, but not connected"))
    }

    @Test
    fun `Xcode gives its version, or why it cannot be used`() {
        assertEquals("Xcode: 27.3", StatusTool.xcode(0, "Xcode 27.3\nBuild version 27D1\n", ""))
        val tools = StatusTool.xcode(1, "", "xcode-select: error: tool 'xcodebuild' requires Xcode, but active developer directory '/Library/Developer/CommandLineTools' is a command line tools instance\n")
        assertTrue(tools, tools.startsWith("Xcode: not usable (tool 'xcodebuild' requires Xcode"))
        assertTrue(StatusTool.xcode(1, "", "").startsWith("Xcode: not usable. iOS simulators need Xcode"))
    }

    @Test
    fun `an Android SDK without adb is told apart from none`() {
        val root = Files.createTempDirectory("sdk").toFile()
        try {
            assertTrue(StatusTool.android(null).startsWith("Android SDK: not found."))
            assertEquals("Android SDK: $root, without adb. Install its Platform-Tools.", StatusTool.android(AndroidSdk(root)))
            fun tool(path: String) = root.resolve(path).apply { parentFile.mkdirs(); writeText(""); setExecutable(true) }
            tool("platform-tools/adb")
            assertTrue(StatusTool.android(AndroidSdk(root)).startsWith("Android SDK: $root, without the emulator"))
            tool("emulator/emulator")
            assertEquals("Android SDK: $root", StatusTool.android(AndroidSdk(root)))
        } finally {
            root.deleteRecursively()
        }
    }
}
