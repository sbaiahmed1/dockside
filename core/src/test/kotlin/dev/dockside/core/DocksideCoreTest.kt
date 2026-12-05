package dev.dockside.core

import org.junit.Assert.assertTrue
import org.junit.Test

class DocksideCoreTest {
    @Test
    fun versionIsPositive() {
        assertTrue(DocksideCore.VERSION > 0)
    }
}
