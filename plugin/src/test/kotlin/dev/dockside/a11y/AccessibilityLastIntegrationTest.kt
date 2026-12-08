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
 * The checks of roadmap sections 9–11 on `examples/expo-app`'s lab screens (src/app/a11y-lab.tsx).
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1`; `DOCKSIDE_TEST_PLATFORM=android` for the emulator;
 * `DOCKSIDE_A11Y_ONLY=looks,sound,…` runs only those parts.
 */
class AccessibilityLastIntegrationTest : BasePlatformTestCase() {
    private val only = System.getenv("DOCKSIDE_A11Y_ONLY")?.split(',')?.map { it.trim() }?.toSet()
    private fun part(name: String) = only == null || name in only

    fun testLastChecksOnDevice() {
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
        val appRoot = File("../examples/expo-app").canonicalFile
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
                all.any { it.title == "SoundLab" }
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

            if (part("looks")) {
                show("LooksLab")
                val looks = runBlocking { a11y.audit() }!!
                val contrast = looks.issues.filter { it.rule == "low-contrast" }.print("Contrast")
                assertEquals("the caption over the light image, measured on the screen", 1, contrast.count { "Summer collection" in it.message && it.message.startsWith("Measured on the screen") })
                val nonText = looks.issues.filter { it.rule == "non-text-contrast" }.print("Non-text contrast")
                assertTrue("the pale icon", nonText.any { "icon's colour" in it.message })
                assertTrue("the checkbox outline", nonText.any { "checkbox's outline" in it.message })
                val down = looks.issues.filter { it.rule == "pointer-down" }.print("Touch down")
                assertEquals("Send now acts on touch down", 1, down.size)
                assertEquals("2.5.2", down.single().reference.wcag)
                // No false alarm on the dark text of the other lab screens.
                show("ControlsLab")
                val controls = runBlocking { a11y.audit() }!!.issues.filter { it.message.startsWith("Measured on the screen") }.print("Measured on ControlsLab")
                assertTrue("dark text on white passes", controls.isEmpty())
            }

            if (part("sound")) {
                show("SoundLab")
                waitUntil(2_000) { false }
                val sound = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "audio-autoplay" }.print("Sound")
                assertEquals("the player that starts by itself", 1, sound.size)
                assertEquals("1.4.2", sound.single().reference.wcag)
                // The lab screen's muted video is fine.
                show("AccessibilityLab")
                assertTrue("a muted video is fine", runBlocking { a11y.audit() }!!.issues.none { it.rule == "audio-autoplay" })
            }

            if (part("sensors")) {
                // Code that reacts to shaking the device (not imported by the app: only read).
                val file = File(appRoot, "src/components/shake-to-undo.ts")
                try {
                    file.writeText("import { Accelerometer } from 'expo-sensors';\n\nexport function onShake(undo: () => void) {\n  return Accelerometer.addListener(({ x }) => { if (Math.abs(x) > 2) undo(); });\n}\n")
                    show("ControlsLab")
                    val found = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "motion-actuation" }.print("Motion actuation")
                    assertEquals(1, found.size)
                    assertEquals("shake-to-undo.ts", found.single().file?.name)
                    assertEquals(1, found.single().line)
                    assertTrue("Accelerometer" in found.single().message)
                } finally {
                    file.delete()
                }
                assertTrue("gone with the file", runBlocking { a11y.audit() }!!.issues.none { it.rule == "motion-actuation" })
            }
            val deviceSettings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
            fun conditions(vararg steps: String): List<A11yIssue> {
                show("LayoutLab")
                val before = runBlocking { deviceSettings.displaySnapshot() }
                val full = runBlocking { a11y.fullAudit(steps = steps.toSet()) }!!
                assertEquals("settings put back", before, runBlocking { deviceSettings.displaySnapshot() })
                return full.issues
            }

            if (part("spacing")) {
                val found = conditions("spacing").filter { it.message.startsWith(A11yIssue.TEXT_SPACING) }.print("Text spacing")
                assertTrue("the delivery note is clipped", found.any { it.rule == "text-spacing" && "Free delivery" in it.message })
                assertTrue("1.4.12", found.all { it.reference.wcag == "1.4.12" })
                // Taken away again.
                assertTrue("no spacing left", runBlocking { bridge.evaluate("String(globalThis.__DOCKSIDE_TEXT_SPACING__)") }.toString().contains("false"))
            }

            if (part("display")) {
                val found = conditions("display").filter { it.message.startsWith(A11yIssue.DISPLAY_SIZE) }.print("Display size")
                if (platform == DevicePlatform.ANDROID) {
                    assertTrue("the third plan is cut off", found.any { "Yearly" in it.message })
                    assertTrue("reflow", found.all { it.reference.wcag == "1.4.10" })
                } else {
                    assertTrue("not run on iOS", found.isEmpty())
                }
            }

            if (part("rtl")) {
                val found = conditions("rtl").filter { it.message.startsWith(A11yIssue.RIGHT_TO_LEFT) }.print("Right to left")
                assertTrue("the bubble keeps its offset", found.any { it.rule == "rtl-not-mirrored" && "40%" in it.message })
                assertTrue("the arrow", found.any { it.rule == "rtl-icon" })
                assertTrue("no false alarm on the mirrored title: ${found.map { it.message }}", found.none { "\"Plans\"" in it.message })
                // Back to left to right.
                val direction = runBlocking { bridge.callAsync("setDirection", kotlinx.serialization.json.buildJsonObject { put("rtl", kotlinx.serialization.json.JsonPrimitive(false)) }) }
                println("Direction after: $direction")
                assertTrue("left to right again", direction.toString().contains("\"isRTL\":false"))
            }
            if (part("talkback") && platform == DevicePlatform.ANDROID) {
                show("OrderLab")
                val adb = devices.android.adbFor(devices.selected.value!!)!!
                val servicesBefore = runBlocking { adb.shell("settings", "get", "secure", "enabled_accessibility_services").stdout.trim() }
                val full = runBlocking { a11y.fullAudit(steps = setOf("talkback")) }!!
                println("TalkBack read: " + full.talkback?.joinToString(" › ") { "${it.label} (${it.className})" })
                full.issues.filter { it.message.startsWith(A11yIssue.TALKBACK) }.print("TalkBack")
                val labels = full.talkback.orEmpty().map { it.label }
                assertTrue("read the lab: $labels", labels.containsAll(listOf("Archive", "Delete", "Inbox")))
                assertTrue("the title after the buttons: $labels", labels.indexOf("Inbox") > labels.indexOf("Delete"))
                assertTrue("reported", full.issues.any { it.rule == "talkback-order" && "Inbox" in it.message })
                assertTrue("all controls reached", full.issues.none { it.rule == "talkback-unreached" })
                assertEquals("TalkBack put back", servicesBefore, runBlocking { adb.shell("settings", "get", "secure", "enabled_accessibility_services").stdout.trim() })
            }
            if (part("vision")) {
                // The device panel's screen, painting a frame streamed from the device.
                show("LooksLab")
                val frame = devices.session.value!!.frames.value!!
                val screen = dev.dockside.ui.DeviceScreen({}, {}, { _, _ -> })
                screen.setSize(400, 800)
                screen.frame = frame
                fun paint(mode: dev.dockside.ui.ColorVision.Mode): java.awt.image.BufferedImage {
                    screen.vision = mode
                    val out = java.awt.image.BufferedImage(400, 800, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    out.createGraphics().also { screen.paint(it) }.dispose()
                    return out
                }
                val rect = screen.imageRect()!!
                fun colourful(img: java.awt.image.BufferedImage) = (0 until 2000).count { i ->
                    val x = rect.x + 4 + (i * 37) % (rect.width - 8)
                    val y = rect.y + 4 + (i * 53) % (rect.height - 8)
                    val c = img.getRGB(x, y)
                    val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
                    maxOf(r, g, b) - minOf(r, g, b) > 40
                }
                val normal = colourful(paint(dev.dockside.ui.ColorVision.Mode.NORMAL))
                val grey = colourful(paint(dev.dockside.ui.ColorVision.Mode.ACHROMATOPSIA))
                println("Vision: colourful samples normal=$normal greyscale=$grey")
                assertTrue("the lab's blue button is in colour", normal > 20)
                assertEquals("no colour left in greyscale", 0, grey)
                val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir")).also { it.mkdirs() }
                for (mode in dev.dockside.ui.ColorVision.Mode.entries) {
                    javax.imageio.ImageIO.write(paint(mode), "png", File(out, "vision-${platform.name.lowercase()}-${mode.name.lowercase()}.png"))
                }
            }
            if (part("labels")) {
                // Icon buttons without names, named from the editor with "Fix all", then checked on the device.
                val labFile = File(appRoot, "src/app/a11y-lab.tsx")
                val original = labFile.readText()
                try {
                    show("IconsLab")
                    val before = runBlocking { a11y.audit() }!!.issues.filter { it.rule == "missing-label" && it.component == "IconsLab" }.print("Unnamed icons")
                    assertEquals("both icon buttons", 2, before.size)
                    com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, labFile.parent)
                    val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(labFile)!!
                    com.intellij.testFramework.PsiTestUtil.addContentRoot(myFixture.module, vf.parent)
                    myFixture.enableInspections(dev.dockside.a11y.editor.AccessibilityJsxInspection())
                    myFixture.openFileInEditor(vf)
                    myFixture.doHighlighting()
                    val at = myFixture.editor.document.text.let { it.indexOf("<Pressable", it.indexOf("export function IconsLab")) }
                    myFixture.editor.caretModel.moveToOffset(at + 1)
                    val fixAll = myFixture.availableIntentions.firstOrNull { it.text.startsWith("Fix all") && "accessibility" in it.text }
                        ?: error("no fix-all: ${myFixture.availableIntentions.map { it.text }}")
                    myFixture.launchAction(fixAll)
                    // "Fix all" can finish after it returns: wait for its edits in the document.
                    waitUntil(20_000) { myFixture.editor.document.text.let { "accessibilityLabel=\"Home\"" in it && "accessibilityLabel=\"Explore\"" in it } }
                    saveAll()
                    val edited = labFile.readText()
                    assertTrue("Home and Explore suggested", "accessibilityLabel=\"Home\"" in edited && "accessibilityLabel=\"Explore\"" in edited)
                    var left: List<A11yIssue> = before
                    waitUntil(30_000) {
                        left = runBlocking { a11y.audit() }?.issues.orEmpty().filter { it.rule == "missing-label" && it.component == "IconsLab" }
                        left.isEmpty()
                    }
                    assertTrue("named on the device: $left", left.isEmpty())
                    assertTrue("announced with the names", a11y.result.value!!.focus.map { it.announcement }.containsAll(listOf(
                        if (platform == DevicePlatform.ANDROID) "Home, Button" else "Home, button",
                        if (platform == DevicePlatform.ANDROID) "Explore, Button" else "Explore, button",
                    )))
                } finally {
                    restoreFile(labFile, original)
                }
            }
            if (part("cli")) {
                // The command-line audit, as a terminal running `webstorm dockside-a11y …` reaches a running IDE.
                val starter = com.intellij.openapi.application.ApplicationStarter.findStarter("dockside-a11y") ?: error("dockside-a11y is not registered")
                val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir"), "cli-${platform.name.lowercase()}")
                out.deleteRecursively()
                val result = runBlocking {
                    starter.processExternalCommandLine(
                        listOf("dockside-a11y", project.basePath!!, "--platform", platform.name.lowercase(), "--preview", "LooksLab", "--metro-port", "8092", "--out", out.path),
                        null,
                    )
                }
                println("CLI exit ${result.exitCode}:\n${result.message}")
                assertEquals("errors on LooksLab fail the run", 1, result.exitCode)
                for (name in listOf("accessibility.json", "accessibility.xml", "accessibility.html")) assertTrue(name, File(out, name).isFile)
                assertTrue("the measured contrast issue", "Summer collection" in File(out, "accessibility.json").readText())
                val wrong = runBlocking { starter.processExternalCommandLine(listOf("dockside-a11y", project.basePath!!, "--scope", "everything"), null) }
                assertEquals(2, wrong.exitCode)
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
