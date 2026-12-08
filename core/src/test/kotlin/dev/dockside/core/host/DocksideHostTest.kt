package dev.dockside.core.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DocksideHostTest {
    @Test
    fun withoutARegisteredHostTheStandaloneOneIsUsed() {
        val host = Dockside.host
        assertTrue(host is StandaloneHost)
        assertNull(host.helperDir)
        assertEquals(System.getenv("PATH"), host.shellEnv("PATH"))
    }

    @Test
    fun loggersDoNotThrow() {
        val log = docksideLog()
        log.debug("debug")
        log.info("info")
        log.warn("warn", IllegalStateException("example"))
    }

    @Test
    fun exactlyOneOperatingSystemOrNone() {
        assertTrue(listOf(Os.isMac, Os.isLinux, Os.isWindows).count { it } <= 1)
    }
}
