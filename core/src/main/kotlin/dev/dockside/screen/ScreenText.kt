package dev.dockside.screen

import dev.dockside.a11y.NativeElement
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.NormalizedRect
import java.util.Locale

/** The screen as text, one element a line, with the point to tap: `button "Log samples" #log at 0.220,0.363 size 0.270x0.038`. */
object ScreenText {
    const val MAX_LINES = 200
    private const val MAX_TEXT = 200

    fun lines(elements: List<NativeElement>): List<String> {
        val keys = keyboardTop(elements)
        val lines = elements.filterNot { underKeyboard(it, keys) }.mapNotNull(::line) +
            listOfNotNull(keys?.let { "keyboard from ${number(it)} down, over what is under it: use rn_type_text and rn_press_key" })
        return if (lines.size <= MAX_LINES) lines else lines.take(MAX_LINES) + "(${lines.size - MAX_LINES} more elements left out)"
    }

    /**
     * Where iOS's on-screen keyboard starts, when it shows: 40 keys an agent has no use for. Known by its space bar
     * and its letters, so that an app's own number pad stays as it is.
     */
    private fun keyboardTop(elements: List<NativeElement>): Double? {
        if (elements.none { it.identifier == "space" && it.interactive }) return null
        val letters = elements.filter { it.interactive && it.identifier.isEmpty() && it.label.length == 1 && it.frame.width < 0.2 && it.frame.y > 0.3 }
        return if (letters.size >= MIN_LETTERS) letters.minOf { it.frame.y } else null
    }

    private fun underKeyboard(e: NativeElement, keys: Double?) = keys != null && e.frame.y + e.frame.height / 2 >= keys

    /** Those of [elements] that a person sees some of: on the screen, and not under the on-screen keyboard. */
    fun visible(elements: List<NativeElement>): List<NativeElement> {
        val keys = keyboardTop(elements)
        return elements.filter { onScreen(it) && !underKeyboard(it, keys) }
    }

    /** The part of [e] on the screen, which is what can be tapped: left, top, right and bottom. */
    private fun shown(e: NativeElement): List<Double> = listOf(e.frame.x, e.frame.y, e.frame.x + e.frame.width, e.frame.y + e.frame.height).map { it.coerceIn(0.0, 1.0) }

    fun contains(e: NativeElement, point: TouchPoint): Boolean = shown(e).let { (left, top, right, bottom) -> point.x in left..right && point.y in top..bottom }

    /**
     * [elements] without those that are one with another to a finger: a button and the text in it, or what has the same
     * middle, so that a tap on either is the same tap. Buttons first: what holds two of them does not make them one.
     */
    fun apart(elements: List<NativeElement>): List<NativeElement> = elements.sortedByDescending { it.interactive }.fold(emptyList()) { kept, e -> if (kept.any { one(it, e) }) kept else kept + e }

    private fun one(a: NativeElement, b: NativeElement): Boolean {
        val (p, q) = middle(a) to middle(b)
        if (kotlin.math.abs(p.x - q.x) < SAME && kotlin.math.abs(p.y - q.y) < SAME) return true
        return !(a.interactive && b.interactive) && (within(a, b) || within(b, a))
    }

    private fun within(inner: NativeElement, outer: NativeElement): Boolean {
        val (i, o) = shown(inner) to shown(outer)
        return i[0] >= o[0] && i[1] >= o[1] && i[2] <= o[2] && i[3] <= o[3]
    }

    /** The part of [e] that is on the screen. */
    fun seen(e: NativeElement): NormalizedRect = shown(e).let { (left, top, right, bottom) -> NormalizedRect(left, top, right - left, bottom - top) }

    /** The middle of what shows of [e]: where to tap it. */
    fun middle(e: NativeElement): TouchPoint = shown(e).let { (left, top, right, bottom) -> TouchPoint((left + right) / 2, (top + bottom) / 2) }

    fun onScreen(e: NativeElement, least: Double = 0.0): Boolean =
        shown(e).let { (left, top, right, bottom) -> right > left && bottom > top && right - left >= least && bottom - top >= least }

    /** [e] in one line, saying so when it lies outside the screen. */
    fun describe(e: NativeElement): String = if (onScreen(e)) text(e) else text(e).substringBeforeLast(" at ") + " (outside the screen)"

    /** Null for an element that says nothing, or that shows too little of itself to tap. */
    private fun line(e: NativeElement): String? =
        if (!onScreen(e, MIN_SIZE) || (e.label.isBlank() && e.value.isBlank() && e.identifier.isBlank() && !e.interactive)) null else text(e)

    private fun text(e: NativeElement): String {
        val (left, top, right, bottom) = shown(e)
        return buildString {
            append(role(e.role))
            if (e.label.isNotBlank()) append(" ").append(quoted(e.label))
            if (e.identifier.isNotBlank()) append(" #").append(e.identifier.trim())
            if (e.value.isNotBlank() && e.value != e.label) append(" value ").append(quoted(e.value))
            if (e.selected) append(" [selected]")
            if (!e.enabled) append(" [disabled]")
            if (e.covered) append(" [covered by the notification below]")
            append(" at ").append(number((left + right) / 2)).append(',').append(number((top + bottom) / 2))
            append(" size ").append(number(right - left)).append('x').append(number(bottom - top))
        }
    }

    /** As the platform names it, in lower case; iOS calls what has no role a GenericElement. */
    fun role(name: String) = name.lowercase(Locale.ROOT).takeUnless { it.isBlank() || it == "genericelement" } ?: "element"

    private fun quoted(text: String): String {
        val flat = text.trim().replace(Regex("\\s+"), " ")
        return "\"" + (if (flat.length > MAX_TEXT) flat.take(MAX_TEXT) + "…" else flat).replace("\"", "'") + "\""
    }

    private fun number(value: Double) = String.format(Locale.ROOT, "%.3f", value)

    private const val MIN_SIZE = 0.002
    private const val SAME = 0.005
    private const val MIN_LETTERS = 20
}
