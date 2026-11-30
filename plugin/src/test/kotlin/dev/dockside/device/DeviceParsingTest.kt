package dev.dockside.device

import dev.dockside.device.android.Adb
import dev.dockside.device.android.AvdReader
import dev.dockside.device.android.RunningEmulators
import dev.dockside.device.ios.Simctl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceParsingTest {
    @Test
    fun `parses simctl device list keeping only iOS runtimes`() {
        val json = """
            {"devices": {
              "com.apple.CoreSimulator.SimRuntime.iOS-27-2": [
                {"udid": "A", "name": "iPhone 18 Pro", "state": "Booted", "isAvailable": true},
                {"udid": "B", "name": "iPad Air", "state": "Shutdown", "isAvailable": true},
                {"udid": "C", "name": "Broken", "state": "Shutdown", "isAvailable": false}
              ],
              "com.apple.CoreSimulator.SimRuntime.watchOS-12-0": [
                {"udid": "W", "name": "Watch", "state": "Shutdown", "isAvailable": true}
              ]
            }}
        """.trimIndent()
        val devices = Simctl.parseDeviceList(json)
        assertEquals(listOf("A", "B"), devices.map { it.id })
        assertTrue(devices[0].running)
        assertEquals("iOS 27.2", devices[0].osVersion)
    }

    @Test
    fun `extracts runtime versions`() {
        assertEquals("27.2", Simctl.runtimeVersion("com.apple.CoreSimulator.SimRuntime.iOS-27-2"))
        assertEquals("18.0.1", Simctl.runtimeVersion("com.apple.CoreSimulator.SimRuntime.iOS-18-0-1"))
        assertEquals("27.2", Simctl.runtimeVersion("com.apple.CoreSimulator.SimRuntime.iOS-27-2-iPhone19-4"))
        assertNull(Simctl.runtimeVersion("com.apple.CoreSimulator.SimRuntime.tvOS-27-2"))
    }

    @Test
    fun `parses emulator discovery file`() {
        val ini = AvdReader.parseIni(
            """
            port.serial=5554
            port.adb=5555
            avd.id=Medium_Phone_API_37.0
            avd.name=Medium Phone API 37.0
            grpc.port=8554
            grpc.token=secret
            """.trimIndent(),
        )
        val emulator = RunningEmulators.parse(42, ini)!!
        assertEquals("emulator-5554", emulator.serial)
        assertEquals("Medium_Phone_API_37.0", emulator.avdName)
        assertEquals(8554, emulator.grpcPort)
        assertEquals("secret", emulator.grpcToken)
        assertFalse(emulator.usesJwt)
        assertNull(RunningEmulators.parse(1, emptyMap()))
    }

    @Test
    fun `parses wm size preferring override`() {
        assertEquals(1080 to 2400, Adb.parseWmSize("Physical size: 1080x2400\n"))
        assertEquals(720 to 1600, Adb.parseWmSize("Physical size: 1080x2400\nOverride size: 720x1600\n"))
        assertNull(Adb.parseWmSize("error"))
    }

    @Test
    fun `maps characters to HID strokes`() {
        assertEquals(HidKeys.Stroke(0x04, false), HidKeys.strokeFor('a'))
        assertEquals(HidKeys.Stroke(0x04, true), HidKeys.strokeFor('A'))
        assertEquals(HidKeys.Stroke(0x1F, true), HidKeys.strokeFor('@'))
        assertEquals(HidKeys.Stroke(0x27, false), HidKeys.strokeFor('0'))
        assertEquals(HidKeys.Stroke(0x2C, false), HidKeys.strokeFor(' '))
        assertNull(HidKeys.strokeFor('é'))
    }

    @Test
    fun `display to native mapping round trips for every rotation`() {
        val p = TouchPoint(0.2, 0.7)
        for (turns in 0..3) {
            val back = nativeToDisplayed(displayedToNative(p, turns), turns)
            assertEquals(p.x, back.x, 1e-9)
            assertEquals(p.y, back.y, 1e-9)
        }
        // Rotated a quarter turn clockwise, the displayed top-left corner is the native bottom-left.
        assertEquals(TouchPoint(0.0, 1.0), displayedToNative(TouchPoint(0.0, 0.0), 1))
    }

    @Test
    fun `sets the bundler location in an app's preferences, keeping other settings`() {
        val created = dev.dockside.device.android.Adb.withDebugHttpHost(null, "localhost:8095")
        assertTrue(created.contains("<string name=\"debug_http_host\">localhost:8095</string>"))
        val existing = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <boolean name=\"fps_debug\" value=\"true\" />\n    <string name=\"debug_http_host\">10.0.2.2:8081</string>\n</map>\n"
        val replaced = dev.dockside.device.android.Adb.withDebugHttpHost(existing, "localhost:8095")
        assertTrue(replaced.contains("fps_debug"))
        assertTrue(replaced.contains("localhost:8095"))
        assertTrue(!replaced.contains("10.0.2.2:8081"))
        assertEquals(1, Regex("debug_http_host").findAll(replaced).count())
        val added = dev.dockside.device.android.Adb.withDebugHttpHost("<?xml version='1.0' ?>\n<map>\n    <boolean name=\"x\" value=\"true\" />\n</map>\n", "localhost:9000")
        assertTrue(added.contains("name=\"x\"") && added.contains("localhost:9000</string>\n</map>"))
        assertTrue(dev.dockside.device.android.Adb.withDebugHttpHost("<map />", "localhost:1").contains("<map>\n    <string name=\"debug_http_host\">localhost:1</string>\n</map>"))
    }
}
