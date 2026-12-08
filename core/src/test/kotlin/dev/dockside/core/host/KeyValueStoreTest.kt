package dev.dockside.core.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyValueStoreTest {
    @Test
    fun nullRemovesAKey() {
        val kv = InMemoryKeyValueStore()
        kv.set("a", "1")
        assertEquals("1", kv.get("a"))
        kv.set("a", null)
        assertNull(kv.get("a"))
    }

    @Test
    fun booleansEqualToTheirDefaultAreNotStored() {
        val kv = InMemoryKeyValueStore()
        kv.setBoolean("follow", true, default = true)
        assertNull(kv.get("follow"))
        kv.setBoolean("follow", false, default = true)
        assertEquals("false", kv.get("follow"))
        assertFalse(kv.getBoolean("follow", default = true))
        assertTrue(kv.getBoolean("missing", default = true))
    }

    @Test
    fun aValueThatIsNotABooleanFallsBackToTheDefault() {
        val kv = InMemoryKeyValueStore()
        kv.set("follow", "yes")
        assertTrue(kv.getBoolean("follow", default = true))
    }
}
