package dev.dockside.device.android

import org.junit.Assert.assertEquals
import org.junit.Test

class EmulatorTextTest {
    @Test
    fun `a long text is typed in pieces the emulator takes`() {
        assertEquals(listOf("Ada"), pieces("Ada"))
        assertEquals(listOf("ada.lovelace", "@example.co", "m"), pieces("ada.lovelace@example.com"))
        assertEquals("a capital or a symbol takes Shift too", listOf("S3cret!Pa", "ss#word$20", "26%"), pieces("S3cret!Pass#word$2026%"))
        assertEquals(emptyList<String>(), pieces(""))
    }

    @Test
    fun `what no key types is on its own, and not cut in two`() {
        assertEquals(listOf("d", "é", "j", "à", " vu ", "\uD83D\uDE80", " now"), pieces("déjà vu \uD83D\uDE80 now"))
    }
}
