package dev.dockside.inspector

import dev.dockside.a11y.NativeAccessibility
import dev.dockside.device.TouchPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Native trees read from a running app (Streamyfin, iPhone simulator, 402×874 pt). */
class NativeOverlayTest {
    private fun tree(name: String) =
        NativeAccessibility.parseIos(javaClass.getResource("/inspector/$name")!!.readText())

    @Test
    fun `finds the alert button under the point`() {
        // iOS exposes only the alert while it is up.
        val hit = NativeOverlay.elementAt(tree("ios-alert.json"), TouchPoint(0.684, 0.557))!!
        assertNotNull(hit)
        assertEquals("OK", hit.label)
        assertEquals("Native Button \"OK\"", NativeOverlay.describe(hit).name)
    }

    @Test
    fun `leaves out the full-screen dismiss layer of a native menu`() {
        val elements = tree("ios-menu.json")
        assertTrue(elements.any { it.label == "Dismiss context menu" })
        assertEquals("Quality: Auto", NativeOverlay.elementAt(elements, TouchPoint(0.6, 0.451))?.label)
        // Outside the menu only the dismiss layer is there: nothing to show.
        assertNull(NativeOverlay.elementAt(elements, TouchPoint(0.5, 0.9)))
    }

    @Test
    fun `knows a native menu is open by its dismiss layer`() {
        val menu = NativeOverlay.openMenu(tree("ios-menu.json"))!!
        // The two menu items: x 136..386 pt, y 373..497 pt of 402×874.
        assertEquals(136 / 402.0, menu.x, 1e-3)
        assertEquals(373.33 / 874.0, menu.y, 1e-3)
        assertEquals((497.33 - 373.33) / 874.0, menu.height, 1e-3)
        assertNull(NativeOverlay.openMenu(tree("ios-alert.json")))
        assertNull(NativeOverlay.openMenu(tree("ios-screen.json")))
        // An alert has no dismiss layer: its bounds are those of what iOS exposes.
        val alert = NativeOverlay.bounds(tree("ios-alert.json"))!!
        assertEquals(57 / 402.0, alert.x, 1e-3)
    }

    @Test
    fun `picks the smallest element on an ordinary screen`() {
        val hit = NativeOverlay.elementAt(tree("ios-screen.json"), TouchPoint(0.1, 0.459))
        assertEquals("2007", hit?.label)
    }

    @Test
    fun `a React view inside the native element is that element`() {
        val button = NormalizedRect(0.841, 0.526, 0.119, 0.055)
        // The icon inside the Media options button.
        assertTrue(NativeOverlay.inside(NormalizedRect(0.87, 0.535, 0.06, 0.03), button))
        // The hero carousel under an alert button.
        assertFalse(NativeOverlay.inside(NormalizedRect(0.0, 0.142, 1.0, 0.461), NormalizedRect(0.51, 0.53, 0.348, 0.055)))
    }
}
