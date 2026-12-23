package dev.dockside.screen

import dev.dockside.a11y.NativeElement
import dev.dockside.secrets.Secrets
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Which element: every part that is given must match. [whole]: as Maestro does it, [text] and [id] as regular expressions for all of it. */
data class ElementQuery(val text: String = "", val id: String = "", val role: String = "", val whole: Boolean = false) {
    val isEmpty: Boolean get() = text.isBlank() && id.isBlank() && role.isBlank()

    private val textPattern by lazy { regex(text) }
    private val idPattern by lazy { regex(id) }

    /** Maestro's rules: a text may also be written as it is, though it is no such expression ("Total (2)"); a line break is a space. */
    private fun matchesWhole(e: NativeElement): Boolean =
        (text.isBlank() || listOf(e.label, e.value).any { v -> v.isNotBlank() && v.replace('\n', ' ').let { it.equals(text, ignoreCase = true) || textPattern?.matches(it) == true } || v.equals(text, ignoreCase = true) }) &&
            (id.isBlank() || e.identifier.isNotBlank() && idPattern?.matches(e.identifier) == true) &&
            (role.isBlank() || ScreenText.role(e.role).contains(role.trim(), ignoreCase = true))

    /** The name of a secret, which the screen has in place of its value, is no expression. */
    private fun regex(pattern: String) = runCatching { Regex(Secrets.escaped(pattern), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL, RegexOption.MULTILINE)) }.getOrNull()

    fun matches(e: NativeElement): Boolean = if (whole) matchesWhole(e) else
        (text.isBlank() || e.label.contains(text.trim(), ignoreCase = true) || e.value.contains(text.trim(), ignoreCase = true)) &&
            (id.isBlank() || e.identifier.equals(id.trim().removePrefix("#"), ignoreCase = true)) &&
            (role.isBlank() || ScreenText.role(e.role).contains(role.trim(), ignoreCase = true))

    override fun toString() = listOfNotNull(
        text.takeIf { it.isNotBlank() }?.let { "text \"$it\"" }, id.takeIf { it.isNotBlank() }?.let { "id $it" }, role.takeIf { it.isNotBlank() }?.let { "role $it" },
    ).joinToString(", ")
}

enum class ElementCondition { VISIBLE, EXISTS, HIDDEN, TEXT }

/** How a wait ended: [met], and [why] in a sentence either way. */
class Waited(val met: Boolean, val why: String)

/** Waits for something on the device's screen, reading it again and again. */
class ElementWait(private val reader: ScreenReader) {
    /** One read within the time left, or null. The first may take longer: it may start the helper, and without it nothing is known. */
    private suspend fun read(first: Boolean, leftMs: Long): List<NativeElement>? =
        withTimeoutOrNull(if (first) maxOf(leftMs, ScreenReader.FIRST_READ_MS) else leftMs.coerceAtLeast(1)) { reader.read() }

    /**
     * Until [query] is visible (some of it on the screen), exists (also outside it, such as further down a list),
     * is hidden (none visible), or its first match holds [expected].
     */
    suspend fun element(query: ElementQuery, condition: ElementCondition, expected: String, timeoutMs: Long): Waited {
        val start = System.nanoTime()
        fun ms() = (System.nanoTime() - start) / 1_000_000
        var reads = 0
        var seen = false
        var found: List<NativeElement>? = null
        while (true) {
            val elements = read(first = reads == 0, timeoutMs - ms())
            if (elements != null) {
                reads++
                val all = elements.filter(query::matches)
                val visible = ScreenText.visible(elements).filter(query::matches)
                seen = seen || visible.isNotEmpty()
                found = visible.ifEmpty { all }
                val hit = when (condition) {
                    ElementCondition.VISIBLE -> visible.firstOrNull()
                    ElementCondition.EXISTS -> all.firstOrNull()
                    ElementCondition.TEXT -> visible.firstOrNull()?.takeIf { it.label.contains(expected, ignoreCase = true) || it.value.contains(expected, ignoreCase = true) }
                    ElementCondition.HIDDEN -> null
                }
                if (hit != null) return Waited(true, "Found after ${seconds(ms())}: ${ScreenText.describe(hit)}")
                // An empty tree is a screen in between two others: no proof that something went.
                if (condition == ElementCondition.HIDDEN && visible.isEmpty() && elements.isNotEmpty()) return Waited(true,
                    if (seen) "Gone after ${seconds(ms())}: $query."
                    else "Not on the screen: $query. It was not there when the wait began either, so check that it is written right.")
            }
            if (ms() >= timeoutMs) break
            delay(EVERY_MS)
        }
        val after = seconds(timeoutMs)
        val first = found?.firstOrNull()
        return Waited(false, when {
            reads == 0 -> "The screen could not be read in $after, so nothing is known about $query."
            condition == ElementCondition.HIDDEN -> "Still on the screen after $after: ${first?.let(ScreenText::describe) ?: query}"
            condition == ElementCondition.TEXT && first != null -> "Does not hold \"$expected\" after $after: ${ScreenText.describe(first)}"
            condition == ElementCondition.VISIBLE && first != null ->
                if (ScreenText.onScreen(first)) "There, but under the on-screen keyboard after $after: ${ScreenText.describe(first)}. Close the keyboard or scroll."
                else "There, but outside the screen after $after: ${ScreenText.describe(first)}. Scroll to it."
            else -> "Not found in $after: $query."
        })
    }

    /** Until the screen has been the same for [QUIET_MS]. */
    suspend fun idle(timeoutMs: Long): Waited {
        val start = System.nanoTime()
        fun ms() = (System.nanoTime() - start) / 1_000_000
        var last: List<String>? = null
        var since = 0L
        var ever = false
        while (true) {
            val at = ms()
            val lines = read(first = !ever, timeoutMs - at)?.let(ScreenText::lines)
            ever = ever || lines != null
            if (lines.isNullOrEmpty() || lines != last) {
                last = lines
                since = at
            } else if (ms() - since >= QUIET_MS) {
                return Waited(true, "Still after ${seconds(ms())}.")
            }
            if (ms() >= timeoutMs) return Waited(false, when {
                !ever -> "The screen could not be read in ${seconds(timeoutMs)}."
                lines == null -> "The screen could no longer be read after ${seconds(timeoutMs)}, so whether it stands still is not known."
                else -> "Still moving after ${seconds(timeoutMs)}."
            })
            delay(EVERY_MS)
        }
    }

    companion object {
        const val QUIET_MS = 600L
        private const val EVERY_MS = 100L

        fun seconds(ms: Long): String = String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0)
    }
}
