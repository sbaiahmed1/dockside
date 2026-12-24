package dev.dockside.screen

import dev.dockside.a11y.NativeAccessibility
import dev.dockside.a11y.NativeElement
import dev.dockside.a11y.NativeScreen
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.NormalizedRect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private fun e(role: String, label: String, x: Int, y: Int, w: Int, h: Int, id: String = "", enabled: Boolean = true) =
        NativeElement(role, label, "", NormalizedRect(x / 402.0, y / 874.0, w / 402.0, h / 874.0), w.toDouble(), h.toDouble(), role == "button", false, identifier = id, enabled = enabled)

    /** As iOS 27 lays them out. */
    private val location = listOf(
        e("text", "Allow “Maps” to use your location?", 71, 290, 260, 42), e("text", "Your location is used to show your position.", 71, 340, 260, 98),
        e("button", "Allow Once", 57, 458, 288, 48), e("button", "Allow While Using App", 57, 514, 288, 48), e("button", "Don’t Allow", 57, 570, 288, 48),
    )
    private val contacts = listOf(
        e("text", "Allow “Maps” to access your contacts?", 71, 410, 260, 42),
        e("button", "Don’t Allow", 57, 539, 140, 48, "kTCCServiceAddressBook-deny-button"), e("button", "Continue", 205, 539, 140, 48, "kTCCServiceAddressBook-learn-more-button"),
    )

    private fun alert(elements: List<NativeElement>, dialog: Boolean? = null) = DeviceAlert.of(NativeScreen(elements, dialog))

    @Test
    fun `knows an iOS alert by its layout`() {
        assertEquals(listOf("Allow Once", "Allow While Using App", "Don’t Allow"), alert(location)!!.labels)
        assertEquals("Allow “Maps” to access your contacts?", alert(contacts)!!.title)
        val home = listOf(e("button", "Maps", 24, 88, 168, 191), e("button", "Calendar", 210, 88, 168, 191), e("button", "Photos", 26, 289, 72, 91))
        assertNull(alert(home))
        assertNull("a screen with one more thing on it", alert(location + e("text", "Tab", 10, 800, 60, 40)))
        assertNull("a button across the screen", alert(listOf(e("text", "Welcome", 71, 290, 260, 42), e("button", "Start", 16, 700, 370, 48))))
        assertNull(alert(emptyList()))
        val page = listOf(e("text", "Ready?", 61, 290, 280, 42), e("button", "Continue", 51, 500, 300, 48))
        assertNull("a page with its button in the middle", alert(page))
        assertNull("its text is as wide as the button", alert(listOf(e("text", "Ready?", 57, 290, 288, 42), e("button", "Continue", 57, 500, 288, 48))))
        val large = listOf(e("text", "Allow “Maps” to use your location?", 48, 100, 306, 249), e("button", "Allow Once", 34, 637, 334, 125), e("button", "Allow While Using App", 34, 770, 334, 187 - 90))
        assertEquals("with the largest text", 2, alert(large)!!.buttons.size)
    }

    @Test
    fun `knows an Android alert by its window`() {
        fun json(bounds: String) = """{"density":420,"width":1080,"height":2400,"nodes":[{"depth":0,"class":"android.widget.FrameLayout","bounds":$bounds}]}"""
        assertEquals(true, NativeAccessibility.isDialog(json("[28,413,1052,1861]")))
        assertEquals(false, NativeAccessibility.isDialog(json("[0,0,1080,2400]")))
        assertEquals("a sheet across the screen", false, NativeAccessibility.isDialog(json("[0,1200,1080,2400]")))
        assertNull(NativeAccessibility.isDialog("""{"density":420,"nodes":[]}"""))
        fun xml(bounds: String) = """<hierarchy rotation="0"><node index="0" text="" class="android.widget.FrameLayout" bounds="$bounds"><node index="0" bounds="[60,60][90,90]" /></node></hierarchy>"""
        assertEquals("as uiautomator writes it", true, NativeAccessibility.isDialog(xml("[28,413][1052,1861]"), 1080 to 2400))
        assertEquals(false, NativeAccessibility.isDialog(xml("[0,0][1080,2400]"), 1080 to 2400))
        assertNull(NativeAccessibility.isDialog(xml("[28,413][1052,1861]"), null))
        assertNull(alert(location, dialog = false))
        val wide = listOf(e("text", "Allow Camera?", 40, 290, 260, 42), e("RadioButton", "Precise", 40, 340, 100, 90), e("button", "DON’T ALLOW", 50, 700, 300, 50, "permission_deny_button"))
        assertEquals(listOf("DON’T ALLOW"), alert(wide, dialog = true)!!.labels)
        assertNull("an app in a window", alert(listOf(e("button", "Menu", 20, 20, 60, 40), e("text", "Inbox", 100, 200, 200, 40), e("button", "Reply", 100, 300, 90, 40)), dialog = true))
        val disabled = e("Button", "OK", 200, 700, 90, 50, "button1", enabled = false)
        val ok = alert(listOf(e("text", "Name?", 40, 290, 260, 42), e("button", "Cancel", 100, 700, 90, 50, "button2"), disabled), dialog = true)!!
        assertEquals("a disabled button is not mistaken for the other", "OK", ok.button(accept = true)!!.label)
    }

    @Test
    fun `finds a button by its label or its meaning`() {
        val a = alert(location)!!
        assertEquals("Don’t Allow", a.button("don't allow")!!.label)
        assertEquals("Allow While Using App", a.button("while using")!!.label)
        assertNull("three have it", a.button("Allow"))
        assertEquals("Allow", alert(listOf(e("text", "Notify?", 71, 410, 260, 42), e("button", "Don’t Allow", 57, 539, 140, 48), e("button", "Allow", 205, 539, 140, 48)))!!.button("allow")!!.label)
        assertNull("iOS does not tell", a.button(accept = true))
        assertEquals("Don’t Allow", alert(contacts)!!.button(accept = false)!!.label)
        val android = listOf("permission_allow_one_time_button", "permission_allow_foreground_only_button", "permission_deny_button").mapIndexed { i, id -> e("button", "B$i", 50, 400 + 60 * i, 300, 50, id) }
        assertEquals("B1", alert(android, dialog = true)!!.button(accept = true)!!.label)
        assertEquals("B2", alert(android, dialog = true)!!.button(accept = false)!!.label)
        // React Native's alert on Android: [Cancel, Archive, Delete], and [Cancel, OK].
        fun react(vararg ids: String) = alert(ids.mapIndexed { i, id -> e("button", id, 50 + 100 * i, 400, 90, 50, id) }, dialog = true)!!
        assertNull(react("button3", "button2", "button1").button(accept = false))
        assertNull(react("button3", "button2", "button1").button(accept = true))
        assertEquals("button2", react("button2", "button1").button(accept = false)!!.label)
        assertEquals("button1", react("button2", "button1").button(accept = true)!!.label)
    }

    @Test
    fun `presses once the alert stands still, and says when it stays open`() = runBlocking {
        val taps = mutableListOf<TouchPoint>()
        val moving = contacts.map { it.copy(frame = it.frame.copy(y = it.frame.y + 0.05)) }
        val reads = ArrayDeque(listOf(emptyList(), moving, contacts, contacts))
        val alerts = Alerts({ taps += it; reads += emptyList<NativeElement>() }) { NativeScreen(if (reads.size > 1) reads.removeFirst() else reads.first(), null) }
        assertEquals("Pressed \"Don’t Allow\" of the alert \"Allow “Maps” to access your contacts?\".", alerts.answer(Alerts.Answer.Button("Don't Allow"), 3_000))
        assertEquals(127.0 / 402, taps.single().x, 0.001)
        assertEquals(563.0 / 874, taps.single().y, 0.001)

        val stuck = Alerts({}) { NativeScreen(contacts, null) }
        assertTrue(stuck.answer(Alerts.Answer.Accept(false), 0).endsWith("It is still open."))
    }

    @Test
    fun `presses nothing when it is not sure`() {
        fun failure(elements: List<NativeElement>?, answer: Alerts.Answer) = assertThrows(Alerts.Unanswered::class.java) {
            runBlocking { Alerts({ error("tapped") }) { elements?.let { NativeScreen(it, null) } }.answer(answer, 0) }
        }.message!!
        assertEquals("No alert is open.", failure(emptyList(), Alerts.Answer.Accept(true)))
        assertTrue(failure(null, Alerts.Answer.Accept(true)).startsWith("The screen could not be read"))
        assertTrue(failure(location, Alerts.Answer.Accept(true)).contains("Buttons: \"Allow Once\", \"Allow While Using App\", \"Don’t Allow\""))
        assertTrue(failure(location, Alerts.Answer.Button("Allow")).contains("Nothing was pressed"))
        assertTrue(failure(location.map { it.copy(enabled = false) }, Alerts.Answer.Button("Allow Once")).contains("is disabled"))
    }
}
