package dev.dockside.inspector

import dev.dockside.a11y.NativeElement
import dev.dockside.device.TouchPoint

/** Picks the native element under a point, for UI that has no React view (alerts, native menus). */
object NativeOverlay {
    /**
     * Elements covering nearly the whole screen are backdrops ("Dismiss context menu", a sheet's
     * dimming view): they would contain every point.
     */
    private const val BACKDROP_AREA = 0.85

    /** The smallest native element containing [point], backdrops left out. */
    fun elementAt(elements: List<NativeElement>, point: TouchPoint): NativeElement? = elements
        .filter { it.frame.width * it.frame.height < BACKDROP_AREA && contains(it.frame, point.x, point.y) }
        .minByOrNull { it.frame.width * it.frame.height }

    /**
     * The bounds of an open native menu, or null: while one is up, iOS exposes a full-screen button that
     * dismisses it and, besides it, only the menu.
     */
    fun openMenu(elements: List<NativeElement>): NormalizedRect? {
        if (backdrop(elements) == null) return null
        return bounds(elements)
    }

    /**
     * A full-screen button over the app: a native menu's dismiss layer, or a React sheet's backdrop
     * (which the runtime recognises as a React view).
     */
    fun backdrop(elements: List<NativeElement>): NativeElement? =
        elements.firstOrNull { it.interactive && it.frame.width * it.frame.height >= BACKDROP_AREA }

    /** The bounds of every element but full-screen backdrops (iOS exposes only a modal's while it is up). */
    fun bounds(elements: List<NativeElement>): NormalizedRect? {
        val items = elements.filter { it.frame.width * it.frame.height < BACKDROP_AREA }
        if (items.isEmpty()) return null
        val left = items.minOf { it.frame.x }
        val top = items.minOf { it.frame.y }
        val right = items.maxOf { it.frame.x + it.frame.width }
        val bottom = items.maxOf { it.frame.y + it.frame.height }
        return NormalizedRect(left, top, right - left, bottom - top)
    }

    /** Whether [inner] lies (nearly all) within [outer]: a React view inside a native element is that element's content. */
    fun inside(inner: NormalizedRect, outer: NormalizedRect): Boolean {
        val w = minOf(inner.x + inner.width, outer.x + outer.width) - maxOf(inner.x, outer.x)
        val h = minOf(inner.y + inner.height, outer.y + outer.height) - maxOf(inner.y, outer.y)
        val area = inner.width * inner.height
        if (w <= 0 || h <= 0 || area <= 0) return false
        return w * h >= 0.8 * area
    }

    fun describe(element: NativeElement): InspectedComponent {
        val label = element.label.replace('\n', ' ').let { if (it.length > 60) it.take(57) + "..." else it }
        val role = element.role.replaceFirstChar { it.uppercase() }
        return InspectedComponent(if (label.isBlank()) "Native $role" else "Native $role \"$label\"", host = true, location = null)
    }

    private fun contains(r: NormalizedRect, x: Double, y: Double) = x >= r.x && x <= r.x + r.width && y >= r.y && y <= r.y + r.height
}
