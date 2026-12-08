package dev.dockside.host

import com.intellij.ide.util.PropertiesComponent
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

    fun testProjectValuesKeepTheirPropertiesComponentKeys() {
        val kv = project.dockside.kv
        kv.set("dockside.lastDevice", "device-1")
        assertEquals("device-1", PropertiesComponent.getInstance(project).getValue("dockside.lastDevice"))
        PropertiesComponent.getInstance(project).setValue("dockside.followEditorCursor", false, true)
        assertFalse(kv.getBoolean("dockside.followEditorCursor", true))
        kv.setBoolean("dockside.followEditorCursor", true, true)
        assertNull(PropertiesComponent.getInstance(project).getValue("dockside.followEditorCursor"))
        kv.set("dockside.lastDevice", null)
    }
}
