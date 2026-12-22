package dev.dockside.screen

/**
 * What each agent was last sent of the screen, so it is not sent the same again: one line when nothing changed, the
 * changed lines when little did. Every change is told against one whole screen, named by its number, so an agent
 * never has to add up changes. The whole screen is sent again after [MAX_SHORT] short answers or [MAX_AGE_MS].
 *
 * An agent whose session is not known always gets the whole screen: it may not be the one that saw the last.
 */
internal class ScreenMemory(private val now: () -> Long = System::currentTimeMillis) {
    private class Seen(val number: Int, val device: String, val lines: List<String>, val at: Long) {
        var short = 0
    }

    private val seen = object : LinkedHashMap<String, Seen>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Seen>?) = size > MAX_SESSIONS
    }
    private var number = 0

    @Synchronized
    fun answer(session: String?, device: String, screen: Screen, whole: Boolean): String {
        val moving = if (screen.settled) "" else " (still moving when read)"
        if (screen.lines.isEmpty()) return "Screen$moving: nothing on it has a label or a role. Use rn_screenshot to see it."
        val last = session?.let { seen[it] }
        if (last != null && !whole && last.device == device && last.short < MAX_SHORT && now() - last.at < MAX_AGE_MS) {
            val removed = last.lines.without(screen.lines)
            val added = screen.lines.without(last.lines)
            if (removed.isEmpty() && added.isEmpty()) {
                last.short++
                return "Screen$moving: the same as screen ${last.number}."
            }
            if (removed.size + added.size <= maxOf(last.lines.size, screen.lines.size) * MAX_CHANGED) {
                last.short++
                return (listOf("Screen$moving, changed from screen ${last.number}:") + removed.map { "- $it" } + added.map { "+ $it" }).joinToString("\n")
            }
        }
        number++
        if (session != null) seen[session] = Seen(number, device, screen.lines, now())
        return (listOf("Screen $number$moving (\"at\" is the point to tap, \"size\" its width and height):") + screen.lines).joinToString("\n")
    }

    /** These lines less [other]'s, counting repeated ones. */
    private fun List<String>.without(other: List<String>): List<String> {
        val left = other.groupingBy { it }.eachCount().toMutableMap()
        return filter { line ->
            val count = left[line] ?: 0
            if (count > 0) left[line] = count - 1
            count == 0
        }
    }

    companion object {
        const val MAX_SHORT = 3
        const val MAX_AGE_MS = 5 * 60_000L
        /** A larger share of changed lines than this costs about as much as the whole screen. */
        const val MAX_CHANGED = 0.6
        private const val MAX_SESSIONS = 32
    }
}
