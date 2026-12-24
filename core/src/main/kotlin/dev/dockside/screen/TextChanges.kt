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
        val text = listOf(e.label, e.value).map { it.trim().replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() }.distinct().joinToString(": ")
        val seen = ScreenText.seen(e)
        if (text.isEmpty()) null else ScreenTextItem(text, e.identifier, ScreenText.role(e.role), seen.x, seen.y, seen.width, seen.height)
    }

    /**
     * [regions]: where the pictures differ, and [differs] whether any pixel in a place does. [top]: where the status bar
     * ends, above which nothing counts. [moved] and [moves]: whether a text of the first and of the second list changes
     * by itself, such as a clock. It is paired like any other, but what became of it is not told.
     */
    fun describe(
        before: List<ScreenTextItem>, now: List<ScreenTextItem>, regions: List<NormalizedRect>, top: Double,
        differs: (NormalizedRect) -> Boolean = { place -> regions.any { touches(it, place) } },
        moved: (ScreenTextItem) -> Boolean = { false }, moves: (ScreenTextItem) -> Boolean = { false },
    ): List<String> {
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

        fun byItself(pair: Pair<ScreenTextItem, ScreenTextItem>) = moved(pair.first) || moves(pair.second)

        for ((a, b) in reworded.filterNot(::byItself)) lines += "changed: ${quoted(a.text)} is now ${quoted(b.text)} ${at(b)}"
        val told = placed.filterNot(::byItself)
        val resized = told.filter { (a, b) -> abs(a.width - b.width) > SAME || abs(a.height - b.height) > SAME }
        for ((a, b) in resized) lines += "resized: ${quoted(b.text)} ${at(b)}, from ${size(a)} to ${size(b)}" +
            if (abs(a.x - b.x) > SAME || abs(a.y - b.y) > SAME) ", moved by ${three(b.x - a.x)},${three(b.y - a.y)}" else ""
        // A larger heading moves all that is under it by the same: one line, not twenty.
        val shifted = (told - resized.toSet()).groupBy { (a, b) -> three(b.x - a.x) to three(b.y - a.y) }
        for ((by, those) in shifted) lines += "moved by ${by.first},${by.second}: ${names(those.map { it.second })}"
        for (b in new.filterNot(moves)) lines += "appeared: ${quoted(b.text)} ${at(b)}"
        for (a in old.filterNot(moved)) lines += "gone: ${quoted(a.text)} ${at(a)}"
        (reworded + placed).forEach { explained += it.first.frame; explained += it.second.frame }
        (new + old).forEach { explained += it.frame }

        // The same text in the same place, though its pixels changed, such as all of them when the screen turned dark. Not
        // the card around one of these, nor around a text that is told of already.
        val pixels = still.filterNot(::byItself).map { it.second }.filter { differs(it.frame) && explained.none { e -> touches(e, it.frame) } }
        val different = pixels.filter { outer -> pixels.none { it != outer && it.frame != outer.frame && covers(outer.frame, it.frame) } }
        if (different.size > MAX_NAMES) lines += "look different: ${names(different)}"
        else for (item in different) lines += "looks different: ${quoted(item.text)} ${at(item)}"
        for (r in regions) if (explained.none { touches(it, r) } && pixels.none { touches(it.frame, r) })
            lines += "no text there: ${three(r.x + r.width / 2)},${three(r.y + r.height / 2)} size ${three(r.width)}x${three(r.height)}"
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
