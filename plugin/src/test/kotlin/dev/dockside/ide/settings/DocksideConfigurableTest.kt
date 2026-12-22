package dev.dockside.ide.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import dev.dockside.mcp.AgentSetup
import javax.swing.JButton

class DocksideConfigurableTest : BasePlatformTestCase() {
    fun testOffersClaudeAndTheAgentsThisMacHas() {
        val configurable = DocksideConfigurable(project)
        try {
            val panel = configurable.createComponent()!!
            val labels = UIUtil.findComponentsOfType(panel, JButton::class.java).mapNotNull { it.text }.filter { it.startsWith("Add to ") }
            assertEquals(listOf("Claude Code", "Claude Desktop") + AgentSetup.found().map { it.label }, labels.map { it.removePrefix("Add to ") })
        } finally {
            configurable.disposeUIResources()
        }
    }
}
