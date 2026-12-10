package dev.dockside.ui

import dev.dockside.project.MetroState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetroWidgetViewTest {
    @Test
    fun `hidden while no bundler runs, the port while one starts or runs`() {
        assertNull(MetroWidgetView.of(MetroState.Stopped, external = false, note = null))
        val starting = MetroWidgetView.of(MetroState.Starting(8082), external = false, note = null)!!
        assertEquals(MetroWidgetView.Kind.STARTING, starting.kind)
        assertEquals("Metro :8082", starting.text)
        val running = MetroWidgetView.of(MetroState.Running(8081), external = false, note = null)!!
        assertEquals("Metro :8081", running.text)
        assertEquals("Metro on port 8081.\nClick to show the Metro output.", running.tooltip)
    }

    @Test
    fun `says when the bundler was started outside Dockside, and why one failed`() {
        val external = MetroWidgetView.of(MetroState.Running(8081), external = true, note = "Started in a terminal.")!!
        assertTrue(external.tooltip.startsWith("Metro on port 8081, started outside Dockside: Stop leaves it running."))
        assertTrue(external.tooltip.endsWith("Started in a terminal."))
        val failed = MetroWidgetView.of(MetroState.Failed("Port 8081 is in use"), external = false, note = null)!!
        assertEquals(MetroWidgetView.Kind.FAILED, failed.kind)
        assertEquals("Metro", failed.text)
        assertEquals("Metro failed: Port 8081 is in use.\nClick to show the Metro output.", failed.tooltip)
    }
}
