package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.bundle.BundleAnalyzer
import dev.dockside.bundle.BundleService
import dev.dockside.host.getInstance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JLabel

/** The Bundle tab: what the production bundle is made of, by package (treemap and list). */
class BundlePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = BundleService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val model = DefaultListModel<BundleAnalyzer.PackageSize>()
    private val treemap = Treemap()
    private val status = JLabel().apply { border = JBUI.Borders.empty(4, 8) }

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideBundle", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Analyze Bundle", "Build the app's production bundle and show what it is made of", AllIcons.Actions.Execute) {
                override fun actionPerformed(e: AnActionEvent) {
                    uiScope.launch { service.analyze() }
                }
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        val list = JBList(model).apply {
            emptyText.text = "Analyze Bundle: the production bundle of the running app, by package"
            cellRenderer = javax.swing.ListCellRenderer<BundleAnalyzer.PackageSize> { _, p, _, selected, _ ->
                val total = service.analysis.value?.totalBytes ?: 1
                val notes = listOfNotNull(p.advice, if (p.copies > 1) "${p.copies} copies installed: deduplicate (npm dedupe, or align versions)." else null)
                JLabel("<html><b>${StringUtil.escapeXmlEntities(p.name)}</b>  ${kb(p.bytes)} (${"%.1f".format(p.bytes * 100.0 / total)}%) · ${p.files.size} files" +
                    notes.joinToString("") { "<br>&nbsp;&nbsp;⚠ ${StringUtil.escapeXmlEntities(it)}" } + "</html>").apply {
                    border = JBUI.Borders.empty(3, 6)
                    isOpaque = selected
                    if (selected) {
                        background = UIUtil.getListSelectionBackground(true)
                        foreground = UIUtil.getListSelectionForeground(true)
                    }
                }
            }
        }
        val content = JBSplitter(true, 0.55f).apply {
            firstComponent = treemap
            secondComponent = JBScrollPane(list)
        }
        setContent(javax.swing.JPanel(java.awt.BorderLayout()).apply {
            add(status, java.awt.BorderLayout.NORTH)
            add(content, java.awt.BorderLayout.CENTER)
        })
        uiScope.launch {
            service.analysis.collect { a ->
                model.clear()
                a?.packages?.forEach(model::addElement)
                treemap.packages = a?.packages.orEmpty()
                status.text = a?.let { "${kb(it.totalBytes)} minified · ${it.packages.size} packages · ${kb(it.unmappedBytes)} not mapped to a source" }.orEmpty()
            }
        }
        uiScope.launch { service.status.collect { s -> if (s != null) status.text = s } }
    }

    override fun dispose() = uiScope.cancel()

    /** Packages as rectangles sized by their bytes (squarified treemap). */
    class Treemap : JComponent() {
        var packages: List<BundleAnalyzer.PackageSize> = emptyList()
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
                val items = packages.filter { it.bytes > 0 }.take(60)
                for ((p, r) in layout(items.map { it.bytes.toDouble() }, Rectangle(2, 2, width - 4, height - 4)).let { items.zip(it) }) {
                    g2.color = when {
                        p.advice != null || p.copies > 1 -> JBColor(0xF2C6B4, 0x6B4337)
                        p.name == "(app)" -> JBColor(0xC6DDF7, 0x2E4A6B)
                        else -> JBColor(0xDCE3EA, 0x3C4148)
                    }
                    g2.fillRect(r.x, r.y, r.width, r.height)
                    g2.color = JBColor.background()
                    g2.drawRect(r.x, r.y, r.width, r.height)
                    if (r.width > 40 && r.height > 16) {
                        g2.color = JBColor.foreground()
                        g2.font = UIUtil.getLabelFont().deriveFont(UIUtil.getLabelFont().size2D - 1)
                        val label = "${p.name} ${kb(p.bytes)}"
                        val clip = g2.clip
                        g2.clipRect(r.x, r.y, r.width, r.height)
                        g2.drawString(label, r.x + 4, r.y + g2.fontMetrics.ascent + 2)
                        g2.clip = clip
                    }
                }
            } finally {
                g2.dispose()
            }
        }

        companion object {
            /** Squarified layout of [values] (largest first) in [bounds]. */
            fun layout(values: List<Double>, bounds: Rectangle): List<Rectangle> {
                val out = MutableList(values.size) { Rectangle() }
                var x = bounds.x.toDouble()
                var y = bounds.y.toDouble()
                var w = bounds.width.toDouble()
                var h = bounds.height.toDouble()
                val total = values.sum().takeIf { it > 0 } ?: return out
                val scale = w * h / total
                var i = 0
                while (i < values.size && w > 0 && h > 0) {
                    val side = minOf(w, h)
                    var row = mutableListOf(i)
                    fun worst(r: List<Int>): Double {
                        val sum = r.sumOf { values[it] * scale }
                        val max = r.maxOf { values[it] * scale }
                        val min = r.minOf { values[it] * scale }
                        return maxOf(side * side * max / (sum * sum), sum * sum / (side * side * min))
                    }
                    var j = i + 1
                    while (j < values.size && worst(row + j) <= worst(row)) {
                        row = (row + j).toMutableList()
                        j++
                    }
                    val rowArea = row.sumOf { values[it] * scale }
                    val thickness = rowArea / side
                    var offset = 0.0
                    for (k in row) {
                        val length = values[k] * scale / thickness
                        out[k] = if (w >= h) Rectangle(x.toInt(), (y + offset).toInt(), thickness.toInt(), length.toInt())
                        else Rectangle((x + offset).toInt(), y.toInt(), length.toInt(), thickness.toInt())
                        offset += length
                    }
                    if (w >= h) { x += thickness; w -= thickness } else { y += thickness; h -= thickness }
                    i = j
                }
                return out
            }
        }
    }

    companion object {
        fun kb(bytes: Long) = if (bytes >= 1_048_576) "%.1f MB".format(bytes / 1_048_576.0) else "${bytes / 1024} KB"
    }
}
