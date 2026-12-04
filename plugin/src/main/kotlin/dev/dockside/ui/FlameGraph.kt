package dev.dockside.ui

import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.perf.CpuFrame
import dev.dockside.perf.CpuNode
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.Locale
import javax.swing.JComponent
import javax.swing.Scrollable
import javax.swing.SwingConstants

/**
 * A CPU profile's call tree as a flame graph, callers above their callees (an icicle): each bar's
 * width is the time spent in the function and what it called. Click a bar to zoom into it (click
 * one above to zoom out), double-click to open its source. Your code, libraries and the engine's own
 * work have their own colours.
 */
class FlameGraph(private val open: (CpuFrame) -> Unit) : JComponent(), Scrollable {
    private var root: CpuNode? = null
    /** The path from the root to the zoomed node (the root alone when not zoomed). */
    private var zoom: List<CpuNode> = emptyList()
    private var hovered: CpuNode? = null
    private val bars = ArrayList<Pair<Rectangle, CpuNode>>()
    private val rowHeight get() = JBUI.scale(18)

    init {
        toolTipText = ""
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val node = at(e.x, e.y)
                if (node !== hovered) {
                    hovered = node
                    repaint()
                }
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = null
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                val node = at(e.x, e.y) ?: return
                if (e.clickCount >= 2) {
                    if (node.frame.file.isNotEmpty()) open(node.frame)
                    return
                }
                val inPath = zoom.indexOf(node)
                zoom = if (inPath >= 0) zoom.take(inPath + 1) else zoom + pathFrom(zoom.last(), node)
                revalidate()
                repaint()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
    }

    fun show(root: CpuNode?) {
        this.root = root
        zoom = listOfNotNull(root)
        hovered = null
        revalidate()
        repaint()
    }

    /** Back to the whole profile. */
    fun resetZoom() {
        zoom = listOfNotNull(root)
        revalidate()
        repaint()
    }

    private fun pathFrom(from: CpuNode, to: CpuNode): List<CpuNode> {
        fun find(n: CpuNode, path: MutableList<CpuNode>): Boolean {
            if (n === to) return true
            for (c in n.children) {
                path += c
                if (find(c, path)) return true
                path.removeAt(path.size - 1)
            }
            return false
        }
        val path = mutableListOf<CpuNode>()
        return if (find(from, path)) path else emptyList()
    }

    private fun at(x: Int, y: Int): CpuNode? = bars.lastOrNull { it.first.contains(x, y) }?.second

    private fun depth(n: CpuNode, level: Int = 0): Int = if (level > 400) level else 1 + (n.children.maxOfOrNull { depth(it, level + 1) } ?: 0)

    override fun getPreferredSize(): Dimension {
        val top = zoom.lastOrNull() ?: return Dimension(JBUI.scale(400), JBUI.scale(100))
        return Dimension(JBUI.scale(400), (zoom.size - 1 + depth(top)) * rowHeight + JBUI.scale(4))
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val n = at(event.x, event.y) ?: return null
        val total = root?.totalMs?.takeIf { it > 0 } ?: return null
        fun ms(v: Double) = "%.1f ms".format(Locale.ROOT, v)
        val where = when {
            n.frame.file.isEmpty() -> "Hermes"
            n.frame.file.startsWith("http") -> "bundle line ${n.frame.line}"
            else -> StringUtil.escapeXmlEntities("${n.frame.file}:${n.frame.line}")
        }
        return "<html><b>${StringUtil.escapeXmlEntities(n.frame.label)}</b><br>$where<br>" +
            "total ${ms(n.totalMs)} (%.1f%%) · self ${ms(n.selfMs)}".format(Locale.ROOT, n.totalMs * 100 / total) +
            (if (n.frame.file.isNotEmpty() && !n.frame.file.startsWith("http")) "<br>Double-click to open" else "") + "</html>"
    }

    private fun color(f: CpuFrame): Color = cpuColor(f)

    override fun paintComponent(g: Graphics) {
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g2.color = UIUtil.getPanelBackground()
        g2.fillRect(0, 0, width, height)
        bars.clear()
        val top = zoom.lastOrNull() ?: return
        val h = rowHeight
        g2.font = JBUI.Fonts.smallFont()
        val fm = g2.fontMetrics
        fun bar(n: CpuNode, x: Double, w: Double, row: Int, faded: Boolean) {
            if (w < 1) return
            val r = Rectangle(x.toInt(), row * h, maxOf(1, (x + w).toInt() - x.toInt() - 1), h - 1)
            var c = color(n.frame)
            if (faded) c = JBColor(Color(c.red, c.green, c.blue, 110), Color(c.red, c.green, c.blue, 110))
            g2.color = if (n === hovered) c.brighter() else c
            g2.fillRect(r.x, r.y, r.width, r.height)
            bars += r to n
            if (r.width > JBUI.scale(24)) {
                g2.color = JBColor(Color(0x1E1E1E), Color(0xEDEDED))
                val text = StringUtil.trimMiddle(n.frame.label + (n.frame.where.takeIf { it.isNotEmpty() && !n.frame.file.startsWith("http") }?.let { "  $it" }.orEmpty()), 200)
                val clipped = clip(text, r.width - JBUI.scale(6), fm)
                g2.drawString(clipped, r.x + JBUI.scale(3), r.y + (h + fm.ascent - fm.descent) / 2 - 1)
            }
        }
        // The zoomed node's callers, full width and faded.
        zoom.dropLast(1).forEachIndexed { i, n -> bar(n, 0.0, width.toDouble(), i, faded = true) }
        val base = zoom.size - 1
        fun draw(n: CpuNode, x: Double, w: Double, row: Int) {
            bar(n, x, w, row, faded = false)
            if (n.totalMs <= 0 || row > 400) return
            // Under the root, only the work is drawn: the time the thread waited (most of a profile) would squeeze it into a corner.
            val children = if (n.frame.isRoot) n.children.filter { it.frame.name != "(idle)" } else n.children
            val whole = if (n.frame.isRoot) children.sumOf { it.totalMs } else n.totalMs
            if (whole <= 0) return
            var cx = x
            for (c in children) {
                val cw = w * c.totalMs / whole
                if (cw >= 1) draw(c, cx, cw, row + 1)
                cx += cw
            }
        }
        draw(top, 0.0, width.toDouble(), base)
    }

    private fun clip(text: String, width: Int, fm: java.awt.FontMetrics): String {
        if (fm.stringWidth(text) <= width) return text
        var end = text.length
        while (end > 0 && fm.stringWidth(text.substring(0, end) + "…") > width) end--
        return if (end <= 0) "" else text.substring(0, end) + "…"
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = rowHeight
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

/** A function's colour in the flame graph and the timeline: your code, React, React Native, other libraries, the engine. */
fun cpuColor(f: CpuFrame): Color = when {
    f.name == "(garbage collector)" -> JBColor(Color(0xE6A23C), Color(0x8A6420))
    f.synthetic -> JBColor(Color(0xC8C8C8), Color(0x5A5A5A))
    f.ours -> JBColor(Color(0xF08C5A), Color(0xA4502A))
    f.library == "react-native" || f.library?.startsWith("@react-native") == true -> JBColor(Color(0x7FB3E0), Color(0x2F5F8A))
    f.library?.startsWith("react") == true || f.library == "scheduler" -> JBColor(Color(0x9FD3E8), Color(0x2E6E80))
    f.library != null -> JBColor(Color(0xB9A7DA), Color(0x5B4A80))
    else -> JBColor(Color(0xF2C46D), Color(0x8A6D2A))
}
