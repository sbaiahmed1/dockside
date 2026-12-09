package dev.dockside.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageValuesTest {
    @Test
    fun `compact JSON is saved back compact`() {
        val original = """{"cart":"{\"items\":2}","_persist":{"version":-1,"rehydrated":true}}"""
        val edited = StorageValues.editable(original).replace("-1", "3")
        assertEquals("""{"cart":"{\"items\":2}","_persist":{"version":3,"rehydrated":true}}""", StorageValues.save(original, edited))
    }

    @Test
    fun `indented JSON and plain text are saved as written`() {
        val original = "{\n  \"a\": 1\n}"
        val edited = "{\n    \"a\": 2\n}"
        assertEquals(edited, StorageValues.save(original, edited))
        assertEquals("hello there", StorageValues.save("hello", "hello there"))
        assertEquals("42", StorageValues.save("41", "42"))
    }

    @Test
    fun `JSON is edited indented, and must stay JSON`() {
        assertEquals("[\n  1,\n  2\n]", StorageValues.editable("[1,2]"))
        assertEquals("plain", StorageValues.editable("plain"))
        assertEquals(StorageValues.NOT_JSON, StorageValues.check("[1,2]", "[1,"))
        assertNull(StorageValues.check("[1,2]", "[1]"))
        assertNull(StorageValues.check("plain", "[1,"))
    }
}
