package dev.dockside.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.network.NetworkLabService
import dev.dockside.network.NetworkLabService.Rule
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.table.DefaultTableModel

/** Mock rules and breakpoints: for requests whose URL contains a text, answer, fail, or hold them. */
class NetworkRulesDialog(project: Project) : DialogWrapper(project) {
    private val lab = NetworkLabService.getInstance(project)
    private val columns = arrayOf("URL contains", "Method", "Action", "Status", "Body", "Content type", "Delay ms")
    private val model = DefaultTableModel(columns, 0)
    private val table = JBTable(model)

    init {
        title = "Network Mocks and Breakpoints"
        lab.rules.value.forEach { r -> model.addRow(arrayOf<Any>(r.url, r.method.orEmpty(), r.action.name, r.status, r.body, r.contentType, r.delayMs)) }
        table.columnModel.getColumn(2).cellEditor = DefaultCellEditor(com.intellij.openapi.ui.ComboBox(Rule.Action.entries.map { it.name }.toTypedArray()))
        init()
    }

    override fun createCenterPanel(): JComponent = ToolbarDecorator.createDecorator(table)
        .setAddAction { model.addRow(arrayOf<Any>("/api/", "", "MOCK", 200, "{}", "application/json", 0)) }
        .setRemoveAction { table.selectedRows.sortedDescending().forEach { model.removeRow(it) } }
        .createPanel().apply { preferredSize = JBUI.size(820, 280) }

    override fun doOKAction() {
        if (table.isEditing) table.cellEditor.stopCellEditing()
        val rules = (0 until model.rowCount).mapNotNull { row ->
            fun cell(c: Int) = model.getValueAt(row, c)?.toString().orEmpty()
            val url = cell(0).ifBlank { return@mapNotNull null }
            Rule(
                url = url,
                method = cell(1).ifBlank { null },
                action = runCatching { Rule.Action.valueOf(cell(2)) }.getOrDefault(Rule.Action.MOCK),
                status = cell(3).toIntOrNull() ?: 200,
                body = cell(4),
                contentType = cell(5).ifBlank { "application/json" },
                delayMs = cell(6).toIntOrNull() ?: 0,
            )
        }
        lab.setRules(rules)
        super.doOKAction()
    }
}
