package dev.dockside.a11y

import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeAccessibilityTest {
    private fun resource(name: String) = javaClass.getResource("/a11y/$name")!!.readText()

    @Test
    fun `reads the iOS tree, with the tab bar's tabs and without LogBox`() {
        val elements = NativeAccessibility.parseIos(resource("ios-native.json"))
        val labels = elements.map { it.label }
        assertTrue(labels.toString(), "click me" in labels && "Home" in labels && "Explore" in labels)
        assertTrue("LogBox left out: $labels", labels.none { "Open debugger" in it })
        assertTrue("containers left out: $labels", "expo-app" !in labels && "Tab Bar" !in labels)
        val home = elements.single { it.label == "Home" }
        assertEquals("tab", home.role)
        assertTrue(home.interactive && home.selected)
        assertTrue(!elements.single { it.label == "Explore" }.selected)
        val button = elements.single { it.label == "click me" }
        assertEquals(82.0, button.widthPt, 1.0)
        assertEquals(160.0 / 402, button.frame.x, 0.01)
    }

    @Test
    fun `reads the Android tree, grouping a button's text into it`() {
        val elements = NativeAccessibility.parseAndroid(resource("android-native.xml"), density = 420)
        val labels = elements.map { it.label }
        assertTrue(labels.toString(), "Home" in labels && "Explore" in labels)
        assertTrue("LogBox left out: $labels", labels.none { "Open debugger" in it || it.startsWith("!") })
        val button = elements.single { it.label.equals("click me", ignoreCase = true) }
        assertTrue(button.interactive)
        assertEquals("the button's own text is part of it", 1, labels.count { it.equals("click me", ignoreCase = true) })
        assertTrue(elements.single { it.label == "Home" }.selected)
        // 207 px at 420 dpi = 79 dp.
        assertEquals(79.0, button.widthPt, 1.0)
    }

    @Test
    fun `reads the dump of Dockside's Android dumper`() {
        val elements = NativeAccessibility.parseAndroidJson(resource("android-native.json"))
        val labels = elements.map { it.label }
        assertEquals(listOf("Welcome to Expo", "GET STARTED", "CLICK ME", "0", "Try editing", "src/app/index.tsx", "Dev tools",
            "press cmd+m (or ctrl+m)", "Fresh start", "npm run reset-project", "Home", "Explore"), labels.map { it.replace('\u00a0', ' ') })
        assertTrue(elements.single { it.label == "Home" }.selected)
        assertTrue(elements.single { it.label == "Explore" }.interactive)
        assertEquals(79.0, elements.single { it.label == "CLICK ME" }.widthPt, 1.0)
        assertEquals(true, elements.single { it.label == "CLICK ME" }.focusable)
    }

    @Test
    fun `finds Android controls a keyboard cannot focus`() {
        val json = """{"density":420,"nodes":[
            {"depth":0,"class":"android.widget.FrameLayout","enabled":true,"bounds":[0,0,1080,2400]},
            {"depth":1,"class":"android.view.ViewGroup","contentDescription":"Skip intro","clickable":true,"enabled":true,"important":true,"bounds":[0,300,1080,426]},
            {"depth":1,"class":"android.widget.Button","contentDescription":"Next","clickable":true,"enabled":true,"focusable":true,"important":true,"bounds":[0,500,1080,626]},
            {"depth":1,"class":"android.widget.Button","contentDescription":"Disabled","clickable":true,"important":true,"bounds":[0,700,1080,826]}
        ]}"""
        val elements = NativeAccessibility.parseAndroidJson(json)
        val comparison = NativeAccessibility.compare(elements, emptyList(), DevicePlatform.ANDROID)
        val unreachable = comparison.issues.filter { it.rule == "keyboard-unreachable" }
        assertEquals(1, unreachable.size)
        assertTrue(unreachable.single().message.startsWith("\"Skip intro\""))
        // iOS has no focusable flag: nothing to report.
        assertTrue(NativeAccessibility.compare(elements.map { it.copy(focusable = null) }, emptyList(), DevicePlatform.IOS).issues.none { it.rule == "keyboard-unreachable" })
    }

    @Test
    fun `finds native-only controls and audits them`() {
        fun native(label: String, x: Double, w: Double = 0.2, pt: Double = 80.0) =
            NativeElement("tab", label, "", NormalizedRect(x, 0.9, w, 0.06), pt, 50.0, interactive = true, selected = false)
        val inReact = native("Save", 0.0)
        val tab = native("Home", 0.3)
        val unnamed = native("", 0.6, pt = 20.0)
        val stop = FocusStop(1, 7, "RCTView", emptyList(), NormalizedRect(0.0, 0.9, 0.2, 0.06), null, "Save", "button", "Save, button", true)
        val missing = FocusStop(2, 8, "RCTText", emptyList(), NormalizedRect(0.0, 0.1, 0.5, 0.05), null, "Hidden", null, "Hidden", false)
        val comparison = NativeAccessibility.compare(listOf(inReact, tab, unnamed), listOf(stop, missing), DevicePlatform.IOS)
        assertEquals(listOf(NativeStatus.MATCHED, NativeStatus.NATIVE_ONLY, NativeStatus.NATIVE_ONLY), comparison.elements.map { it.second })
        assertEquals(listOf(missing), comparison.notExposed)
        assertEquals(listOf("native-missing-label", "target-size"), comparison.issues.map { it.rule })
        assertTrue(comparison.issues.all { it.frame == unnamed.frame })
    }

    @Test
    fun `finds the test or tool that keeps the connection`() {
        fun holder(line: String) = NativeAccessibility.holder("ARGS\ninit second_stage\n$line\ncom.android.systemui\n")
        assertEquals("com.argent.androiddevtools", holder("app_process /system/bin com.android.commands.am.Am instrument -w com.argent.androiddevtools/.SnapshotInstrumentation"))
        assertEquals("com.example.test", holder("app_process /system/bin com.android.commands.am.Am instrument -w -e class com.example.LoginTest com.example.test/androidx.test.runner.AndroidJUnitRunner"))
        assertEquals("dev.mobile.maestro.test", holder("cmd activity instrument -w -r dev.mobile.maestro.test/androidx.test.runner.AndroidJUnitRunner"))
        assertEquals(null, holder("com.android.chrome"))
    }

    @Test
    fun `a dialog's elements are where they are on the screen`() {
        val nodes = """"nodes":[{"class":"android.widget.FrameLayout","bounds":[28,413,1052,1861]},{"class":"android.widget.Button","text":"Don't allow","clickable":true,"important":true,"bounds":[133,1609,947,1756]}]"""
        fun middle(json: String) = NativeAccessibility.parseAndroidJson(json).single().frame.let { it.y + it.height / 2 }
        assertEquals(1682.5 / 2400, middle("""{"density":420,"width":1080,"height":2400,$nodes}"""), 0.001)
        // Without the display's size, as an older reader tells it, the window is all there is to go by.
        assertEquals((1682.5 - 413) / 1448, middle("""{"density":420,"width":0,"height":0,$nodes}"""), 0.001)
        assertEquals(1080 to 2400, NativeAccessibility.displaySize("Physical size: 1440x3200\nOverride size: 1080x2400\n", "<hierarchy rotation=\"0\">"))
        assertEquals(2400 to 1080, NativeAccessibility.displaySize("Physical size: 1080x2400\n", "<hierarchy rotation=\"1\">"))
    }
}
