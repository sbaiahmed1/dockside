package dev.dockside.core.settings

import dev.dockside.core.testContext
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class RememberedTest {
    @Test
    fun `keeps the flavour and the automatic port out of the settings`() {
        val ctx = testContext("remembered", root = null)
        ctx.remembered.flavor = "int"
        ctx.remembered.autoMetroPort = 8083
        assertEquals("int", ctx.kv.get(Remembered.FLAVOR))
        assertEquals("8083", ctx.kv.get(Remembered.AUTO_METRO_PORT))
        assertEquals("", ctx.settings.state.flavor)
        assertEquals(0, ctx.settings.state.autoMetroPort)

        ctx.remembered.flavor = ""
        ctx.remembered.autoMetroPort = 0
        assertNull(ctx.kv.get(Remembered.FLAVOR))
        assertNull(ctx.kv.get(Remembered.AUTO_METRO_PORT))
        assertEquals("", ctx.remembered.flavor)
        assertEquals(0, ctx.remembered.autoMetroPort)
        ctx.close()
    }

    @Test
    fun `moves values saved in the settings by an older version to the store`() {
        val ctx = testContext("remembered", root = null)
        ctx.settings.state.apply {
            flavor = "prd"
            metroPort = 8082 // version 1 saved its automatic choice here
        }.migrated()
        assertEquals("prd", ctx.remembered.flavor)
        assertEquals(8082, ctx.remembered.autoMetroPort)
        assertEquals("prd", ctx.kv.get(Remembered.FLAVOR))
        assertEquals("8082", ctx.kv.get(Remembered.AUTO_METRO_PORT))
        assertEquals("", ctx.settings.state.flavor)
        assertEquals(0, ctx.settings.state.autoMetroPort)
        assertEquals(0, ctx.settings.state.metroPort)
        ctx.close()
    }

    @Test
    fun `prefers the store over a value the host sends in the settings`() {
        val ctx = testContext("remembered", root = null)
        ctx.remembered.flavor = "int"
        ctx.settings.state.flavor = "prd"
        assertEquals("int", ctx.remembered.flavor)
        ctx.close()
    }
}
