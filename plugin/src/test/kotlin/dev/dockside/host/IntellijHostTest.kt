package dev.dockside.host

import com.intellij.openapi.application.PathManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.core.host.Dockside
import java.io.File

class IntellijHostTest : BasePlatformTestCase() {
    fun testTheCoreFindsTheIdeHost() {
        val host = Dockside.host
        assertTrue("registered in META-INF/services, got ${host::class.java.name}", host is IntellijHost)
        assertEquals(File(PathManager.getSystemPath()), host.systemDir)
        assertEquals(File(PathManager.getLogPath()), host.logDir)
    }
}
