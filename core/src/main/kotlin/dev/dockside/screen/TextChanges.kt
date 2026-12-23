package dev.dockside.screen

import dev.dockside.a11y.NativeElement
import dev.dockside.inspector.NormalizedRect
import java.util.Locale
import kotlin.math.abs
import kotlinx.serialization.Serializable

/** A text on the screen as the platform tells it: an element's label or value, and where it is. */
@Serializable
data class ScreenTextItem(val text: String, val id: String, val role: String, val x: Double, val y: Double, val width: Double, val height: Double) {
    val frame get() = NormalizedRect(x, y, width, height)
}

/**
 * What happened to the texts between two pictures of a screen, in a line each: far shorter to read than two pictures.
 * It knows what the platform tells, so not a text inside an image, nor which colour or font one has.
 */
object TextChanges {
    fun items(elements: List<NativeElement>): List<ScreenTextItem> = ScreenText.visible(elements).mapNotNull { e ->
        val text = listOf(e.label, e.value).filter { it.isNotBlank() }.distinct().joinToString(": ") { it.trim().replace(Regex("\\s+"), " ") }
        if (text.isEmpty()) null else ScreenTextItem(text, e.identifier, ScreenText.role(e.role), e.frame.x, e.frame.y, e.frame.width, e.frame.height)
    }

    /** [regions]: where the pictures differ. [top]: where the status bar ends, above which nothing counts. */
    fun describe(before: List<ScreenTextItem>, now: List<ScreenTextItem>, regions: List<NormalizedRect>, top: Double): List<String> {
        val old = before.filter { it.y + it.height > top }.toMutableList()
        val new = now.filter { it.y + it.height > top }.toMutableList()
        val lines = mutableListOf<String>()
        val explained = mutableListOf<NormalizedRect>()

        /** Pairs each of [old] with the one of [new] that [same] accepts and that is nearest, and takes both out. */
        fun pair(same: (ScreenTextItem, ScreenTextItem) -> Boolean): List<Pair<ScreenTextItem, ScreenTextItem>> {
            val all = old.flatMapIndexed { i, a -> new.mapIndexedNotNull { j, b -> if (same(a, b)) Triple(i, j, distance(a, b)) else null } }.sortedBy { it.third }
            val (left, right) = mutableSetOf<Int>() to mutableSetOf<Int>()
            val pairs = all.filter { (i, j) -> i !in left && j !in right && left.add(i) && right.add(j) }.map { (i, j) -> i to j }.sortedBy { it.first }
            val result = pairs.map { (i, j) -> old[i] to new[j] }
            left.sortedDescending().forEach(old::removeAt)
            right.sortedDescending().forEach(new::removeAt)
            return result
        }

        val still = pair { a, b -> a.text == b.text && close(a, b) }
        val placed = pair { a, b -> a.text == b.text && a.id == b.id } + pair { a, b -> a.text == b.text }
        val reworded = pair { a, b -> a.id.isNotEmpty() && a.id == b.id } + pair { a, b -> a.id == b.id && a.role == b.role && a.frame.overlaps(b.frame) }

        for ((a, b) in reworded) lines += "changed: ${quoted(a.text)} is now ${quoted(b.text)} ${at(b)}"
        val resized = placed.filter { (a, b) -> abs(a.width - b.width) > SAME || abs(a.height - b.height) > SAME }
        for ((a, b) in resized) lines += "resized: ${quoted(b.text)} ${at(b)}, from ${size(a)} to ${size(b)}" +
            if (abs(a.x - b.x) > SAME || abs(a.y - b.y) > SAME) ", moved by ${three(b.x - a.x)},${three(b.y - a.y)}" else ""
        // A larger heading moves all that is under it by the same: one line, not twenty.
        val moved = (placed - resized.toSet()).groupBy { (a, b) -> three(b.x - a.x) to three(b.y - a.y) }
        for ((by, those) in moved) lines += "moved by ${by.first},${by.second}: ${names(those.map { it.second })}"
        for (b in new) lines += "appeared: ${quoted(b.text)} ${at(b)}"
        for (a in old) lines += "gone: ${quoted(a.text)} ${at(a)}"
        (reworded + placed).forEach { explained += it.first.frame; explained += it.second.frame }
        (new + old).forEach { explained += it.frame }

        // The same text in the same place, though its pixels changed: all that lie in a region, such as when the whole
        // screen turned dark, or else the smallest around it, not the card or the button around that.
        val left = regions.filterNot { r -> explained.any { touches(it, r) } }
        val looks = left.map { r ->
            val texts = still.map { it.second }
            r to texts.filter { covers(r, it.frame) }.ifEmpty { listOfNotNull(texts.filter { covers(it.frame, r) }.minByOrNull { it.width * it.height }) }
        }
        val different = looks.flatMap { it.second }.distinct()
        if (different.size > MAX_NAMES) lines += "look different: ${names(different)}"
        else for (item in different) lines += "looks different: ${quoted(item.text)} ${at(item)}"
        for ((r, items) in looks) if (items.isEmpty()) lines += "no text there: ${three(r.x + r.width / 2)},${three(r.y + r.height / 2)} size ${three(r.width)}x${three(r.height)}"
        return if (lines.size <= MAX_LINES) lines else lines.take(MAX_LINES) + "and ${lines.size - MAX_LINES} more"
    }

    private fun close(a: ScreenTextItem, b: ScreenTextItem) = abs(a.x - b.x) <= SAME && abs(a.y - b.y) <= SAME && abs(a.width - b.width) <= SAME && abs(a.height - b.height) <= SAME
    private fun distance(a: ScreenTextItem, b: ScreenTextItem) = abs(a.x - b.x) + abs(a.y - b.y)
    private fun touches(a: NormalizedRect, b: NormalizedRect) = minOf(a.x + a.width, b.x + b.width) > maxOf(a.x, b.x) && minOf(a.y + a.height, b.y + b.height) > maxOf(a.y, b.y)
    private fun covers(outer: NormalizedRect, inner: NormalizedRect) =
        inner.x >= outer.x - SAME && inner.y >= outer.y - SAME && inner.x + inner.width <= outer.x + outer.width + SAME && inner.y + inner.height <= outer.y + outer.height + SAME

    private fun names(items: List<ScreenTextItem>) = items.take(MAX_NAMES).joinToString { quoted(it.text) } + if (items.size > MAX_NAMES) " and ${items.size - MAX_NAMES} more" else ""

    private fun quoted(text: String) = "\"" + (if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text).replace("\"", "'") + "\""
    private fun at(i: ScreenTextItem) = "at ${three(i.x + i.width / 2)},${three(i.y + i.height / 2)}"
    private fun size(i: ScreenTextItem) = "${three(i.width)}x${three(i.height)}"
    private fun three(value: Double) = String.format(Locale.ROOT, "%.3f", value).let { if (it == "-0.000") "0.000" else it }

    /** Rounding to whole pixels, as fractions of the screen. */
    private const val SAME = 0.002
    private const val MAX_TEXT = 80
    private const val MAX_NAMES = 5
    private const val MAX_LINES = 25
}
