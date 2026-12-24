package dev.dockside.screen

import dev.dockside.a11y.NativeAccessibility
import dev.dockside.a11y.NativeElement
import dev.dockside.device.ios.Simctl
import dev.dockside.core.mcp.McpSession
import dev.dockside.core.testContext
import dev.dockside.inspector.NormalizedRect
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTest {
    private fun element(label: String, y: Double = 0.1, role: String = "button", x: Double = 0.1, width: Double = 0.2, height: Double = 0.04, id: String = "", value: String = "", selected: Boolean = false, enabled: Boolean = true, interactive: Boolean = true) =
        NativeElement(role, label, value, NormalizedRect(x, y, width, height), width * 400, height * 800, interactive, selected, identifier = id, enabled = enabled)

    @Test
    fun `an element is told with the point to tap`() {
        assertEquals(listOf("""button "Log samples" #log at 0.200,0.120 size 0.200x0.040"""), ScreenText.lines(listOf(element("Log samples", id = "log"))))
        assertEquals(
            """textfield "Say 'hi' twice" value "a b" [selected] [disabled] at 0.200,0.120 size 0.200x0.040""",
            ScreenText.lines(listOf(element("Say \"hi\"\n twice", role = "TextField", value = "a  b", selected = true, enabled = false))).single(),
        )
        // Half of it below the edge: the point is on the part that shows.
        assertEquals("""button "Low" at 0.200,0.990 size 0.200x0.020""", ScreenText.lines(listOf(element("Low", y = 0.98))).single())
        // Outside the screen, or nothing to say.
        assertEquals(emptyList<String>(), ScreenText.lines(listOf(element("Below", y = 1.2), element("", interactive = false, role = "group"))))
        // A button without a label is still one to tap.
        assertEquals("button at 0.200,0.120 size 0.200x0.040", ScreenText.lines(listOf(element(""))).single())
        val many = ScreenText.lines((1..250).map { element("e$it") })
        assertEquals(ScreenText.MAX_LINES + 1, many.size)
        assertEquals("(50 more elements left out)", many.last())
    }

    @Test
    fun `the on-screen keyboard is one line, an app's own number pad is not`() {
        val letters = ('a'..'z').mapIndexed { i, c -> element("$c", y = 0.7 + 0.06 * (i / 10), x = 0.1 * (i % 10), width = 0.1) }
        val keyboard = letters + element("space", y = 0.9, id = "space")
        assertEquals(
            listOf("""button "Search" at 0.200,0.120 size 0.200x0.040""", "keyboard from 0.700 down, over what is under it: use rn_type_text and rn_press_key"),
            // The tab bar is under the keyboard: a tap there presses a key.
            ScreenText.lines(listOf(element("Search"), element("Home", y = 0.92, role = "tab")) + keyboard),
        )
        val pad = (0..9).map { element("$it", y = 0.7) } + element("Delete", y = 0.8, id = "delete")
        assertEquals(11, ScreenText.lines(pad).size)
    }

    @Test
    fun `test IDs and disabled elements are read on both platforms`() {
        val ios = NativeAccessibility.parseIos("""{"elements":[
            {"role":"AXApplication","roleDescription":"application","label":"app","value":"","identifier":"","enabled":true,"depth":0,"frame":{"x":0,"y":0,"width":400,"height":800}},
            {"role":"AXButton","roleDescription":"button","label":"Pay","value":"","identifier":"pay","enabled":false,"depth":1,"frame":{"x":40,"y":80,"width":80,"height":32}},
            {"role":"AXGenericElement","roleDescription":"","label":"Shop","value":"","identifier":"tab-shop","enabled":true,"selected":true,"depth":1,"frame":{"x":40,"y":80,"width":80,"height":32}},
            {"role":"AXGroup","roleDescription":"group","label":"!, payment declined","value":"","identifier":"","enabled":true,"depth":1,"frame":{"x":0,"y":700,"width":400,"height":40}}]}""", overlays = true)
        assertEquals("""button "Pay" #pay [disabled] at 0.200,0.120 size 0.200x0.040""", ScreenText.lines(ios).first())
        assertEquals("""element "Shop" #tab-shop [selected] at 0.200,0.120 size 0.200x0.040""", ScreenText.lines(ios)[1])
        assertEquals("LogBox covers what is under it, so it is told", 3, ios.size)
        val android = NativeAccessibility.parseAndroidJson("""{"density":160,"nodes":[
            {"class":"android.widget.FrameLayout","enabled":true,"bounds":[0,0,400,800]},
            {"class":"android.widget.EditText","text":"","resourceId":"search","clickable":true,"enabled":true,"important":true,"bounds":[40,80,120,112]},
            {"class":"android.widget.Button","text":"OK","resourceId":"android:id/button1","clickable":true,"important":true,"bounds":[40,80,120,112]}]}""")
        assertEquals(listOf("""edittext #search at 0.200,0.120 size 0.200x0.040""", """button "OK" #button1 [disabled] at 0.200,0.120 size 0.200x0.040"""), ScreenText.lines(android))
    }

    @Test
    fun `a LogBox notification hides what is under it, and marks what it partly covers`() {
        fun item(label: String, y: Int, height: Int, x: Int = 0, width: Int = 400) =
            """{"role":"AXButton","roleDescription":"button","label":"$label","value":"","identifier":"","enabled":true,"depth":1,"frame":{"x":$x,"y":$y,"width":$width,"height":$height}}"""
        val elements = NativeAccessibility.parseIos("""{"elements":[
            {"role":"AXApplication","roleDescription":"application","label":"app","value":"","identifier":"","enabled":true,"depth":0,"frame":{"x":0,"y":0,"width":400,"height":800}},
            ${item("Pay", 710, 20)},${item("Shop", 690, 70)},${item("Search", 80, 32)},${item("!, payment declined", 700, 44)}]}""", overlays = true)
        assertEquals(listOf("Shop", "Search", "!, payment declined"), elements.map { it.label })
        assertEquals(listOf(true, false, false), elements.map { it.covered })
        assertTrue(ScreenText.lines(elements).first().startsWith("button \"Shop\" [covered by the notification below] at "))
    }

    private fun screen(vararg labels: String, settled: Boolean = true) = Screen(labels.map { element(it) }, settled)

    private fun line(label: String) = """button "$label" at 0.200,0.120 size 0.200x0.040"""

    @Test
    fun `an agent is sent the whole screen, then only what changed since`() {
        val memory = ScreenMemory { 0 }
        val first = memory.answer("a", "phone", screen("1", "2", "3", "4", "5"), whole = false)
        assertEquals("""Screen 1 ("at" is the point to tap, "size" its width and height):""", first.lines().first())
        assertEquals(listOf("1", "2", "3", "4", "5").map(::line), first.lines().drop(1))
        assertEquals("Screen: the same as screen 1.", memory.answer("a", "phone", screen("1", "2", "3", "4", "5"), whole = false))
        assertEquals(
            listOf("Screen, changed from screen 1:", "- " + line("2"), "+ " + line("two")),
            memory.answer("a", "phone", screen("1", "two", "3", "4", "5"), whole = false).lines(),
        )
        // Told against screen 1 again, not against the change before it.
        assertEquals(
            listOf("Screen (still moving when read), changed from screen 1:", "- " + line("5")),
            memory.answer("a", "phone", screen("1", "2", "3", "4", settled = false), whole = false).lines(),
        )
        // Three short answers: whole again.
        assertTrue(memory.answer("a", "phone", screen("1", "2", "3", "4", "5"), whole = false).startsWith("Screen 2 ("))
        // Most of it changed: whole. Asked for: whole. Another device: whole.
        assertTrue(memory.answer("a", "phone", screen("x", "y", "z", "4", "5"), whole = false).startsWith("Screen 3 ("))
        assertTrue(memory.answer("a", "phone", screen("x", "y", "z", "4", "5"), whole = true).startsWith("Screen 4 ("))
        assertTrue(memory.answer("a", "tablet", screen("x", "y", "z", "4", "5"), whole = false).startsWith("Screen 5 ("))
    }

    @Test
    fun `an agent is never told about a screen it did not get`() {
        val memory = ScreenMemory { 0 }
        assertTrue(memory.answer("a", "phone", screen("1"), whole = false).startsWith("Screen 1 ("))
        assertTrue(memory.answer("b", "phone", screen("1"), whole = false).startsWith("Screen 2 ("))
        // One whose session is not known gets it whole each time.
        assertTrue(memory.answer(null, "phone", screen("1"), whole = false).startsWith("Screen 3 ("))
        assertTrue(memory.answer(null, "phone", screen("1"), whole = false).startsWith("Screen 4 ("))
        assertEquals("Screen: the same as screen 1.", memory.answer("a", "phone", screen("1"), whole = false))
    }

    @Test
    fun `the whole screen is sent again after a while, and repeated elements are counted`() {
        var now = 0L
        val memory = ScreenMemory { now }
        memory.answer("a", "phone", screen("row", "row", "row", "x"), whole = false)
        assertEquals(listOf("Screen, changed from screen 1:", "- " + line("row")), memory.answer("a", "phone", screen("row", "row", "x"), whole = false).lines())
        now = ScreenMemory.MAX_AGE_MS
        assertTrue(memory.answer("a", "phone", screen("row", "row", "x"), whole = false).startsWith("Screen 2 ("))
        assertTrue(memory.answer("a", "phone", Screen(emptyList(), true), whole = false).contains("Use rn_screenshot"))
    }

    @Test
    fun `a screen is settled once two reads are the same`() = runBlocking {
        val ctx = testContext("ScreenTest")
        try {
            val reader = ScreenReader.getInstance(ctx)
            val reads = ArrayDeque(listOf("a", "b", "c", "c", "d"))
            reader.source = { listOf(element(reads.removeFirst())) }
            reader.settled(5_000)!!.let { assertTrue(it.settled); assertEquals("c", it.elements.single().label) }
            assertEquals("no more reads than needed", 1, reads.size)
            // An empty screen (an alert closing) is not where it settles, unless it stays so.
            val afterAlert = ArrayDeque(listOf(emptyList(), emptyList(), emptyList(), listOf(element("Shop")), listOf(element("Shop"))))
            reader.source = { afterAlert.removeFirst() }
            assertEquals("Shop", reader.settled(5_000)!!.elements.single().label)
            reader.source = { emptyList() }
            assertFalse(reader.settled(300)!!.settled)
            // Still as it was before the action: a change that starts late is waited for, for a moment.
            reader.source = { listOf(element("App")) }
            reader.settled(5_000)
            var from = System.nanoTime()
            fun since() = (System.nanoTime() - from) / 1_000_000
            reader.source = { listOf(element(if (since() < 500) "App" else "Home screen")) }
            assertEquals("Home screen", reader.settled(5_000)!!.elements.single().label)
            from = System.nanoTime()
            reader.source = { listOf(element("Home screen")) }
            reader.settled(5_000)!!.let { assertTrue(it.settled); assertEquals("Home screen", it.elements.single().label) }
            assertTrue("${since()}", since() in ScreenReader.LATE_MS..2_000)
            // An action known to go through a stage that stands still for a moment is given that long at least.
            from = System.nanoTime()
            reader.source = { listOf(element(if (since() < 400) "App without its keyboard" else "Springboard")) }
            assertEquals("Springboard", reader.settled(5_000, atLeastMs = 800)!!.elements.single().label)
            reader.source = { listOf(element("Springboard")) }
            // Only looked at, there is nothing to wait for, unless something was done before without looking.
            from = System.nanoTime()
            reader.settled(5_000, acted = false)
            assertTrue("${since()}", since() < ScreenReader.LATE_MS)
            reader.actedWithoutLooking()
            from = System.nanoTime()
            reader.settled(5_000, acted = false)
            assertTrue("${since()}", since() >= ScreenReader.LATE_MS)
            // One that keeps moving is given up on in time, with what was read last.
            var n = 0
            reader.source = { listOf(element("${n++}")) }
            val start = System.nanoTime()
            assertFalse(reader.settled(400)!!.settled)
            assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
            // So is a read that hangs, once there is an earlier one.
            n = 0
            reader.source = { if (n++ > 0) delay(60_000); listOf(element("slow")) }
            assertEquals("slow", reader.settled(300)!!.elements.single().label)
            // One that fails half way is tried again: the screen from before it is not the answer.
            n = 0
            reader.source = { when (n++) { 0 -> listOf(element("before")); 1 -> null; else -> listOf(element("after")) } }
            assertEquals("after", reader.settled(5_000)!!.elements.single().label)
            // The first read is not waited for longer than there is time.
            reader.source = { delay(60_000); emptyList() }
            assertNull(reader.settled(300))
            reader.source = { error("no helper") }
            assertNull(reader.settled(300))
            assertEquals("Screen: could not be read. Use rn_screenshot.", reader.describe())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `the calling agent's session decides what it is sent`() = runBlocking {
        val ctx = testContext("ScreenSessionTest")
        try {
            val reader = ScreenReader.getInstance(ctx)
            reader.source = { listOf(element("Home")) }
            withContext(McpSession("one")) {
                assertTrue(reader.describe().startsWith("Screen 1 ("))
                assertEquals("Screen: the same as screen 1.", reader.describe())
            }
            withContext(McpSession("two")) { assertTrue(reader.describe().startsWith("Screen 2 (")) }
            assertTrue(reader.describe().startsWith("Screen 3 ("))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `an empty screen says when the simulator kept its apps from telling`() {
        val ctx = dev.dockside.core.testContext("hidden")
        try {
            val reader = ScreenReader.getInstance(ctx)
            reader.source = { emptyList() }
            var now = Simctl.Exposure.TURNED_ON
            var launched = 0L
            reader.exposure = { now.also { now = Simctl.Exposure.ON } }
            reader.launchedAt = { launched }
            reader.settleMs = 100
            fun told() = kotlinx.coroutines.runBlocking { reader.describe() }
            assertTrue(told().endsWith("It is on again: start the app again with rn_run_app."))
            assertTrue("the app that runs still tells nothing", told().endsWith("It is on again: start the app again with rn_run_app."))
            launched = System.currentTimeMillis() + 1
            assertTrue(told().endsWith("nothing on it has a label or a role. Use rn_screenshot to see it."))
            now = Simctl.Exposure.OFF
            launched = 0
            assertTrue(told().contains("Dockside could not turn it on. Run: xcrun simctl spawn"))
            now = Simctl.Exposure.ON
            assertTrue("turned on by hand, the app still runs", told().endsWith("It is on again: start the app again with rn_run_app."))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `a screen that cannot be read says what keeps it, if that can be told`() {
        val ctx = dev.dockside.core.testContext("blocked")
        try {
            val reader = ScreenReader.getInstance(ctx)
            reader.source = { null }
            reader.settleMs = 100
            fun told() = kotlinx.coroutines.runBlocking { reader.describe() }
            reader.blocked = { "com.example.test" }
            assertTrue(told().startsWith("Screen: could not be read, because com.example.test is running on the device"))
            reader.blocked = { throw java.io.IOException("adb is gone") }
            assertEquals("Screen: could not be read. Use rn_screenshot.", told())
        } finally {
            ctx.close()
        }
    }
}
