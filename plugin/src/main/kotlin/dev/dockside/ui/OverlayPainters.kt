package dev.dockside.ui

import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import dev.dockside.inspector.NormalizedRect
import dev.dockside.overlay.BoxModel
import dev.dockside.overlay.Edges
import dev.dockside.overlay.LayoutOverlay
import dev.dockside.overlay.TouchArea
import dev.dockside.overlay.points
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.Area
import java.awt.geom.Rectangle2D

/** Paints the Layout and Touch Areas overlays over the device picture ([r] is the picture's rectangle). */
object OverlayPainters {
    // The box model colors browsers' developer tools use: margin, border, padding, content.
    private val MARGIN = Color(0xF6, 0xB2, 0x6B, 0x90)
    private val BORDER = Color(0xFC, 0xD3, 0x6B, 0xA0)
    private val PADDING = Color(0x93, 0xC4, 0x7D, 0x90)
    private val CONTENT = Color(0x6F, 0xA8, 0xDC, 0x70)
    private val GAP = Color(0xB0, 0x7C, 0xF0, 0x80)
    private val OUTLINE = Color(0xE0, 0x3E, 0xA0, 0x70)
    private val TOUCH = JBColor(Color(0x0E9F8E), Color(0x2EC4B6))
    private val TOUCH_SMALL = JBColor(Color(0xD9480F), Color(0xF76707))
    private val DISABLED = JBColor(Color(0x868E96), Color(0x909296))

    private fun px(rect: NormalizedRect, r: Rectangle) = Rectangle2D.Double(r.x + rect.x * r.width, r.y + rect.y * r.height, rect.width * r.width, rect.height * r.height)

    /** A rectangle grown by sides in points (shrunk with negative [sign]). */
    private fun grow(b: Rectangle2D.Double, e: Edges, sx: Double, sy: Double, sign: Double = 1.0) = Rectangle2D.Double(
        b.x - sign * (e.left ?: 0.0) * sx, b.y - sign * (e.top ?: 0.0) * sy,
        b.width + sign * ((e.left ?: 0.0) + (e.right ?: 0.0)) * sx, b.height + sign * ((e.top ?: 0.0) + (e.bottom ?: 0.0)) * sy,
    )

    private fun ring(g: Graphics2D, outer: Rectangle2D.Double, inner: Rectangle2D.Double, color: Color) {
        if (outer.width <= 0 || outer.height <= 0) return
        val area = Area(outer)
        if (inner.width > 0 && inner.height > 0) area.subtract(Area(inner))
        g.color = color
        g.fill(area)
    }

    fun paintLayout(g: Graphics2D, r: Rectangle, overlay: LayoutOverlay?) {
        overlay ?: return
        g.stroke = BasicStroke(JBUIScale.scale(1f))
        g.color = OUTLINE
        for (box in overlay.boxes) {
            val b = px(box.rect, r)
            g.drawRect(b.x.toInt(), b.y.toInt(), b.width.toInt().coerceAtLeast(1), b.height.toInt().coerceAtLeast(1))
        }
        overlay.focus?.let { paintBoxModel(g, r, it) }
    }

    fun paintBoxModel(g: Graphics2D, r: Rectangle, m: BoxModel) {
        val sx = r.width / m.rootWidth
        val sy = r.height / m.rootHeight
        val frame = px(m.frame, r)
        val margin = grow(frame, m.margin, sx, sy)
        val inBorder = grow(frame, m.border, sx, sy, -1.0)
        val content = grow(inBorder, m.padding, sx, sy, -1.0)
        ring(g, margin, frame, MARGIN)
        ring(g, frame, inBorder, BORDER)
        ring(g, inBorder, content, PADDING)
        // Gaps between the children along the main axis.
        m.flex?.let { flex ->
            val kids = m.children.map { px(it, r) }.sortedBy { if (flex.row) it.x else it.y }
            g.color = GAP
            for ((a, b) in kids.zipWithNext()) {
                if (flex.row) {
                    val x1 = a.x + a.width
                    val x2 = b.x
                    if (x2 - x1 >= 1) g.fill(Rectangle2D.Double(x1, minOf(a.y, b.y), x2 - x1, maxOf(a.y + a.height, b.y + b.height) - minOf(a.y, b.y)))
                } else {
                    val y1 = a.y + a.height
                    val y2 = b.y
                    if (y2 - y1 >= 1) g.fill(Rectangle2D.Double(minOf(a.x, b.x), y1, maxOf(a.x + a.width, b.x + b.width) - minOf(a.x, b.x), y2 - y1))
                }
            }
        }
        g.color = CONTENT
        if (content.width > 0 && content.height > 0) g.fill(content)
        g.color = JBColor(Color(0x1F6FEB), Color(0x58A6FF))
        g.stroke = BasicStroke(JBUIScale.scale(1.2f))
        g.draw(frame)
        label(g, r, frame, buildString {
            append(m.name.ifEmpty { m.element })
            if (m.element.isNotEmpty() && m.element != m.name) append(" › ").append(m.element)
            append("  ").append(points(m.width)).append(" × ").append(points(m.height))
            m.flex?.let { f -> append("  ·  ").append(f.direction); f.mainGap?.let { append(", gap ").append(points(it)) } }
        })
    }

    fun paintTouchAreas(g: Graphics2D, r: Rectangle, areas: List<TouchArea>, minimum: Double) {
        val dash = BasicStroke(JBUIScale.scale(1.5f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(JBUIScale.scale(4f), JBUIScale.scale(3f)), 0f)
        for (a in areas) {
            val small = a.hitWidth < minimum || a.hitHeight < minimum
            val color = if (!a.enabled) DISABLED else if (small) TOUCH_SMALL else TOUCH
            val frame = px(a.frame, r)
            val hit = px(a.hit, r)
            g.color = Color(color.red, color.green, color.blue, 0x30)
            g.fill(hit)
            g.color = color
            if (a.grown) {
                g.stroke = dash
                g.draw(hit)
            }
            g.stroke = BasicStroke(JBUIScale.scale(1.5f))
            g.draw(frame)
            label(g, r, hit, a.kind + (if (!a.enabled) " (off)" else "") + (if (small) "  ${points(a.hitWidth)}×${points(a.hitHeight)}" else ""), color, inside = true)
        }
    }

    private fun label(g: Graphics2D, r: Rectangle, box: Rectangle2D.Double, text: String, color: Color = JBColor(Color(0x1F6FEB), Color(0x2F6FD0)), inside: Boolean = false) {
        g.font = JBUI.Fonts.miniFont()
        val fm = g.fontMetrics
        val w = fm.stringWidth(text) + JBUI.scale(8)
        val h = fm.height + JBUI.scale(2)
        val x = box.x.toInt().coerceIn(r.x, (r.x + r.width - w).coerceAtLeast(r.x))
        var y = if (inside) box.y.toInt() else (box.y - h).toInt()
        if (!inside && y < r.y) y = (box.y + box.height).toInt()
        y = y.coerceIn(r.y, (r.y + r.height - h).coerceAtLeast(r.y))
        g.color = color
        g.fillRoundRect(x, y, w, h, JBUI.scale(4), JBUI.scale(4))
        g.color = Color.WHITE
        g.drawString(text, x + JBUI.scale(4), y + fm.ascent + JBUI.scale(1))
    }
}
