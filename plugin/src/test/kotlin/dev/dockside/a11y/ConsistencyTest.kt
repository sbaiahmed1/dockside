package dev.dockside.a11y

import dev.dockside.inspector.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsistencyTest {
    private fun stop(label: String, role: String?, component: String, interactive: Boolean = true) =
        FocusStop(1, label.hashCode(), "RCTView", listOf(7 to component), NormalizedRect(0.1, 0.1, 0.3, 0.05), null, label, role, "$label, $role", interactive)

    @Test
    fun `finds the same name with another role, and the same component with another name`() {
        val feed = listOf(stop("Search", "button", "SearchBar"), stop("Share", "button", "ShareButton"), stop("Open", "button", "Pressable"))
        val article = listOf(stop("search", "link", "Header"), stop("Send", "button", "ShareButton"), stop("Close", "button", "Pressable"), stop("Title", null, "Header", interactive = false))
        val issues = Consistency.issues(listOf("/feed" to feed, "/article" to article))
        assertEquals(setOf("/article"), issues.keys)
        val found = issues.getValue("/article")
        assertEquals(listOf(IssueSeverity.WARNING, IssueSeverity.INFO), found.map { it.severity })
        assertTrue(found[0].message.contains("link here but as button on /feed"))
        assertTrue(found[1].message.startsWith("ShareButton is named \"Send\" here and \"Share\" on /feed"))
        assertTrue(found.all { it.screen == "/article" && it.reference.wcag == "3.2.4" })
    }

    @Test
    fun `leaves out components used several times on a screen, and screens that agree`() {
        val a = listOf(stop("Item 1", "button", "Row"), stop("Item 2", "button", "Row"), stop("Share", "button", "ShareButton"))
        val b = listOf(stop("Item 3", "button", "Row"), stop("Share", "button", "ShareButton"))
        assertEquals(emptyMap<String, List<A11yIssue>>(), Consistency.issues(listOf("/a" to a, "/b" to b)))
    }
}
