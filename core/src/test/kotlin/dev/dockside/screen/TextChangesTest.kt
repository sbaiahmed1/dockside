package dev.dockside.screen

import dev.dockside.a11y.NativeElement
import dev.dockside.inspector.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Test

class TextChangesTest {
    private fun item(text: String, y: Double, id: String = "", height: Double = 0.04, x: Double = 0.1, width: Double = 0.4) = ScreenTextItem(text, id, "text", x, y, width, height)
    private fun changes(before: List<ScreenTextItem>, now: List<ScreenTextItem>, vararg regions: NormalizedRect) = TextChanges.describe(before, now, regions.toList(), 0.07)

    @Test
    fun `an element is told by what shows of it, its text once`() {
        val field = NativeElement("text field", "Save", " Save\n", NormalizedRect(-0.1, 0.9, 0.5, 0.2), 80.0, 32.0, true, false)
        val item = TextChanges.items(listOf(field)).single()
        assertEquals("Save", item.text)
        assertEquals(listOf(0.0, 0.9, 0.4, 0.1), listOf(item.x, item.y, item.width, item.height).map { Math.round(it * 1000) / 1000.0 })
    }

    @Test
    fun `tells what happened to each text`() {
        val before = listOf(item("9:41", 0.01), item("Total: €12", 0.2, "total"), item("Pay", 0.3), item("Terms", 0.4), item("Offer", 0.6))
        val now = listOf(item("9:42", 0.01), item("Total: €15", 0.2, "total"), item("Pay now", 0.3), item("Terms", 0.45), item("Help", 0.8))
        assertEquals(listOf(
            "changed: \"Total: €12\" is now \"Total: €15\" at 0.300,0.220",
            "changed: \"Pay\" is now \"Pay now\" at 0.300,0.320",
            "moved by 0.000,0.050: \"Terms\"",
            "appeared: \"Help\" at 0.300,0.820",
            "gone: \"Offer\" at 0.300,0.620",
        ), changes(before, now))
        assertEquals("nothing but the clock", emptyList<String>(), changes(before, listOf(item("9:42", 0.01)) + before.drop(1)))
    }

    @Test
    fun `what a larger heading pushes down is one line`() {
        val before = listOf(item("Heading", 0.1)) + (1..7).map { item("Row $it", 0.1 + it * 0.1) }
        val now = listOf(item("Heading", 0.1, height = 0.06)) + (1..7).map { item("Row $it", 0.12 + it * 0.1) }
        assertEquals(listOf(
            "resized: \"Heading\" at 0.300,0.130, from 0.400x0.040 to 0.400x0.060",
            "moved by 0.000,0.020: \"Row 1\", \"Row 2\", \"Row 3\", \"Row 4\", \"Row 5\" and 2 more",
        ), changes(before, now))
    }

    @Test
    fun `what grew and moved says both`() {
        assertEquals(listOf("resized: \"Row\" at 0.300,0.430, from 0.400x0.040 to 0.400x0.060, moved by 0.000,0.100"), changes(listOf(item("Row", 0.3)), listOf(item("Row", 0.4, height = 0.06))))
    }

    @Test
    fun `equal texts are paired with the nearest`() {
        val before = listOf(item("Delete", 0.2), item("Delete", 0.4), item("Delete", 0.6))
        assertEquals(listOf("gone: \"Delete\" at 0.300,0.420"), changes(before, listOf(before[0], before[2])))
    }

    @Test
    fun `when the whole screen looks different all its texts do`() {
        val same = (1..7).map { item("Row $it", it * 0.1) }
        val all = NormalizedRect(0.0, 0.0, 1.0, 1.0)
        assertEquals(listOf("look different: \"Row 1\", \"Row 2\", \"Row 3\", \"Row 4\", \"Row 5\" and 2 more"), changes(same, same, all))
        assertEquals(listOf("looks different: \"Row 1\" at 0.300,0.120", "looks different: \"Row 2\" at 0.300,0.220"), changes(same.take(2), same.take(2), all))
    }

    @Test
    fun `a reworded text does not hide the others that look different`() {
        val before = listOf(item("Card", 0.05, height = 0.9), item("Pay", 0.2), item("Terms", 0.4))
        val now = listOf(before[0], item("Pay now", 0.2), before[2])
        assertEquals(listOf("changed: \"Pay\" is now \"Pay now\" at 0.300,0.220", "looks different: \"Terms\" at 0.300,0.420"), changes(before, now, NormalizedRect(0.0, 0.0, 1.0, 1.0)))
    }

    @Test
    fun `what changes by itself is paired, and not told`() {
        val before = listOf(item("0:01", 0.2), item("Pay", 0.4))
        val now = listOf(item("0:09", 0.2), item("Pay", 0.4), item("New", 0.22, x = 0.6, width = 0.1))
        fun told(moved: (ScreenTextItem) -> Boolean, moves: (ScreenTextItem) -> Boolean) = TextChanges.describe(before, now, emptyList(), 0.07, moved = moved, moves = moves)
        val new = listOf("appeared: \"New\" at 0.650,0.240")
        assertEquals(new, told({ it.text == "0:01" }, { false }))
        assertEquals(new, told({ false }, { it.text == "0:09" }))
        assertEquals("changed: \"0:01\" is now \"0:09\" at 0.300,0.220", told({ false }, { false }).first())
    }

    @Test
    fun `a change that no text explains is said to be one of looks, or of no text`() {
        val same = listOf(item("Card", 0.2, height = 0.3), item("Price", 0.3), item("Footer", 0.9))
        assertEquals(listOf("looks different: \"Price\" at 0.300,0.320", "no text there: 0.500,0.750 size 0.200x0.100"),
            changes(same, same, NormalizedRect(0.12, 0.31, 0.2, 0.02), NormalizedRect(0.4, 0.7, 0.2, 0.1)))
    }
}
