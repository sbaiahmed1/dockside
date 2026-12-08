package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import dev.dockside.components.ComponentDetails
import dev.dockside.components.ComponentNode
import dev.dockside.components.ComponentTree
import dev.dockside.components.ComponentTreeService
import dev.dockside.components.EditTarget
import dev.dockside.components.ValueItem
import dev.dockside.host.getInstance
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** The app's React component tree, with each component's props, hooks and state. */
class ComponentsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = ComponentTreeService.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val search = SearchTextField(false)

    private val treeModel = DefaultTreeModel(DefaultMutableTreeNode())
    private val tree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = ComponentRenderer()
        emptyText.text = "Run the app to see its components."
    }

    private val valuesModel = DefaultTreeModel(DefaultMutableTreeNode())
    private val values = Tree(valuesModel).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = ValueRenderer()
        emptyText.text = "Select a component."
    }
    private val title = com.intellij.ui.components.JBLabel().apply { border = JBUI.Borders.empty(6, 8, 2, 8) }
    private val sourceLink = com.intellij.ui.components.ActionLink("") { current?.let { d -> scope.launch { service.open(d) } } }
    private val usageLink = com.intellij.ui.components.ActionLink("") { current?.let { d -> scope.launch { service.open(d, usage = true) } } }
    private val owners = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0))

    private var current: ComponentDetails? = null
    private var detailsJob: Job? = null
    private var lastTree: ComponentTree? = null

    init {
        Disposer.register(parent, this)
        val left = JPanel(BorderLayout()).apply {
            add(search, BorderLayout.NORTH)
            add(JBScrollPane(tree), BorderLayout.CENTER)
        }
        val header = JPanel(BorderLayout()).apply {
            add(title, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(0, 8, 4, 8)
                add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
                    add(sourceLink)
                    add(javax.swing.Box.createHorizontalStrut(JBUI.scale(12)))
                    add(usageLink)
                }, BorderLayout.NORTH)
                add(owners, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }
        val right = JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(JBScrollPane(values), BorderLayout.CENTER)
        }
        setContent(JBSplitter(false, 0.5f).apply {
            firstComponent = left
            secondComponent = right
        })
        toolbar = ActionManager.getInstance().createActionToolbar("DocksideComponents", actions(), true).also { it.targetComponent = this }.component

        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = lastTree?.let(::show) ?: Unit
        })
        tree.addTreeSelectionListener {
            val node = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ComponentNode
            if (node != null) select(node.id) else showDetails(null)
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) current?.let { d -> scope.launch { service.open(d) } }
            }
        })
        values.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val path = values.getPathForLocation(e.x, e.y) ?: return
                editValue(path, RelativePoint(e))
            }
        })
        values.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER) return
                val path = values.selectionPath ?: return
                val bounds = values.getPathBounds(path) ?: return
                editValue(path, RelativePoint(values, java.awt.Point(bounds.x, bounds.y + bounds.height)))
            }
        })

        scope.launch { service.tree.collect { it?.let(::show) ?: clear() } }
        scope.launch {
            service.reveal.collect { id -> findNode(id)?.let { path -> TreeUtil.selectPath(tree, path) } }
        }
        scope.launch {
            RuntimeBridge.getInstance(project).state.collect { state ->
                tree.emptyText.text = if (state is BridgeState.Connected) "No components found." else "Run the app to see its components."
            }
        }
        // Follow the app's renders only while the tab is on screen.
        addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) service.setWatching(this@ComponentsPanel, isShowing) }
    }

    private fun actions() = DefaultActionGroup().apply {
        add(object : DumbAwareAction("Refresh", "Reload the component tree", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = service.refresh()
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : ToggleAction("Show Host Views", "Also show native views such as View and Text", AllIcons.Nodes.Tag) {
            override fun isSelected(e: AnActionEvent) = service.includeHost
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                service.includeHost = state
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        add(object : DumbAwareAction("Expand All", null, AllIcons.Actions.Expandall) {
            override fun actionPerformed(e: AnActionEvent) = TreeUtil.expandAll(tree)
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction("Collapse All", null, AllIcons.Actions.Collapseall) {
            override fun actionPerformed(e: AnActionEvent) = TreeUtil.collapseAll(tree, 1)
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
    }

    // ---- Tree ----

    private fun clear() {
        lastTree = null
        treeModel.setRoot(DefaultMutableTreeNode())
        showDetails(null)
    }

    /** Rebuilds the tree, keeping expanded and selected components. */
    private fun show(snapshot: ComponentTree) {
        val first = lastTree == null
        lastTree = snapshot
        val expanded = expandedIds()
        val selected = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ComponentNode)?.id
        val filter = search.text.trim().lowercase()
        val root = DefaultMutableTreeNode()
        snapshot.roots.forEach { node -> build(node, filter)?.let(root::add) }
        if (snapshot.truncated) root.add(DefaultMutableTreeNode("Only the first 5000 components are shown."))
        treeModel.setRoot(root)
        when {
            filter.isNotEmpty() -> TreeUtil.expandAll(tree)
            first -> expandSingleChains()
            else -> restoreExpanded(expanded)
        }
        if (selected != null) findNode(selected)?.let { path -> tree.selectionPath = path; tree.scrollPathToVisible(path) }
    }

    private fun build(node: ComponentNode, filter: String): DefaultMutableTreeNode? {
        val children = node.children.mapNotNull { build(it, filter) }
        val matches = filter.isEmpty() || filter in node.name.lowercase() || (node.key?.lowercase()?.contains(filter) == true)
        if (!matches && children.isEmpty()) return null
        return DefaultMutableTreeNode(node).apply { children.forEach(::add) }
    }

    /** Opens the tree down to the first branch: wrapper components with one child each. */
    private fun expandSingleChains() {
        var path: TreePath? = TreePath(treeModel.root)
        var depth = 0
        while (path != null && depth < 60) {
            val node = path.lastPathComponent as DefaultMutableTreeNode
            tree.expandPath(path)
            if (node.childCount != 1 && depth > 0) break
            path = if (node.childCount >= 1) path.pathByAddingChild(node.getChildAt(0)) else null
            depth++
        }
    }

    private fun expandedIds(): Set<Int> {
        val ids = mutableSetOf<Int>()
        val root = treeModel.root as DefaultMutableTreeNode
        val expanded = tree.getExpandedDescendants(TreePath(root)) ?: return ids
        while (expanded.hasMoreElements()) {
            ((expanded.nextElement().lastPathComponent as DefaultMutableTreeNode).userObject as? ComponentNode)?.let { ids += it.id }
        }
        return ids
    }

    private fun restoreExpanded(ids: Set<Int>) {
        val root = treeModel.root as DefaultMutableTreeNode
        tree.expandPath(TreePath(root))
        root.depthFirstEnumeration().toList().reversed().forEach { n ->
            val node = n as DefaultMutableTreeNode
            if ((node.userObject as? ComponentNode)?.id in ids) tree.expandPath(TreePath(node.path))
        }
    }

    private fun findNode(id: Int): TreePath? {
        val root = treeModel.root as DefaultMutableTreeNode
        val found = root.depthFirstEnumeration().toList().firstOrNull { ((it as DefaultMutableTreeNode).userObject as? ComponentNode)?.id == id }
            as? DefaultMutableTreeNode ?: return null
        return TreePath(found.path)
    }

    // ---- Details ----

    private fun select(id: Int) {
        dev.dockside.style.StyleService.getInstance(project).select(id)
        service.highlight(id)
        detailsJob?.cancel()
        detailsJob = scope.launch { showDetails(service.details(id)) }
    }

    private fun showDetails(details: ComponentDetails?) {
        current = details
        val expanded = expandedValuePaths()
        title.text = details?.let { d -> "<html><b>${escape(d.name)}</b>${d.key?.let { k -> " &nbsp;<font color='gray'>key=\"${escape(k)}\"</font>" } ?: ""}</html>" } ?: ""
        val location = details?.location
        sourceLink.text = location?.let { "Defined in ${java.io.File(it.file).name}:${it.line}" } ?: ""
        sourceLink.isVisible = location != null
        val usage = details?.usage
        usageLink.text = usage?.let { "Used in ${java.io.File(it.file).name}:${it.line}" } ?: ""
        usageLink.isVisible = usage != null
        owners.removeAll()
        if (details != null && details.owners.isNotEmpty()) {
            owners.add(com.intellij.ui.components.JBLabel("Rendered by").apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND })
            details.owners.take(6).forEach { owner ->
                owners.add(com.intellij.ui.components.ActionLink(owner.name) {
                    findNode(owner.id)?.let { path -> TreeUtil.selectPath(tree, path) } ?: service.reveal(owner.id)
                })
            }
        }
        owners.revalidate()
        owners.repaint()
        val root = DefaultMutableTreeNode()
        if (details != null) {
            root.add(section("Props", details.props.map { ValueEntry(it, EditTarget.Prop) }))
            if (details.hooks.isNotEmpty()) {
                root.add(section("Hooks", details.hooks.map { hook ->
                    ValueEntry(hook.value.copy(name = "${hook.index + 1}. ${hook.kind}"), EditTarget.Hook(hook.index))
                }))
            }
            details.state?.let { state -> root.add(section("State", state.map { ValueEntry(it, EditTarget.ClassState) })) }
        }
        valuesModel.setRoot(root)
        if (expanded.isEmpty()) {
            for (i in 0 until root.childCount) values.expandPath(TreePath((root.getChildAt(i) as DefaultMutableTreeNode).path))
        } else {
            restoreValuePaths(expanded)
        }
    }

    private fun section(name: String, entries: List<ValueEntry>) = DefaultMutableTreeNode(name).apply {
        if (entries.isEmpty()) add(DefaultMutableTreeNode("(none)"))
        entries.forEach { add(valueNode(it)) }
    }

    private fun valueNode(entry: ValueEntry): DefaultMutableTreeNode = DefaultMutableTreeNode(entry).apply {
        entry.item.children?.forEach { child -> add(valueNode(ValueEntry(child, entry.target))) }
    }

    private fun expandedValuePaths(): Set<String> {
        val root = valuesModel.root as DefaultMutableTreeNode
        val expanded = values.getExpandedDescendants(TreePath(root)) ?: return emptySet()
        val keys = mutableSetOf<String>()
        while (expanded.hasMoreElements()) keys += pathKey(expanded.nextElement())
        return keys
    }

    private fun restoreValuePaths(keys: Set<String>) {
        val root = valuesModel.root as DefaultMutableTreeNode
        root.depthFirstEnumeration().toList().reversed().forEach { n ->
            val path = TreePath((n as DefaultMutableTreeNode).path)
            if (pathKey(path) in keys) values.expandPath(path)
        }
    }

    private fun pathKey(path: TreePath): String = path.path.drop(1).joinToString("/") { node ->
        when (val o = (node as DefaultMutableTreeNode).userObject) {
            is ValueEntry -> o.item.name
            else -> o.toString()
        }
    }

    /** Inline editor for a value: JSON, or plain text for strings. */
    private fun editValue(path: TreePath, where: RelativePoint) {
        val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ValueEntry ?: return
        val details = current ?: return
        if (!entry.item.editable || entry.item.children != null) return
        val initial = if (entry.item.kind == "string") {
            runCatching { dev.dockside.cdp.CdpClient.json.parseToJsonElement(entry.item.preview).let { (it as kotlinx.serialization.json.JsonPrimitive).content } }.getOrDefault(entry.item.preview)
        } else {
            entry.item.preview
        }
        val field = JBTextField(initial, 24)
        val popup = JBPopupFactory.getInstance().createComponentPopupBuilder(field, field)
            .setRequestFocus(true)
            .setCancelOnClickOutside(true)
            .setAdText("Enter to apply · JSON or text")
            .createPopup()
        field.addActionListener {
            val value = ComponentTreeService.parseInput(field.text, entry.item.kind)
            if (value == null) {
                field.putClientProperty("JComponent.outline", "error")
                return@addActionListener
            }
            popup.closeOk(null)
            scope.launch {
                val applied = service.edit(details.id, entry.target, entry.item.path, value)
                if (applied) {
                    kotlinx.coroutines.delay(250)
                    showDetails(service.details(details.id))
                } else {
                    com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                        .createNotification("Could not change ${entry.item.name}", "The component is no longer mounted.", com.intellij.notification.NotificationType.WARNING)
                        .notify(project)
                }
            }
        }
        popup.show(where)
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    override fun dispose() {
        service.setWatching(this, false)
        service.clearHighlight()
        scope.cancel()
    }

    private data class ValueEntry(val item: ValueItem, val target: EditTarget)

    private class ComponentRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val node = (value as? DefaultMutableTreeNode)?.userObject) {
                is ComponentNode -> {
                    append(node.name, if (node.host) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    node.key?.let { append("  key=\"$it\"", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
                }
                null -> Unit
                else -> append(node.toString(), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
        }
    }

    private class ValueRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                is ValueEntry -> {
                    append(o.item.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append(": ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    val style = when (o.item.kind) {
                        "string" -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, com.intellij.ui.JBColor(0x067D17, 0x6AAB73))
                        "number", "boolean" -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, com.intellij.ui.JBColor(0x1750EB, 0x2AACB8))
                        "function", "element", "null", "undefined" -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                        else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                    }
                    append(o.item.preview, style)
                    if (o.item.editable && o.item.children == null) append("   ✎", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
                is String -> append(o, if (o.startsWith("(")) SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                else -> Unit
            }
        }
    }
}
