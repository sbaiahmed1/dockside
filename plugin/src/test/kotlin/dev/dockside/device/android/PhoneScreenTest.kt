package dev.dockside.device.android

import junit.framework.TestCase

class PhoneScreenTest : TestCase() {
    fun testTheVideoIsScaledToAtMost1280AndMultiplesOf16() {
        assertEquals(640 to 1280, PhoneScreen.videoSize(1080, 2160))
        assertEquals(576 to 1280, PhoneScreen.videoSize(1080, 2400))
        assertEquals(1280 to 576, PhoneScreen.videoSize(2400, 1080))
        assertEquals(480 to 800, PhoneScreen.videoSize(480, 800))
    }

    fun testTextIsOneShellWord() {
        assertEquals("'it'\\''s%sme'", AdbShell.quote("it's%sme"))
    }
}
