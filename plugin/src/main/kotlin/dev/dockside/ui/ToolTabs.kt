package dev.dockside.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Dockside's tools in a few groups: a row of groups, then the chosen group's tabs, always in the same
 * order (the row wraps when narrow instead of scrolling, so no tab moves). The group and the tab of
 * each group are remembered.
 */
class ToolTabs(private val project: Project) : JPanel(BorderLayout()) {
    /** A tool, built the first time it is shown (two dozen panels, most never opened in a session). */
    class Tool(val title: String, private val create: () -> JComponent) {
        internal val holder = JPanel(BorderLayout())
        private var built: JComponent? = null

        /** Whether it has been built yet. */
        val created: Boolean get() = built != null

        val component: JComponent
            get() = built ?: create().also {
                built = it
                holder.add(it, BorderLayout.CENTER)
                holder.revalidate()
            }
    }
    class Group(val name: String, val tools: List<Tool>)

    private val groups = ArrayList<Group>()
    private val cards = CardLayout()
    private val content = JPanel(cards)
    private val groupRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
    private val tabRow = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0))
    private val properties = PropertiesComponent.getInstance(project)

    var selectedGroup: Group? = null
        private set
    var selectedTool: Tool? = null
        private set

    init {
        groupRow.border = JBUI.Borders.empty(6, 6, 4, 6)
        tabRow.border = JBUI.Borders.empty(0, 4)
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineBottom(JBColor.border())
            add(groupRow, BorderLayout.NORTH)
            add(tabRow, BorderLayout.CENTER)
        }
        add(header, BorderLayout.NORTH)
        add(content, BorderLayout.CENTER)
        // The tab row wraps to the width it gets: measure again when the width changes.
        tabRow.addComponentListener(object : java.awt.event.ComponentAdapter() {
            private var lastWidth = -1
            override fun componentResized(e: java.awt.event.ComponentEvent) {
                if (tabRow.width != lastWidth) {
                    lastWidth = tabRow.width
                    javax.swing.SwingUtilities.invokeLater { header.revalidate() }
                }
            }
        })
    }

    private val header get() = getComponent(0) as JPanel

    fun addGroup(name: String, vararg tools: Pair<String, JComponent>) =
        addLazyGroup(name, *tools.map { (title, component) -> title to { component } }.toTypedArray())

    /** A group whose tools are built when first shown. */
    fun addLazyGroup(name: String, vararg tools: Pair<String, () -> JComponent>) {
        val group = Group(name, tools.map { Tool(it.first, it.second) })
        groups += group
        group.tools.forEach { content.add(it.holder, it.title) }
        groupRow.add(GroupButton(group))
    }

    /** Shows the remembered group and tab (the first ones the first time). */
    fun restore() {
        val group = groups.firstOrNull { it.name == properties.getValue(GROUP_KEY) } ?: groups.firstOrNull() ?: return
        selectGroup(group)
    }

    /** Shows the tool named [title], whichever group it is in. */
    fun select(title: String): Boolean {
        val group = groups.firstOrNull { g -> g.tools.any { it.title == title } } ?: return false
        selectGroup(group, group.tools.first { it.title == title })
        return true
    }

    private fun selectGroup(group: Group, tool: Tool? = null) {
        selectedGroup = group
        properties.setValue(GROUP_KEY, group.name)
        val remembered = group.tools.firstOrNull { it.title == properties.getValue(tabKey(group)) }
        val shown = tool ?: remembered ?: group.tools.first()
        tabRow.removeAll()
        group.tools.forEach { tabRow.add(TabLabel(group, it)) }
        selectTool(group, shown)
        groupRow.repaint()
    }

    private fun selectTool(group: Group, tool: Tool) {
        selectedTool = tool
        properties.setValue(tabKey(group), tool.title)
        tool.component // built now if it was not yet
        cards.show(content, tool.title)
        tabRow.revalidate()
        tabRow.repaint()
    }

    private fun tabKey(group: Group) = "$TAB_KEY.${group.name}"

    /** A group: its name, filled when chosen (like the IDE's segmented buttons). */
    private inner class GroupButton(private val group: Group) : JComponent() {
        init {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isFocusable = true
            toolTipText = group.tools.joinToString(", ") { it.title }
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = choose()
                override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
                override fun mouseExited(e: MouseEvent) { hover = false; repaint() }
            })
            addKeyListener(object : java.awt.event.KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE) choose()
                }
            })
            addFocusListener(object : java.awt.event.FocusAdapter() {
                override fun focusGained(e: java.awt.event.FocusEvent) = repaint()
                override fun focusLost(e: java.awt.event.FocusEvent) = repaint()
            })
        }

        private var hover = false

        private fun choose() {
            if (selectedGroup !== group) selectGroup(group)
        }

        private val selected get() = selectedGroup === group

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(JBUI.Fonts.label().asBold())
            return Dimension(fm.stringWidth(group.name) + JBUI.scale(20), JBUI.scale(24))
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                com.intellij.util.ui.GraphicsUtil.setupAAPainting(g2)
                val arc = JBUI.scale(8)
                when {
                    selected -> {
                        g2.color = JBUI.CurrentTheme.ActionButton.pressedBackground()
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    }
                    hover -> {
                        g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    }
                }
                if (isFocusOwner) {
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                g2.font = if (selected) JBUI.Fonts.label().asBold() else JBUI.Fonts.label()
                g2.color = if (selected) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
                val fm = g2.fontMetrics
                g2.drawString(group.name, (width - fm.stringWidth(group.name)) / 2, (height - fm.height) / 2 + fm.ascent)
            } finally {
                g2.dispose()
            }
        }
    }

    /** A tab of the chosen group, underlined when shown (like the IDE's tabs). */
    private inner class TabLabel(private val group: Group, private val tool: Tool) : JComponent() {
        private var hover = false

        init {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = selectTool(group, tool)
                override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
                override fun mouseExited(e: MouseEvent) { hover = false; repaint() }
            })
        }

        private val selected get() = selectedTool === tool

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(JBUI.Fonts.label())
            return Dimension(fm.stringWidth(tool.title) + JBUI.scale(20), JBUI.scale(30))
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                com.intellij.util.ui.GraphicsUtil.setupAAPainting(g2)
                if (hover && !selected) {
                    g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                    g2.fillRoundRect(JBUI.scale(2), JBUI.scale(4), width - JBUI.scale(4), height - JBUI.scale(8), JBUI.scale(6), JBUI.scale(6))
                }
                g2.font = JBUI.Fonts.label()
                g2.color = UIUtil.getLabelForeground()
                val fm = g2.fontMetrics
                g2.drawString(tool.title, (width - fm.stringWidth(tool.title)) / 2, (height - fm.height) / 2 + fm.ascent)
                if (selected) {
                    g2.color = JBUI.CurrentTheme.TabbedPane.ENABLED_SELECTED_COLOR
                    val h = JBUI.scale(2)
                    g2.fillRect(JBUI.scale(4), height - h, width - JBUI.scale(8), h)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val GROUP_KEY = "dockside.tools.group"
        private const val TAB_KEY = "dockside.tools.tab"
    }
}
