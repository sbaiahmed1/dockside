package dev.dockside.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.JLabel

/** Tools are built the first time they are shown, not all when the window opens. */
class LazyToolTabsTest : BasePlatformTestCase() {
    fun testToolsAreBuiltWhenFirstShown() {
        val built = mutableListOf<String>()
        fun tool(name: String): Pair<String, () -> javax.swing.JComponent> = name to { built += name; JLabel(name) }
        val tabs = ToolTabs(project)
        tabs.addLazyGroup("One", tool("A"), tool("B"))
        tabs.addLazyGroup("Two", tool("C"))
        assertEquals(emptyList<String>(), built)
        assertTrue(tabs.select("A"))
        assertEquals(listOf("A"), built)
        assertTrue(tabs.select("C"))
        assertTrue(tabs.select("A"))
        assertEquals(listOf("A", "C"), built) // each built once
        assertEquals("A", tabs.selectedTool?.title)
    }
}
