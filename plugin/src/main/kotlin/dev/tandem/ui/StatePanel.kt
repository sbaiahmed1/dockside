package dev.tandem.ui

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
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.tandem.state.StateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.DefaultListModel
import javax.swing.JPanel

/** The State tab: the app's stores, their current state, what changed them, and time travel. */
class StatePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = StateService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val sources = DefaultListModel<StateService.Source>()
    private val history = DefaultListModel<StateService.Entry>()
    private val sourceList = JBList(sources)
    private val historyList = JBList(history)
    private val stateView = JBTextArea().apply { isEditable = false; font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, 12) }
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }
    private val time = SimpleDateFormat("HH:mm:ss.SSS")

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("TandemState", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Find the app's stores and read their state", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
            add(object : DumbAwareAction("Jump to State", "Put the store back to the state after the selected change", AllIcons.Actions.Back) {
                override fun actionPerformed(e: AnActionEvent) {
                    val source = sourceList.selectedValue ?: return
                    val entry = historyList.selectedValue ?: return
                    uiScope.launch {
                        if (!service.jump(source, entry)) Messages.showInfoMessage(project, JUMP_HELP, "Time Travel")
                        refresh()
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = sourceList.selectedValue?.kind in setOf("redux", "zustand", "jotai") && historyList.selectedValue != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Refetch Query", "React Query: refetch a query by its key", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = queryAction("refetch")
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = sourceList.selectedValue?.kind == "react-query"
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Invalidate Query", "React Query: mark a query stale (refetched when used)", AllIcons.Actions.Cancel) {
                override fun actionPerformed(e: AnActionEvent) = queryAction("invalidate")
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = sourceList.selectedValue?.kind == "react-query"
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        sourceList.emptyText.text = "Refresh to find Redux, Zustand, Jotai and React Query state"
        historyList.cellRenderer = javax.swing.ListCellRenderer<StateService.Entry> { _, e, _, selected, _ ->
            JBLabel("${time.format(Date(e.time))}  #${e.seq}  ${e.label}").apply {
                border = JBUI.Borders.empty(2, 6)
                isOpaque = selected
                if (selected) {
                    background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
                    foreground = com.intellij.util.ui.UIUtil.getListSelectionForeground(true)
                }
            }
        }
        sourceList.addListSelectionListener { showSource() }
        historyList.addListSelectionListener {
            historyList.selectedValue?.let { e -> stateView.text = e.state + (e.payload?.let { "\n\n// payload\n$it" }.orEmpty()) }
        }
        val right = JBSplitter(true, 0.5f).apply {
            firstComponent = JBScrollPane(stateView)
            secondComponent = JBScrollPane(historyList)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JBSplitter(false, 0.3f).apply {
                firstComponent = JBScrollPane(sourceList)
                secondComponent = right
            }, BorderLayout.CENTER)
        })
    }

    fun refresh() {
        uiScope.launch {
            val list = runCatching { service.list() }.getOrNull()
            if (list == null) {
                status.text = "The app is not connected."
                return@launch
            }
            val selected = sourceList.selectedValue?.id
            sources.clear()
            list.forEach(sources::addElement)
            (0 until sources.size).firstOrNull { sources[it].id == selected }?.let { sourceList.selectedIndex = it }
            status.text = if (list.isEmpty()) "No stores found among the app's module exports and providers." else ""
            showSource()
        }
    }

    private fun showSource() {
        val source = sourceList.selectedValue ?: return
        history.clear()
        source.history.asReversed().forEach(history::addElement)
        stateView.text = source.state
        if (!source.canJump && source.kind == "redux") status.text = JUMP_HELP
    }

    private fun queryAction(action: String) {
        val source = sourceList.selectedValue ?: return
        val key = Messages.showInputDialog(project, "Query key (JSON, e.g. [\"profile\"]):", "React Query", null) ?: return
        uiScope.launch {
            service.query(source, action, key)
            refresh()
        }
    }

    override fun dispose() = uiScope.cancel()

    companion object {
        const val JUMP_HELP = "Redux time travel needs the store made with Tandem connected: reload JavaScript (the store is made again, through Tandem's devtools hook)."
    }
}
