package dev.dockside.device

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewportTest {
    @Test
    fun `frames follow the panel unless something needs them larger`() {
        // Nothing asks for more: the panel's own box.
        assertEquals(600 to 900, viewportFor(600 to 900, 0))
        // The replay's 1280: grown in both directions, so a portrait phone in a wide panel is not
        // held to the panel's height.
        assertEquals(1280 to 1280, viewportFor(900 to 400, 1280))
        // A panel already larger keeps its size.
        assertEquals(1600 to 2400, viewportFor(1600 to 2400, 1280))
        // A recording asks for everything; each stream caps it at the device's own size.
        assertEquals(100_000 to 100_000, viewportFor(600 to 900, 100_000))
    }
}
