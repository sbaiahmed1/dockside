package dev.dockside.recording

import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D

/** Where the fingers are on the screen, for a video to show them. One that went up fades, or a tap would hardly be seen. */
internal class Fingers {
    private var points = emptyList<TouchPoint>()
    private var changedNanos = 0L
    private var up = true

    @Synchronized
    fun on(event: TouchEvent, now: Long = System.nanoTime()) {
        if (event.phase == TouchPhase.UP) {
            if (up) return
            up = true
            // One finger of two may be named: where both were stays.
            if (event.points.size == points.size) points = event.points
        } else {
            up = false
            points = event.points
        }
        changedNanos = now
    }

    @Synchronized
    fun clear() {
        up = true
        points = emptyList()
    }

    /** How much of them shows: 1 while down, then less until 0. */
    @Synchronized
    fun opacity(now: Long = System.nanoTime()): Float {
        val since = now - changedNanos
        return when {
            points.isEmpty() -> 0f
            // One that never went up, because its editor went away, does not stay for ever.
            !up -> if (since < LOST_NANOS) 1f else 0f
            else -> (1f - since.toFloat() / FADE_NANOS).coerceIn(0f, 1f)
        }
    }

    /** Draws them on an upright picture of the screen. */
    fun draw(g: Graphics2D, width: Int, height: Int, now: Long = System.nanoTime()) {
        val opacity = opacity(now)
        if (opacity == 0f) return
        val at = synchronized(this) { points }
        val radius = minOf(width, height) * RADIUS
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.stroke = BasicStroke((radius / 8).toFloat())
        for (p in at) {
            val circle = Ellipse2D.Double(p.x * width - radius, p.y * height - radius, radius * 2, radius * 2)
            g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.55f * opacity)
            // Light with a dark edge: seen on both a white and a black screen.
            g.color = Color.WHITE
            g.fill(circle)
            g.color = Color.BLACK
            g.draw(circle)
        }
    }

    companion object {
        const val FADE_NANOS = 350_000_000L
        const val LOST_NANOS = 15_000_000_000L
        /** Of the screen's short side: about a fingertip. */
        const val RADIUS = 0.05
    }
}
