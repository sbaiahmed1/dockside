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
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.dockside.host.getInstance
import dev.dockside.release.AppSize
import dev.dockside.release.Finding
import dev.dockside.release.ReleaseService
import dev.dockside.release.summary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.io.File
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/** The Release tab: store checks, security checks and the size of a built app. */
class ReleasePanel(project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())

    init {
        Disposer.register(parent, this)
        val service = ReleaseService.getInstance(project)
        add(JBTabbedPane().apply {
            addTab("Store Checks", ChecksView(project, uiScope, "DocksideStoreChecks",
                "What App Store Connect and Google Play check: privacy manifest, permission texts, icons, launch screens, versions, permissions.") { service.storeChecks() })
            addTab("Security", ChecksView(project, uiScope, "DocksideSecurityChecks",
                "Secrets in the app, tokens in plain storage, plain-HTTP traffic. Run the app to also check its production bundle, storage and traffic.") { service.securityChecks() })
            addTab("App Size", SizeView(project, uiScope))
        }, BorderLayout.CENTER)
    }

    override fun dispose() = uiScope.cancel()
}

private fun open(project: Project, file: File?, line: Int) {
    val vf = file?.let { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) } ?: return
    if (vf.isDirectory) return
    OpenFileDescriptor(project, vf, (line - 1).coerceAtLeast(0), 0).navigate(true)
}

private fun icon(severity: Finding.Severity) = when (severity) {
    Finding.Severity.ERROR -> AllIcons.General.Error
    Finding.Severity.WARNING -> AllIcons.General.Warning
    Finding.Severity.INFO -> AllIcons.General.Information
    Finding.Severity.OK -> AllIcons.General.InspectionsOK
}

/** A list of findings grouped by area, with the selected one's text below. */
private class ChecksView(
    private val project: Project,
    private val scope: CoroutineScope,
    place: String,
    intro: String,
    private val run: suspend () -> ReleaseService.Checks?,
) : SimpleToolWindowPanel(true, true) {
    private val summary = JBLabel(intro).apply { border = JBUI.Borders.empty(6, 8); foreground = UIUtil.getContextHelpForeground() }
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val detail = JEditorPane("text/html", "").apply { isEditable = false; border = JBUI.Borders.empty(6, 8) }
    private var last: ReleaseService.Checks? = null
    private var showPassed = true
    private var running = false
    private var ran = false

    private data class Area(val name: String, val findings: List<Finding>)

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                    is Area -> {
                        icon = icon(o.findings.minOf { it.severity })
                        append(o.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        val problems = o.findings.count { it.severity == Finding.Severity.ERROR || it.severity == Finding.Severity.WARNING }
                        append("  " + if (problems == 0) "${o.findings.size} passed" else "$problems to fix", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    is Finding -> {
                        icon = icon(o.severity)
                        append(o.title)
                        append("  ${o.platform.label}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        if (o.file != null && o.file.isFile) append("  ${o.file.name}${if (o.line > 0) ":${o.line}" else ""}", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                    }
                }
            }
        }
        tree.addTreeSelectionListener { showDetail((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Finding) }
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Finding)?.let { open(project, it.file, it.line) }
            }
        })
        val toolbar = ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup().apply {
            add(object : DumbAwareAction("Check Again", "Read the project (and the running app) again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = check()
                override fun update(e: AnActionEvent) { e.presentation.isEnabled = !running }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : ToggleAction("Show Passed Checks", "List the checks that passed too", AllIcons.General.InspectionsOK) {
                override fun isSelected(e: AnActionEvent) = showPassed
                override fun setSelected(e: AnActionEvent, state: Boolean) { showPassed = state; last?.let(::show) }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(JPanel(BorderLayout()).apply {
            add(summary, BorderLayout.NORTH)
            add(OnePixelSplitter(true, "dockside.release.$place", 0.7f).apply {
                firstComponent = JBScrollPane(tree)
                secondComponent = JBScrollPane(detail)
            }, BorderLayout.CENTER)
        })
        addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && !ran) check() }
    }

    fun check() {
        if (running) return
        running = true
        ran = true
        summary.text = "Checking…"
        scope.launch {
            try {
                val result = runCatching { run() }.onFailure { summary.text = "The checks failed: ${it.message}" }.getOrNull()
                if (result == null) {
                    if (summary.text == "Checking…") summary.text = "No React Native app in this project."
                    return@launch
                }
                last = result
                show(result)
            } finally {
                running = false
            }
        }
    }

    private fun show(result: ReleaseService.Checks) {
        val shown = result.findings.filter { showPassed || it.severity != Finding.Severity.OK }
        root.removeAllChildren()
        shown.groupBy { it.area }.map { (name, list) -> Area(name, list) }
            .sortedWith(compareBy({ a -> a.findings.minOf { it.severity.ordinal } }, { it.name }))
            .forEach { area ->
                val node = DefaultMutableTreeNode(area)
                area.findings.forEach { node.add(DefaultMutableTreeNode(it)) }
                root.add(node)
            }
        model.reload()
        // Areas with something to fix open; passed ones stay closed.
        for (i in 0 until root.childCount) {
            val node = root.getChildAt(i) as DefaultMutableTreeNode
            val area = node.userObject as Area
            if (area.findings.any { it.severity <= Finding.Severity.WARNING }) tree.expandPath(javax.swing.tree.TreePath(node.path))
        }
        summary.text = "<html>${result.findings.summary()}" + result.notes.joinToString("") { "<br>$it" } + "</html>"
        TreeUtil.promiseSelectFirstLeaf(tree)
    }

    private fun showDetail(f: Finding?) {
        if (f == null) { detail.text = ""; return }
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val where = f.file?.let { "<p style='color:gray'>${esc(it.path)}${if (f.line > 0) ":${f.line}" else ""} (double-click to open)</p>" }.orEmpty()
        detail.text = "<html><body style='font-family:sans-serif'><b>${esc(f.title)}</b> <span style='color:gray'>· ${f.severity.label} · ${f.platform.label}</span>" +
            (if (f.detail.isNotEmpty()) "<p>${esc(f.detail)}</p>" else "") + where + "</body></html>"
        detail.caretPosition = 0
    }
}

