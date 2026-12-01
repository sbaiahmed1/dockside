package dev.dockside.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** A closed Dockside window must not keep its project registered (and so alive). */
class DeviceWindowLeakTest : BasePlatformTestCase() {
    fun testTabsAreForgottenWithTheirWindow() {
        val before = DeviceWindow.registered
        val window = Disposer.newDisposable()
        DeviceWindow.registerTabs(project, ToolTabs(project), window)
        assertEquals(before + 1, DeviceWindow.registered)
        Disposer.dispose(window)
        assertEquals(before, DeviceWindow.registered)
    }
}
