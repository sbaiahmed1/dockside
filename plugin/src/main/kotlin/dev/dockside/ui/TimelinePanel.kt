package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.host.getInstance
import dev.dockside.inspector.InspectedComponent
import dev.dockside.inspector.InspectorService
import dev.dockside.network.NetworkService
import dev.dockside.perf.CpuFrame
import dev.dockside.perf.CpuSpan
import dev.dockside.timeline.BugReport
import dev.dockside.timeline.Lane
import dev.dockside.timeline.TimelineCapture
import dev.dockside.timeline.TimelineEvent
import dev.dockside.timeline.TimelineService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * The Timeline tab: the last 30 seconds (the instant replay) with everything that happened meanwhile
 * on one time axis. Drag along the lanes to scrub the replay; the events up to that moment are
 * highlighted in the list. Export Bug Report saves it all as one HTML file to send to someone.
 */
class TimelinePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = TimelineService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val frame = FrameView()
    private val lanes = LanesView(::seek, ::openEvent, ::openFrame)
    /** The replay and events above, the lanes below: the lanes get more room when they show the JS thread's calls. */
    private val split = JBSplitter(true, 0.72f)
    private val profiler = dev.dockside.perf.CpuProfiler.getInstance(project)
    private val model = DefaultListModel<TimelineEvent>()
    private val details = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, UIUtil.getLabelFont().size - 1)
        border = JBUI.Borders.empty(6)
    }
    private val status = JLabel(" ").apply { border = JBUI.Borders.empty(4, 8) }
    private var capture: TimelineCapture? = null
    private var cursorTime = 0L
    private var decoded: Pair<Int, BufferedImage?>? = null

    private val list = JBList(model).apply {
        emptyText.text = "Capture to see the last 30 seconds"
        cellRenderer = javax.swing.ListCellRenderer<TimelineEvent> { _, e, _, selected, _ ->
            val start = capture?.end ?: e.time
            val at = "%+.1fs".format(Locale.ROOT, (e.time - start) / 1000.0)
            val future = e.time > cursorTime
            val color = when {
                selected -> null
                e.warning -> "#D9534F"
                future -> "gray"
                else -> null
            }
            val title = StringUtil.escapeXmlEntities(e.title).let { if (color != null) "<font color='$color'>$it</font>" else it }
            JLabel("<html><font color='gray'>$at</font>&nbsp;&nbsp;<b>${e.lane.label}</b>&nbsp;&nbsp;$title</html>").apply {
                border = JBUI.Borders.empty(2, 6)
                isOpaque = selected
                if (selected) {
                    background = UIUtil.getListSelectionBackground(true)
                    foreground = UIUtil.getListSelectionForeground(true)
                }
            }
        }
        addListSelectionListener {
            val e = selectedValue ?: return@addListSelectionListener
            details.text = buildString {
                append(e.title)
                e.location?.let { append("\n${it.file}:${it.line}") }
                e.detail?.let { append("\n\n").append(it) }
            }
            details.caretPosition = 0
            if (!it.valueIsAdjusting) seek(e.time, fromList = true)
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) selectedValue?.let(::openEvent)
            }
        })
    }

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideTimeline", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Capture", "Freeze the last 30 seconds: the replay and every event of the same time", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = capture()
            })
            add(object : DumbAwareAction("Record with CPU Profile", "Profile the JavaScript thread while you reproduce the problem; stop to see its calls under the lanes", AllIcons.Actions.StartMemoryProfile) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch {
                        if (profiler.recording.value) {
                            status.text = "Reading the profile…"
                            profiler.stop()
                            capture()
                        } else if (profiler.start()) {
                            status.text = "Profiling… reproduce the problem, then press Stop."
                        } else {
                            status.text = profiler.error.value ?: "Could not start profiling."
                        }
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.text = if (profiler.recording.value) "Stop and Capture" else "Record with CPU Profile"
                    e.presentation.icon = if (profiler.recording.value) AllIcons.Actions.Suspend else AllIcons.Actions.StartMemoryProfile
                }
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
            addSeparator()
            add(object : DumbAwareAction("Zoom In", "Show less time (also ⌘ or Ctrl + wheel over the lanes; Shift + wheel moves)", AllIcons.General.ZoomIn) {
                override fun actionPerformed(e: AnActionEvent) = lanes.zoom(0.5)
            })
            add(object : DumbAwareAction("Zoom Out", "Show more time", AllIcons.General.ZoomOut) {
                override fun actionPerformed(e: AnActionEvent) = lanes.zoom(2.0)
            })
            add(object : DumbAwareAction("Whole Capture", "Show the whole capture", AllIcons.General.ActualZoom) {
                override fun actionPerformed(e: AnActionEvent) = lanes.resetZoom()
            })
            addSeparator()
            add(object : DumbAwareAction("Export Bug Report…", "Save the capture as one HTML file (replay, logs, requests, state, input) to send to someone", AllIcons.ToolbarDecorator.Export) {
                override fun actionPerformed(e: AnActionEvent) = export()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = capture != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        val top = JBSplitter(false, 0.32f).apply {
            firstComponent = frame
            secondComponent = JBSplitter(true, 0.6f).apply {
                firstComponent = JBScrollPane(list)
                secondComponent = JBScrollPane(details)
            }
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(split.apply {
                firstComponent = top
                secondComponent = JBScrollPane(lanes)
            }, BorderLayout.CENTER)
        })
        uiScope.launch { service.capture.collect { it?.let(::show) } }
        if (service.capture.value == null) capture()
    }

    private fun capture() {
        status.text = "Capturing…"
        uiScope.launch {
            runCatching { service.capture() }.onFailure { status.text = "Could not capture: ${it.message}" }
        }
    }

    private fun show(c: TimelineCapture) {
        capture = c
        decoded = null
        model.clear()
        c.events.forEach(model::addElement)
        lanes.show(c)
        split.proportion = if (c.cpu != null) 0.45f else 0.72f
        val warnings = c.events.count { it.warning }
        status.text = "%.0f s captured, %d events%s, %d frames%s. Drag along the lanes to scrub; double-click an event to open its code or request.".format(
            Locale.ROOT, (c.end - c.start) / 1000.0, c.events.size, if (warnings > 0) " ($warnings warnings)" else "", c.frames.size,
            if (c.cpu != null) ", with the JS thread's calls (zoom in to read them)" else "")
        seek(c.frames.lastOrNull()?.wallMillis ?: c.end)
    }

    private fun seek(time: Long, fromList: Boolean = false) {
        val c = capture ?: return
        cursorTime = time.coerceIn(c.start, c.end)
        lanes.cursorAt = cursorTime
        val index = c.frames.indexOfLast { it.wallMillis <= cursorTime }.takeIf { it >= 0 } ?: if (c.frames.isEmpty()) -1 else 0
        if (decoded?.first != index) {
            val image = c.frames.getOrNull(index)?.let { runCatching { ImageIO.read(it.jpeg.inputStream()) }.getOrNull() }
            decoded = index to image
            frame.image = image
        }
        if (!fromList) {
            val last = c.events.indexOfLast { it.time <= cursorTime }
            if (last >= 0) list.ensureIndexIsVisible(last)
        }
        list.repaint()
    }

    private fun openFrame(frame: CpuFrame) {
        if (!frame.file.startsWith("/")) return
        uiScope.launch { InspectorService.getInstance(project).open(InspectedComponent(frame.label, false, dev.dockside.cdp.StackFrame(frame.label, frame.file, frame.line, frame.column))) }
    }

    private fun openEvent(e: TimelineEvent) {
        // A busy stretch is read in the calls under the lanes: zoom to it.
        if (e.lane == Lane.JS && e.end != null) {
            lanes.zoomTo(e.time, e.end)
            return
        }
        e.location?.let { location ->
            uiScope.launch { InspectorService.getInstance(project).open(InspectedComponent(e.title, false, location)) }
            return
        }
        if (e.requestId != null) DeviceWindow.showTab(project, "Network")
    }

    private fun export() {
        val c = capture ?: return
        val descriptor = FileSaverDescriptor("Export Bug Report", "One HTML file with the replay and every event", "html")
        val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(project.basePath?.let { java.nio.file.Path.of(it) }, BugReport.defaultName(c)) ?: return
        uiScope.launch {
            val network = NetworkService.getInstance(project)
            val requests = network.all().associateBy { it.id }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    BugReport.write(c, target.file) { id -> requests[id]?.let { r -> requestDetail(r, network) } }
                }
            }
            status.text = result.fold({ "Saved ${target.file.path}" }, { "Could not save: ${it.message}" })
            if (result.isSuccess) com.intellij.ide.actions.RevealFileAction.openFile(target.file)
        }
    }

    override fun dispose() {
        uiScope.cancel()
    }

    companion object {
        /** A request's headers and bodies for the report (bodies cut to stay readable). */
        fun requestDetail(r: dev.dockside.network.NetworkRequest, network: NetworkService): String = buildString {
            append("Request headers:\n")
            r.requestHeaders.forEach { (k, v) -> append("  $k: ${if (k.equals("authorization", true) || k.equals("cookie", true)) "(hidden)" else v}\n") }
            r.requestBody?.let { append("Request body:\n").append(it.take(4000)).append('\n') }
            append("Response headers:\n")
            r.responseHeaders.forEach { (k, v) -> append("  $k: ${if (k.equals("set-cookie", true)) "(hidden)" else v}\n") }
            r.responseBody?.takeIf { !r.responseBodyBase64 }?.let { append("Response body:\n").append(it.take(8000)) }
        }.trimEnd()
    }

    /** The replay frame at the cursor, scaled to fit. */
    private class FrameView : JComponent() {
        var image: BufferedImage? = null
            set(value) {
                field = value
                repaint()
            }

        init {
            preferredSize = Dimension(JBUI.scale(200), JBUI.scale(360))
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.color = UIUtil.getPanelBackground()
            g2.fillRect(0, 0, width, height)
            val img = image
            if (img == null) {
                g2.color = UIUtil.getContextHelpForeground()
                val text = "No replay frames"
                g2.drawString(text, (width - g2.fontMetrics.stringWidth(text)) / 2, height / 2)
                return
            }
            val pad = JBUI.scale(8)
            val scale = minOf((width - 2 * pad).toDouble() / img.width, (height - 2 * pad).toDouble() / img.height)
            val w = (img.width * scale).toInt()
            val h = (img.height * scale).toInt()
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.drawImage(img, (width - w) / 2, (height - h) / 2, w, h, null)
        }
    }

    /**
     * One row per lane, events as ticks (requests and busy stretches as bars), the cursor, and under
     * them the JS thread's calls when a CPU profile was recorded. The time axis zooms (⌘ or Ctrl +
     * wheel, or the toolbar) and pans (Shift + wheel) to read calls a few milliseconds long.
     */
    private class LanesView(private val onSeek: (Long) -> Unit, private val onOpen: (TimelineEvent) -> Unit, private val onOpenFrame: (CpuFrame) -> Unit) : JComponent() {
        private var capture: TimelineCapture? = null
        private val hits = ArrayList<Pair<Rectangle, TimelineEvent>>()
        private val calls = ArrayList<Pair<Rectangle, CpuSpan>>()
        var cursorAt: Long = 0
            set(value) {
                field = value
                repaint()
            }
        /** The part of the capture shown (wall clock, ms). */
        private var viewStart = 0L
        private var viewEnd = 1L
        private val rowHeight get() = JBUI.scale(20)
        private val callHeight get() = JBUI.scale(15)
        private val labelWidth get() = JBUI.scale(84)
        private val span get() = (width - labelWidth - JBUI.scale(8)).coerceAtLeast(1)

        init {
            toolTipText = ""
            val mouse = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = seekTo(e)
                override fun mouseDragged(e: MouseEvent) = seekTo(e)
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount != 2) return
                    hits.lastOrNull { it.first.contains(e.point) }?.second?.let(onOpen)
                        ?: calls.lastOrNull { it.first.contains(e.point) }?.second?.let { onOpenFrame(it.frame) }
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            addMouseWheelListener { e ->
                val c = capture
                when {
                    c == null -> parent?.dispatchEvent(javax.swing.SwingUtilities.convertMouseEvent(this, e, parent))
                    e.isMetaDown || e.isControlDown -> zoom(if (e.preciseWheelRotation < 0) 0.7 else 1 / 0.7, timeAt(e.x))
                    e.isShiftDown -> pan(((viewEnd - viewStart) * 0.1 * e.preciseWheelRotation).toLong())
                    else -> parent?.dispatchEvent(javax.swing.SwingUtilities.convertMouseEvent(this, e, parent))
                }
            }
        }

        fun show(c: TimelineCapture) {
            shown = Lane.entries.filter { lane -> c.events.any { it.lane == lane } }.ifEmpty { Lane.entries }
            capture = c
            viewStart = c.start
            viewEnd = c.end
            revalidate()
            repaint()
        }

        private fun timeAt(x: Int): Long = viewStart + ((viewEnd - viewStart) * ((x - labelWidth).toDouble() / span).coerceIn(0.0, 1.0)).toLong()

        /** Shows [factor] times as much time (less than 1 zooms in), keeping [around] where it is. */
        fun zoom(factor: Double, around: Long = cursorAt) {
            val c = capture ?: return
            val length = ((viewEnd - viewStart) * factor).toLong().coerceIn(MIN_VIEW_MS, c.end - c.start)
            val at = around.coerceIn(viewStart, viewEnd)
            val share = (at - viewStart).toDouble() / (viewEnd - viewStart).coerceAtLeast(1)
            setView(at - (length * share).toLong(), length)
        }

        fun resetZoom() {
            val c = capture ?: return
            setView(c.start, c.end - c.start)
        }

        /** Zooms to [from]..[to] with some room around it. */
        fun zoomTo(from: Long, to: Long) {
            val pad = ((to - from) / 2).coerceAtLeast(MIN_VIEW_MS / 2)
            setView(from - pad, (to - from) + 2 * pad)
        }

        private fun pan(by: Long) = setView(viewStart + by, viewEnd - viewStart)

        private fun setView(start: Long, length: Long) {
            val c = capture ?: return
            val len = length.coerceIn(MIN_VIEW_MS, (c.end - c.start).coerceAtLeast(MIN_VIEW_MS))
            viewStart = start.coerceIn(c.start, (c.end - len).coerceAtLeast(c.start))
            viewEnd = viewStart + len
            repaint()
        }

        private fun seekTo(e: MouseEvent) {
            if (capture == null) return
            onSeek(timeAt(e.x))
        }

        private val depths: Int get() = capture?.cpu?.spans?.maxOfOrNull { it.depth + 1 }?.coerceAtMost(MAX_ROWS) ?: 0

        /** The lanes with something in this capture (all of them when it has no events): empty ones only push the calls out of sight. */
        private var shown: List<Lane> = Lane.entries

        override fun getPreferredSize() = Dimension(JBUI.scale(400), rowHeight * (shown.size + 1) + depths * callHeight + JBUI.scale(8))

        override fun getToolTipText(event: MouseEvent): String? {
            hits.lastOrNull { it.first.contains(event.point) }?.second?.let { e ->
                return "<html><b>${StringUtil.escapeXmlEntities(e.lane.label)}</b> ${StringUtil.escapeXmlEntities(e.title)}</html>"
            }
            val call = calls.lastOrNull { it.first.contains(event.point) }?.second ?: return null
            val where = if (call.frame.file.startsWith("/")) "<br>${StringUtil.escapeXmlEntities("${call.frame.file}:${call.frame.line}")}<br>Double-click to open" else ""
            return "<html><b>${StringUtil.escapeXmlEntities(call.frame.label)}</b> %.1f ms$where</html>".format(Locale.ROOT, call.endMs - call.startMs)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = UIUtil.getPanelBackground()
            g2.fillRect(0, 0, width, height)
            hits.clear()
            calls.clear()
            val c = capture ?: return
            val left = labelWidth
            val right = left + span
            val duration = (viewEnd - viewStart).coerceAtLeast(1)
            fun x(t: Double) = left + ((t - viewStart) / duration * span).toInt()
            fun x(t: Long) = x(t.toDouble())
            val h = rowHeight
            g2.font = JBUI.Fonts.smallFont()
            val fm = g2.fontMetrics
            // Time axis: about eight marks, counted back from the end of the capture.
            val step = listOf(1L, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000, 30_000).firstOrNull { duration / it <= 8 } ?: 60_000L
            g2.color = UIUtil.getContextHelpForeground()
            var mark = (c.end - viewEnd) / step * step
            while (c.end - mark >= viewStart) {
                val px = x(c.end - mark)
                if (px in left..right) {
                    g2.drawLine(px, 0, px, JBUI.scale(4))
                    val text = if (step >= 1000) "-${mark / 1000}s" else "-%.3fs".format(Locale.ROOT, mark / 1000.0)
                    g2.drawString(text, (px - fm.stringWidth(text) / 2).coerceAtLeast(left), fm.ascent + JBUI.scale(4))
                }
                mark += step
            }
            val blue = JBColor(Color(0x3574F0), Color(0x548AF7))
            val red = JBColor(Color(0xD9534F), Color(0xF0776C))
            val clip = g2.clip
            shown.forEachIndexed { i, lane ->
                val y = h * (i + 1)
                g2.clip = clip
                g2.color = JBColor.border()
                g2.drawLine(0, y, width, y)
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(lane.label, JBUI.scale(6), y + (h + fm.ascent - fm.descent) / 2)
                g2.clipRect(left, 0, span + 1, height)
                c.events.filter { it.lane == lane && (it.end ?: it.time) >= viewStart && it.time <= viewEnd }.forEach { e ->
                    val x0 = x(e.time)
                    val x1 = e.end?.let { x(it) }?.coerceAtLeast(x0 + JBUI.scale(3)) ?: (x0 + JBUI.scale(3))
                    val r = Rectangle(x0, y + JBUI.scale(5), x1 - x0, h - JBUI.scale(10))
                    g2.color = if (e.warning) red else blue
                    g2.fillRoundRect(r.x, r.y, r.width, r.height, JBUI.scale(3), JBUI.scale(3))
                    hits += Rectangle(r.x - 2, r.y - 2, r.width + 4, r.height + 4) to e
                }
            }
            // The JS thread's calls, callers above callees.
            val cpu = c.cpu
            val origin = cpu?.wallStart
            if (cpu != null && origin != null) {
                val top = h * (shown.size + 1) + JBUI.scale(4)
                g2.clip = clip
                g2.color = JBColor.border()
                g2.drawLine(0, top - JBUI.scale(2), width, top - JBUI.scale(2))
                g2.color = UIUtil.getLabelForeground()
                g2.drawString("Calls", JBUI.scale(6), top + fm.ascent)
                g2.clipRect(left, 0, span + 1, height)
                val ch = callHeight
                for (s in cpu.spans) {
                    if (s.depth >= MAX_ROWS) continue
                    val t0 = origin + s.startMs
                    val t1 = origin + s.endMs
                    if (t1 < viewStart || t0 > viewEnd) continue
                    val x0 = x(t0)
                    val x1 = x(t1)
                    if (x1 - x0 < 1 && s.depth > 0) continue
                    val r = Rectangle(x0, top + s.depth * ch, maxOf(1, x1 - x0 - 1), ch - 1)
                    g2.color = cpuColor(s.frame)
                    g2.fillRect(r.x, r.y, r.width, r.height)
                    if (r.width >= 3) calls += r to s
                    if (r.width > JBUI.scale(30)) {
                        g2.color = JBColor(Color(0x1E1E1E), Color(0xEDEDED))
                        var text = s.frame.label
                        while (text.length > 1 && fm.stringWidth(text) > r.width - JBUI.scale(6)) text = text.dropLast(2) + "…"
                        g2.drawString(text, maxOf(r.x, left) + JBUI.scale(3), r.y + (ch + fm.ascent - fm.descent) / 2 - 1)
                    }
                }
            }
            g2.clip = clip
            if (cursorAt in viewStart..viewEnd) {
                g2.color = UIUtil.getLabelForeground()
                g2.fillRect(x(cursorAt) - 1, 0, JBUI.scale(2), height)
            }
        }

        private companion object {
            const val MIN_VIEW_MS = 50L
            const val MAX_ROWS = 60
        }
    }
}
