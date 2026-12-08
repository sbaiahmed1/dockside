package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.style.StyleService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

/**
 * The Styles tab: the style of the element picked on the device, chosen in the element tree, or
 * under the editor's cursor (Follow Editor Cursor), edited live on the device, then written to the code.
 */
class StylePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = StyleService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val title = JBLabel(EMPTY).apply { border = JBUI.Borders.empty(4, 8) }
    private val locator = dev.dockside.inspector.ElementLocator.getInstance(project)
    private val components = dev.dockside.components.ComponentTreeService.getInstance(project)
    private val followStatus = JBLabel().apply {
        border = JBUI.Borders.empty(0, 8, 4, 8)
        foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
        isVisible = false
    }

    /** A tree node: its text is also what speed search matches. */
    private class Item(val node: dev.dockside.components.ComponentNode) {
        override fun toString() = node.name + (node.key?.let { " key=$it" } ?: "")
    }
    private val treeRoot = javax.swing.tree.DefaultMutableTreeNode()
    private val treeModel = javax.swing.tree.DefaultTreeModel(treeRoot)
    private val tree = com.intellij.ui.treeStructure.Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        emptyText.text = "Run the app to see its elements"
    }
    private var syncing = false
    /** Why the selection was just cleared, shown instead of the usual hint. */
    private var clearedBecause: String? = null
    private var current: StyleService.Styles? = null
    private var loading = false
    private val model = object : DefaultTableModel(arrayOf("Property", "Value"), 0) {
        override fun isCellEditable(row: Int, column: Int) = column == 1
    }
    private val table = JBTable(model)
    private val boxModel = BoxModelView()

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideStyles", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Pick on Device", "Show the device and click the element to edit", dev.dockside.ui.DocksideIcons.Inspect) {
                override fun actionPerformed(e: AnActionEvent) = DeviceWindow.pickElement(project)
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : com.intellij.openapi.actionSystem.ToggleAction(
                "Follow Editor Cursor", "Select the element whose JSX tag holds the editor's cursor", AllIcons.General.Locate,
            ), com.intellij.openapi.project.DumbAware {
                override fun isSelected(e: AnActionEvent) = locator.following
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    locator.following = state
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Refresh Elements", "Read the elements on the screen again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = components.refresh()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
            add(object : DumbAwareAction("Add Property", "Add a style property (e.g. padding)", AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) {
                    val styles = current ?: return
                    val prop = Messages.showInputDialog(project, "Property:", "Add Style Property", null) ?: return
                    val value = Messages.showInputDialog(project, "Value of $prop:", "Add Style Property", null) ?: return
                    uiScope.launch {
                        service.set(styles.hostId, prop.trim(), value)
                        reload()
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = current != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Reset", "Put back the app's own style on the device", AllIcons.Actions.Rollback) {
                override fun actionPerformed(e: AnActionEvent) {
                    val styles = current ?: return
                    uiScope.launch {
                        styles.overrides.keys.forEach { service.set(styles.hostId, it, null) }
                        reload()
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = current?.overrides?.isNotEmpty() == true
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Write to Code", "Write the changed properties into the JSX that creates this element", AllIcons.Actions.MenuSaveall) {
                override fun actionPerformed(e: AnActionEvent) = writeToCode()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = current?.overrides?.isNotEmpty() == true
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        table.emptyText.text = "No style"
        model.addTableModelListener { e ->
            if (loading || e.column != 1) return@addTableModelListener
            val styles = current ?: return@addTableModelListener
            val prop = model.getValueAt(e.firstRow, 0) as String
            val value = (model.getValueAt(e.firstRow, 1) as? String)?.trim()
            uiScope.launch {
                service.set(styles.hostId, prop, value?.ifEmpty { null })
                reload()
            }
        }
        val details = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(title, BorderLayout.NORTH)
                add(followStatus, BorderLayout.CENTER)
                add(boxModel, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
        }
        setContent(com.intellij.ui.OnePixelSplitter(true, "dockside.stylesTreeSplit", 0.4f).apply {
            firstComponent = JBScrollPane(tree)
            secondComponent = details
        })

        // The element tree: type to search, select to edit (and outline it on the device).
        com.intellij.ui.TreeSpeedSearch.installOn(tree, true) { path -> path.lastPathComponent.toString() }
        tree.addTreeSelectionListener {
            if (syncing) return@addTreeSelectionListener
            val item = (tree.lastSelectedPathComponent as? javax.swing.tree.DefaultMutableTreeNode)?.userObject as? Item ?: return@addTreeSelectionListener
            service.select(item.node.id)
            components.highlight(item.node.id)
        }
        uiScope.launch {
            components.tree.collect {
                rebuildTree(it)
                dropIfGone()
            }
        }
        uiScope.launch { dev.dockside.router.RouterService.getInstance(project).current.collect { dropIfGone() } }
        // Follows the app's renders while this tab is shown (the Components tab does the same).
        addHierarchyListener {
            if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) components.setWatching(this, isShowing)
        }
        dev.dockside.ide.EditorCursorFollower.getInstance(project).install()
        uiScope.launch {
            locator.status.collect { text ->
                followStatus.text = text.orEmpty()
                followStatus.isVisible = text != null
            }
        }
        uiScope.launch {
            service.target.collect { id ->
                reload()
                selectInTree(id)
            }
        }
    }

    private fun rebuildTree(data: dev.dockside.components.ComponentTree?) {
        val expanded = com.intellij.ide.util.treeView.TreeState.createOn(tree, treeRoot)
        treeRoot.removeAllChildren()
        fun add(parent: javax.swing.tree.DefaultMutableTreeNode, node: dev.dockside.components.ComponentNode) {
            val child = javax.swing.tree.DefaultMutableTreeNode(Item(node))
            parent.add(child)
            node.children.forEach { add(child, it) }
        }
        data?.roots?.forEach { add(treeRoot, it) }
        syncing = true
        treeModel.reload()
        if (expanded.isEmpty) com.intellij.util.ui.tree.TreeUtil.expand(tree, 3) else expanded.applyTo(tree, treeRoot)
        syncing = false
        selectInTree(service.target.value)
    }

    /** The device changed screen and the selected element is gone: clear it rather than show a stale one. */
    private fun dropIfGone() {
        val id = service.target.value ?: return
        uiScope.launch {
            if (service.target.value == id && runCatching { service.get(id) }.getOrNull() == null) {
                clearedBecause = "The device's screen changed: choose an element again."
                service.select(null)
            }
        }
    }

    /** Shows the selected element in the tree, without selecting it again. */
    private fun selectInTree(id: Int?) {
        if (id == null) return
        val match = treeRoot.depthFirstEnumeration().asSequence()
            .firstOrNull { ((it as javax.swing.tree.DefaultMutableTreeNode).userObject as? Item)?.node?.id == id } as? javax.swing.tree.DefaultMutableTreeNode ?: return
        val path = javax.swing.tree.TreePath(match.path)
        if (tree.selectionPath == path) return
        syncing = true
        tree.selectionPath = path
        tree.scrollPathToVisible(path)
        syncing = false
    }

        fun reload() {
        val id = service.target.value
        if (id == null) {
            current = null
            boxModel.model = null
            loading = true
            model.rowCount = 0
            loading = false
            title.text = clearedBecause ?: EMPTY
            clearedBecause = null
            return
        }
        uiScope.launch {
            val styles = runCatching { service.get(id) }.getOrNull()
            current = styles
            boxModel.model = styles?.let { dev.dockside.overlay.LayoutOverlayService.getInstance(project).boxModel(it.hostId) }
            loading = true
            model.rowCount = 0
            if (styles != null) {
                val merged = styles.style + styles.overrides
                merged.toSortedMap().forEach { (k, v) -> model.addRow(arrayOf(k, (v as? JsonPrimitive)?.content ?: v.toString())) }
                title.text = "<html><b>${styles.owner ?: styles.element}</b> · ${styles.element}" +
                    (if (styles.overrides.isNotEmpty()) " · changed on the device: ${styles.overrides.keys.joinToString()}" else "") + "</html>"
            } else {
                title.text = "That element is gone (the screen changed). Pick it again."
            }
            loading = false
        }
    }

    private fun writeToCode() {
        val styles = current ?: return
        uiScope.launch {
            val location = service.location(styles)
            if (location == null) {
                Messages.showInfoMessage(project, "The code that creates this element is not in the project.", "Write Style")
                return@launch
            }
            val changes = styles.overrides.mapValues { (_, v) -> StyleService.jsValue((v as? JsonPrimitive)?.content ?: v.toString()) }
            val what = dev.dockside.ide.StyleCodeWriter.getInstance(project).writeToCode(location, changes)
            if (what == null) {
                Messages.showInfoMessage(project, "The style of the element at ${java.io.File(location.file).name}:${location.line} could not be edited.", "Write Style")
                return@launch
            }
            title.text = "Written to ${java.io.File(location.file).name}:${location.line} ($what)"
        }
    }

    private companion object {
        const val EMPTY = "Choose an element: in the tree above, with Pick on Device, or by putting the editor's cursor in its JSX tag"
    }

    override fun dispose() {
        components.setWatching(this, false)
        uiScope.cancel()
    }
}
