package dev.tandem.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import dev.tandem.network.NetworkRequest
import dev.tandem.network.NetworkService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableCellRenderer

/** Request list and details for the app's network traffic. */
class NetworkPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = NetworkService.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val search = SearchTextField(false)

    private val columns = arrayOf<ColumnInfo<NetworkRequest, *>>(
        column("Status", 60) { r -> r.error ?: r.status?.toString() ?: if (r.isWebSocket) "WS" else "…" },
        column("Method", 60) { it.method },
        column("Name", 260) { it.name },
        column("Type", 90) { it.type.ifEmpty { it.mimeType } },
        column("Size", 70) { if (it.size > 0) formatSize(it.size) else "" },
        column("Time", 70) { r -> r.durationMillis?.let { "$it ms" } ?: "" },
    )
    private val model = ListTableModel<NetworkRequest>(*columns)
    private val table = JBTable(model).apply {
        setShowGrid(false)
        autoCreateRowSorter = false
        setDefaultRenderer(Any::class.java, StatusRenderer())
        emptyText.text = "No requests yet. Network activity appears here while the app runs."
    }
    private val headersArea = textArea()
    private val requestArea = textArea()
    private val responseArea = textArea()
    private val timingArea = textArea()

    init {
        Disposer.register(parent, this)
        val details = JBTabbedPane().apply {
            addTab("Headers", JBScrollPane(headersArea))
            addTab("Request", JBScrollPane(requestArea))
            addTab("Response", JBScrollPane(responseArea))
            addTab("Timing", JBScrollPane(timingArea))
        }
        val splitter = JBSplitter(true, 0.55f).apply {
            firstComponent = JBScrollPane(table)
            secondComponent = details
        }
        setContent(splitter)

        val actions = DefaultActionGroup().apply {
            add(object : DumbAwareAction("Clear", null, AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) = service.clear()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("TandemNetwork", actions, true)
        toolbar.targetComponent = this
        val lab = dev.tandem.network.NetworkLabService.getInstance(project)
        val profiles = com.intellij.openapi.ui.ComboBox(dev.tandem.network.NetworkLabService.Profile.entries.toTypedArray()).apply {
            toolTipText = "Network conditions for the app's fetch and XMLHttpRequest requests"
            addActionListener { lab.setProfile(selectedItem as dev.tandem.network.NetworkLabService.Profile) }
        }
        val loss = com.intellij.openapi.ui.ComboBox(arrayOf(0, 5, 10, 25, 50)).apply {
            toolTipText = "Share of requests dropped (packet loss)"
            renderer = javax.swing.DefaultListCellRenderer().let { base ->
                javax.swing.ListCellRenderer<Int> { list, value, index, selected, focus -> base.getListCellRendererComponent(list, "$value% loss", index, selected, focus) }
            }
            addActionListener { lab.setLoss(selectedItem as Int) }
        }
        val rules = javax.swing.JButton("Mocks & Breakpoints…").apply {
            addActionListener { NetworkRulesDialog(project).show() }
        }
        val paused = JPanel(BorderLayout()).apply { isVisible = false; border = JBUI.Borders.empty(2, 8) }
        setToolbar(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(search.apply { border = JBUI.Borders.empty(2, 4) }, BorderLayout.CENTER)
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0)).apply {
                add(profiles)
                add(loss)
                add(rules)
            }, BorderLayout.EAST)
            add(paused, BorderLayout.SOUTH)
        })
        scope.launch {
            lab.paused.collect { held ->
                paused.removeAll()
                paused.isVisible = held.isNotEmpty()
                held.firstOrNull()?.let { p ->
                    paused.add(com.intellij.ui.components.JBLabel("Held at a breakpoint: ${p.method} ${p.url}" + if (held.size > 1) " (+${held.size - 1} more)" else ""), BorderLayout.CENTER)
                    paused.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 4, 0)).apply {
                        add(javax.swing.JButton("Continue").apply { addActionListener { lab.release(p, true) } })
                        add(javax.swing.JButton("Fail").apply { addActionListener { lab.release(p, false) } })
                    }, BorderLayout.EAST)
                }
                paused.revalidate()
                paused.repaint()
            }
        }

        search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = reload()
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        reload()
        scope.launch {
            service.changes.collect { changed ->
                if (changed == null) {
                    reload()
                } else {
                    val index = model.items.indexOfFirst { it === changed }
                    when {
                        index >= 0 -> model.fireTableRowsUpdated(index, index)
                        matches(changed) -> model.addRow(changed)
                    }
                    if (selected() === changed) showSelected()
                }
            }
        }
    }

    private fun matches(request: NetworkRequest): Boolean {
        val text = search.text.trim()
        return text.isEmpty() || request.url.contains(text, ignoreCase = true) || request.method.equals(text, ignoreCase = true)
    }

    private fun reload() {
        model.items = service.all().filter(::matches)
    }

    private fun selected(): NetworkRequest? = table.selectedRow.takeIf { it >= 0 }?.let { model.getItem(table.convertRowIndexToModel(it)) }

    private fun showSelected() {
        val r = selected() ?: run {
            listOf(headersArea, requestArea, responseArea, timingArea).forEach { it.text = "" }
            return
        }
        headersArea.text = buildString {
            appendLine("${r.method} ${r.url}")
            r.status?.let { appendLine("Status: $it ${r.statusText}") }
            r.error?.let { appendLine("Error: $it") }
            appendLine()
            appendLine("Request headers")
            r.requestHeaders.forEach { (k, v) -> appendLine("  $k: $v") }
            appendLine()
            appendLine("Response headers")
            r.responseHeaders.forEach { (k, v) -> appendLine("  $k: $v") }
        }
        requestArea.text = prettify(r.requestBody) ?: "(no body)"
        timingArea.text = buildString {
            appendLine("Started: ${java.text.SimpleDateFormat("HH:mm:ss.SSS").format(java.util.Date(r.wallTimeMillis))}")
            r.responseTime?.let { appendLine("Waiting for response: ${((it - r.startTime) * 1000).toLong()} ms") }
            r.durationMillis?.let { appendLine("Total: $it ms") }
        }
        if (r.isWebSocket) {
            responseArea.text = synchronized(r.frames) { r.frames.joinToString("\n") { (if (it.sent) "↑ " else "↓ ") + it.data } }
            return
        }
        responseArea.text = "Loading…"
        scope.launch {
            val body = service.loadBody(r)
            if (selected() !== r) return@launch
            responseArea.text = when {
                body == null -> if (r.finished) "(body not available)" else "(waiting for the response)"
                r.responseBodyBase64 -> "(binary, ${body.length * 3 / 4} bytes)"
                else -> prettify(body)
            }
            responseArea.caretPosition = 0
        }
    }

    private fun prettify(text: String?): String? {
        if (text == null) return null
        val trimmed = text.trim()
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) return text
        return runCatching {
            val element = kotlinx.serialization.json.Json.parseToJsonElement(trimmed)
            kotlinx.serialization.json.Json { prettyPrint = true }.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), element)
        }.getOrDefault(text)
    }

    private fun textArea() = JBTextArea().apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)
        border = JBUI.Borders.empty(6)
    }

    private inner class StatusRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, false, row, column)
            val request = model.getItem(table.convertRowIndexToModel(row))
            if (!isSelected) {
                foreground = when {
                    request.error != null || (request.status ?: 0) >= 400 -> JBColor.RED
                    !request.finished -> JBColor.GRAY
                    else -> table.foreground
                }
            }
            return c
        }
    }

    private fun column(name: String, width: Int, value: (NetworkRequest) -> String) = object : ColumnInfo<NetworkRequest, String>(name) {
        override fun valueOf(item: NetworkRequest) = value(item)
        override fun getPreferredStringValue() = "X".repeat(width / 8)
    }

    private fun formatSize(bytes: Long) = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f kB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }

    override fun dispose() {
        scope.cancel()
    }
}
