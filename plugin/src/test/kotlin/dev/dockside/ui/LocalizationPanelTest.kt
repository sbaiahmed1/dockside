package dev.dockside.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.UIUtil

class LocalizationPanelTest : BasePlatformTestCase() {
    fun testTheLocalizationTabHasScreenChecksAndTranslations() {
        val panel = LocalizationPanel(project, testRootDisposable)
        val tabs = UIUtil.findComponentOfType(panel, JBTabbedPane::class.java)!!
        assertEquals(listOf("Screen", "Translations"), (0 until tabs.tabCount).map { tabs.getTitleAt(it) })
        val translations = tabs.getComponentAt(1) as TranslationsView
        // Nothing is read until the view is shown; the table starts empty.
        assertEquals(0, UIUtil.findComponentOfType(translations, JBTable::class.java)!!.rowCount)
    }
}
