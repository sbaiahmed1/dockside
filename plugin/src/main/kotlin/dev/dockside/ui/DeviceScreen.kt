package dev.dockside.ui

import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dockside.device.Frame
import dev.dockside.device.KeyInput
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.min

/**
 * Paints device frames scaled to fit and turns mouse and keyboard events into device input.
 * Holding Alt while dragging produces a two-finger pinch mirrored around the screen centre.
 */
class DeviceScreen(
    private val onTouch: (TouchEvent) -> Unit,
    private val onKey: (KeyInput) -> Unit,
    private val onViewportChanged: (Int, Int) -> Unit,
) : JComponent() {
    var frame: Frame? = null
        set(value) {
            val geometryChanged = field?.let { it.width != value?.width || it.height != value.height || it.rotation != value.rotation } ?: true
            field = value
            if (geometryChanged) revalidate()
            repaint()
        }

    /** How the screen is shown: as it is, or as people with a colour vision deficiency or low vision see it. */
    var vision: ColorVision.Mode = ColorVision.Mode.NORMAL
        set(value) {
            field = value
            filtered = null
            repaint()
        }

    /** The last frame as seen in [vision]: the frame, the size it was made for, and the image. */
    private var filtered: Triple<Frame, Pair<Int, Int>, java.awt.image.BufferedImage>? = null

    /** The frame's image as painted at [w]×[h] (before rotation). */
    fun displayedImage(f: Frame, w: Int, h: Int): java.awt.Image {
        if (vision == ColorVision.Mode.NORMAL) return f.image
        filtered?.let { (frame, size, image) -> if (frame === f && size == (w to h)) return image }
        val image = ColorVision.apply(f.image, vision, w, h)
        filtered = Triple(f, w to h, image)
        return image
    }

    var interactive: Boolean = true
    var message: String? = null
        set(value) {
            field = value
            repaint()
        }

    /** A design laid over the device (Design overlay), semi-transparent or as the difference. */
    var design: dev.dockside.overlay.DesignOverlayService.Shown? = null
        set(value) {
            field = value
            repaint()
        }
    private var differenceCache: Triple<Any, Any, java.awt.image.BufferedImage>? = null

    private fun paintDesign(g2: Graphics2D, f: Frame, r: Rectangle) {
        val d = design ?: return
        val dh = (d.image.height.toDouble() * r.width / d.image.width).toInt()
        when (d.mode) {
            dev.dockside.overlay.DesignOverlayService.Mode.OVERLAY -> {
                val c = g2.create() as Graphics2D
                c.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, d.opacity)
                c.drawImage(d.image, r.x, r.y, r.width, dh, null)
                c.dispose()
            }
            dev.dockside.overlay.DesignOverlayService.Mode.DIFFERENCE -> {
                val key = f to (r.width to r.height)
                val cached = differenceCache?.takeIf { it.first == key && it.second === d.image }?.third
                val diff = cached ?: run {
                    val shot = java.awt.image.BufferedImage(r.width, r.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    val sg = shot.createGraphics()
                    sg.translate(r.width / 2.0, r.height / 2.0)
                    sg.rotate(Math.toRadians(90.0 * f.rotation))
                    val (w, h) = if (f.rotation % 2 == 0) r.width to r.height else r.height to r.width
                    sg.drawImage(displayedImage(f, w, h), -w / 2, -h / 2, w, h, null)
                    sg.dispose()
                    dev.dockside.overlay.DesignOverlayService.difference(shot, d.image).also { differenceCache = Triple(key, d.image, it) }
                }
                g2.drawImage(diff, r.x, r.y, null)
            }
        }
    }

    /** Optional extra painting over the device image, in image-rect coordinates. */
    var overlayPainter: ((Graphics2D, Rectangle) -> Unit)? = null

    /** In inspect mode the mouse inspects components instead of touching the device. */
    var inspectMode: Boolean = false
        set(value) {
            field = value
            cursor = Cursor.getPredefinedCursor(if (value) Cursor.CROSSHAIR_CURSOR else Cursor.HAND_CURSOR)
            if (!value) highlight = null
        }
    var onInspectHover: (TouchPoint) -> Unit = {}
    var onInspectClick: (TouchPoint, MouseEvent) -> Unit = { _, _ -> }

    /** The highlighted element, as fractions of the displayed frame. */
    var highlight: dev.dockside.inspector.NormalizedRect? = null
        set(value) {
            field = value
            repaint()
        }

    private var dragging = false
    private var pinching = false
    private var lastViewport = Dimension()

    init {
        isFocusable = true
        isOpaque = true
        background = JBColor.namedColor("Dockside.deviceBackground", JBColor(0xE9EBEE, 0x1E1F22))
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                if (inspectMode) toDevice(e.point)?.let(onInspectHover)
            }

            override fun mousePressed(e: MouseEvent) {
                requestFocusInWindow()
                if (inspectMode) {
                    toDevice(e.point)?.let { onInspectClick(it, e) }
                    return
                }
                if (!interactive || e.button != MouseEvent.BUTTON1) return
                val p = toDevice(e.point) ?: return
                dragging = true
                pinching = e.isAltDown
                onTouch(TouchEvent(TouchPhase.DOWN, points(p)))
            }

            override fun mouseDragged(e: MouseEvent) {
                if (!dragging) return
                val p = toDevice(e.point, clamp = true) ?: return
                onTouch(TouchEvent(TouchPhase.MOVE, points(p)))
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (!dragging) return
                dragging = false
                val p = toDevice(e.point, clamp = true) ?: return
                onTouch(TouchEvent(TouchPhase.UP, points(p)))
                pinching = false
                repaint()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (!interactive) return
                val special = when (e.keyCode) {
                    KeyEvent.VK_ENTER -> SpecialKey.ENTER
                    KeyEvent.VK_BACK_SPACE -> SpecialKey.BACKSPACE
                    KeyEvent.VK_DELETE -> SpecialKey.DELETE
                    KeyEvent.VK_TAB -> SpecialKey.TAB
                    KeyEvent.VK_ESCAPE -> SpecialKey.ESCAPE
                    KeyEvent.VK_LEFT -> SpecialKey.ARROW_LEFT
                    KeyEvent.VK_RIGHT -> SpecialKey.ARROW_RIGHT
                    KeyEvent.VK_UP -> SpecialKey.ARROW_UP
                    KeyEvent.VK_DOWN -> SpecialKey.ARROW_DOWN
                    else -> null
                }
                if (special != null) {
                    onKey(KeyInput.Special(special))
                    e.consume()
                }
            }

            override fun keyTyped(e: KeyEvent) {
                if (!interactive) return
                val c = e.keyChar
                if (c == KeyEvent.CHAR_UNDEFINED || c.code < 0x20 || c.code == 0x7F) return
                if (e.isMetaDown || e.isControlDown) return
                onKey(KeyInput.Text(c.toString()))
                e.consume()
            }
        })
        setFocusTraversalKeysEnabled(false)
    }

    private fun points(p: TouchPoint): List<TouchPoint> =
        if (pinching) listOf(p, TouchPoint(1 - p.x, 1 - p.y)) else listOf(p)

    /** Display rectangle of the (rotated) frame inside the component. */
    fun imageRect(): Rectangle? {
        val f = frame ?: return null
        val (w, h) = displayedSize(f)
        val insets = JBUI.scale(12)
        val availW = width - 2 * insets
        val availH = height - 2 * insets
        if (availW <= 0 || availH <= 0) return null
        val scale = min(availW.toDouble() / w, availH.toDouble() / h)
        val dw = (w * scale).toInt()
        val dh = (h * scale).toInt()
        return Rectangle((width - dw) / 2, (height - dh) / 2, dw, dh)
    }

    /** Converts a component point into a fraction of the displayed frame. */
    fun toDevice(point: Point, clamp: Boolean = false): TouchPoint? {
        val r = imageRect() ?: return null
        var x = (point.x - r.x).toDouble() / r.width
        var y = (point.y - r.y).toDouble() / r.height
        if (clamp) {
            x = x.coerceIn(0.0, 1.0)
            y = y.coerceIn(0.0, 1.0)
        } else if (x !in 0.0..1.0 || y !in 0.0..1.0) {
            return null
        }
        return TouchPoint(x, y)
    }

    private fun displayedSize(f: Frame): Pair<Int, Int> =
        if (f.rotation % 2 == 0) f.width to f.height else f.height to f.width

    override fun doLayout() {
        super.doLayout()
        reportViewport()
    }

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        super.setBounds(x, y, width, height)
        reportViewport()
    }

    private fun reportViewport() {
        val scale = JBUIScale.sysScale(this).toDouble()
        val size = Dimension((width * scale).toInt(), (height * scale).toInt())
        if (size.width <= 0 || size.height <= 0 || size == lastViewport) return
        lastViewport = size
        onViewportChanged(size.width, size.height)
    }

    override fun getPreferredSize(): Dimension = JBUI.size(360, 640)

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = background
            g2.fillRect(0, 0, width, height)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            val f = frame
            val r = imageRect()
            if (f != null && r != null) {
                val radius = min(r.width, r.height) * 0.09
                val clip = RoundRectangle2D.Double(r.x.toDouble(), r.y.toDouble(), r.width.toDouble(), r.height.toDouble(), radius, radius)
                val saved = g2.clip
                g2.clip(clip)
                val img = g2.create() as Graphics2D
                img.translate(r.x + r.width / 2.0, r.y + r.height / 2.0)
                img.rotate(Math.toRadians(90.0 * f.rotation))
                val (w, h) = if (f.rotation % 2 == 0) r.width to r.height else r.height to r.width
                img.drawImage(displayedImage(f, w, h), -w / 2, -h / 2, w, h, null)
                img.dispose()
                paintDesign(g2, f, r)
                highlight?.let { h ->
                    val hx = (r.x + h.x * r.width).toInt()
                    val hy = (r.y + h.y * r.height).toInt()
                    val hw = (h.width * r.width).toInt().coerceAtLeast(1)
                    val hh = (h.height * r.height).toInt().coerceAtLeast(1)
                    g2.color = JBColor(java.awt.Color(0x3C3574F0, true), java.awt.Color(0x46548AF7, true))
                    g2.fillRect(hx, hy, hw, hh)
                    g2.color = JBColor(0x3574F0, 0x548AF7)
                    g2.stroke = BasicStroke(JBUIScale.scale(1.5f))
                    g2.drawRect(hx, hy, hw, hh)
                }
                overlayPainter?.invoke(g2, r)
                g2.clip = saved
                g2.color = JBColor(0xC9CCD1, 0x393B40)
                g2.stroke = BasicStroke(JBUIScale.scale(1f))
                g2.draw(clip)
            }
            message?.let { drawMessage(g2, it, f != null) }
        } finally {
            g2.dispose()
        }
    }

    private fun drawMessage(g2: Graphics2D, text: String, overImage: Boolean) {
        g2.font = UIUtil.getLabelFont()
        val fm = g2.fontMetrics
        val lines = wrap(text, fm, width - JBUI.scale(48))
        val lineHeight = fm.height
        val boxH = lines.size * lineHeight + JBUI.scale(16)
        val boxW = (lines.maxOfOrNull { fm.stringWidth(it) } ?: 0) + JBUI.scale(24)
        val x = (width - boxW) / 2
        val y = (height - boxH) / 2
        if (overImage) {
            g2.color = JBColor(0xF7F8FA, 0x2B2D30)
            g2.fillRoundRect(x, y, boxW, boxH, JBUI.scale(10), JBUI.scale(10))
        }
        g2.color = UIUtil.getContextHelpForeground()
        lines.forEachIndexed { i, line ->
            g2.drawString(line, (width - fm.stringWidth(line)) / 2, y + JBUI.scale(8) + fm.ascent + i * lineHeight)
        }
    }

    private fun wrap(text: String, fm: java.awt.FontMetrics, maxWidth: Int): List<String> {
        val result = mutableListOf<String>()
        text.lines().forEach { paragraph ->
            var line = StringBuilder()
            paragraph.split(' ').forEach { word ->
                val candidate = if (line.isEmpty()) word else "$line $word"
                if (fm.stringWidth(candidate) > maxWidth && line.isNotEmpty()) {
                    result += line.toString()
                    line = StringBuilder(word)
                } else {
                    line = StringBuilder(candidate)
                }
            }
            result += line.toString()
        }
        return result
    }
}
