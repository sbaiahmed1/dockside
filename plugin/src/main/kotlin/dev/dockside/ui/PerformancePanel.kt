package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.util.text.StringUtil
import dev.dockside.host.getInstance
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.perf.PerfPoint
import dev.dockside.perf.PerformanceService
import dev.dockside.perf.SlowCommit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BasicStroke
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JPanel

/** The Performance tab: frame rates, load, CPU and memory over time, and the commits that dropped frames. */
class PerformancePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = PerformanceService.getInstance(project)
    private val cpu = dev.dockside.perf.CpuProfiler.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val charts = listOf(
        Chart("JS frames/s", 60.0, { it.jsFps?.toDouble() }, "UI frames/s", { it.uiFps }),
        Chart("Longest JS frame ms", null, { it.longestFrameMs }, "Janky UI frames %", { it.jank?.times(100) }),
        Chart("CPU % (app process)", 100.0, { it.cpu }),
        Chart("Memory MB", null, { it.memoryMb }, "JS heap MB", { it.heapMb }),
    )
    private val slowModel = DefaultListModel<SlowCommit>()
    private val profileModel = DefaultListModel<dev.dockside.perf.ProfiledComponent>()
    private val tabs = com.intellij.ui.components.JBTabbedPane()
    private val time = SimpleDateFormat("HH:mm:ss")

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksidePerformance", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Record", "Sample the app's performance every second", AllIcons.Actions.Execute) {
                override fun actionPerformed(e: AnActionEvent) = service.start()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = !service.running.value
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : DumbAwareAction("Stop", "Stop sampling", AllIcons.Actions.Suspend) {
                override fun actionPerformed(e: AnActionEvent) = service.stop()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = service.running.value
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
            add(object : DumbAwareAction("Profile Renders", "Record every render and why it happened; stop to see the results", AllIcons.Actions.ProfileCPU) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch {
                        if (service.profiling.value) {
                            service.stopProfile()
                            tabs.selectedIndex = 1
                        } else {
                            service.startProfile()
                        }
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.text = if (service.profiling.value) "Stop Profiling" else "Profile Renders"
                    e.presentation.icon = if (service.profiling.value) AllIcons.Actions.Suspend else AllIcons.Actions.ProfileCPU
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : DumbAwareAction("Profile CPU", "Sample where the JavaScript thread spends its time; stop to see the flame graph", AllIcons.Actions.StartMemoryProfile) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch {
                        if (cpu.recording.value) {
                            cpu.stop()
                        } else {
                            cpu.start()
                        }
                        tabs.selectedIndex = CPU_TAB
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.text = if (cpu.recording.value) "Stop CPU Profile" else "Profile CPU"
                    e.presentation.icon = if (cpu.recording.value) AllIcons.Actions.Suspend else AllIcons.Actions.StartMemoryProfile
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            add(object : DumbAwareAction("Open CPU Profile…", "Open a .cpuprofile file (saved by Dockside or Chrome DevTools)", AllIcons.Actions.MenuOpen) {
                override fun actionPerformed(e: AnActionEvent) {
                    val descriptor = com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor("cpuprofile")
                    val start = cpu.profile.value?.file?.parentFile?.let { com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByIoFile(it) }
                    val chosen = com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, start) ?: return
                    uiScope.launch {
                        cpu.load(java.io.File(chosen.path))
                        tabs.selectedIndex = CPU_TAB
                    }
                }
            })
            addSeparator()
            add(object : DumbAwareAction("Take Heap Baseline", "Snapshot the JS heap now, to compare with later (after using the app)", AllIcons.Actions.Dump) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch { if (service.heapBaseline()) tabs.selectedIndex = 2 }
                }
            })
            add(object : DumbAwareAction("Compare Heap", "Snapshot the JS heap again: objects created since the baseline and still alive, and what holds them", AllIcons.Actions.Diff) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch {
                        service.heapCompare()
                        tabs.selectedIndex = 2
                    }
                }
            })
            add(object : DumbAwareAction("Clear", "Clear the graphs and slow commits", AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) = service.clear()
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        val grid = JPanel(GridLayout(2, 2, JBUI.scale(8), JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8)
            charts.forEach { add(it) }
        }
        val list = JBList(slowModel).apply {
            emptyText.text = "Commits slower than a frame (16 ms) appear here while recording"
            cellRenderer = javax.swing.ListCellRenderer<SlowCommit> { _, value, _, selected, _ ->
                javax.swing.JLabel(
                    "${time.format(Date(value.time))}  ${"%.0f".format(value.ms)} ms  " +
                        value.components.joinToString("  ·  ") { "${it.name} ${"%.1f".format(it.ms)} ms" },
                ).apply {
                    border = JBUI.Borders.empty(2, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount != 2) return
                    val commit = selectedValue ?: return
                    val component = commit.components.firstOrNull { it.site != null } ?: return
                    uiScope.launch {
                        val inspector = InspectorService.getInstance(project)
                        inspector.location(component.site!!)?.let { inspector.open(InspectedComponent(component.name, false, it)) }
                    }
                }
            })
            toolTipText = "Double-click to open the slowest component's code"
        }
        val profileList = JBList(profileModel).apply {
            emptyText.text = "Profile Renders, use the app, then Stop Profiling: each component's renders and why"
            cellRenderer = javax.swing.ListCellRenderer<dev.dockside.perf.ProfiledComponent> { _, c, _, selected, _ ->
                val why = c.reasons.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ×${it.value}" }
                javax.swing.JLabel("<html><b>${c.name}</b>  ${c.renders} renders · ${"%.1f".format(c.totalMs)} ms (max ${"%.1f".format(c.maxMs)})<br>&nbsp;&nbsp;$why</html>").apply {
                    border = JBUI.Borders.empty(3, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount != 2) return
                    val c = selectedValue ?: return
                    val site = c.site ?: return
                    uiScope.launch {
                        val inspector = InspectorService.getInstance(project)
                        inspector.location(site)?.let { inspector.open(InspectedComponent(c.name, false, it)) }
                    }
                }
            })
        }
        tabs.addTab("Slow commits", JBScrollPane(list))
        tabs.addTab("Renders", JBScrollPane(profileList))
        val growthModel = DefaultListModel<PerformanceService.Growth>()
        val growthList = JBList(growthModel).apply {
            emptyText.text = "Take Heap Baseline, use the app (open and close a screen), then Compare Heap"
            cellRenderer = javax.swing.ListCellRenderer<PerformanceService.Growth> { _, g, _, selected, _ ->
                val held = g.path?.let { "<br>&nbsp;&nbsp;held by: " + com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(it.joinToString(" → ")) }.orEmpty() +
                    g.site?.let { "<br>&nbsp;&nbsp;kept by the function at ${java.io.File(it.file).name}:${it.line}" }.orEmpty()
                javax.swing.JLabel("<html><b>${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(g.group)}</b>  +${g.count} objects · ${g.bytes / 1024} KB$held</html>").apply {
                    border = JBUI.Borders.empty(3, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
        }
        growthList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val site = growthList.selectedValue?.site ?: return
                uiScope.launch { InspectorService.getInstance(project).open(InspectedComponent("closure", false, site)) }
            }
        })
        tabs.addTab("Memory", JBScrollPane(growthList))
        val startupModel = DefaultListModel<dev.dockside.perf.StartupService.Run>()
        val startup = dev.dockside.perf.StartupService.getInstance(project)
        val startupList = JBList(startupModel).apply {
            emptyText.text = "Each launch from Dockside (Run App) is timed here"
            cellRenderer = javax.swing.ListCellRenderer<dev.dockside.perf.StartupService.Run> { _, r, _, selected, _ ->
                fun ms(v: Long?) = v?.let { "$it ms" } ?: "–"
                val ratio = dev.dockside.perf.StartupService.comparedWithBefore(r, startup.runs.value)
                val trend = when {
                    ratio == null -> ""
                    ratio > 1.2 -> "  <font color='#D9534F'>⚠ ${((ratio - 1) * 100).toInt()}% slower than before</font>"
                    ratio < 0.8 -> "  ${((1 - ratio) * 100).toInt()}% faster than before"
                    else -> ""
                }
                javax.swing.JLabel("<html><b>${time.format(Date(r.time))}</b> ${StringUtil.escapeXmlEntities(r.device)}: ${ms(r.totalMs)} to the first screen$trend" +
                    "<br>&nbsp;&nbsp;native start ${ms(r.nativeMs)} · runtime and bundle load ${ms(r.bundleMs)} · app code to first screen ${ms(r.screenMs)}</html>").apply {
                    border = JBUI.Borders.empty(3, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
        }
        tabs.addTab("Startup", JBScrollPane(startupList))
        tabs.addTab("CPU", cpuPanel())
        uiScope.launch {
            startup.runs.collect { runs ->
                startupModel.clear()
                runs.asReversed().forEach(startupModel::addElement)
            }
        }
        uiScope.launch {
            service.growth.collect { growth ->
                growthModel.clear()
                growth?.forEach(growthModel::addElement)
            }
        }
        setContent(JBSplitter(true, 0.6f).apply {
            firstComponent = grid
            secondComponent = tabs
        })
        uiScope.launch {
            service.profile.collect { profile ->
                profileModel.clear()
                profile?.components?.forEach(profileModel::addElement)
            }
        }
        uiScope.launch { service.points.collect { points -> charts.forEach { it.points = points } } }
        uiScope.launch {
            service.slow.collect { slow ->
                slowModel.clear()
                slow.asReversed().forEach(slowModel::addElement)
            }
        }
    }

    override fun dispose() = uiScope.cancel()

    /** A line chart of one or two series over the last two minutes. [max]: the scale's top (null: from the data). */
    class Chart(
        private val title: String,
        private val max: Double?,
        private val series: (PerfPoint) -> Double?,
        private val title2: String? = null,
        private val series2: ((PerfPoint) -> Double?)? = null,
    ) : JComponent() {
        var points: List<PerfPoint> = emptyList()
            set(value) {
                field = value
                repaint()
            }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = JBColor.background()
                g2.fillRect(0, 0, width, height)
                g2.color = JBColor.border()
                g2.drawRect(0, 0, width - 1, height - 1)
                val shown = points.takeLast(120)
                val first = series
                val values = shown.mapNotNull(first) + (series2?.let { s -> shown.mapNotNull(s) } ?: emptyList())
                val top = max ?: ((values.maxOrNull() ?: 1.0) * 1.2).coerceAtLeast(1.0)
                val fm = g2.fontMetrics
                val pad = JBUI.scale(6)
                val chartTop = pad + fm.height
                val chartHeight = height - chartTop - pad
                fun draw(s: (PerfPoint) -> Double?, color: JBColor) {
                    g2.color = color
                    g2.stroke = BasicStroke(JBUI.scale(1.5f))
                    var previous: Pair<Int, Int>? = null
                    shown.forEachIndexed { i, p ->
                        val v = s(p) ?: run { previous = null; return@forEachIndexed }
                        val x = pad + (i * (width - 2 * pad)) / 119.coerceAtLeast(1)
                        val y = chartTop + chartHeight - ((v / top).coerceIn(0.0, 1.0) * chartHeight).toInt()
                        previous?.let { (px, py) -> g2.drawLine(px, py, x, y) }
                        previous = x to y
                    }
                }
                val blue = JBColor(0x3574F0, 0x548AF7)
                val orange = JBColor(0xE08855, 0xE5A06A)
                draw(first, blue)
                series2?.let { draw(it, orange) }
                g2.font = UIUtil.getLabelFont().deriveFont(UIUtil.getLabelFont().size2D - 1)
                val last = shown.lastOrNull()
                fun value(v: Double?) = v?.let { "%.0f".format(it) } ?: "–"
                g2.color = blue
                val label1 = "$title ${value(last?.let(first))}"
                g2.drawString(label1, pad, pad + fm.ascent)
                if (title2 != null && series2 != null) {
                    g2.color = orange
                    g2.drawString("$title2 ${value(last?.let(series2))}", pad + g2.fontMetrics.stringWidth(label1) + JBUI.scale(12), pad + fm.ascent)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    /** The CPU tab: the flame graph above, the functions by self time below. */
    private fun cpuPanel(): JComponent {
        val inspector = InspectorService.getInstance(project)
        fun open(frame: dev.dockside.perf.CpuFrame) {
            if (frame.file.isEmpty() || frame.file.startsWith("http")) return
            uiScope.launch { inspector.open(InspectedComponent(frame.label, false, dev.dockside.cdp.StackFrame(frame.label, frame.file, frame.line, frame.column))) }
        }
        val flame = FlameGraph(::open)
        val functions = DefaultListModel<dev.dockside.perf.CpuFunction>()
        var totalMs = 1.0
        val list = JBList(functions).apply {
            emptyText.text = "Profile CPU, use the app, then stop: the functions that took the time appear here"
            cellRenderer = javax.swing.ListCellRenderer<dev.dockside.perf.CpuFunction> { _, f, _, selected, _ ->
                val where = when {
                    f.frame.file.isEmpty() -> "Hermes"
                    f.frame.file.startsWith("http") -> "bundle line ${f.frame.line}"
                    else -> f.frame.library?.let { "$it · ${f.frame.where}" } ?: f.frame.where
                }
                javax.swing.JLabel("<html><b>${"%.1f".format(f.selfMs)} ms</b> self (${"%.0f".format(f.selfMs * 100 / totalMs)}%) · ${"%.1f".format(f.totalMs)} ms total" +
                    "&nbsp;&nbsp;<b>${StringUtil.escapeXmlEntities(f.frame.label)}</b>&nbsp;&nbsp;<font color='gray'>${StringUtil.escapeXmlEntities(where)}</font></html>").apply {
                    border = JBUI.Borders.empty(2, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) selectedValue?.let { open(it.frame) }
                }
            })
        }
        val status = javax.swing.JLabel(" ").apply { border = JBUI.Borders.empty(4, 8) }
        val reset = javax.swing.JButton("Whole Profile").apply { addActionListener { flame.resetZoom() } }
        val reveal = javax.swing.JButton("Show File").apply {
            isEnabled = false
            addActionListener { cpu.profile.value?.file?.let { com.intellij.ide.actions.RevealFileAction.openFile(it) } }
        }
        val header = JPanel(java.awt.BorderLayout()).apply {
            add(status, java.awt.BorderLayout.CENTER)
            add(JPanel().apply { add(reset); add(reveal) }, java.awt.BorderLayout.EAST)
        }
        fun update() {
            val profile = cpu.profile.value
            status.text = when {
                cpu.recording.value -> "Profiling… use the app, then press Stop CPU Profile."
                cpu.error.value != null -> cpu.error.value
                profile == null -> "Click a bar to zoom in, double-click to open the code."
                else -> "%.1f s profiled, JS thread busy %.0f%%. Click a bar to zoom in, double-click to open the code.".format(
                    profile.durationMs / 1000, if (profile.root.totalMs > 0) profile.busyMs * 100 / profile.root.totalMs else 0.0)
            }
            reveal.isEnabled = profile?.file != null
        }
        uiScope.launch {
            cpu.profile.collect { profile ->
                flame.show(profile?.root)
                totalMs = profile?.root?.totalMs?.takeIf { it > 0 } ?: 1.0
                functions.clear()
                profile?.functions?.filter { it.frame.name != "(idle)" }?.take(300)?.forEach(functions::addElement)
                update()
            }
        }
        uiScope.launch { cpu.recording.collect { update() } }
        uiScope.launch { cpu.error.collect { update() } }
        return JPanel(java.awt.BorderLayout()).apply {
            add(header, java.awt.BorderLayout.NORTH)
            add(JBSplitter(true, 0.6f).apply {
                firstComponent = JBScrollPane(flame)
                secondComponent = JBScrollPane(list)
            }, java.awt.BorderLayout.CENTER)
        }
    }

    private companion object {
        const val CPU_TAB = 4
    }
}
