package dev.dockside.a11y

/**
 * Consistent identification across screens (WCAG 3.2.4): what does the same thing should be named
 * and announced the same way on every screen. Judged on the screen reader stops of each screen.
 *
 * - The same name with a different role ("Search" a button on one screen, a link on another).
 * - The same component of the app, once per screen with the same role, named differently
 *   (a share button labelled "Share" on one screen and "Send" on another).
 */
object Consistency {
    /** Components that wrap anything: the same one on two screens says nothing about their function. */
    private val GENERIC = setOf(
        "View", "Text", "Pressable", "TouchableOpacity", "TouchableHighlight", "TouchableWithoutFeedback", "TouchableNativeFeedback",
        "Button", "Image", "TextInput", "ScrollView", "FlatList", "SectionList", "Switch", "PressableVirtualText", "Link", "ExternalLink",
        "ForwardRef", "Anonymous", "Memo", "RCTView", "RCTText", "ThemedText", "ThemedView", "Collapsible",
    )

    private fun normalized(label: String) = label.trim().lowercase().replace(Regex("\\s+"), " ")

    /** Issues per screen (by its name), each on the stop that differs from the first screen it was seen on. */
    fun issues(screens: List<Pair<String, List<FocusStop>>>): Map<String, List<A11yIssue>> {
        val out = mutableMapOf<String, MutableList<A11yIssue>>()
        fun add(screen: String, stop: FocusStop, rule: String, severity: IssueSeverity, message: String) {
            out.getOrPut(screen) { mutableListOf() } +=
                A11yIssue(rule, severity, message, stop.id, stop.owners, stop.element, stop.frame, stop.site, screen = screen)
        }
        val controls = screens.map { (name, focus) -> name to focus.filter { it.interactive && it.label.isNotBlank() && it.role != null } }

        // The same name, different roles.
        val byName = controls.flatMap { (screen, stops) -> stops.map { Triple(normalized(it.label), screen, it) } }.groupBy { it.first }
        for ((_, seen) in byName) {
            val first = seen.first()
            if (seen.none { it.second != first.second }) continue // on one screen only
            for ((_, screen, stop) in seen) {
                if (screen == first.second || stop.role == first.third.role) continue
                add(screen, stop, "inconsistent-identification", IssueSeverity.WARNING,
                    "\"${stop.label}\" is announced as ${stop.role} here but as ${first.third.role} on ${first.second}: the same function should be identified the same way on every screen.")
            }
        }

        // The same component (once per screen, same role), different names.
        val byComponent = controls.flatMap { (screen, stops) ->
            stops.groupBy { it.component to it.role }.filter { (key, list) -> list.size == 1 && key.first !in GENERIC && !key.first.startsWith("Animated") }
                .map { (key, list) -> Triple(key, screen, list.single()) }
        }.groupBy { it.first }
        for ((key, seen) in byComponent) {
            val first = seen.first()
            for ((_, screen, stop) in seen) {
                if (screen == first.second || normalized(stop.label) == normalized(first.third.label)) continue
                add(screen, stop, "inconsistent-identification", IssueSeverity.INFO,
                    "${key.first} is named \"${stop.label}\" here and \"${first.third.label}\" on ${first.second}. If it does the same thing, give it the same name on every screen.")
            }
        }
        return out
    }
}
