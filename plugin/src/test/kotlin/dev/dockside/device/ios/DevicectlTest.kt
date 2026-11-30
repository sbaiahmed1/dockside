package dev.dockside.device.ios

import junit.framework.TestCase

class DevicectlTest : TestCase() {
    /** The app's own arguments come after `--`, or devicectl reads `-RCT_jsLocation` as its `-t` option. */
    fun testAppArgumentsFollowTheEndOfOptions() {
        val command = Devicectl.launchCommand("UDID", "com.example", listOf("-RCT_jsLocation", "10.0.0.2:8081"), "exp+app://x", terminateExisting = true)
        assertEquals(
            listOf("xcrun", "devicectl", "device", "process", "launch", "--device", "UDID", "--terminate-existing",
                "--payload-url", "exp+app://x", "--", "com.example", "-RCT_jsLocation", "10.0.0.2:8081"),
            command,
        )
        assertFalse("--terminate-existing" in Devicectl.launchCommand("UDID", "com.example", emptyList(), "app://route", terminateExisting = false))
    }
}
