package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.crash.CrashService
import dev.dockside.host.getInstance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.time.format.DateTimeFormatter
import javax.swing.DefaultListModel
import javax.swing.JPanel

/** The Crashes tab: the app's native crashes on the device, with the crashing thread. */
class CrashesPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = CrashService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val crashes = DefaultListModel<CrashService.Crash>()
    private val frames = DefaultListModel<CrashService.Frame>()
    private val crashList = JBList(crashes)
    private val header = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val time = DateTimeFormatter.ofPattern("d MMM HH:mm:ss")

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideCrashes", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Read the app's crashes on the device", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : DumbAwareAction("Copy Report", "Copy the whole crash report", AllIcons.Actions.Copy) {
                override fun actionPerformed(e: AnActionEvent) {
                    crashList.selectedValue?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.raw)) }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = crashList.selectedValue != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        crashList.emptyText.text = "No crash of the app on this device"
        crashList.cellRenderer = object : com.intellij.ui.ColoredListCellRenderer<CrashService.Crash>() {
            override fun customizeCellRenderer(list: javax.swing.JList<out CrashService.Crash>, value: CrashService.Crash, index: Int, selected: Boolean, hasFocus: Boolean) {
                icon = AllIcons.General.Error
                append(value.title, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                value.reason?.let { append("  ${it.take(90)}") }
                append("  ${value.time.format(time)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        val frameList = JBList(frames).apply {
            emptyText.text = "Select a crash"
            cellRenderer = object : com.intellij.ui.ColoredListCellRenderer<CrashService.Frame>() {
                override fun customizeCellRenderer(list: javax.swing.JList<out CrashService.Frame>, value: CrashService.Frame, index: Int, selected: Boolean, hasFocus: Boolean) {
                    when {
                        value.file != null -> append(value.text, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                        value.ours -> append(value.text, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                        else -> append(value.text, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    val frame = selectedValue ?: return
                    val path = frame.file ?: return
                    if (e.clickCount < 2 && e.button != java.awt.event.MouseEvent.BUTTON1) return
                    LocalFileSystem.getInstance().findFileByPath(path)?.let {
                        OpenFileDescriptor(project, it, ((frame.line ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
                    }
                }
            })
        }
        crashList.addListSelectionListener {
            if (it.valueIsAdjusting) return@addListSelectionListener
            val crash = crashList.selectedValue
            frames.clear()
            crash?.frames?.forEach(frames::addElement)
            header.text = crash?.let { c ->
                "<html><b>${c.title}</b>${c.reason?.let { r -> "<br>${UIUtil.toHtml(r).removePrefix("<html>").removeSuffix("</html>").take(400)}" }.orEmpty()}" +
                    "<br><span style='color:gray'>${c.time.format(time)} · crashing thread (links open the project's code)</span></html>"
            }.orEmpty()
        }
        setContent(OnePixelSplitter(true, "dockside.crashesSplit", 0.35f).apply {
            firstComponent = JBScrollPane(crashList)
            secondComponent = JPanel(BorderLayout()).apply {
                add(header, BorderLayout.NORTH)
                add(JBScrollPane(frameList), BorderLayout.CENTER)
            }
        })
        uiScope.launch {
            service.crashes.collect { list ->
                val selected = crashList.selectedValue?.id
                crashes.clear()
                list.forEach(crashes::addElement)
                val index = list.indexOfFirst { it.id == selected }.takeIf { it >= 0 } ?: if (list.isNotEmpty()) 0 else -1
                if (index >= 0) crashList.selectedIndex = index
            }
        }
        // Read when the tab is first shown.
        addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) refresh() }
    }

    private fun refresh() {
        uiScope.launch { runCatching { service.refresh() } }
    }

    override fun dispose() = uiScope.cancel()
}