/** The size of a built app, by category, compared with the platform's previous report. */
private class SizeView(private val project: Project, private val scope: CoroutineScope) : SimpleToolWindowPanel(true, true) {
    private val service = ReleaseService.getInstance(project)
    private val header = JBLabel("Choose a build: an APK, AAB, IPA, .app or .xcarchive.").apply { border = JBUI.Borders.empty(6, 8) }
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val notes = JEditorPane("text/html", "").apply { isEditable = false; border = JBUI.Borders.empty(6, 8) }
    private var result: ReleaseService.SizeResult? = null
    private var busy = false

    private data class Row(val name: String, val compressed: Long, val raw: Long, val share: Double, val delta: Long?)

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                val r = (value as? DefaultMutableTreeNode)?.userObject as? Row ?: return
                append(r.name, if (leaf) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("   ${AppSize.format(r.compressed)}", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(String.format(java.util.Locale.ROOT, "  %.1f%%", r.share * 100), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (r.raw != r.compressed) append("  ${AppSize.format(r.raw)} uncompressed", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                r.delta?.takeIf { it != 0L }?.let { d ->
                    append("  ${if (d > 0) "+" else "−"}${AppSize.format(Math.abs(d))}", if (d > 0) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
                }
            }
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideAppSize", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Analyze Build…", "Choose an APK, AAB, IPA, .app or .xcarchive", AllIcons.Actions.MenuOpen) {
                override fun actionPerformed(e: AnActionEvent) = choose()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Recent Builds", "The project's builds: Gradle outputs, Xcode products and archives", AllIcons.Vcs.History) {
                override fun actionPerformed(e: AnActionEvent) = recent(e)
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Analyze Again", "Read the same build again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) { result?.report?.file?.let(::analyze) }
                override fun update(e: AnActionEvent) { e.presentation.isEnabled = result != null && !busy }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        setContent(JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(OnePixelSplitter(true, "dockside.release.size", 0.72f).apply {
                firstComponent = JBScrollPane(tree)
                secondComponent = JBScrollPane(notes)
            }, BorderLayout.CENTER)
        })
        service.size.value?.let(::show)
        addHierarchyListener {
            if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && result == null && !busy) {
                scope.launch {
                    val latest = withContext(Dispatchers.IO) { service.builds() }.firstOrNull()
                    if (latest != null && result == null) analyze(latest) else if (latest == null) header.text = "No build found: build the app (Run builds a development one), or choose a file."
                }
            }
        }
    }

