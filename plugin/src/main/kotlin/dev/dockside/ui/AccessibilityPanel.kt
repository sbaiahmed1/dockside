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
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import dev.dockside.a11y.A11yIssue
import dev.dockside.a11y.AccessibilityService
import dev.dockside.a11y.AuditResult
import dev.dockside.a11y.IssueSeverity
import dev.dockside.components.ComponentTreeService
import dev.dockside.host.getInstance
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.DefaultTableCellRenderer

/** Accessibility problems on the screen the app shows: what, where on the device, and in which code. */
class AccessibilityPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = AccessibilityService.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val shown = mutableSetOf(IssueSeverity.ERROR, IssueSeverity.WARNING, IssueSeverity.INFO)

    private val model = ListTableModel<A11yIssue>(
        column("", 28) { "" },
        column("Issue", 150) { issue -> (if (service.comparison.value?.isNew(issue) == true) "New · " else "") + issue.title },
        column("Component", 160) { issue -> (issue.screen?.let { "$it  ›  " } ?: "") + "${issue.component}  ·  ${issue.element}" },
        column("Reference", 150) { it.reference.short },
        column("Details", 420) { it.message },
    )
    private val table = object : JBTable(model) {
        override fun getToolTipText(event: MouseEvent): String? {
            val row = rowAtPoint(event.point).takeIf { it >= 0 } ?: return null
            val issue = this@AccessibilityPanel.model.getItem(convertRowIndexToModel(row))
            return "<html>${issue.reference.description.replace("\n", "<br>")}<br><br>${issue.message}</html>"
        }
    }.apply {
        setShowGrid(false)
        emptyText.text = "Run the audit to check the screen the app shows."
        columnModel.getColumn(0).apply { maxWidth = JBUI.scale(28); cellRenderer = SeverityRenderer() }
    }
    private val summary = JBLabel().apply { border = JBUI.Borders.empty(4, 8) }

    /** The screen reader's focus order and what each stop announces. */
    private val focusModel = ListTableModel<dev.dockside.a11y.FocusStop>(
        object : ColumnInfo<dev.dockside.a11y.FocusStop, String>("#") {
            override fun valueOf(item: dev.dockside.a11y.FocusStop) = item.order.toString()
            override fun getPreferredStringValue() = "000"
        },
        object : ColumnInfo<dev.dockside.a11y.FocusStop, String>("Announces") {
            override fun valueOf(item: dev.dockside.a11y.FocusStop) = "“${item.announcement.ifEmpty { "(nothing)" }}”"
            override fun getPreferredStringValue() = "X".repeat(60)
        },
        object : ColumnInfo<dev.dockside.a11y.FocusStop, String>("Component") {
            override fun valueOf(item: dev.dockside.a11y.FocusStop) = "${item.component}  ·  ${item.element}"
            override fun getPreferredStringValue() = "X".repeat(24)
        },
    )
    private val focusTable = JBTable(focusModel).apply {
        setShowGrid(false)
        emptyText.text = "Run the audit to see what the screen reader focuses and announces."
        columnModel.getColumn(0).maxWidth = JBUI.scale(40)
    }
    /** A row of the native tree: an element the platform exposes, or a React stop it does not. */
    private data class NativeRow(val role: String, val text: String, val status: String, val frame: dev.dockside.inspector.NormalizedRect?)

    private val nativeModel = ListTableModel<NativeRow>(
        object : ColumnInfo<NativeRow, String>("Role") {
            override fun valueOf(item: NativeRow) = item.role
            override fun getPreferredStringValue() = "X".repeat(14)
        },
        object : ColumnInfo<NativeRow, String>("Label and value") {
            override fun valueOf(item: NativeRow) = item.text
            override fun getPreferredStringValue() = "X".repeat(50)
        },
        object : ColumnInfo<NativeRow, String>("Status") {
            override fun valueOf(item: NativeRow) = item.status
            override fun getPreferredStringValue() = "X".repeat(22)
        },
    )
    private val nativeTable = JBTable(nativeModel).apply {
        setShowGrid(false)
        emptyText.text = "Run the audit to see what iOS or Android expose to the screen reader."
    }
    private val tabs = com.intellij.ui.components.JBTabbedPane()

    init {
        Disposer.register(parent, this)
        tabs.addTab("Issues", JBScrollPane(table))
        tabs.addTab("Screen reader", JBScrollPane(focusTable))
        tabs.addTab("Native tree", JBScrollPane(nativeTable))
        nativeTable.selectionModel.addListSelectionListener { e ->
            if (e.valueIsAdjusting) return@addListSelectionListener
            val row = nativeTable.selectedRow.takeIf { it >= 0 }?.let { nativeModel.getItem(nativeTable.convertRowIndexToModel(it)) } ?: return@addListSelectionListener
            ComponentTreeService.getInstance(project).showRect(row.frame)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(summary, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        })
        focusTable.selectionModel.addListSelectionListener { e ->
            if (e.valueIsAdjusting) return@addListSelectionListener
            val stop = focusTable.selectedRow.takeIf { it >= 0 }?.let { focusModel.getItem(focusTable.convertRowIndexToModel(it)) } ?: return@addListSelectionListener
            ComponentTreeService.getInstance(project).showRect(stop.frame)
        }
        focusTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val stop = focusTable.selectedRow.takeIf { it >= 0 }?.let { focusModel.getItem(focusTable.convertRowIndexToModel(it)) } ?: return
                scope.launch { if (!service.open(stop)) summary.text = "No source location in this project for ${stop.component}." }
            }
        })
        toolbar = ActionManager.getInstance().createActionToolbar("DocksideAccessibility", actions(), true).also { it.targetComponent = this }.component

        table.selectionModel.addListSelectionListener { e ->
            if (e.valueIsAdjusting) return@addListSelectionListener
            val issue = selected() ?: return@addListSelectionListener
            val router = dev.dockside.router.RouterService.getInstance(project)
            val screen = issue.screen
            if (screen != null && router.current.value?.display != screen) {
                // Found on another screen: open it first, so the outline lands on the right element.
                router.open(screen)
                scope.launch {
                    kotlinx.coroutines.delay(1500)
                    ComponentTreeService.getInstance(project).showRect(issue.frame)
                }
            } else {
                ComponentTreeService.getInstance(project).showRect(issue.frame)
            }
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val issue = selected() ?: return
                scope.launch {
                    if (!service.open(issue)) summary.text = "No source location in this project for ${issue.component}."
                }
            }
        })
        scope.launch { service.result.collect { show(it) } }
        scope.launch { service.comparison.collect { show(service.result.value) } }
        scope.launch {
            RuntimeBridge.getInstance(project).state.collect { state ->
                if (state !is BridgeState.Connected) {
                    service.clear()
                    table.emptyText.text = "Run the app, then run the audit to check the screen it shows."
                } else {
                    table.emptyText.text = "Run the audit to check the screen the app shows."
                }
            }
        }
        // Audit when the tab is first shown, so it is never empty for no reason.
        addHierarchyListener {
            if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && service.result.value == null) runAudit()
        }
    }

    private fun selected(): A11yIssue? = table.selectedRow.takeIf { it >= 0 }?.let { model.getItem(table.convertRowIndexToModel(it)) }

    private fun runAudit() {
        scope.launch {
            summary.text = "Checking…"
            if (service.audit() == null) summary.text = "The app is not connected. Run it first."
        }
    }

    private fun show(result: AuditResult?) {
        val issues = result?.issues.orEmpty()
        model.items = issues.filter { it.severity in shown }
        focusModel.items = result?.focus.orEmpty()
        tabs.setTitleAt(1, result?.let { "${it.screenReader} (${it.focus.size} stops)" } ?: "Screen reader")
        val native = result?.native
        nativeModel.items = native?.let { n ->
            n.elements.map { (el, status) ->
                val text = listOf(el.label.ifBlank { "(no name)" }, el.value).filter { it.isNotBlank() }.joinToString(", ") + if (el.selected) ", selected" else ""
                NativeRow(el.role, text, status.text, el.frame)
            } + n.notExposed.map { NativeRow(it.role ?: it.element, it.announcement, "Expected, not exposed", it.frame) }
        }.orEmpty()
        tabs.setTitleAt(2, when {
            result == null -> "Native tree"
            native == null -> "Native tree (unavailable)"
            else -> "Native tree (${native.elements.size}, ${native.elements.count { it.second == dev.dockside.a11y.NativeStatus.NATIVE_ONLY }} native only)"
        })
        if (result == null) {
            summary.text = ""
            return
        }
        val counts = IssueSeverity.entries.associateWith { s -> issues.count { it.severity == s } }
        val since = service.comparison.value?.let { c ->
            " Since the baseline (${c.saved.savedAt.take(16).replace('T', ' ')}): ${c.new.size} new, ${c.fixed.size} fixed, ${c.open.size} still open."
        }.orEmpty()
        if (result.screens.isNotEmpty()) {
            val audited = result.screens.count { it.result != null }
            val skipped = result.screens.filter { it.result == null }
            summary.text = "$audited of ${result.screens.size} screens audited: ${counts[IssueSeverity.ERROR]} errors, ${counts[IssueSeverity.WARNING]} warnings, " +
                "${counts[IssueSeverity.INFO]} suggestions." + since + if (skipped.isEmpty()) "" else " Not audited: " + skipped.joinToString { "${it.screen} (${it.note})" }
            return
        }
        val standard = "${result.screenReader} focus modelled (${result.focus.size} stops). Checked against EN 301 549 (V3.2.1, WCAG 2.1 AA; V4.1.1 target size)."
        summary.text = if (issues.isEmpty()) {
            "No issues found in ${result.checked} elements on screen.$since $standard"
        } else {
            "${result.checked} elements checked: ${counts[IssueSeverity.ERROR]} errors, ${counts[IssueSeverity.WARNING]} warnings, " +
                "${counts[IssueSeverity.INFO]} suggestions.$since $standard Double-click an issue to open its code."
        }
    }

    private fun actions() = DefaultActionGroup().apply {
        add(object : DumbAwareAction("Run Audit", "Check the screen the app shows", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = runAudit()
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : DumbAwareAction(
            "Run Full Audit",
            "Also watches for content moving on its own, and checks the screen at the largest text size, in dark mode, with Increase Contrast (iOS) and in landscape; your device settings are restored afterwards",
            AllIcons.Actions.RunAll,
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                scope.launch {
                    val result = service.fullAudit { step -> scope.launch { summary.text = step } }
                    if (result == null) summary.text = "The app is not connected. Run it first."
                }
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : DumbAwareAction(
            "Audit Every Screen",
            "Opens every route of the app (Expo Router files or React Navigation screens), audits each, then returns to this screen",
            AllIcons.Actions.ListFiles,
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                scope.launch {
                    val result = service.auditAllScreens { step -> scope.launch { summary.text = step } }
                    if (result == null) summary.text = "No screen could be audited. Run the app first; screens are found from Expo Router files or React Navigation."
                }
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : DumbAwareAction(
            "Save as Baseline",
            "Save this result in .dockside/accessibility-baseline.json: later audits show what is new, fixed and still open",
            AllIcons.Actions.MenuSaveall,
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                val file = service.saveBaseline()
                summary.text = if (file == null) "Run an audit first." else "Baseline saved to ${file.path}. Later audits are compared with it."
            }
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = service.result.value != null
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : DumbAwareAction(
            "Export Report…",
            "Save the result: an EN 301 549 conformance report (HTML, every success criterion per screen, with screenshots), or JSON / JUnit XML for CI",
            AllIcons.ToolbarDecorator.Export,
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                val result = service.result.value ?: run {
                    summary.text = "Run an audit first (Audit Every Screen covers the whole app)."
                    return
                }
                val descriptor = com.intellij.openapi.fileChooser.FileSaverDescriptor(
                    "Export Accessibility Report", "HTML report, JSON, or JUnit XML (.xml) for CI", "html", "json", "xml",
                )
                val target = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
                    .save(project.basePath?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(it) }, "accessibility-report.html")
                    ?.file ?: return
                val device = dev.dockside.device.DeviceManager.getInstance(project).selected.value?.name ?: "Device"
                val app = dev.dockside.project.AppRunner.getInstance(project).app?.name ?: project.name
                // Compared now: the comparison shown can lag a result that just arrived.
                val comparison = service.baseline.value?.let { dev.dockside.a11y.Baseline.compare(it, result) }
                target.writeText(
                    when (target.extension.lowercase()) {
                        "json" -> dev.dockside.a11y.Exports.json(result, comparison, app, device)
                        "xml" -> dev.dockside.a11y.Exports.junit(result, comparison, app)
                        else -> dev.dockside.a11y.ConformanceReport.html(result, app, device, comparison = comparison)
                    },
                )
                summary.text = "Report saved to ${target.path}."
                if (target.extension.lowercase() == "html") com.intellij.ide.BrowserUtil.browse(target)
            }
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = service.result.value != null
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        add(object : ToggleAction("Outline Issues on Device", "Draw every issue on the device screen", DocksideIcons.Inspect) {
            override fun isSelected(e: AnActionEvent) = service.outlined.value
            override fun setSelected(e: AnActionEvent, state: Boolean) = service.setOutlined(state)
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        for ((severity, icon, label) in listOf(
            Triple(IssueSeverity.ERROR, AllIcons.General.Error, "Show Errors"),
            Triple(IssueSeverity.WARNING, AllIcons.General.Warning, "Show Warnings"),
            Triple(IssueSeverity.INFO, AllIcons.General.Information, "Show Suggestions"),
        )) {
            add(object : ToggleAction(label, null, icon) {
                override fun isSelected(e: AnActionEvent) = severity in shown
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state) shown += severity else shown -= severity
                    show(service.result.value)
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
    }

    override fun dispose() {
        service.setOutlined(false)
        scope.cancel()
    }

    private fun column(name: String, width: Int, value: (A11yIssue) -> String) = object : ColumnInfo<A11yIssue, String>(name) {
        override fun valueOf(item: A11yIssue) = value(item)
        override fun getPreferredStringValue() = "X".repeat(width / 8)
    }

    private inner class SeverityRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
            val c = super.getTableCellRendererComponent(table, "", isSelected, false, row, column)
            icon = when (model.getItem(table.convertRowIndexToModel(row)).severity) {
                IssueSeverity.ERROR -> AllIcons.General.Error
                IssueSeverity.WARNING -> AllIcons.General.Warning
                IssueSeverity.INFO -> AllIcons.General.Information
            }
            toolTipText = model.getItem(table.convertRowIndexToModel(row)).severity.name.lowercase()
            return c
        }
    }
}
