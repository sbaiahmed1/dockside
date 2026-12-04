package dev.dockside.device.ios

import org.junit.Assert.assertEquals
import org.junit.Test

class SimctlUrlSchemesTest {
    @Test
    fun `the schemes of every URL type are read`() {
        val json = """[{"CFBundleURLSchemes":["expoapp","dev.tandem.examples.expoapp"]},{"CFBundleURLName":"x","CFBundleURLSchemes":["fb123"]}]"""
        assertEquals(listOf("expoapp", "dev.tandem.examples.expoapp", "fb123"), Simctl.urlSchemes(json))
    }

    @Test
    fun `no URL types, or text that is not JSON, give none`() {
        assertEquals(emptyList<String>(), Simctl.urlSchemes("[]"))
        assertEquals(emptyList<String>(), Simctl.urlSchemes("Could not extract value"))
    }
}
