package dev.dockside.a11y

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
import dev.dockside.inspector.InspectorService
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.RunState
import dev.dockside.ide.DocksideSettings
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * The accessibility audit on `examples/expo-app`'s home screen, whose "click me" button is smaller
 * than the platforms' minimum touch target and whose logo image has no label.
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest).
 */
class AccessibilityIntegrationTest : BasePlatformTestCase() {
    fun testAuditFindsRealIssues() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val settings = DocksideSettings.getInstance(project).state
        settings.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        settings.metroPort = 8092
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }
        DebugService.getInstance(project).autoAttach = false
        val runner = AppRunner.getInstance(project)
        val bridge = RuntimeBridge.getInstance(project)
        val a11y = AccessibilityService.getInstance(project)
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}", runner.state.value is RunState.Launched)
            waitUntil(120_000) { bridge.state.value is BridgeState.Connected && runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            dev.dockside.router.RouterService.getInstance(project).open("/")
            waitUntil(4_000) { false }

            val result = runBlocking { a11y.audit() }
            assertNotNull("audit result", result)
            result!!
            println("Audit: ${result.checked} elements checked, ${result.issues.size} issues")
            result.issues.forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element}: ${it.message}") }
            assertTrue("elements checked", result.checked > 10)

            // The "click me" button: has text (no missing label), but is a small target.
            // Above EN 301 549 V4.1.1's 24×24 minimum, below the platforms' 44/48 recommendation.
            assertTrue("no required-size failure", result.issues.none { it.rule == "target-size" && it.component.startsWith("HomeScreen") })
            val small = result.issues.filter { it.rule == "small-target" && it.component.startsWith("HomeScreen") }
            assertTrue("a suggestion, not a requirement", small.all { it.severity == IssueSeverity.INFO && it.reference.enV3 == null })
            assertTrue("small 'click me' button reported: ${result.issues.map { it.rule + "/" + it.component }}", small.isNotEmpty())
            val button = small.first()
            assertTrue("button frame: ${button.frame}", button.frame != null && button.frame!!.y in 0.4..0.7)
            val location = button.site?.let { runBlocking { InspectorService.getInstance(project).location(it) } }
            println("Small target created at $location")
            assertTrue("points at index.tsx: $location", location?.file?.endsWith("src/app/index.tsx") == true)
            val buttonLine = File("../examples/expo-app/src/app/index.tsx").readLines().indexOfFirst { "<Button" in it } + 1
            assertEquals("points at the <Button> line", buttonLine, location!!.line)
            assertTrue("no missing label on 'click me'", result.issues.none { it.rule == "missing-label" && it.frame == button.frame })

            // Only what is on screen: the Explore tab (Collapsible rows) is mounted but hidden.
            assertTrue("no issues from the hidden Explore tab", result.issues.none { it.component == "Collapsible" })

            // The button's text: iOS's system blue on white is 4.02:1, Android's white on blue about 3.1:1.
            val contrast = result.issues.filter { it.rule == "low-contrast" && it.component.startsWith("HomeScreen") }
            assertTrue("button text contrast reported", contrast.isNotEmpty())
            assertTrue("contrast fails EN 301 549 11.1.4.3", contrast.all { it.severity == IssueSeverity.ERROR && it.reference.enV3 == "11.1.4.3" })

            // The screen reader model: focus order and announcements in the platform's words.
            println("${result.screenReader} focus (${result.focus.size} stops):")
            result.focus.forEach { println("  ${it.order}. \"${it.announcement}\"  [${it.component} · ${it.element}]") }
            val clickMe = result.focus.firstOrNull { it.label.equals("click me", ignoreCase = true) }
            assertNotNull("'click me' is a focus stop", clickMe)
            assertEquals(if (platform == DevicePlatform.ANDROID) "CLICK ME, Button" else "click me, button", clickMe!!.announcement)
            assertTrue("button text is read with the button", result.focus.none { it.label.equals("click me", ignoreCase = true) && it !== clickMe })
            // The big title is not announced as a heading.
            assertTrue("title not announced as a heading", result.issues.any { it.rule == "heading-not-marked" && "Welcome" in it.message })
            assertTrue("no orientation lock (app.json orientation is default)", result.issues.none { it.rule == "orientation-lock" })

            // The logo image has no label.
            assertTrue("unlabeled logo image reported", result.issues.any { it.rule == "image-label" })

            // The native tree: what VoiceOver / TalkBack actually see, compared with the React model.
            val native = result.native
            assertNotNull("native tree read", native)
            native!!
            println("Native: " + native.elements.joinToString { (e, s) -> "${e.role} '${e.label}'${if (e.selected) " selected" else ""} [${s.name}]" })
            println("Not exposed: " + native.notExposed.joinToString { it.announcement })
            val tabs = native.elements.filter { (e, _) -> e.label == "Home" || e.label == "Explore" }
            assertEquals("both native tabs found: ${native.elements.map { it.first.label }}", 2, tabs.size)
            assertTrue("tabs are native only", tabs.all { it.second == NativeStatus.NATIVE_ONLY })
            assertTrue("selected tab", tabs.single { it.first.label == "Home" }.first.selected)
            assertTrue("the button is in both models", native.elements.any { (e, s) -> e.label.equals("click me", ignoreCase = true) && s == NativeStatus.MATCHED })
            // The full audit: largest text size, dark mode, Increase Contrast (iOS), landscape.
            val settingsService = dev.dockside.settings.DeviceSettingsService.getInstance(project)
            val before = runBlocking { settingsService.displaySnapshot() }
            val full = runBlocking { a11y.fullAudit { println("  … $it") } }
            assertNotNull("full audit", full)
            full!!
            val conditions = full.issues.filter { i -> listOf(A11yIssue.LARGEST_TEXT, A11yIssue.DARK_MODE, A11yIssue.INCREASED_CONTRAST, A11yIssue.LANDSCAPE).any { i.message.startsWith(it) } }
            println("Full audit: ${full.issues.size} issues, ${conditions.size} from the conditions")
            conditions.forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element}: ${it.message}") }
            full.issues.filter { it.rule == "moving-content" }.forEach { println("  Home moving: ${it.severity} ${it.component} · ${it.element} ${it.frame}: ${it.message}") }
            assertTrue("the app's text grows with the system text size", conditions.none { it.rule == "text-not-scaling" && "ignores the system text size" in it.message })
            assertEquals("device settings restored", before, runBlocking { settingsService.displaySnapshot() })
            waitUntil(5_000) { false }
            val frame = devices.session.value?.frames?.value
            assertTrue("back in portrait: ${frame?.image?.width}x${frame?.image?.height}", frame == null || frame.image.height > frame.image.width)

            // Screen reader rules, on the lab screen with known defects (src/app/a11y-lab.tsx, shown as a preview).
            val previews = dev.dockside.preview.PreviewService.getInstance(project)
            val labs = runBlocking { previews.list() }.filter { it.title == "AccessibilityLab" }
            assertEquals("both lab previews registered", 2, labs.size)
            try {
                assertEquals(dev.dockside.preview.PreviewResult.Shown, runBlocking { previews.show(labs[0]) })
                waitUntil(3_000) { false } // the status text changes after 1 s
                val lab = runBlocking { a11y.audit() }!!
                println("Lab: ${lab.issues.size} issues")
                lab.issues.forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element}: ${it.message}") }
                val rules = lab.issues.map { it.rule }.toSet()
                for (rule in listOf("touch-only", "gesture-only", "status-not-announced", "screen-title")) {
                    assertTrue("$rule reported on the lab screen", rule in rules)
                }
                // A button span: its own element for VoiceOver, part of the paragraph for TalkBack.
                if (lab.platform == DevicePlatform.ANDROID) {
                    assertTrue("inline link names the span", lab.issues.any { it.rule == "inline-link" && "terms of use" in it.message })
                } else {
                    assertTrue("button span reachable on iOS", "inline-link" !in rules)
                }
                assertTrue("status change names the texts", lab.issues.any { it.rule == "status-not-announced" && "Loaded 3 items" in it.message })
                assertTrue("icon button named by its icon", lab.focus.any { "Settings" in it.announcement })
                assertTrue("icon button has a name", lab.issues.none { it.rule == "missing-label" })
                assertTrue("no overlay yet", "overlay-not-modal" !in rules)
                // Forms.
                assertTrue("email field without purpose", lab.issues.any { it.rule == "input-purpose" && "email" in it.message })
                assertEquals("only the email field lacks a purpose", 1, lab.issues.count { it.rule == "input-purpose" })
                assertEquals("red border alone", 1, lab.issues.count { it.rule == "error-colour-only" })
                assertTrue("error text not announced", lab.issues.any { it.rule == "error-not-announced" && "Name is required" in it.message })
                // Media: the video has no subtitle track.
                assertEquals("video without captions, reported once", 1, lab.issues.count { it.rule == "video-captions" && it.severity == IssueSeverity.WARNING })

                // Motion: the pulsing banner never stops; the video loops too, but its controls can pause it.
                val watched = runBlocking { a11y.fullAudit { println("  … $it") } }!!
                val moving = watched.issues.filter { it.rule == "moving-content" }
                moving.forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element} ${it.frame}: ${it.message}") }
                assertEquals("two moving elements (the banner and the sliding bar, not the video)", 2, moving.size)
                val banner = moving.minBy { it.frame!!.y }.frame!!
                assertTrue("the banner is at the top left: $banner", banner.x < 0.2 && banner.y < 0.25 && banner.x + banner.width < 0.55)

                assertEquals(dev.dockside.preview.PreviewResult.Shown, runBlocking { previews.show(labs[1]) })
                waitUntil(2_000) { false }
                val covered = runBlocking { a11y.audit() }!!
                println("Covered: ${covered.issues.size} issues, ${covered.focus.size} stops: " + covered.focus.joinToString { it.announcement.take(25) })
                covered.issues.forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.message}") }
                assertTrue("overlay without focus containment reported", covered.issues.any { it.rule == "overlay-not-modal" })
            } finally {
                runBlocking { previews.close() }
            }

            // Every screen: the app's routes are opened and audited one by one.
            waitUntil(3_000) { false }
            val router = dev.dockside.router.RouterService.getInstance(project)
            val startRoute = router.current.value?.display
            val all = runBlocking { a11y.auditAllScreens { println("  … $it") } }
            assertNotNull("screens audited", all)
            all!!
            all.screens.forEach { println("Screen ${it.screen}: ${it.result?.let { r -> "${r.issues.size} issues, ${r.focus.size} stops" } ?: it.note}") }
            val audited = all.screens.filter { it.result != null }.map { it.screen }
            assertTrue("home and explore audited: $audited", "/" in audited && "/explore" in audited)
            assertTrue("issues carry their screen", all.issues.filter { it.file == null }.all { it.screen != null })
            assertTrue("explore has its own issues", all.issues.any { it.screen == "/explore" })
            val explore = all.screens.single { it.screen == "/explore" }.result!!
            assertTrue("explore's focus differs from home's: ${explore.focus.map { it.label }}", explore.focus.none { it.label == "click me" })
            waitUntil(4_000) { router.current.value?.display == startRoute }
            assertEquals("back on the starting screen", startRoute, router.current.value?.display)

            // The conformance report of every screen.
            assertTrue("screenshots kept", all.screens.filter { it.result != null }.all { it.result!!.screenshot != null })
            val html = ConformanceReport.html(all, "expo-app", devices.selected.value!!.name)
            val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir"), "accessibility-report-${devices.selected.value!!.platform.name.lowercase()}.html")
            out.parentFile.mkdirs()
            out.writeText(html)
            println("Report: ${out.path} (${html.length / 1024} KB)")
            assertTrue("both screens in the report", "<th>/</th>" in html && "<th>/explore</th>" in html)
            assertEquals("a screenshot per audited screen", 2, Regex("data:image/png;base64,").findAll(html).count())
            assertTrue("name, role, value failed", Regex("<td>4\\.1\\.2</td>.*?<td class=\"status failed\">", RegexOption.DOT_MATCHES_ALL).containsMatchIn(html) ||
                all.issues.none { it.severity == IssueSeverity.ERROR && it.reference.wcag == "4.1.2" })
        } finally {
            MetroService.getInstance(project).stop()
            settings.metroPort = 0
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
