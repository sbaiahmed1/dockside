package dev.dockside.device.ios

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SimClipboardTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the program is written once, and again when it is damaged`() {
        val file = SimClipboard.program(folder.root.resolve("new"))!!
        assertTrue(file.canExecute())
        val written = file.readBytes()
        file.setLastModified(1_000_000)
        assertEquals(file, SimClipboard.program(file.parentFile))
        assertEquals("kept", 1_000_000, file.lastModified())
        file.writeBytes(written.copyOf(100))
        assertTrue(written.contentEquals(SimClipboard.program(file.parentFile)!!.readBytes()))
        assertEquals("nothing left over", listOf(file.name), file.parentFile.list()!!.toList())
    }
}
