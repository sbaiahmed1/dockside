package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.apptools.AppArg
import dev.dockside.apptools.AppCommand
import dev.dockside.apptools.AppPanel
import dev.dockside.apptools.AppResult
import dev.dockside.apptools.AppToolsService
import dev.dockside.host.getInstance
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The App tab: the commands and panels the app registered with `command()` and `panel()` from
 * dockside-preview. A command is run with its arguments from a form; a panel's data is shown as a
 * tree and read again on demand.
 */
class AppToolsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private sealed interface Entry {
        val name: String
        val description: String
    }

    private class CommandEntry(val command: AppCommand) : Entry {
        override val name get() = command.name
        override val description get() = command.description
    }

    private class PanelEntry(val panel: AppPanel) : Entry {
        override val name get() = panel.name
        override val description get() = panel.description
    }

    private val service = AppToolsService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val model = DefaultListModel<Entry>()
    private val title = JBLabel(" ").apply { font = JBUI.Fonts.label().asBold() }
    private val description = JBLabel(" ").apply { foreground = UIUtil.getContextHelpForeground() }
    private val form = JPanel(BorderLayout())
    private val action = JButton("Run").apply { isVisible = false }
    private val status = JBLabel(" ")
    private val result = JsonTree(unfoldDepth = 2)
    private var inputs: List<Pair<AppArg, () -> String>> = emptyList()

    private val list = JBList(model).apply {
        emptyText.text = "No commands or panels"
        emptyText.appendLine("Register them in the app with command() and panel() from dockside-preview")
        cellRenderer = javax.swing.ListCellRenderer<Entry> { _, e, _, selected, _ ->
            val kind = if (e is CommandEntry) "Command" else "Panel"
            val about = if (e.description.isEmpty()) "" else "<br><font color='gray'>${StringUtil.escapeXmlEntities(e.description)}</font>"
            JBLabel("<html><b>${StringUtil.escapeXmlEntities(e.name)}</b>&nbsp;&nbsp;<font color='gray'>$kind</font>$about</html>").apply {
                icon = if (e is CommandEntry) AllIcons.Actions.Execute else AllIcons.Nodes.DataTables
                border = JBUI.Borders.empty(4, 6)
                isOpaque = selected
                if (selected) {
                    background = UIUtil.getListSelectionBackground(true)
                    foreground = UIUtil.getListSelectionForeground(true)
                }
            }
        }
        addListSelectionListener { if (!it.valueIsAdjusting) select(selectedValue) }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val entry = selectedValue ?: return
                val location = (entry as? CommandEntry)?.command?.location ?: (entry as? PanelEntry)?.panel?.location ?: return
                uiScope.launch { InspectorService.getInstance(project).open(InspectedComponent(entry.name, false, location)) }
            }
        })
    }

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideAppTools", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Read the app's commands and panels again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        result.emptyText.text = "Select a command or a panel"
        val detail = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(8)
                add(JPanel(BorderLayout()).apply {
                    add(title, BorderLayout.NORTH)
                    add(description, BorderLayout.CENTER)
                }, BorderLayout.NORTH)
                add(form, BorderLayout.CENTER)
                add(JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.emptyTop(6)
                    add(action, BorderLayout.WEST)
                    add(status.apply { border = JBUI.Borders.emptyLeft(8) }, BorderLayout.CENTER)
                }, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(JBScrollPane(result), BorderLayout.CENTER)
        }
        setContent(JBSplitter(false, 0.35f).apply {
            firstComponent = JBScrollPane(list)
            secondComponent = detail
        })
        action.addActionListener { act() }
        // The app registers them as its modules load, some after the first screen: read again a moment after it connects.
        uiScope.launch {
            RuntimeBridge.getInstance(project).state.collect { state ->
                if (state is BridgeState.Connected) {
                    refresh()
                    delay(2500)
                    refresh()
                } else {
                    model.clear()
                    list.emptyText.text = "Run the app to see its commands and panels"
                }
            }
        }
    }

    private fun refresh() {
        uiScope.launch {
            val tools = service.list()
            val selected = list.selectedValue?.let { it.name to (it is CommandEntry) }
            model.clear()
            list.emptyText.text = if (tools == null) "Run the app to see its commands and panels" else "No commands or panels"
            tools?.commands?.forEach { model.addElement(CommandEntry(it)) }
            tools?.panels?.forEach { model.addElement(PanelEntry(it)) }
            val again = (0 until model.size()).firstOrNull { i -> model[i].let { it.name to (it is CommandEntry) } == selected }
            if (again != null) list.selectedIndex = again
        }
    }

    private fun select(entry: Entry?) {
        form.removeAll()
        inputs = emptyList()
        status.text = " "
        title.text = entry?.name ?: " "
        description.text = entry?.description?.ifEmpty { " " } ?: " "
        action.isVisible = entry != null
        when (entry) {
            is CommandEntry -> {
                action.text = "Run"
                result.show(null, keepFolds = false)
                result.emptyText.text = "Run the command to see what it returns"
                val builder = FormBuilder.createFormBuilder()
                inputs = entry.command.args.map { arg ->
                    val (component, read) = input(arg)
                    builder.addLabeledComponent(arg.name + ":", component)
                    if (arg.description.isNotEmpty()) builder.addTooltip(arg.description)
                    arg to read
                }
                if (inputs.isNotEmpty()) form.add(builder.panel.apply { border = JBUI.Borders.emptyTop(6) }, BorderLayout.CENTER)
            }
            is PanelEntry -> {
                action.text = "Read Again"
                act()
            }
            null -> result.show(null, keepFolds = false)
        }
        form.revalidate()
        form.repaint()
    }

    /** The field for an argument and how to read it as text. */
    private fun input(arg: AppArg): Pair<JComponent, () -> String> = when {
        arg.type == "boolean" -> JBCheckBox().apply { isSelected = arg.default?.content == "true" }.let { box -> box to { box.isSelected.toString() } }
        arg.choices.isNotEmpty() -> ComboBox(arg.choices.toTypedArray()).apply { arg.default?.content?.let { selectedItem = it } }.let { box -> box to { box.selectedItem as? String ?: "" } }
        else -> JBTextField(arg.default?.content.orEmpty(), 24).let { field -> field to { field.text } }
    }

    private fun act() {
        val entry = list.selectedValue ?: return
        status.foreground = UIUtil.getLabelForeground()
        status.text = if (entry is CommandEntry) "Running…" else "Reading…"
        uiScope.launch {
            val answer: AppResult = when (entry) {
                is CommandEntry -> {
                    val values = HashMap<String, JsonPrimitive>()
                    for ((arg, read) in inputs) {
                        val text = read()
                        if (text.isEmpty() && arg.type != "string") continue
                        values[arg.name] = AppToolsService.value(arg, text) ?: run {
                            fail("${arg.name} must be a ${arg.type}.")
                            return@launch
                        }
                    }
                    service.run(entry.command, values)
                }
                is PanelEntry -> service.read(entry.panel)
            }
            if (list.selectedValue !== entry) return@launch
            if (answer.ok) {
                status.text = if (entry is CommandEntry) "Done." else " "
                result.show(answer.value, keepFolds = entry is PanelEntry)
                result.emptyText.text = "Nothing returned"
            } else {
                fail(answer.error ?: "Failed.")
            }
        }
    }

    private fun fail(message: String) {
        status.foreground = JBColor.RED
        status.text = message
    }

    override fun dispose() {
        uiScope.cancel()
    }
}
