package dev.dockside.device.ios

import dev.dockside.util.Cli
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimctlExposeAppsTest {
    @Test
    fun `only a simulator that says so has it off`() {
        assertTrue(Simctl.isOff(Cli.Result(0, "0\n".toByteArray(), "")))
        assertFalse(Simctl.isOff(Cli.Result(0, "1\n".toByteArray(), "")))
        assertFalse("never set", Simctl.isOff(Cli.Result(1, ByteArray(0), "The domain/default pair of (com.apple.Accessibility, ApplicationAccessibilityEnabled) does not exist")))
    }
}
