package dev.dockside.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.apptools.AppArg
import dev.dockside.apptools.AppCommand
import dev.dockside.apptools.AppPanel
import dev.dockside.network.RequestReplay
import dev.dockside.perf.CpuFrame
import dev.dockside.perf.CpuProfile
import dev.dockside.timeline.Lane
import dev.dockside.timeline.TimelineCapture
import dev.dockside.timeline.TimelineEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Component
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JComponent
import javax.swing.JFrame

/**
 * Renders the timeline (with a CPU profile's calls), the flame graph, the resend dialog and the App
 * tab into PNGs for a look: build/device-test/screen-*.png. Needs a .cpuprofile in
 * `DOCKSIDE_TEST_PROFILE`; opt in with `DOCKSIDE_DEVICE_TESTS=1`.
 */
class DebugScreensRenderTest : BasePlatformTestCase() {
    private val out = File("build/device-test").apply { mkdirs() }

    private fun render(name: String, component: Component, width: Int, height: Int, prepare: () -> Unit = {}) {
        val frame = JFrame().apply {
            contentPane.add(component)
            setSize(width, height)
            addNotify()
            validate()
        }
        prepare()
        repeat(3) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(200)
            frame.validate()
        }
        val image = BufferedImage(component.width, component.height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().also { component.paint(it); it.dispose() }
        javax.imageio.ImageIO.write(image, "png", File(out, "screen-$name.png"))
        frame.dispose()
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        val m = target.javaClass.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true
        return m.invoke(target, *args)
    }

    private fun field(target: Any, name: String): Any = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    fun testRendersTheScreens() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        val file = File(System.getenv("DOCKSIDE_TEST_PROFILE") ?: return)
        val ours = setOf("SlowRow", "SlowList", "renderItem", "expensive", "work")
        val profile = CpuProfile.parse(Json.parseToJsonElement(file.readText()) as JsonObject, file) { f ->
            when {
                f.file.isEmpty() -> f
                f.name in ours -> f.copy(file = "/proj/src/app/shop/slow.tsx")
                f.name.startsWith("render") || f.name.contains("Fiber") || f.name.startsWith("perform") || f.name.startsWith("begin") || f.name.startsWith("commit") ->
                    f.copy(file = "/proj/node_modules/react-native/Libraries/Renderer/ReactFabric-dev.js")
                f.name.startsWith("flush") || f.name.startsWith("work") -> f.copy(file = "/proj/node_modules/scheduler/index.js")
                else -> f.copy(file = "/proj/node_modules/expo-router/build/index.js")
            }
        }
        println("profile ${profile.durationMs} ms, ${profile.spans.size} spans, ${profile.busy.size} busy, depth ${profile.spans.maxOfOrNull { it.depth }}")

        // The flame graph.
        val flame = FlameGraph { }
        flame.show(profile.root)
        render("flame", com.intellij.ui.components.JBScrollPane(flame), 1000, 420)

        // The timeline with the profile's calls, whole and zoomed to the longest busy stretch.
        val end = System.currentTimeMillis()
        val start = end - 30_000
        val cpuStart = end - profile.durationMs.toLong() - 500
        profile.wallStart = cpuStart
        val busy = profile.busy.map { b ->
            TimelineEvent(cpuStart + b.startMs.toLong(), Lane.JS, "Busy %.0f ms: %s".format(b.ms, b.main?.label ?: "?"), end = cpuStart + b.endMs.toLong(), warning = b.ms >= 100)
        }
        val events = listOf(
            TimelineEvent(start + 2_000, Lane.INPUT, "Tap (0.84, 0.98)"),
            TimelineEvent(start + 2_300, Lane.ROUTE, "/shop/slow"),
            TimelineEvent(start + 6_000, Lane.NETWORK, "GET /products 200", end = start + 6_900),
            TimelineEvent(start + 9_000, Lane.LOG, "Loaded 30 products"),
            TimelineEvent(cpuStart + 200, Lane.INPUT, "Typed \"ab\""),
        ) + busy
        val capture = TimelineCapture(end, start, end, emptyList(), events.sortedBy { it.time }, "expo-app", "iPad (A16) (iOS 27.2)", profile)
        val timeline = TimelinePanel(project, testRootDisposable)
        render("timeline", timeline, 1100, 620) { call(timeline, "show", capture) }
        val longest = profile.busy.maxByOrNull { it.ms }
        if (longest != null) {
            render("timeline-zoomed", timeline, 1100, 620) {
                call(timeline, "show", capture)
                call(field(timeline, "lanes"), "zoomTo", cpuStart + longest.startMs.toLong() - 20, cpuStart + longest.endMs.toLong() + 20)
            }
        }

        // The resend dialog's form.
        val draft = RequestReplay.Draft("POST", "https://dummyjson.com/carts/add", listOf("Content-Type" to "application/json", "Authorization" to "Bearer abc"), "{\n  \"userId\": 1,\n  \"products\": [{ \"id\": 144, \"quantity\": 2 }]\n}")
        val dialog = ResendDialog(project, draft)
        render("resend", call(dialog, "createCenterPanel") as JComponent, 700, 520)
        dialog.close(0)

        // The App tab with a command selected.
        val app = AppToolsPanel(project, testRootDisposable)
        render("app", app, 1000, 460) {
            // The panel's own first read (no app here) empties the list: let it finish first.
            repeat(5) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(200) }
            @Suppress("UNCHECKED_CAST")
            val model = field(app, "model") as javax.swing.DefaultListModel<Any>
            fun entry(kind: String, value: Any) = Class.forName("dev.dockside.ui.AppToolsPanel\$$kind").declaredConstructors.first().apply { isAccessible = true }.newInstance(value)
            model.clear()
            model.addElement(entry("CommandEntry", AppCommand("Fill the cart", "Adds test items to the cart, to try the cart and checkout without browsing.", listOf(
                AppArg("items", "number", JsonPrimitive(3), "", emptyList()),
                AppArg("price", "number", JsonPrimitive(4.5), "Price of each item", emptyList()),
                AppArg("currency", "string", JsonPrimitive("EUR"), "", listOf("EUR", "USD")),
                AppArg("express", "boolean", JsonPrimitive(true), "", emptyList())), null)))
            model.addElement(entry("CommandEntry", AppCommand("Empty the cart", "", emptyList(), null)))
            model.addElement(entry("PanelEntry", AppPanel("Cart", "What is in the cart now.", null)))
            model.addElement(entry("PanelEntry", AppPanel("Orders", "The orders in the SQLite database, newest first.", null)))
            (field(app, "list") as javax.swing.JList<*>).selectedIndex = 0
            (field(app, "result") as JsonTree).show(Json.parseToJsonElement("""{"lines":2,"total":9,"items":[{"id":901,"title":"Test item 1"},{"id":902,"title":"Test item 2"}]}"""), keepFolds = false)
        }
        assertTrue(File(out, "screen-timeline.png").length() > 0)
    }
}