    private fun choose() {
        val descriptor = FileChooserDescriptor(true, true, false, false, false, false)
            .withTitle("Built App").withDescription("An APK, AAB, IPA, .app or .xcarchive")
            .withFileFilter { it.isDirectory && (it.name.endsWith(".app") || it.name.endsWith(".xcarchive")) || it.extension?.lowercase() in setOf("apk", "aab", "ipa") }
        val start = service.root()?.let { LocalFileSystem.getInstance().findFileByIoFile(it) }
        FileChooser.chooseFile(descriptor, project, start)?.let { analyze(File(it.path)) }
    }

    private fun recent(e: AnActionEvent) {
        scope.launch {
            val builds = withContext(Dispatchers.IO) { service.builds() }
            if (builds.isEmpty()) { header.text = "No build found: build the app, or choose a file."; return@launch }
            val base = service.root()
            val dates = java.text.SimpleDateFormat("d MMM HH:mm")
            JBPopupFactory.getInstance().createPopupChooserBuilder(builds)
                .setTitle("Recent Builds")
                .setRenderer(com.intellij.ui.SimpleListCellRenderer.create<File> { label, f, _ ->
                    val path = base?.let { b -> runCatching { f.relativeTo(b).path }.getOrNull()?.takeIf { !it.startsWith("..") } } ?: f.path.replace(System.getProperty("user.home"), "~")
                    label.text = "${f.name}   ${dates.format(java.util.Date(f.lastModified()))}   $path"
                })
                .setItemChosenCallback { analyze(it) }
                .createPopup().showUnderneathOf(e.inputEvent?.component ?: this@SizeView)
        }
    }

    fun analyze(file: File) {
        if (busy) return
        busy = true
        header.text = "Reading ${file.name}…"
        scope.launch {
            try {
                runCatching { service.analyzeSize(file) }.onSuccess(::show).onFailure { header.text = "${file.name} could not be read: ${it.message}" }
            } finally {
                busy = false
            }
        }
    }

    private fun show(r: ReleaseService.SizeResult) {
        result = r
        val report = r.report
        val total = report.compressed.coerceAtLeast(1)
        root.removeAllChildren()
        for (c in report.categories) {
            val delta = r.previous?.let { p -> c.compressed - (p.categories[c.name] ?: 0) }
            val node = DefaultMutableTreeNode(Row(c.name, c.compressed, c.raw, c.compressed.toDouble() / total, delta))
            c.items.take(200).forEach { node.add(DefaultMutableTreeNode(Row(it.path, it.compressed, it.raw, it.compressed.toDouble() / total, null))) }
            if (c.items.size > 200) node.add(DefaultMutableTreeNode(Row("${c.items.size - 200} more…", c.items.drop(200).sumOf { it.compressed }, c.items.drop(200).sumOf { it.raw }, 0.0, null)))
            root.add(node)
        }
        model.reload()
        val delta = r.previous?.let { report.compressed - it.compressed }
        header.text = "<html><b>${report.file.name}</b> <span style='color:gray'>${report.kind.label}</span><br>" +
            "${AppSize.format(report.compressed)} compressed · ${AppSize.format(report.raw)} uncompressed" +
            (report.download?.let { " · about ${AppSize.format(it)} downloaded" } ?: "") +
            (delta?.let { d -> " · ${if (d >= 0) "+" else "−"}${AppSize.format(Math.abs(d))} since ${r.previous.file.substringAfterLast('/')}" } ?: "") +
            (if (report.facts.isNotEmpty()) "<br><span style='color:gray'>" + report.facts.joinToString(" · ") { "${it.first}: ${it.second}" } + "</span>" else "") + "</html>"
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        notes.text = "<html><body style='font-family:sans-serif'><ul>" + report.notes.joinToString("") { "<li>${esc(it)}</li>" } + "</ul></body></html>"
        notes.caretPosition = 0
    }
}
