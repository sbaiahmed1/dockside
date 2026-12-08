package dev.dockside.a11y

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
import dev.dockside.preview.PreviewResult
import dev.dockside.preview.PreviewService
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
 * The checks of roadmap sections 6–8 on `examples/expo-app`'s lab screens (src/app/a11y-lab.tsx).
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1`; `DOCKSIDE_TEST_PLATFORM=android` for the emulator;
 * `DOCKSIDE_A11Y_ONLY=motion,keyboard,…` runs only those parts.
 */
class AccessibilityMoreIntegrationTest : BasePlatformTestCase() {
    private val only = System.getenv("DOCKSIDE_A11Y_ONLY")?.split(',')?.map { it.trim() }?.toSet()
    private fun part(name: String) = only == null || name in only

    fun testMoreChecksOnDevice() {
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
        val previews = PreviewService.getInstance(project)
        try {
            // The state can still say Launched from an earlier test: wait for this run to finish.
            val run = runner.run()
            waitUntil(45 * 60_000L) { run.isCompleted }
            assertTrue("run: ${runner.state.value}", runner.state.value is RunState.Launched)
            waitUntil(120_000) { bridge.state.value is BridgeState.Connected && runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            waitUntil(4_000) { false }
            // The app registers its previews as its modules load: wait for the lab's.
            var all = runBlocking { previews.list() }
            waitUntil(60_000) {
                all = runBlocking { previews.list() }
                all.count { it.title == "ConsistencyLab" } == 2
            }
            fun show(title: String, index: Int = 0) {
                val p = all.filter { it.title == title }.getOrNull(index) ?: error("preview $title #$index not found: ${all.map { it.title }}")
                assertEquals(PreviewResult.Shown, runBlocking { previews.show(p) })
                waitUntil(3_000) { false }
            }
            fun List<A11yIssue>.print(label: String) = also {
                println("$label: $size issues")
                forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element} ${it.frame}: ${it.message}") }
            }

            if (part("motion")) {
                // The pulsing banner and the sliding bar keep moving; only the bar stops with Reduce Motion.
                show("AccessibilityLab")
                val (moving, regions) = runBlocking { a11y.watchScreen(platform) }!!
                moving.print("Moving")
                assertEquals("banner and bar keep moving", 2, moving.count { it.rule == "moving-content" })
                assertTrue("nothing flashes on the lab", moving.none { it.rule == "flashing" })
                assertTrue(regions.isNotEmpty())
                val snapshot = runBlocking { dev.dockside.settings.DeviceSettingsService.getInstance(project).displaySnapshot() }
                val reduced = runBlocking { a11y.reduceMotionIssues(platform) }.print("Reduce Motion")
                assertEquals("only the banner ignores Reduce Motion", 1, reduced.size)
                val banner = reduced.single().frame!!
                assertTrue("the banner is at the top left: $banner", banner.x < 0.2 && banner.y < 0.25 && banner.x + banner.width < 0.55)
                assertEquals("settings put back", snapshot, runBlocking { dev.dockside.settings.DeviceSettingsService.getInstance(project).displaySnapshot() })

                show("FlashingLab")
                val flashing = runBlocking { a11y.watchScreen(platform) }!!.first.print("Flashing")
                val flash = flashing.filter { it.rule == "flashing" }
                assertEquals("the block flashes", 1, flash.size)
                assertEquals(IssueSeverity.ERROR, flash.single().severity)
                assertTrue("names the block: ${flash.single().element}", flash.single().frame!!.width in 0.3..0.7)
            }
            if (part("keyboard")) {
                show("ControlsLab")
                val lab = runBlocking { a11y.audit() }!!
                val unreachable = lab.issues.filter { it.rule == "keyboard-unreachable" }.print("Keyboard")
                if (platform == DevicePlatform.ANDROID) {
                    assertEquals("the focusable={false} button, reported once", 1, unreachable.size)
                    assertTrue("points at the code", unreachable.single().owners.isNotEmpty())
                    assertTrue("native tree read", lab.native != null)
                    println("Native focusable: " + lab.native!!.elements.filter { it.first.interactive }.joinToString { "${it.first.label}=${it.first.focusable}" })
                } else {
                    assertTrue("iOS ignores focusable", unreachable.isEmpty())
                }
            }
            if (part("adjustable")) {
                show("ControlsLab")
                val controls = runBlocking { a11y.audit() }!!
                val sliders = controls.issues.filter { it.rule == "adjustable-no-actions" || (it.rule == "missing-state" && "Adjustable" in it.message) }.print("Sliders")
                assertEquals("the Volume slider: no actions, no value", listOf("adjustable-no-actions", "missing-state"), sliders.map { it.rule }.sorted())
                assertTrue("the Speed slider is announced with its value: ${controls.focus.map { it.announcement }}", controls.focus.any { "Speed" in it.announcement && "3" in it.announcement })
            }

            if (part("links")) {
                show("ControlsLab")
                val links = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "link-colour-only" }.print("Links")
                assertEquals("only the link without underline", 1, links.size)
                assertTrue(links.single().message.startsWith("\"help centre\""))
            }

            if (part("consistency")) {
                show("ConsistencyLab", 0)
                val feed = runBlocking { a11y.audit() }!!
                show("ConsistencyLab", 1)
                val article = runBlocking { a11y.audit() }!!
                val combined = a11y.combine(listOf(ScreenAudit("Feed", feed), ScreenAudit("Article", article)))!!
                val found = combined.issues.filter { it.rule == "inconsistent-identification" }.print("Consistency")
                assertEquals("both on the second screen", listOf("Article", "Article"), found.map { it.screen })
                assertTrue("Search: link vs button", found.any { it.severity == IssueSeverity.WARNING && "\"Search\"" in it.message })
                assertTrue("ShareButton: Send vs Share", found.any { it.severity == IssueSeverity.INFO && it.message.startsWith("ShareButton is named \"Send\"") })
            }

            if (part("toast")) {
                show("ToastLab") // 3 s: the toast comes at 0.5 s and goes at 2.5 s
                waitUntil(1_000) { false }
                val toasts = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "message-too-fast" }.print("Toasts")
                assertEquals("the toast", 1, toasts.count { "Message sent" in it.message })
                assertTrue("points at the lab: ${toasts.map { it.component }}", toasts.any { it.component == "ToastLab" })
            }

            if (part("editor")) {
                // The audit's issues on the code, fixed from the editor, and gone from the device.
                val labFile = File("../examples/expo-app/src/app/a11y-lab.tsx").canonicalFile
                val original = labFile.readText()
                try {
                    show("ControlsLab")
                    runBlocking { a11y.audit() }
                    // Located after this audit (earlier parts leave locations of other previews).
                    waitUntil(30_000) { a11y.locations.value.any { it.first.rule == "adjustable-no-actions" && it.second.file == labFile.path } }
                    val located = a11y.locations.value.filter { it.second.file == labFile.path }
                    located.forEach { (i, l) -> println("  located ${i.rule} at ${l.line}") }
                    assertTrue("the slider issue points at a11y-lab.tsx", located.any { it.first.rule == "adjustable-no-actions" })
                    com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, labFile.parent)
                    val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(labFile)!!
                    // Inside the project, as in the developer's IDE (the daemon skips files outside it).
                    com.intellij.testFramework.PsiTestUtil.addContentRoot(myFixture.module, vf.parent)
                    myFixture.enableInspections(dev.dockside.a11y.editor.AccessibilityJsxInspection())
                    myFixture.openFileInEditor(vf)
                    val highlights = myFixture.doHighlighting().mapNotNull { it.description }.filter { "WCAG" in it }
                    highlights.forEach { println("  editor: ${it.take(140)}") }
                    assertTrue("audit annotation (missing value) on the slider", highlights.any { it.startsWith("Accessibility: State not announced") || it.startsWith("Accessibility: Slider") })
                    assertEquals("the slider's actions reported once (as you type)", 1, highlights.count { "increment and decrement" in it })
                    assertTrue("as-you-type check on the Skip intro button", highlights.any { it.startsWith("focusable={false}") })
                    val fix = myFixture.getAllQuickFixes().firstOrNull { it.text == "Add increment and decrement actions" } ?: error("fixes: ${myFixture.getAllQuickFixes().map { it.text }}")
                    myFixture.launchAction(fix)
                    saveAll()
                    assertTrue("the file was edited", "accessibilityActions={[{ name: 'increment' }" in labFile.readText())
                    // Fast Refresh, then the device: the Volume slider has its actions.
                    var after: List<A11yIssue> = emptyList()
                    waitUntil(30_000) {
                        after = runBlocking { a11y.audit() }?.issues.orEmpty().filter { it.rule == "adjustable-no-actions" }
                        after.isEmpty()
                    }
                    assertTrue("fixed on the device: $after", after.isEmpty())
                } finally {
                    restoreFile(labFile, original)
                }
            }

            if (part("baseline")) {
                // The test framework can hand over the previous test's light project: allow its folder.
                project.basePath?.let { com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, it) }
                val labFile = File("../examples/expo-app/src/app/a11y-lab.tsx").canonicalFile
                val original = labFile.readText()
                try {
                    show("ControlsLab")
                    val before = runBlocking { a11y.audit() }!!
                    println("Baseline screen: ${before.screenName}")
                    val saved = a11y.saveBaseline()!!
                    assertTrue("saved in the project", saved.isFile && saved.path.endsWith(".dockside/accessibility-baseline.json"))
                    // Fix the Volume slider; make the privacy policy link colour-only (a new issue).
                    val edited = original
                        .replace("<View accessible accessibilityRole=\"adjustable\" accessibilityLabel=\"Volume\"",
                            "<View accessible accessibilityRole=\"adjustable\" accessibilityLabel=\"Volume\" accessibilityValue={{ min: 0, max: 10, now: 4 }} accessibilityActions={[{ name: 'increment' }, { name: 'decrement' }]} onAccessibilityAction={() => {}}")
                        .replace("style={{ color: '#0645ad', textDecorationLine: 'underline' }}", "style={{ color: '#0645ad' }}")
                    assertTrue("lab edited", edited != original)
                    labFile.writeText(edited)
                    var comparison: Baseline.Comparison? = null
                    waitUntil(30_000) {
                        runBlocking { a11y.audit() }
                        comparison = a11y.comparison.value
                        comparison?.fixed?.any { it.rule == "adjustable-no-actions" } == true
                    }
                    val c = comparison!!
                    println("New: " + c.new.map { "${it.rule} ${it.message.take(40)}" })
                    println("Fixed: " + c.fixed.map { it.rule })
                    println("Open: " + c.open.map { it.rule })
                    assertTrue("the slider's issues are fixed", c.fixed.map { it.rule }.containsAll(listOf("adjustable-no-actions", "missing-state")))
                    assertEquals("the new link issue only", listOf("link-colour-only"), c.new.map { it.rule })
                    assertTrue("privacy policy", "privacy policy" in c.new.single().message)
                    assertTrue("help centre still open", c.open.any { it.rule == "link-colour-only" && "help centre" in it.message })
                    // CI output: only the new error fails.
                    val result = a11y.result.value!!
                    val now = Baseline.compare(a11y.baseline.value!!, result)!!
                    val junit = Exports.junit(result, now, "expo-app")
                    val json = Exports.json(result, now, "expo-app", devices.selected.value!!.name)
                    val failing = Regex("<testcase classname=\"[^\"]*\" name=\"([^\"]*)\">\\s*<failure").findAll(junit).map { it.groupValues[1] }.toList()
                    assertEquals("JUnit fails 1.4.1 only: $failing", listOf("WCAG 1.4.1 Use of colour (EN 11.1.4.1)"), failing)
                    assertTrue("JSON marks it new", "\"baseline\": \"new\"" in json)
                    val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir"))
                    out.mkdirs()
                    val tag = platform.name.lowercase()
                    File(out, "accessibility-$tag.json").writeText(json)
                    File(out, "accessibility-$tag.xml").writeText(junit)
                    File(out, "accessibility-baseline-$tag.html").writeText(ConformanceReport.html(result, "expo-app", devices.selected.value!!.name, comparison = now))
                    println("Exports in ${out.path}")
                } finally {
                    restoreFile(labFile, original)
                }
            }

            if (part("focus")) {
                // The sheet opens 0.8 s after its screen; the first one leaves focus behind it.
                show("SheetLab", 0)
                val left = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "focus-not-moved" }.print("Sheet without focus")
                println("Panels: " + runBlocking { bridge.evaluate("JSON.stringify(globalThis.__DOCKSIDE_A11Y_RECORDS__.panels())") })
                assertEquals("the sheet is reported", 1, left.size)
                assertTrue("at the bottom: ${left.single().frame}", left.single().frame!!.y > 0.5)
                show("SheetLab", 1)
                val moved = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "focus-not-moved" }.print("Sheet with focus")
                assertTrue("focus moved into it: no issue", moved.isEmpty())
            }
            if (part("home")) {
                // The app's own screens: no false alarms on ordinary Pressables, buttons and tabs.
                runBlocking { previews.close() }
                dev.dockside.router.RouterService.getInstance(project).open("/")
                waitUntil(3_000) { false }
                val home = runBlocking { a11y.audit() }!!
                val noisy = home.issues.filter { it.rule in setOf("keyboard-unreachable", "focus-not-moved", "adjustable-no-actions", "link-colour-only", "message-too-fast") }
                assertEquals("home: ${noisy.map { it.rule + ": " + it.message }}", 0, noisy.size)
            }
        } finally {
            runCatching { runBlocking { previews.close() } }
            MetroService.getInstance(project).stop()
            settings.metroPort = 0
        }
    }

    private fun saveAll() = com.intellij.openapi.application.WriteAction.run<RuntimeException> {
        com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveAllDocuments()
    }

    /**
     * Puts [file] back to [original], on disk and in its editor document: a document left with the
     * test's edits would be saved over the file later (by another test).
     */
    private fun restoreFile(file: File, original: String) {
        val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
        val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        val document = vf?.let { documents.getCachedDocument(it) }
        if (document != null && document.text != original) {
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { document.setText(original) }
            com.intellij.openapi.application.WriteAction.run<RuntimeException> { documents.saveDocument(document) }
        }
        file.writeText(original)
        vf?.refresh(false, false)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
