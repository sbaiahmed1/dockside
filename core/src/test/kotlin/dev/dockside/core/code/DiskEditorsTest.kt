package dev.dockside.core.code

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DiskEditorsTest {
    @Test
    fun anEditReplacesTheRangeItWasComputedOn() = runBlocking {
        val file = File.createTempFile("dockside", ".json").apply { writeText("""{ "a": "1" }"""); deleteOnExit() }
        val changed = DiskEditors.edit("test", file.path) { text -> TextEdit(text.indexOf("\"1\""), 3, "\"2\"") }
        assertTrue(changed)
        assertEquals("""{ "a": "2" }""", file.readText())
    }

    @Test
    fun noEditLeavesTheFileAlone() = runBlocking {
        val file = File.createTempFile("dockside", ".json").apply { writeText("x"); deleteOnExit() }
        assertFalse(DiskEditors.edit("test", file.path) { null })
        assertEquals("x", file.readText())
    }
}
