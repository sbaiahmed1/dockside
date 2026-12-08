package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatus
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.host.getInstance
import dev.dockside.state.StateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.event.DocumentEvent

/**
 * The State tab, laid out like Redux DevTools: the store at the top, its actions on the left (newest
 * first, with how much each changed), and for the selected one what changed (Diff), what it carried
 * (Action) and the whole state after it (State, a foldable tree). Follows the app live while shown.
 */
class StatePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = StateService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())

    private val stores = DefaultComboBoxModel<StateService.Source>()
    private val storeBox = ComboBox(stores).apply {
        renderer = SimpleListCellRenderer.create("No stores") { s -> "${s.name}  ·  ${kindName(s.kind)}" }
    }
    private val entries = DefaultListModel<StateService.Entry>()
    private val entryList = JBList(entries).apply { cellRenderer = EntryRenderer() }
    private val filter = SearchTextField(false).apply { textEditor.emptyText.text = "Filter actions" }
    private val changes = DefaultListModel<StateService.Change>()
    private val changeList = JBList(changes).apply { cellRenderer = ChangeRenderer() }
    private val actionTree = JsonTree()
    private val stateTree = JsonTree()
    private val tabs = JBTabbedPane()
    private val status = JBLabel().apply {
        border = JBUI.Borders.empty(4, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val time = SimpleDateFormat("HH:mm:ss.SSS")

    /** All entries of the selected store, oldest first (the list shows them filtered, newest first). */
    private var history: List<StateService.Entry> = emptyList()
    private var live = true
    /** The store the state tree shows: another one starts with its folds reset. */
    private var shownStoreId: String? = null
    private var stateJob: Job? = null

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideState", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Find the app's stores and read their state", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
            add(object : ToggleAction("Follow the App", "Update while the app changes its state", AllIcons.Actions.Resume) {
                override fun isSelected(e: AnActionEvent) = live
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    live = state
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            add(jumpAction())
            add(object : DumbAwareAction("Refetch Query", "React Query: refetch a query by its key", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = queryAction("refetch")
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = selectedStore()?.kind == "react-query"
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Invalidate Query", "React Query: mark a query stale (refetched when used)", AllIcons.Actions.Cancel) {
                override fun actionPerformed(e: AnActionEvent) = queryAction("invalidate")
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = selectedStore()?.kind == "react-query"
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            add(object : DumbAwareAction("Expand All", "Unfold the whole state", AllIcons.Actions.Expandall) {
                override fun actionPerformed(e: AnActionEvent) = currentTree()?.expandAllNodes() ?: Unit
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = currentTree() != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Collapse All", "Fold the whole state", AllIcons.Actions.Collapseall) {
                override fun actionPerformed(e: AnActionEvent) = currentTree()?.collapseAllNodes() ?: Unit
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = currentTree() != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(JPanel(BorderLayout()).apply {
            add(storeBox.apply { border = JBUI.Borders.empty(2, 6, 2, 0) }, BorderLayout.WEST)
            add(toolbar.component, BorderLayout.CENTER)
        })

        entryList.emptyText.text = "No changes recorded yet"
        changeList.emptyText.text = "Nothing changed"
        actionTree.emptyText.text = "This action carries nothing besides its type"
        stateTree.emptyText.text = "Refresh to find Redux, Zustand, Jotai and React Query state"

        storeBox.addActionListener { showStore() }
        entryList.addListSelectionListener { if (!it.valueIsAdjusting) showEntry() }
        filter.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = fillEntries()
        })
        PopupHandler.installPopupMenu(entryList, DefaultActionGroup(jumpAction()), "DocksideStateHistory")
        // Double-click a change: show it in the state.
        changeList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val change = changeList.selectedValue ?: return
                tabs.selectedIndex = 2
                stateTree.reveal(change.path.map { k -> (k as? JsonPrimitive)?.let { if (it.isString) it.content else "[${it.content}]" } ?: "" })
            }
        })

        tabs.addTab("Diff", JBScrollPane(changeList))
        tabs.addTab("Action", JBScrollPane(actionTree))
        tabs.addTab("State", JBScrollPane(stateTree))
        tabs.selectedIndex = 2

        val left = JPanel(BorderLayout()).apply {
            add(filter.apply { border = JBUI.Borders.empty(4) }, BorderLayout.NORTH)
            add(JBScrollPane(entryList), BorderLayout.CENTER)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JBSplitter(false, "Dockside.State.split", 0.38f).apply {
                firstComponent = left
                secondComponent = tabs
            }, BorderLayout.CENTER)
        })
        follow()
    }

    private fun jumpAction() = object : DumbAwareAction("Jump to This State", "Put the store back to the state after the selected change", AllIcons.Actions.Back) {
        override fun actionPerformed(e: AnActionEvent) {
            val source = selectedStore() ?: return
            val entry = entryList.selectedValue ?: return
            uiScope.launch {
                if (!service.jump(source, entry)) Messages.showInfoMessage(project, JUMP_HELP, "Time Travel")
                refresh()
            }
        }
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedStore()?.kind in setOf("redux", "zustand", "jotai") && entryList.selectedValue != null
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private fun selectedStore(): StateService.Source? = storeBox.selectedItem as? StateService.Source

    private fun currentTree(): JsonTree? = when (tabs.selectedIndex) {
        1 -> actionTree
        2 -> stateTree
        else -> null
    }

    /** While the tab is shown, picks up new changes every two seconds. */
    private fun follow() {
        uiScope.launch {
            while (isActive) {
                delay(2000)
                if (live && isShowing && stores.size > 0) refresh(quiet = true)
            }
        }
    }

    fun refresh() = refresh(quiet = false)

    private fun refresh(quiet: Boolean) {
        uiScope.launch {
            val list = runCatching { service.list() }.getOrNull()
            if (list == null) {
                if (!quiet) status.text = "The app is not connected."
                return@launch
            }
            val selectedId = selectedStore()?.id
            val selected = list.firstOrNull { it.id == selectedId } ?: list.firstOrNull()
            // Same stores: only the selected one's data changes (keeps the combo and the selection still).
            if (list.map { it.id } == (0 until stores.size).map { stores.getElementAt(it).id }) {
                for (i in list.indices) if (stores.getElementAt(i) != list[i]) {
                    val wasSelected = stores.getElementAt(i).id == selectedId
                    stores.removeElementAt(i)
                    stores.insertElementAt(list[i], i)
                    if (wasSelected) stores.selectedItem = list[i]
                }
            } else {
                stores.removeAllElements()
                list.forEach(stores::addElement)
                stores.selectedItem = selected
            }
            status.text = when {
                list.isEmpty() -> "No stores found among the app's module exports and providers."
                selected?.kind == "redux" && !selected.canJump -> JUMP_HELP
                else -> ""
            }
            status.isVisible = status.text.isNotEmpty()
            showStore()
        }
    }

    private fun showStore() {
        val source = selectedStore()
        val newHistory = source?.history.orEmpty()
        if (newHistory.map { it.seq } == history.map { it.seq } && entries.size > 0) {
            // Nothing new: the current state may still have changed (a store found later).
            if (entryList.selectedValue == null) showState(source, source?.state)
            return
        }
        history = newHistory
        fillEntries()
        if (entryList.selectedValue == null) showEntry()
    }

    private fun fillEntries() {
        val selected = entryList.selectedValue?.seq
        val text = filter.text.trim()
        entries.clear()
        history.asReversed().filter { text.isEmpty() || it.label.contains(text, ignoreCase = true) }.forEach(entries::addElement)
        (0 until entries.size).firstOrNull { entries[it].seq == selected }?.let { entryList.selectedIndex = it }
    }

    private fun showEntry() {
        val source = selectedStore()
        val entry = entryList.selectedValue
        changes.clear()
        if (source == null || entry == null) {
            actionTree.show(null)
            showState(source, source?.state)
            return
        }
        entry.changes.forEach(changes::addElement)
        changeList.emptyText.text = if (entry.thunk) "A thunk changes nothing itself: the actions it dispatches do" else "Nothing changed"
        actionTree.show(entry.payload)
        stateJob?.cancel()
        stateJob = uiScope.launch {
            // The latest entry's state is the current one, already here.
            val json = if (entry.seq == history.lastOrNull()?.seq) source.state else runCatching { service.stateAt(source, entry) }.getOrNull()
            if (entryList.selectedValue?.seq == entry.seq) showState(source, json)
        }
    }

    private fun showState(source: StateService.Source?, json: String?) {
        stateTree.show(JsonTree.parse(json), keepFolds = source?.id == shownStoreId)
        shownStoreId = source?.id
    }

    private fun queryAction(action: String) {
        val source = selectedStore() ?: return
        val key = Messages.showInputDialog(project, "Query key (JSON, e.g. [\"profile\"]):", "React Query", null) ?: return
        uiScope.launch {
            service.query(source, action, key)
            refresh()
        }
    }

    /** An action: its type first, then how much it changed and when (greyed when it changed nothing). */
    private inner class EntryRenderer : ListCellRenderer<StateService.Entry> {
        private val label = SimpleColoredComponent()
        private val right = SimpleColoredComponent()
        private val panel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
            add(label, BorderLayout.CENTER)
            add(right, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out StateService.Entry>, e: StateService.Entry, index: Int, selected: Boolean, focused: Boolean): java.awt.Component {
            label.clear()
            right.clear()
            label.font = list.font
            right.font = list.font
            val quiet = e.thunk || (e.changeCount == 0 && e.label != "(found)")
            val selectedFg = if (selected) com.intellij.ui.render.RenderingUtil.getForeground(list, true) else null
            fun attrs(base: SimpleTextAttributes) = if (selectedFg != null) base.derive(-1, selectedFg, null, null) else base
            val main = attrs(if (quiet) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            if (e.thunk) label.append("ƒ ", attrs(SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES))
            val (prefix, last) = e.label.lastIndexOf('/').let { if (it > 0 && !e.thunk) e.label.substring(0, it + 1) to e.label.substring(it + 1) else "" to e.label }
            if (prefix.isNotEmpty()) label.append(prefix, attrs(if (quiet) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES))
            label.append(last, main)
            if (e.changeCount > 0) right.append("${e.changeCount} change${if (e.changeCount == 1) "" else "s"}   ", attrs(SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES))
            right.append(time.format(Date(e.time)), attrs(SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES))
            val background = com.intellij.ui.render.RenderingUtil.getBackground(list, selected)
            panel.background = background
            label.background = background
            right.background = background
            return panel
        }
    }

    /** `clients.list[1].name   "Ada" → "Grace"` */
    private class ChangeRenderer : ColoredListCellRenderer<StateService.Change>() {
        override fun customizeCellRenderer(list: JList<out StateService.Change>, c: StateService.Change, index: Int, selected: Boolean, hasFocus: Boolean) {
            border = JBUI.Borders.empty(3, 8)
            append(c.pathText, JsonTree.attributes(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.INSTANCE_FIELD))
            append("   ")
            val removed = SimpleTextAttributes(SimpleTextAttributes.STYLE_STRIKEOUT, FileStatus.DELETED.color)
            val added = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, FileStatus.ADDED.color)
            when (c.kind) {
                "added" -> {
                    append("added  ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    append(oneLine(c.after), added)
                }
                "removed" -> {
                    append("removed  ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    append(oneLine(c.before), removed)
                }
                else -> {
                    append(oneLine(c.before), removed)
                    append("  →  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append(oneLine(c.after), added)
                }
            }
            toolTipText = "Double-click to show it in the state"
        }

        private fun oneLine(json: JsonElement?): String = when {
            json == null -> ""
            JsonTree.isSpecial(json) -> JsonTree.specialText(json)
            json is JsonObject || json is JsonArray -> JsonTree.summary(json, 80)
            json is JsonPrimitive && json.isString -> "\"${json.content.take(120)}${if (json.content.length > 120) "…" else ""}\""
            else -> json.toString()
        }
    }

    /** For tests: shows [kind]'s store, the last entry labelled [label] and the tab [tab]. */
    internal fun showForTest(kind: String, label: String?, tab: Int) {
        (0 until stores.size).firstOrNull { stores.getElementAt(it).kind == kind }?.let { stores.selectedItem = stores.getElementAt(it); showStore() }
        if (label != null) (0 until entries.size).firstOrNull { entries[it].label == label }?.let { entryList.selectedIndex = it }
        tabs.selectedIndex = tab
    }

    override fun dispose() = uiScope.cancel()

    companion object {
        const val JUMP_HELP = "Redux time travel needs the store made with Dockside connected: reload JavaScript (the store is made again, through Dockside's devtools hook)."

        private fun kindName(kind: String) = when (kind) {
            "redux" -> "Redux"
            "zustand" -> "Zustand"
            "jotai" -> "Jotai"
            "react-query" -> "React Query"
            else -> kind
        }
    }
}
