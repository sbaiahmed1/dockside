package dev.dockside.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.UIUtil

class ReleasePanelTest : BasePlatformTestCase() {
    fun testTheReleaseTabHasItsThreeViews() {
        val panel = ReleasePanel(project, testRootDisposable)
        val tabs = UIUtil.findComponentOfType(panel, JBTabbedPane::class.java)!!
        assertEquals(listOf("Store Checks", "Security", "App Size"), (0 until tabs.tabCount).map { tabs.getTitleAt(it) })
    }
}
