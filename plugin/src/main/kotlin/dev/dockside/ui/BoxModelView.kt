package dev.dockside.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.overlay.BoxModel
import dev.dockside.overlay.Edges
import dev.dockside.overlay.points
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent

/** The box model diagram of the Styles tab: margin, border, padding and size, as browsers draw it. */
class BoxModelView : JComponent() {
    var model: BoxModel? = null
        set(value) {
            field = value
            isVisible = value != null
            toolTipText = value?.let { m ->
                "<html>margin ${m.margin}<br>border ${m.border}<br>padding ${m.padding}" +
                    (m.flex?.let { f -> "<br>${f.direction}, justify ${f.justify}, align ${f.align}" + (f.mainGap?.let { ", gap ${points(it)}" } ?: "") } ?: "") + "</html>"
            }
            repaint()
        }

    init {
        isVisible = false
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(300), JBUI.scale(150))
    override fun getMinimumSize() = Dimension(JBUI.scale(200), JBUI.scale(150))

    override fun paintComponent(g: Graphics) {
        val m = model ?: return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.font = JBUI.Fonts.smallFont()
            val fm = g2.fontMetrics
            val step = fm.height + JBUI.scale(6)
            val w = minOf(width - JBUI.scale(16), JBUI.scale(360))
            var x = (width - w) / 2
            var y = JBUI.scale(4)
            var bw = w
            var bh = height - JBUI.scale(8)
            val layers = listOf(
                Triple("margin", m.margin, MARGIN),
                Triple("border", m.border, BORDER),
                Triple("padding", m.padding, PADDING),
            )
            for ((name, edges, color) in layers) {
                g2.color = color
                g2.fillRect(x, y, bw, bh)
                g2.color = JBColor(Color(0x9AA0A6), Color(0x6F737A))
                g2.drawRect(x, y, bw - 1, bh - 1)
                g2.color = TEXT
                g2.drawString(name, x + JBUI.scale(4), y + fm.ascent + JBUI.scale(2))
                sides(g2, edges, x, y, bw, bh, step)
                x += step
                y += step
                bw -= 2 * step
                bh -= 2 * step
                if (bw <= 0 || bh <= 0) return
            }
            g2.color = CONTENT
            g2.fillRect(x, y, bw, bh)
            g2.color = TEXT
            val size = "${points(m.width - h(m.border) - h(m.padding))} × ${points(m.height - v(m.border) - v(m.padding))}"
            g2.drawString(size, x + (bw - fm.stringWidth(size)) / 2, y + (bh + fm.ascent - fm.descent) / 2)
        } finally {
            g2.dispose()
        }
    }

    private fun h(e: Edges) = (e.left ?: 0.0) + (e.right ?: 0.0)
    private fun v(e: Edges) = (e.top ?: 0.0) + (e.bottom ?: 0.0)

    private fun sides(g: Graphics2D, e: Edges, x: Int, y: Int, w: Int, h: Int, step: Int) {
        val fm = g.fontMetrics
        fun text(v: Double?) = when (v) { null -> "auto"; 0.0 -> "–"; else -> points(v) }
        fun centered(s: String, cx: Int, cy: Int) = g.drawString(s, cx - fm.stringWidth(s) / 2, cy + (fm.ascent - fm.descent) / 2)
        centered(text(e.top), x + w / 2, y + step / 2)
        centered(text(e.bottom), x + w / 2, y + h - step / 2)
        centered(text(e.left), x + step / 2, y + h / 2)
        centered(text(e.right), x + w - step / 2, y + h / 2)
    }

    private companion object {
        val MARGIN = JBColor(Color(0xF9, 0xCC, 0x9D), Color(0x7A, 0x52, 0x2E))
        val BORDER = JBColor(Color(0xFD, 0xDD, 0x9B), Color(0x7D, 0x6A, 0x2E))
        val PADDING = JBColor(Color(0xC3, 0xD0, 0x8B), Color(0x4E, 0x63, 0x34))
        val CONTENT = JBColor(Color(0x8C, 0xB6, 0xC0), Color(0x34, 0x5C, 0x6E))
        val TEXT: Color get() = UIUtil.getLabelForeground()
    }
}
