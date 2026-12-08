package dev.dockside.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditCommandTest {
    @Test
    fun `the daemon's options are taken apart from the audit's`() {
        val (daemon, audit) = AuditCommand.split(listOf("app", "--sim-helper", "/bin/helper", "--platform", "ios", "--data-dir=/tmp/d", "--out", "report"))
        assertEquals(listOf("--sim-helper", "/bin/helper", "--data-dir", "/tmp/d"), daemon)
        assertEquals(listOf("app", "--platform", "ios", "--out", "report"), audit)
    }

    @Test
    fun `wrong arguments exit with 2 and the usage`() {
        val out = StringBuilder()
        assertEquals(2, AuditCommand.run(listOf("--platform", "windows")) { out.appendLine(it) })
        assertTrue(out.toString(), "--platform is ios or android" in out && "Usage: dockside-daemon a11y" in out)
        assertEquals(2, AuditCommand.run(listOf("/no/such/folder")) { out.appendLine(it) })
        assertEquals(2, AuditCommand.run(listOf(".", "--sim-helper")) { out.appendLine(it) })
    }
}
