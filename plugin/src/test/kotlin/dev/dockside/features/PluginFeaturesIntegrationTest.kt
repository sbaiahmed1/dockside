package dev.dockside.features

import dev.dockside.a11y.A11yIssue
import dev.dockside.a11y.AccessibilityService

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.dockside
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * The features of docs/plugin-roadmap.md on `examples/expo-app`'s lab screens (src/app/dev-lab.tsx).
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1`; `DOCKSIDE_TEST_PLATFORM=android` for the emulator;
 * `DOCKSIDE_A11Y_ONLY=perf,…` runs only those parts.
 */
class PluginFeaturesIntegrationTest : BasePlatformTestCase() {
    private val only = System.getenv("DOCKSIDE_A11Y_ONLY")?.split(',')?.map { it.trim() }?.toSet()
    private fun part(name: String) = only == null || name in only

    fun testFeaturesOnDevice() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val settings = DocksideSettings.getInstance(project).state
        settings.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        settings.metroPort = 8092
        // The phone path (adb screencap and input) on the emulator: DOCKSIDE_A11Y_ONLY=adbphone.
        if (only == setOf("adbphone")) System.setProperty("dockside.forceAdbSession", "true")
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        println("Devices: " + devices.devices.value.map { "${it.id.take(14)} ${it.osVersion} running=${it.running}" })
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
                all.any { it.title == "PerfLab" }
            }
            fun show(title: String, index: Int = 0) {
                var p = all.filter { it.title == title }.getOrNull(index)
                var shown = p?.let { runBlocking { previews.show(it) } }
                if (shown != PreviewResult.Shown) {
                    // The file was reloaded (Fast Refresh): its previews have new ids.
                    waitUntil(3_000) { false }
                    all = runBlocking { previews.list() }
                    p = all.filter { it.title == title }.getOrNull(index) ?: error("preview $title #$index not found: ${all.map { it.title }}")
                    shown = runBlocking { previews.show(p) }
                }
                assertEquals(PreviewResult.Shown, shown)
                waitUntil(3_000) { false }
            }
            fun List<A11yIssue>.print(label: String) = also {
                println("$label: $size issues")
                forEach { println("  ${it.severity} ${it.rule} [${it.reference.short}] ${it.component} · ${it.element} ${it.frame}: ${it.message}") }
            }

            if (part("perf")) {
                val perf = dev.dockside.perf.PerformanceService.getInstance(project)
                perf.clear()
                perf.start()
                show("PerfLab")
                waitUntil(10_000) { false }
                perf.stop()
                val points = perf.points.value
                println("Perf points: ${points.size}; JS fps ${points.mapNotNull { it.jsFps }}")
                println("Perf native: cpu ${points.mapNotNull { it.cpu }.map { it.toInt() }} memory ${points.mapNotNull { it.memoryMb }.map { it.toInt() }} ui ${points.mapNotNull { it.uiFps }.map { it.toInt() }} jank ${points.mapNotNull { it.jank }}")
                perf.slow.value.forEach { c -> println("Perf slow: ${c.ms} ms ${c.components.map { "${it.name} ${it.ms}" }}") }
                assertTrue("JS samples", points.count { it.jsFps != null } >= 10)
                assertTrue("frames dropped while SlowList renders", points.mapNotNull { it.jsFps }.min() < 55)
                assertTrue("a stall of SlowList's length", points.mapNotNull { it.longestFrameMs }.max() >= 100)
                assertTrue("the JS thread busy at times", points.mapNotNull { it.jsLoad }.max() > 0.1)
                assertTrue("heap measured", points.any { (it.heapMb ?: 0.0) > 1 })
                assertTrue("process CPU and memory", points.any { it.cpu != null } && points.any { (it.memoryMb ?: 0.0) > 20 })
                if (platform == DevicePlatform.ANDROID) assertTrue("UI frames (gfxinfo)", points.any { it.uiFps != null })
                val slow = perf.slow.value
                assertTrue("slow commits name SlowList", slow.any { c -> c.ms >= 100 && c.components.firstOrNull()?.name == "SlowList" })
            }
            if (part("profile")) {
                val perf = dev.dockside.perf.PerformanceService.getInstance(project)
                show("ProfileLab")
                assertTrue("profiling started", runBlocking { perf.startProfile() })
                waitUntil(5_000) { false }
                val profile = runBlocking { perf.stopProfile() }!!
                println("Profile: ${profile.commits} commits in ${profile.seconds} s")
                profile.components.forEach { c -> println("Profile: ${c.name} ${c.renders}× ${c.totalMs} ms ${c.reasons}") }
                fun named(n: String) = profile.components.firstOrNull { it.name == n }
                assertTrue("Counter renders for its count", named("Counter")!!.reasons.keys.contains("props: count"))
                assertTrue("Label for a new style object with the same values", named("Label")!!.reasons.keys.any { "style (new object, same value)" in it })
                assertTrue("Clock for its own state hook", named("Clock")!!.reasons.keys.any { it.startsWith("hook") })
                assertTrue("ProfileLab for its state", named("ProfileLab")!!.reasons.keys.any { it.startsWith("hook") })
                assertNull("the memoized Footer did not render again", named("Footer"))
                assertTrue("linked to the code", named("Counter")!!.site != null)
            }
            if (part("leaks")) {
                val perf = dev.dockside.perf.PerformanceService.getInstance(project)
                show("PerfLab")
                assertTrue("baseline", runBlocking { perf.heapBaseline() })
                repeat(3) {
                    show("LeakLab")
                    show("ProfileLab")
                }
                val growth = runBlocking { perf.heapCompare() }!!
                growth.take(10).forEach { println("Heap: ${it.group} +${it.count} ${it.bytes / 1024} KB held by ${it.path?.joinToString(" → ")}") }
                println("Heap: snapshot ${perf.lastHeapSummary}")
                val leaked = growth.firstOrNull { it.group == "LeakedItem" } ?: error("no LeakedItem growth: ${growth.map { it.group }}")
                assertEquals("three mounts of 500 items, all kept", 1500, leaked.count)
                println("Heap: kept by ${leaked.site}")
                assertTrue("held through an array of functions: ${leaked.path}", leaked.path!!.count { it.startsWith("JSArray") } >= 2)
                val pushLine = File(appRoot, "src/app/dev-lab.tsx").readLines().indexOfFirst { "leakedListeners.push" in it } + 1
                assertTrue("points at the listener in dev-lab.tsx:$pushLine: ${leaked.site}", leaked.site.let { it != null && it.file?.endsWith("dev-lab.tsx") == true && it.line == pushLine })
            }
            if (part("bundle")) {
                val bundle = dev.dockside.bundle.BundleService.getInstance(project)
                val analysis = runBlocking { bundle.analyze() } ?: error("no analysis: ${bundle.status.value}")
                println("Bundle: ${analysis.url}")
                println("Bundle: ${analysis.totalBytes / 1024} KB, unmapped ${analysis.unmappedBytes / 1024} KB, ${analysis.packages.size} packages")
                analysis.packages.take(8).forEach { println("Bundle: ${it.name} ${it.bytes / 1024} KB ${it.files.size} files ${it.advice ?: ""} ${if (it.copies > 1) "copies=${it.copies}" else ""}") }
                assertTrue("for this platform", "platform=${platform.name.lowercase()}" in analysis.url && "dev=false" in analysis.url)
                assertTrue("a real bundle", analysis.totalBytes > 500_000)
                assertTrue("mostly mapped", analysis.unmappedBytes < analysis.totalBytes / 5)
                val names = analysis.packages.map { it.name }
                assertTrue("react-native and expo-router: $names", "react-native" in names && "expo-router" in names)
                assertTrue("the app's own files, with dev-lab.tsx", analysis.packages.first { it.name == "(app)" }.files.any { it.path.endsWith("dev-lab.tsx") })
            }
            if (part("startup")) {
                val startup = dev.dockside.perf.StartupService.getInstance(project)
                repeat(2) { attempt ->
                    val before = startup.runs.value.size
                    assertTrue("relaunched", runBlocking { runner.relaunch() })
                    waitUntil(120_000) { startup.runs.value.size > before }
                    val run = startup.runs.value.last()
                    println("Startup ${attempt + 1}: total ${run.totalMs} ms = native ${run.nativeMs} + bundle ${run.bundleMs} + screen ${run.screenMs} on ${run.device}")
                    assertTrue("measured: $run", startup.runs.value.size > before)
                    assertTrue("every stage: $run", run.nativeMs != null && run.bundleMs != null && run.screenMs != null)
                    assertTrue("plausible: $run", run.totalMs!! in 100..60_000)
                }
                val last = startup.runs.value.last()
                val ratio = dev.dockside.perf.StartupService.comparedWithBefore(last, startup.runs.value)
                println("Startup: compared with before ${ratio}")
                assertTrue("compared with the earlier launch", ratio != null)
            }
            if (part("storage")) {
                val storage = dev.dockside.storage.StorageService.getInstance(project)
                show("StorageLab")
                waitUntil(3_000) { false }
                val contents = runBlocking { storage.list() }!!
                contents.stores.forEach { s -> println("Storage: ${s.label}: ${s.entries.joinToString { "${it.key}=${it.value}(${it.type ?: ""})" }}") }
                println("Storage: databases ${contents.databases}")
                fun store(label: String) = contents.stores.first { it.label.startsWith(label) }
                assertEquals("{\"name\":\"Ada\",\"plan\":\"pro\"}", store("Async Storage").entries.first { it.key == "user" }.value)
                val mmkv = store("MMKV · mmkv.default").entries.associate { it.key to it.value }
                assertEquals(mapOf("launches" to "3", "locale" to "en-GB", "onboarded" to "true"), mmkv.filterKeys { it in setOf("launches", "locale", "onboarded") })
                assertEquals("[1,2,3]", store("MMKV · cache").entries.first { it.key == "feed" }.value)
                assertEquals("secret-123", store("SecureStore").entries.first { it.key == "token" }.value)
                assertTrue("lab.db listed", "lab.db" in contents.databases)
                // Edit from the IDE, read back.
                assertTrue(runBlocking { storage.set(store("Async Storage"), "theme", "dark") })
                assertTrue(runBlocking { storage.set(store("MMKV · mmkv.default"), "launches", "4") })
                assertTrue(runBlocking { storage.set(store("SecureStore"), "token", null) })
                val after = runBlocking { storage.list() }!!
                fun afterStore(label: String) = after.stores.first { it.label.startsWith(label) }
                assertEquals("dark", afterStore("Async Storage").entries.first { it.key == "theme" }.value)
                assertEquals("4" to "number", afterStore("MMKV · mmkv.default").entries.first { it.key == "launches" }.let { it.value to it.type })
                assertEquals(null, afterStore("SecureStore").entries.first { it.key == "token" }.value)
                val notes = runBlocking { storage.query("lab.db", "SELECT text FROM notes ORDER BY id") }
                assertEquals(listOf(listOf("Buy milk"), listOf("Call Ada")), notes.rows)
                assertEquals(1, runBlocking { storage.query("lab.db", "UPDATE notes SET text = 'Buy oat milk' WHERE id = 1") }.changes)
                assertEquals("Buy oat milk", runBlocking { storage.query("lab.db", "SELECT text FROM notes WHERE id = 1") }.rows.single().single())
                // The Storage tab as people see it (build/device-test/storage-*.png): a redux-persist value
                // (JSON inside JSON strings) and a table with a JSON column.
                val persisted = """{"auth":"{\"token\":\"abc\",\"user\":{\"id\":1,\"name\":\"Ada\"}}","settings":"{\"theme\":\"dark\",\"locale\":\"fr\"}","_persist":"{\"version\":-1,\"rehydrated\":true}"}"""
                assertTrue(runBlocking { storage.set(afterStore("Async Storage"), "persist:root", persisted) })
                runBlocking {
                    storage.query("lab.db", "CREATE TABLE IF NOT EXISTS dockside_profiles (id INTEGER PRIMARY KEY, name TEXT, prefs TEXT, score REAL, archived INTEGER)")
                    storage.query("lab.db", "INSERT INTO dockside_profiles (name, prefs, score, archived) VALUES ('Ada', '{\"theme\":\"dark\",\"tags\":[\"vip\",\"skin\"]}', 9.5, 0), ('Grace', NULL, 7, 1)")
                }
                try {
                    val panel = dev.dockside.ui.StoragePanel(project, testRootDisposable)
                    val frame = javax.swing.JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(1000, 560); addNotify() }
                    panel.refresh()
                    waitUntil(4_000) { false }
                    val out = File("build/device-test").apply { mkdirs() }
                    fun render(name: String) {
                        waitUntil(1_500) { false }
                        frame.validate()
                        val image = java.awt.image.BufferedImage(panel.width, panel.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                        image.createGraphics().also { panel.paint(it); it.dispose() }
                        javax.imageio.ImageIO.write(image, "png", File(out, "storage-$name.png"))
                    }
                    panel.showForTest("Async Storage"); render("none")
                    panel.showForTest("Async Storage", key = "persist:root"); render("persist")
                    panel.showForTest("MMKV · cache", key = "feed"); render("mmkv")
                    panel.showForTest("SQLite", sqlText = "SELECT * FROM dockside_profiles")
                    waitUntil(2_000) { false }
                    panel.showForTest("SQLite", row = 0); render("db")
                    frame.dispose()
                } finally {
                    runBlocking {
                        storage.set(afterStore("Async Storage"), "persist:root", null)
                        storage.query("lab.db", "DROP TABLE IF EXISTS dockside_profiles")
                    }
                }
            }
            if (part("state")) {
                val state = dev.dockside.state.StateService.getInstance(project)
                fun sources() = runBlocking { state.list() }!!
                fun check(withJump: Boolean) {
                    sources() // the stores are followed from here on
                    show("StateLab")
                    waitUntil(3_000) { false }
                    val found = sources()
                    found.forEach { s -> println("State: ${s.kind} ${s.name} jump=${s.canJump} history=${s.history.map { it.label }} state=${s.state.replace("\n", "").take(120)}") }
                    val cart = found.first { it.kind == "zustand" && it.name == "useCartStore" }
                    val redux = found.first { it.kind == "redux" }
                    val theme = found.first { it.kind == "jotai" && it.name == "themeAtom" }
                    val query = found.first { it.kind == "react-query" }
                    assertTrue("Zustand changes recorded", cart.history.count { it.label == "setState" } >= 1)
                    assertTrue("the profile query", "\"profile\"" in query.state && "Ada" in query.state)
                    fun first(s: dev.dockside.state.StateService.Source) = runBlocking { state.stateAt(s, s.history.first()) }!!
                    // Back to the first state recorded.
                    val cartFirst = first(cart)
                    assertTrue(runBlocking { state.jump(cart, cart.history.first()) })
                    assertEquals(cartFirst, sources().first { it.id == cart.id }.state)
                    val themeFirst = first(theme)
                    assertTrue(runBlocking { state.jump(theme, theme.history.first()) })
                    assertEquals(themeFirst, sources().first { it.id == theme.id }.state)
                    val setState = cart.history.first { it.label == "setState" }
                    println("State: cart change ${setState.changes.map { "${it.pathText} ${it.kind}" }} of ${setState.changeCount}")
                    assertTrue("what setState changed", setState.changeCount > 0 && setState.changes.isNotEmpty())
                    if (withJump) {
                        assertTrue("Redux made through Dockside's hook", redux.canJump)
                        val increment = redux.history.firstOrNull { it.label == "counter/increment" }
                        assertNotNull("Redux actions recorded", increment)
                        println("State: counter/increment changed ${increment!!.changes.map { "${it.pathText}: ${it.before} → ${it.after}" }}")
                        assertTrue("the counter changed", increment.changes.any { it.kind == "changed" })
                        val reduxFirst = first(redux)
                        assertTrue(runBlocking { state.jump(redux, redux.history.first()) })
                        assertEquals(reduxFirst, sources().first { it.id == redux.id }.state)
                    }
                }
                check(withJump = false)
                // After a reload the runtime is there before the app's code: Redux stores can travel in time.
                runner.reload()
                waitUntil(15_000) { false }
                waitUntil(60_000) { runCatching { runBlocking { previews.list() } }.getOrNull()?.any { it.title == "StateLab" } == true }
                all = runBlocking { previews.list() }
                check(withJump = true)
                // The State tab as people see it, for a look (build/device-test/state-*.png).
                val panel = dev.dockside.ui.StatePanel(project, testRootDisposable)
                // In a window that is never shown: painted as on screen (fonts, renderers).
                val frame = javax.swing.JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(900, 560); addNotify() }
                panel.refresh()
                waitUntil(10_000) { false }
                val out = File("build/device-test").apply { mkdirs() }
                for ((name, args) in listOf(
                    "diff" to Triple("redux", "counter/increment", 0),
                    "action" to Triple("redux", "counter/increment", 1),
                    "state" to Triple("react-query", null, 2),
                    "zustand" to Triple("zustand", "setState", 2),
                )) {
                    panel.showForTest(args.first, args.second, args.third)
                    waitUntil(2_000) { false }
                    frame.validate()
                    val image = java.awt.image.BufferedImage(panel.width, panel.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    image.createGraphics().also { panel.paint(it); it.dispose() }
                    javax.imageio.ImageIO.write(image, "png", File(out, "state-$name.png"))
                }
                frame.dispose()
            }
            if (part("arch")) {
                val info = runBlocking { bridge.call("archInfo") } as kotlinx.serialization.json.JsonObject
                println("Arch: running $info")
                for (key in listOf("fabric", "turboModules", "bridgeless")) assertEquals(key, "true", (info[key] as JsonPrimitive).content)
                assertEquals("0.88.1", (info["reactNative"] as JsonPrimitive).content)
                val config = dev.dockside.health.NewArchitecture.config(appRoot)
                val libs = dev.dockside.health.NewArchitecture.libraries(appRoot)
                val legacy = dev.dockside.health.NewArchitecture.legacyUses(appRoot)
                println("Arch: config $config; ${libs.size} libraries ${libs.groupBy { it.support }.mapValues { it.value.size }}; legacy ${legacy.map { "${it.file.name}:${it.line} ${it.api}" }}")
                assertTrue(config.alwaysOn)
                assertTrue("every library supports it", libs.all { it.support.ok })
                assertTrue(libs.any { it.name == "react-native-mmkv" && it.support == dev.dockside.health.NewArchitecture.Support.NITRO })
            }
            if (part("crash")) {
                val crashes = dev.dockside.crash.CrashService.getInstance(project)
                runBlocking { crashes.refresh() }
                val before = crashes.crashes.value.map { it.id }.toSet()
                val started = System.currentTimeMillis()
                val identity = runner.identity!!
                val device = devices.selected.value!!
                if (platform == DevicePlatform.IOS) {
                    val list = com.intellij.execution.util.ExecUtil.execAndGetOutput(com.intellij.execution.configurations.GeneralCommandLine("xcrun", "simctl", "spawn", device.id, "launchctl", "list")).stdout
                    val pid = list.lines().first { "UIKitApplication:${identity.iosBundleId}[" in it }.trim().split(Regex("\\s+")).first()
                    println("Crash: sending SIGSEGV to $pid")
                    // Simulator apps are Mac processes.
                    com.intellij.execution.util.ExecUtil.execAndGetOutput(com.intellij.execution.configurations.GeneralCommandLine("kill", "-SEGV", pid))
                } else {
                    runBlocking { devices.android.adbFor(device)!!.shell("am", "crash", identity.androidPackage!!) }
                }
                var found: dev.dockside.crash.CrashService.Crash? = null
                waitUntil(40_000) {
                    found = runBlocking { crashes.refresh(); crashes.crashes.value }.firstOrNull { it.id !in before && it.time.toInstant().toEpochMilli() >= started - 2000 }
                    found != null
                }
                println("Crash: found ${found?.title} · ${found?.reason} · ${found?.frames?.take(3)?.map { it.text }}")
                assertNotNull("the crash is listed", found)
                if (platform == DevicePlatform.IOS) {
                    assertEquals("SIGSEGV", found!!.title)
                    assertTrue(found!!.reason.orEmpty().contains("sent by"))
                } else {
                    assertTrue(found!!.title.contains("RemoteServiceException"))
                    assertEquals("shell-induced crash", found!!.reason)
                }
                assertTrue("the crashing thread's frames", found!!.frames.isNotEmpty())
                // Back to a running app for the next parts.
                runBlocking { runner.relaunch() }
                waitUntil(60_000) { runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            }
            if (part("overlays") || part("animate")) {
                val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir")).also { it.mkdirs() }
                val tag = platform.name.lowercase()
                fun element(label: String): kotlinx.serialization.json.JsonObject {
                    var raw: kotlinx.serialization.json.JsonObject? = null
                    waitUntil(10_000) {
                        raw = runBlocking { bridge.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { put("text", JsonPrimitive(label)) }) } as? kotlinx.serialization.json.JsonObject
                        raw != null
                    }
                    if (raw == null) {
                        println("Overlays: $label not found; previews ${runBlocking { previews.list() }.map { it.title }}, open ${previews.open.value?.title}")
                        println("Overlays: labels on screen ${runBlocking { a11y.audit() }?.focus?.map { it.announcement }}")
                    }
                    return raw?.get("frame")?.jsonObject ?: error("$label not found")
                }
                fun num(o: kotlinx.serialization.json.JsonObject, k: String) = o[k]!!.jsonPrimitive.content.toDouble()
                fun rootSize(): Pair<Double, Double> {
                    val r = (runBlocking { bridge.call("layoutOverlay", kotlinx.serialization.json.buildJsonObject { put("focus", kotlinx.serialization.json.JsonNull) }) } as kotlinx.serialization.json.JsonObject)["root"]!!.jsonObject
                    return num(r, "width") to num(r, "height")
                }
                fun picture() = devices.session.value!!.frames.value!!.image
                /** The device picture with an overlay painted on it, saved for a look. */
                fun painted(name: String, paint: (java.awt.Graphics2D, java.awt.Rectangle) -> Unit): java.awt.image.BufferedImage {
                    val shot = picture()
                    val copy = java.awt.image.BufferedImage(shot.width, shot.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    val g = copy.createGraphics()
                    g.drawImage(shot, 0, 0, null)
                    paint(g, java.awt.Rectangle(0, 0, shot.width, shot.height))
                    g.dispose()
                    javax.imageio.ImageIO.write(copy, "png", File(out, "$name-$tag.png"))
                    return copy
                }
                if (part("overlays")) {
                    // Layout: the row's box model, from its style and the device's layout.
                    show("BoxLab")
                    val rowFrame = element("Row")
                    val boxes = (runBlocking { bridge.call("layoutOverlay", kotlinx.serialization.json.buildJsonObject { put("focus", kotlinx.serialization.json.JsonNull) }) } as kotlinx.serialization.json.JsonObject)["boxes"] as kotlinx.serialization.json.JsonArray
                    val rowId = boxes.map { it.jsonObject }.first { b ->
                        val f = b["frame"]!!.jsonObject
                        listOf("x", "y", "width", "height").all { k -> Math.abs(num(f, k) - num(rowFrame, k)) < 0.5 }
                    }["id"]!!.jsonPrimitive.content.toInt()
                    val layout = dev.dockside.overlay.LayoutOverlayService.getInstance(project)
                    dev.dockside.style.StyleService.getInstance(project).select(rowId)
                    layout.setEnabled(true)
                    try {
                        waitUntil(5_000) { layout.overlay.value?.focus?.id == rowId }
                        if (layout.overlay.value?.focus == null) {
                            val raw = runBlocking { bridge.call("layoutOverlay", kotlinx.serialization.json.buildJsonObject { put("focus", JsonPrimitive(rowId)) }) } as kotlinx.serialization.json.JsonObject
                            println("Layout: row $rowId, target ${dev.dockside.style.StyleService.getInstance(project).target.value}, focus raw ${raw["focus"]}")
                        }
                        val overlay = layout.overlay.value!!
                        val m = overlay.focus!!
                        println("Layout: ${overlay.boxes.size} boxes; ${m.name} ${m.element} ${m.width}x${m.height} margin ${m.margin} border ${m.border} padding ${m.padding} ${m.flex} children ${m.children.size}")
                        assertTrue(overlay.boxes.size >= 5)
                        assertEquals("16", m.padding.toString())
                        assertEquals("8", m.margin.toString())
                        assertEquals("2", m.border.toString())
                        assertTrue(m.flex!!.row)
                        assertEquals(12.0, m.flex!!.mainGap)
                        assertEquals(3, m.children.size)
                        // The children really are 12 points apart, 18 (border + padding) from the row's edge.
                        val kids = m.children.sortedBy { it.x }
                        val gapPoints = (kids[1].x - (kids[0].x + kids[0].width)) * m.rootWidth
                        val insetPoints = (kids[0].x - m.frame.x) * m.rootWidth
                        println("Layout: gap $gapPoints pt, first child $insetPoints pt in")
                        assertEquals(12.0, gapPoints, 0.6)
                        assertEquals(18.0, insetPoints, 0.6)
                        val image = painted("layout") { g, r -> dev.dockside.ui.OverlayPainters.paintLayout(g, r, overlay) }
                        // The padding band (green) left of the first child, the margin band (orange) left of the row.
                        val sx = image.width.toDouble()
                        val sy = image.height.toDouble()
                        val midY = ((m.frame.y + m.frame.height / 2) * sy).toInt()
                        val padding = java.awt.Color(image.getRGB(((m.frame.x + 10 / m.rootWidth) * sx).toInt(), midY))
                        val margin = java.awt.Color(image.getRGB(((m.frame.x - 4 / m.rootWidth) * sx).toInt(), midY))
                        println("Layout: padding pixel $padding, margin pixel $margin")
                        assertTrue("padding painted green", padding.green > padding.blue && padding.green > padding.red)
                        assertTrue("margin painted orange", margin.red > margin.blue + 30)
                        // The Styles tab's diagram gets the same box model.
                        assertEquals("16", runBlocking { layout.boxModel(rowId) }!!.padding.toString())
                    } finally {
                        layout.setEnabled(false)
                        dev.dockside.style.StyleService.getInstance(project).select(null)
                    }

                    // Design: the screen itself as the design matches it; a changed design does not.
                    val design = dev.dockside.overlay.DesignOverlayService.getInstance(project)
                    waitUntil(1_500) { false }
                    val key = design.screenKey()
                    println("Design: screen key $key")
                    assertEquals("preview:BoxLab", key)
                    try {
                        val shot = picture()
                        design.setDesign(key!!, shot)
                        design.setMode(dev.dockside.overlay.DesignOverlayService.Mode.DIFFERENCE)
                        waitUntil(3_000) { design.shown.value?.key == key }
                        assertNotNull("shown on its screen", design.shown.value)
                        fun meanDifference(d: java.awt.image.BufferedImage): Double {
                            val diff = dev.dockside.overlay.DesignOverlayService.difference(picture(), d)
                            var total = 0L
                            for (y in 0 until diff.height step 4) for (x in 0 until diff.width step 4) {
                                val p = diff.getRGB(x, y)
                                total += (p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)
                            }
                            return total.toDouble() / ((diff.width / 4) * (diff.height / 4) * 3)
                        }
                        val same = meanDifference(design.shown.value!!.image)
                        val changed = java.awt.image.BufferedImage(shot.width, shot.height, java.awt.image.BufferedImage.TYPE_INT_RGB).also {
                            it.createGraphics().apply { drawImage(shot, 0, 0, null); color = java.awt.Color.RED; fillRect(0, shot.height / 2, shot.width, shot.height / 6); dispose() }
                        }
                        val other = meanDifference(changed)
                        println("Design: mean difference same $same, changed $other")
                        assertTrue("the same picture matches: $same", same < 3.0)
                        assertTrue("a changed design shows: $other", other > same + 10)
                        javax.imageio.ImageIO.write(dev.dockside.overlay.DesignOverlayService.difference(picture(), changed), "png", File(out, "design-diff-$tag.png"))
                        // Another screen has no design; a design for every screen shows there.
                        show("StyleLab")
                        waitUntil(3_000) { design.shown.value == null }
                        assertNull("not on another screen", design.shown.value)
                        design.setDesign(dev.dockside.overlay.DesignOverlayService.EVERY_SCREEN, changed)
                        waitUntil(3_000) { design.shown.value?.key == dev.dockside.overlay.DesignOverlayService.EVERY_SCREEN }
                        assertEquals(dev.dockside.overlay.DesignOverlayService.EVERY_SCREEN, design.shown.value?.key)
                    } finally {
                        design.settings.value.designs.keys.toList().forEach(design::remove)
                        design.setMode(dev.dockside.overlay.DesignOverlayService.Mode.OVERLAY)
                    }

                    // Touch areas: Gesture Handler's pan and tap, the small button with its hitSlop.
                    show("AnimationLab")
                    val animations = dev.dockside.overlay.AnimationService.getInstance(project)
                    animations.showTouchAreas(true)
                    try {
                        waitUntil(6_000) { animations.areas.value.any { it.kind == "Pan" } }
                        val areas = animations.areas.value
                        areas.forEach { println("Touch: ${it.kind} ${it.name} ${it.width}x${it.height} hit ${it.hitWidth}x${it.hitHeight} enabled=${it.enabled}") }
                        val pan = areas.first { it.kind == "Pan" }
                        assertEquals(pan.width + 40, pan.hitWidth, 0.6)
                        assertTrue(areas.any { it.kind == "Tap" && it.gestureHandler })
                        val small = areas.first { it.kind == "Pressable" && it.width < 30 }
                        assertEquals(48.0, small.hitWidth, 0.6)
                        assertNotNull("opens the code", runBlocking { animations.location(pan) })
                        painted("touch") { g, r -> dev.dockside.ui.OverlayPainters.paintTouchAreas(g, r, areas, 44.0) }
                    } finally {
                        animations.showTouchAreas(false)
                    }
                }
                if (part("animate")) {
                    show("AnimationLab")
                    val animations = dev.dockside.overlay.AnimationService.getInstance(project)
                    val spinner = element("Spinner")
                    val (rootW, _) = rootSize()
                    fun crop(): java.awt.image.BufferedImage {
                        val shot = picture()
                        val s = shot.width / rootW
                        // The spinner's box, grown to hold it at any angle.
                        val x = ((num(spinner, "x") - 25) * s).toInt().coerceAtLeast(0)
                        val y = ((num(spinner, "y") - 25) * s).toInt().coerceAtLeast(0)
                        val w = ((num(spinner, "width") + 50) * s).toInt()
                        return shot.getSubimage(x, y, w.coerceAtMost(shot.width - x), w.coerceAtMost(shot.height - y)).let { sub ->
                            java.awt.image.BufferedImage(sub.width, sub.height, java.awt.image.BufferedImage.TYPE_INT_RGB).also { it.createGraphics().apply { drawImage(sub, 0, 0, null); dispose() } }
                        }
                    }
                    fun changed(a: java.awt.image.BufferedImage, b: java.awt.image.BufferedImage) = dev.dockside.preview.PreviewCapture.diff(a, b).first
                    fun moves(): Double {
                        val a = crop()
                        waitUntil(700) { false }
                        return changed(a, crop())
                    }
                    fun clockTime() = ((runBlocking { bridge.call("animationClock", kotlinx.serialization.json.buildJsonObject { }) } as kotlinx.serialization.json.JsonObject)["time"]!!.jsonPrimitive.content.toDouble())
                    fun scale() = runBlocking { devices.android.adbFor(devices.selected.value!!)!!.shell("settings", "get", "global", "animator_duration_scale") }.stdout.trim()
                    try {
                        val normal = moves()
                        println("Animate: normal speed changes ${"%.4f".format(normal)} of the spinner")
                        assertTrue("it turns", normal > 0.005)
                        val slow = runBlocking { animations.setSpeed(0.25) }
                        assertNull(slow.error, slow.error)
                        val t1 = clockTime()
                        waitUntil(2_000) { false }
                        val t2 = clockTime()
                        println("Animate: ¼× → ${t2 - t1} ms of animation in 2 s")
                        assertEquals(500.0, t2 - t1, 120.0)
                        if (platform == DevicePlatform.ANDROID) assertEquals("4", scale().removeSuffix(".0"))
                        runBlocking { animations.setPaused(true) }
                        waitUntil(400) { false }
                        val p1 = clockTime()
                        val still = moves()
                        val p2 = clockTime()
                        println("Animate: paused changes ${"%.4f".format(still)}, clock ${p2 - p1} ms")
                        assertEquals(0.0, p2 - p1, 0.001)
                        assertTrue("paused: it does not move ($still)", still < 0.001)
                        fun frames() = ((runBlocking { bridge.call("animationClock", kotlinx.serialization.json.buildJsonObject { }) } as kotlinx.serialization.json.JsonObject)["frames"]!!.jsonPrimitive.content)
                        val f1 = frames(); waitUntil(500) { false }; println("Animate: frames while paused ${f1} → ${frames()}")
                        runBlocking { animations.setPaused(false) }
                        val slowMoves = moves()
                        println("Animate: resumed at ¼× changes ${"%.4f".format(slowMoves)}")
                        runBlocking { animations.setPaused(true) }
                        waitUntil(300) { false }
                        val before = crop()
                        val beforeStep = clockTime()
                        runBlocking { animations.step(20) }
                        val p3 = clockTime()
                        waitUntil(500) { false }
                        val stepped = changed(before, crop())
                        println("Animate: 20 frames on (a sixth of a turn) → clock +${p3 - beforeStep} ms, spinner changes ${"%.4f".format(stepped)}")
                        assertEquals(1000.0 / 3, p3 - beforeStep, 1.0)
                        assertTrue("resumed at ¼× it moves ($slowMoves)", slowMoves > 0.005)
                        assertTrue("stepping moves it", stepped > 0.005)
                        javax.imageio.ImageIO.write(before, "png", File(out, "animate-before-$tag.png"))
                        javax.imageio.ImageIO.write(crop(), "png", File(out, "animate-stepped-$tag.png"))
                    } finally {
                        runBlocking { animations.reset() }
                    }
                    val again = moves()
                    println("Animate: after reset changes ${"%.4f".format(again)}")
                    assertTrue("turns again", again > 0.005)
                    if (platform == DevicePlatform.ANDROID) assertEquals("1", scale().removeSuffix(".0"))
                }
            }
            if (part("release")) {
                val release = dev.dockside.release.ReleaseService.getInstance(project)
                fun List<dev.dockside.release.Finding>.print(label: String) = also { list ->
                    list.forEach { println("$label: ${it.severity} ${it.area} [${it.platform.label}] ${it.title} — ${it.detail.take(200)} ${it.file?.name ?: ""}${if (it.line > 0) ":${it.line}" else ""}") }
                }
                fun List<dev.dockside.release.Finding>.one(text: String) = filter { text in it.title }.singleOrNull()
                    ?: error("no single \"$text\" in ${map { it.title }}")

                // Store checks: the example app's real project.
                val store = runBlocking { release.storeChecks() }!!.findings.print("Store")
                assertEquals(dev.dockside.release.Finding.Severity.OK, store.one("Bundle identifier dev.dockside.examples.expoapp").severity)
                assertEquals(dev.dockside.release.Finding.Severity.OK, store.one("App icon: expo.icon").severity)
                assertEquals("no camera library", dev.dockside.release.Finding.Severity.WARNING, store.one("NSCameraUsageDescription is never used").severity)
                assertTrue("expo-location uses motion activity", store.one("NSMotionUsageDescription").let { it.severity == dev.dockside.release.Finding.Severity.WARNING && "too generic" in it.title && "expo-location" in it.detail })
                assertEquals(dev.dockside.release.Finding.Severity.OK, store.one("NSLocationWhenInUseUsageDescription").severity)
                assertEquals(dev.dockside.release.Finding.Severity.OK, store.one("File timestamps: declared").severity)
                assertEquals(dev.dockside.release.Finding.Severity.WARNING, store.one("Info.plist says 1.0.0, the Xcode target says 1.0").severity)
                assertEquals(dev.dockside.release.Finding.Severity.WARNING, store.one("CAMERA is never used").severity)
                assertEquals(dev.dockside.release.Finding.Severity.WARNING, store.one("SYSTEM_ALERT_WINDOW in release builds").severity)
                assertEquals(dev.dockside.release.Finding.Severity.OK, store.one("Targets API 36").severity)
                assertEquals(dev.dockside.release.Finding.Severity.ERROR, store.one("Release builds are signed with the debug key").severity)

                // Security, with the app running: a token in Async Storage and a plain-HTTP request.
                val storage = dev.dockside.storage.StorageService.getInstance(project)
                val async = runBlocking { storage.list() }!!.stores.first { it.kind == "asyncStorage" }
                val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
                val token = b64.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray()) + "." + b64.encodeToString("""{"sub":"ada","exp":4102444800}""".toByteArray()) + ".dGFuZGVtLXNpZ25hdHVyZS10ZXN0"
                assertTrue(runBlocking { storage.set(async, "authToken", token) })
                val network = dev.dockside.network.NetworkService.getInstance(project)
                // .test never resolves: the request fails, but the app made it.
                runBlocking { bridge.evaluate("fetch('http://plain-http.dockside.test/ping').catch(() => 0), 1") }
                waitUntil(20_000) { network.all().any { "plain-http.dockside.test" in it.url } }
                try {
                    val security = runBlocking { release.securityChecks() }!!
                    security.notes.forEach { println("Security note: $it") }
                    security.findings.print("Security")
                    assertTrue("the production bundle was built: ${security.notes}", security.notes.isEmpty())
                    val key = security.findings.one("AWS access key in the JavaScript bundle")
                    val keyLine = File(appRoot, "src/app/dev-lab.tsx").readLines().indexOfFirst { "const DEMO_AWS_KEY" in it } + 1
                    assertEquals(dev.dockside.release.Finding.Severity.ERROR, key.severity)
                    assertTrue("points at dev-lab.tsx:$keyLine: ${key.file}:${key.line}", key.file?.name == "dev-lab.tsx" && key.line == keyLine)
                    assertTrue("shortened, not shown: ${key.detail}", "AKIAIO…LE" in key.detail && "AKIAIOSFODNN7EXAMPLE" !in key.detail)
                    assertEquals(dev.dockside.release.Finding.Severity.WARNING, security.findings.one("\"authToken\" in Async Storage looks like a token").severity)
                    assertEquals(dev.dockside.release.Finding.Severity.WARNING, security.findings.one("plain HTTP request(s) to plain-http.dockside.test").severity)
                    assertTrue("the bundler's own requests are left out", security.findings.none { "localhost" in it.title || "127.0.0.1" in it.title })
                } finally {
                    runBlocking { storage.set(async, "authToken", null) }
                }

                // App size: the build running on this device, and the release builds when there are some.
                val builds = release.builds()
                builds.forEach { println("Size: build ${it.path}") }
                val running = builds.first { if (platform == DevicePlatform.ANDROID) it.name == "app-debug.apk" else it.name == "expoapp.app" && "Debug-iphonesimulator" in it.path }
                fun report(file: File) = runBlocking { release.analyzeSize(file) }.also { r ->
                    val rep = r.report
                    println("Size: ${file.name} ${rep.kind} ${dev.dockside.release.AppSize.format(rep.compressed)} compressed, ${dev.dockside.release.AppSize.format(rep.raw)} uncompressed, download ${rep.download?.let(dev.dockside.release.AppSize::format)}, previous ${r.previous?.file?.substringAfterLast('/')}")
                    rep.facts.forEach { println("Size:   ${it.first}: ${it.second}") }
                    rep.categories.forEach { c -> println("Size:   ${c.name} ${dev.dockside.release.AppSize.format(c.compressed)} / ${dev.dockside.release.AppSize.format(c.raw)} · " + c.items.take(3).joinToString { "${it.path.substringAfterLast('/')} ${dev.dockside.release.AppSize.format(it.compressed)}" }) }
                    rep.notes.forEach { println("Size:   note: $it") }
                }.report
                val devBuild = report(running)
                assertTrue("a development build: no bundle", devBuild.notes.any { it.startsWith("No JavaScript bundle") })
                if (platform == DevicePlatform.ANDROID) {
                    assertTrue(devBuild.categories.any { it.name == "Native libraries (arm64-v8a)" && it.items.any { i -> i.path.endsWith("libreactnative.so") } })
                    assertTrue(devBuild.categories.any { it.name == "Code (dex)" })
                } else {
                    assertEquals("iphonesimulator", devBuild.facts.toMap()["Platform"])
                    assertTrue(devBuild.categories.first().name == "Frameworks" && devBuild.categories.first().items.any { it.path.endsWith("hermesvm.framework") })
                    assertTrue(devBuild.categories.any { it.name == "Executable (debug build)" })
                }
                // Release builds made outside the project's folders (DOCKSIDE_RELEASE_BUILDS, separated by ':').
                val extra = System.getenv("DOCKSIDE_RELEASE_BUILDS")?.split(':')?.filter { it.isNotBlank() }?.map(::File).orEmpty()
                val releases = (builds + extra).distinct().filter { if (platform == DevicePlatform.ANDROID) it.name.startsWith("app-release") else "Release-iphonesimulator" in it.path || it.extension == "ipa" }
                for (file in releases) {
                    val rep = report(file)
                    assertEquals("Hermes bytecode in ${file.name}", "Hermes bytecode", rep.facts.toMap()["JavaScript"])
                    assertTrue(rep.categories.any { it.name == "JavaScript bundle" && it.compressed > 100_000 })
                    if (rep.kind == dev.dockside.release.AppSize.Kind.AAB) assertTrue("one ABI: ${rep.download} < ${rep.compressed}", rep.download!! < rep.compressed)
                }
            }
            if (part("tour")) {
                val tour = dev.dockside.preview.ScreenTour.getInstance(project)
                runBlocking { previews.close() }
                waitUntil(10_000) { dev.dockside.router.RouterService.getInstance(project).routes.value.isNotEmpty() }
                println("Tour: plan ${tour.plan()}")
                val saved = runBlocking { tour.saveBaseline { println("Tour: $it") } }
                saved.forEach { println("Tour: saved ${it.label} ${it.image?.let { i -> "${i.width}x${i.height}" }} ${it.problem.orEmpty()}") }
                assertTrue("/explore captured in light and dark", saved.count { it.route == "/explore" && it.image != null } == 2)
                // Nothing changed: /explore matches its baseline in both appearances.
                val same = runBlocking { tour.compare() }
                same.forEach { println("Tour: same? ${it.preview} ${"%.4f".format(it.changedShare)}") }
                same.filter { it.changed && it.diff != null }.forEachIndexed { i, c ->
                    System.getenv("DOCKSIDE_TEST_OUT")?.let { out -> javax.imageio.ImageIO.write(c.diff, "png", File(out, "tour-diff-$i.png").also { it.parentFile.mkdirs() }) }
                }
                assertTrue("every screen reached is unchanged", same.filter { !it.baselineMissing && it.problem == null }.all { !it.changed })
                // A visible change on /explore is caught.
                val explore = File(appRoot, "src/app/explore.tsx")
                val original = explore.readText()
                try {
                    explore.writeText(original.replace(">Explore</ThemedText>", ">Explore everything here</ThemedText>"))
                    waitUntil(6_000) { false }
                    val changed = runBlocking { tour.compare() }
                    changed.forEach { println("Tour: after edit ${it.preview} ${"%.4f".format(it.changedShare)}") }
                    assertTrue("/explore changed", changed.filter { it.preview.startsWith("/explore") }.all { it.changed && it.diff != null })
                    assertTrue("/ did not", changed.filter { it.preview.startsWith("/ ·") }.none { it.changed })
                } finally {
                    restoreFile(explore, original)
                    waitUntil(4_000) { false }
                }
            }
            if (part("select")) {
                val styleService = dev.dockside.style.StyleService.getInstance(project)
                val locator = dev.dockside.inspector.ElementLocator.getInstance(project)
                val labFile = File(appRoot, "src/app/dev-lab.tsx")
                show("StyleLab")
                val lines = labFile.readLines()
                val index = lines.indexOfFirst { "accessibilityLabel=\"Card\"" in it }
                val column = lines[index].indexOf('<')
                // The JSX line of the card → the card on the device.
                val found = runBlocking { locator.elementsAt(labFile.path, index + 1, column) }
                println("Select: line ${index + 1} → ${found.map { "${it.name}#${it.id} ${it.usage.line}:${it.usage.column}" }}")
                assertTrue("the card's line matches an element", found.isNotEmpty())
                val card = runBlocking { styleService.get(found.first().id) }!!
                assertEquals("12", (card.style["padding"] as JsonPrimitive).content)
                // A line that makes nothing on this screen.
                val other = lines.indexOfFirst { "<View style={{ padding: 16, backgroundColor: highlighted" in it }
                assertEquals(emptyList<Any>(), runBlocking { locator.elementsAt(labFile.path, other + 1, lines[other].indexOf('<')) })
                // The editor's cursor in the card's tag selects it in Styles.
                styleService.select(null)
                locator.following = true
                dev.dockside.ide.EditorCursorFollower.getInstance(project).install()
                val vfile = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(labFile)!!
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
                    val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                        .openTextEditor(com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vfile, index, column + 3), false)!!
                    editor.caretModel.moveToOffset(editor.caretModel.offset + 1)
                }
                waitUntil(10_000) { styleService.target.value != null }
                val selected = styleService.target.value
                println("Select: cursor → ${selected}; status ${locator.status.value}")
                assertNotNull("the cursor selected an element", selected)
                assertEquals("12", (runBlocking { styleService.get(selected!!) }!!.style["padding"] as JsonPrimitive).content)
                // A pick on the device, as the device panel does it: the clicked element is selected, then its
                // source opens (moving the cursor). The selection must stay the clicked element.
                val inspector = dev.dockside.inspector.InspectorService.getInstance(project)
                val focus = runBlocking { a11y.audit() }!!.focus
                val cardFrame = focus.first { it.label == "Card" }.frame!!
                val hit = runBlocking { inspector.inspectAt(dev.dockside.device.TouchPoint(cardFrame.x + cardFrame.width * 0.2, cardFrame.y + cardFrame.height * 0.12)) }!!
                val picked = (hit.components.firstOrNull { it.host && it.id != null } ?: hit.components.first { it.id != null }).id!!
                println("Select: picked on the device ${hit.components.map { "${it.name}#${it.id}" }} → $picked")
                styleService.select(picked)
                // Off the UI thread, as the device panel does (opening the file needs the UI thread free).
                hit.primary?.let { primary -> com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { runBlocking { inspector.open(primary) } } }
                waitUntil(3_000) { false }
                println("Select: after the source opened → ${styleService.target.value}")
                assertEquals("the device pick stays selected", picked, styleService.target.value)
                // The user then clicks in that same tag: still the picked element (it is inside what the tag makes).
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
                    val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedTextEditor!!
                    editor.caretModel.moveToOffset(editor.caretModel.offset + 2)
                }
                waitUntil(3_000) { false }
                println("Select: after a click in the same tag → ${styleService.target.value}; status ${locator.status.value}")
                assertEquals("still the device pick", picked, styleService.target.value)
                // The cursor on a tag of another screen: the card is not left selected.
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
                    val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedTextEditor!!
                    editor.caretModel.moveToOffset(editor.document.getLineStartOffset(other) + lines[other].indexOf('<') + 3)
                }
                waitUntil(10_000) { styleService.target.value == null }
                println("Select: other screen's tag → ${styleService.target.value}; status ${locator.status.value}")
                assertNull("cleared for a tag that is not on screen", styleService.target.value)
                assertTrue(locator.status.value.orEmpty().contains("not on the device's screen"))
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).closeFile(vfile)
                }
            }
            if (part("style")) {
                val styleService = dev.dockside.style.StyleService.getInstance(project)
                val labFile = File(appRoot, "src/app/dev-lab.tsx")
                val original = labFile.readText()
                try {
                    show("StyleLab")
                    val focus = runBlocking { a11y.audit() }!!.focus
                    println("Style: focus ${focus.map { it.label to it.frame }}")
                    val card = focus.first { it.label == "Card" }.frame!!
                    // The card's empty lower part: the card's own view.
                    val cardHit = runBlocking { dev.dockside.inspector.InspectorService.getInstance(project).inspectAt(dev.dockside.device.TouchPoint(card.x + card.width / 2, card.y + card.height * 0.85)) }!!
                    val cardId = (cardHit.components.firstOrNull { it.host } ?: cardHit.components.first { it.id != null }).id!!
                    val before = runBlocking { styleService.get(cardId) }!!
                    println("Style: card ${before.element} ${before.style}")
                    assertEquals("12", (before.style["padding"] as JsonPrimitive).content)
                    // Live: the card grows taller with more padding? Its height is fixed: change the height.
                    assertTrue(runBlocking { styleService.set(cardId, "height", "220") })
                    waitUntil(1_000) { false }
                    val grown = runBlocking { a11y.audit() }!!.focus.first { it.label == "Card" }.frame!!
                    println("Style: card height ${card.height} → ${grown.height}")
                    assertTrue("taller on the device", grown.height > card.height * 1.25)
                    val changed = runBlocking { styleService.get(cardId) }!!
                    assertEquals(mapOf("height" to "220"), changed.overrides.mapValues { (it.value as JsonPrimitive).content })
                    // Written to the StyleSheet entry.
                    println("Style: site ${changed.site.toString().take(400)} owner ${changed.owner}")
                    println("Style: resolved ${runBlocking { changed.site?.let { dev.dockside.inspector.InspectorService.getInstance(project).location(it) } }}")
                    val location = runBlocking { styleService.location(changed) }!!
                    println("Style: card created at ${location.file}:${location.line}")
                    val what = runBlocking { dev.dockside.ide.StyleCodeWriter.getInstance(project).writeToCode(location, mapOf("height" to "220")) }
                    println("Style: wrote $what")
                    assertTrue("StyleSheet edited: ${labFile.readText().substringAfter("StyleSheet.create").take(120)}", "card: { padding: 12, height: 220, backgroundColor: '#eeeeee' }" in labFile.readText())
                    // The title's inline style.
                    // The title, read as part of the card: at the card's top left (inside its 12 pt padding).
                    val now = runBlocking { a11y.audit() }!!.focus.first { it.label == "Card" }.frame!!
                    val titleHit = runBlocking { dev.dockside.inspector.InspectorService.getInstance(project).inspectAt(dev.dockside.device.TouchPoint(now.x + now.width * 0.12, now.y + now.height * 0.12)) }!!
                    println("Style: title hit ${titleHit.components.map { it.name }}")
                    val titleId = (titleHit.components.firstOrNull { it.host } ?: titleHit.components.first { it.id != null }).id!!
                    assertTrue(runBlocking { styleService.set(titleId, "fontSize", "20") })
                    val titleStyles = runBlocking { styleService.get(titleId) }!!
                    val titleWhat = runBlocking { dev.dockside.ide.StyleCodeWriter.getInstance(project).writeToCode(runBlocking { styleService.location(titleStyles) }!!, mapOf("fontSize" to "20", "fontWeight" to "'bold'")) }
                    println("Style: wrote $titleWhat")
                    assertTrue("inline style edited", "<Text style={{ fontSize: 20, color: '#000000', fontWeight: 'bold' }}>Card title</Text>" in labFile.readText())
                } finally {
                    restoreFile(labFile, original)
                }
            }
            if (part("network")) {
                val lab = dev.dockside.network.NetworkLabService.getInstance(project)
                // A server on this Mac the app can reach as localhost (Android: adb reverse).
                val payload = "x".repeat(60_000)
                val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 8)
                server.createContext("/data") { ex -> val b = payload.toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
                server.start()
                val port = server.address.port
                if (platform == DevicePlatform.ANDROID) runBlocking { devices.android.adbFor(devices.selected.value!!)!!.reverse(port) }
                fun fetch(): kotlinx.serialization.json.JsonObject {
                    val js = "(async () => { const t = Date.now(); try { const r = await fetch('http://localhost:$port/data'); const b = await r.text(); return JSON.stringify({ ok: true, status: r.status, len: b.length, ms: Date.now() - t, mock: r.headers.get('x-dockside-mock') }); } catch (e) { return JSON.stringify({ ok: false, error: String(e), ms: Date.now() - t }); } })()"
                    val raw = settled(js)
                    return kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject.also { println("Network: ${lab.profile.value} loss ${lab.loss.value} rules ${lab.rules.value.size}: $it") }
                }
                fun ms(o: kotlinx.serialization.json.JsonObject) = o["ms"]!!.jsonPrimitive.content.toLong()
                try {
                    val plain = fetch()
                    assertEquals("60000", plain["len"]!!.jsonPrimitive.content)
                    lab.setProfile(dev.dockside.network.NetworkLabService.Profile.SLOW_3G)
                    waitUntil(1_000) { false }
                    println("Network: app conditions " + runBlocking { bridge.evaluate("JSON.stringify(globalThis.__DOCKSIDE_NET__) + ' patched=' + globalThis.__DOCKSIDE_NETWORK_PATCHED__ + ' xhrSend=' + String(XMLHttpRequest.prototype.send).slice(0, 80)") })
                    val slow = fetch()
                    println("Network: handled ${lab.handled.value}")
                    assertEquals("60000", slow["len"]!!.jsonPrimitive.content)
                    assertTrue("Slow 3G: latency and 400 kbit/s (${ms(slow)} ms)", ms(slow) >= 1200)
                    lab.setProfile(dev.dockside.network.NetworkLabService.Profile.OFFLINE)
                    waitUntil(500) { false }
                    assertEquals("offline", "false", fetch()["ok"]!!.jsonPrimitive.content)
                    lab.setProfile(dev.dockside.network.NetworkLabService.Profile.NONE)
                    lab.setLoss(100)
                    waitUntil(500) { false }
                    assertEquals("all lost", "false", fetch()["ok"]!!.jsonPrimitive.content)
                    lab.setLoss(0)
                    lab.setRules(listOf(dev.dockside.network.NetworkLabService.Rule("/data", action = dev.dockside.network.NetworkLabService.Rule.Action.MOCK, status = 503, body = "{\"error\":\"mock\"}")))
                    waitUntil(500) { false }
                    val mocked = fetch()
                    assertEquals("503", mocked["status"]!!.jsonPrimitive.content)
                    assertEquals("1", mocked["mock"]!!.jsonPrimitive.content)
                    // XMLHttpRequest (axios and other XHR-based libraries) too.
                    val xhr = settled("new Promise((resolve) => { const x = new XMLHttpRequest(); x.onload = () => resolve(x.status + ' ' + x.responseText); x.onerror = () => resolve('error'); x.open('GET', 'http://localhost:$port/data'); x.send(); })")
                    println("Network: XHR $xhr")
                    assertEquals("503 {\"error\":\"mock\"}", xhr)
                    // Held at a breakpoint until continued.
                    lab.setRules(listOf(dev.dockside.network.NetworkLabService.Rule("/data", action = dev.dockside.network.NetworkLabService.Rule.Action.PAUSE)))
                    waitUntil(500) { false }
                    runBlocking { bridge.evaluate("globalThis.__held = fetch('http://localhost:$port/data').then((r) => r.text()).then((b) => 'done ' + b.length, (e) => 'failed ' + e)") }
                    waitUntil(10_000) { lab.paused.value.isNotEmpty() }
                    assertEquals("held", 1, lab.paused.value.size)
                    assertEquals("not finished while held", "pending", runBlocking { bridge.evaluate("(() => { let s = 'pending'; globalThis.__held.then((v) => { s = v; }); return s; })()") }!!.jsonPrimitive.content)
                    lab.release(lab.paused.value.single(), true)
                    val held = settled("globalThis.__held")
                    println("Network: held request $held")
                    assertEquals("done 60000", held)
                    println("Network handled: ${lab.handled.value.map { it.outcome }}")
                    lab.setRules(emptyList())
                    waitUntil(500) { false }
                    val before = lab.handled.value.size
                    assertEquals("direct again", "60000", fetch()["len"]!!.jsonPrimitive.content)
                    assertEquals("not through the proxy", before, lab.handled.value.size)
                } finally {
                    lab.setRules(emptyList())
                    lab.setLoss(0)
                    lab.setProfile(dev.dockside.network.NetworkLabService.Profile.NONE)
                    server.stop(0)
                }
            }
            if (part("netview")) {
                // The Network tab as people see it, for a look (build/device-test/network-*.png).
                val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 8)
                fun reply(ex: com.sun.net.httpserver.HttpExchange, status: Int, type: String, body: String) {
                    val b = body.toByteArray()
                    ex.responseHeaders.add("Content-Type", type)
                    ex.responseHeaders.add("Cache-Control", "no-cache")
                    ex.sendResponseHeaders(status, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                server.createContext("/api/clients") { ex ->
                    Thread.sleep(120)
                    reply(ex, 200, "application/json", """{"page":1,"total":2,"clients":[{"id":1,"name":"Ada Lovelace","email":"ada@example.com","tags":["vip","skin"]},{"id":2,"name":"Grace Hopper","email":"grace@example.com","tags":[]}]}""")
                }
                server.createContext("/api/diagnostics") { ex -> ex.requestBody.readAllBytes(); reply(ex, 201, "application/json", """{"id":"diag-42","status":"created"}""") }
                server.createContext("/login") { ex -> ex.requestBody.readAllBytes(); reply(ex, 302, "text/html", "") }
                server.createContext("/missing") { ex -> reply(ex, 404, "text/html", "<html><body><h1>Not found</h1></body></html>") }
                server.start()
                val port = server.address.port
                if (platform == DevicePlatform.ANDROID) runBlocking { devices.android.adbFor(devices.selected.value!!)!!.reverse(port) }
                try {
                    val panel = dev.dockside.ui.NetworkPanel(project, testRootDisposable)
                    val frame = javax.swing.JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(1000, 640); addNotify() }
                    println("NetView: " + settled("""(async () => {
                        const base = 'http://localhost:$port';
                        const a = await fetch(base + '/api/clients?page=1&q=ada%20l', { headers: { Authorization: 'Bearer abc' } }).then((r) => r.status);
                        const b = await fetch(base + '/api/diagnostics', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ client: 1, kind: 'skin', answers: { hydration: 3, sensitivity: 'high' } }) }).then((r) => r.status);
                        const c = await fetch(base + '/login', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: 'user=ada&remember=true&next=%2Fhome', redirect: 'manual' }).then((r) => r.status, (e) => String(e));
                        const d = await fetch(base + '/missing').then((r) => r.status);
                        return [a, b, c, d].join(' ');
                    })()"""))
                    waitUntil(3_000) { false }
                    val out = File("build/device-test").apply { mkdirs() }
                    for ((name, args) in listOf(
                        "headers" to ("/api/clients" to 0),
                        "payload" to ("/api/diagnostics" to 1),
                        "form" to ("/login" to 1),
                        "response" to ("/api/clients" to 2),
                        "html" to ("/missing" to 2),
                        "timing" to ("/api/clients" to 3),
                    )) {
                        panel.showForTest(args.first, args.second)
                        waitUntil(1_500) { false }
                        frame.validate()
                        val image = java.awt.image.BufferedImage(panel.width, panel.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                        image.createGraphics().also { panel.paint(it); it.dispose() }
                        javax.imageio.ImageIO.write(image, "png", File(out, "network-$name.png"))
                    }
                    frame.dispose()
                } finally {
                    server.stop(0)
                }
            }
            val capture = dev.dockside.preview.PreviewCapture.getInstance(project)
            val deviceSettings = dev.dockside.settings.DeviceSettingsService.getInstance(project)
            fun luminance(img: java.awt.image.BufferedImage): Double {
                var sum = 0.0
                var n = 0
                for (y in img.height / 8 until img.height step 7) for (x in 0 until img.width step 7) {
                    val c = img.getRGB(x, y); sum += ((c shr 16) and 255) * 0.3 + ((c shr 8) and 255) * 0.59 + (c and 255) * 0.11; n++
                }
                return sum / n
            }
            if (part("matrix")) {
                val card = all.first { it.title == "ThemeCard" }
                val before = runBlocking { deviceSettings.displaySnapshot() }
                val shots = runBlocking { capture.matrix(card) { println("Matrix: $it") } }
                assertEquals("settings put back", before, runBlocking { deviceSettings.displaySnapshot() })
                val by = shots.associate { it.label to it.image }
                println("Matrix: ${shots.map { "${it.label} ${it.image.width}x${it.image.height} lum ${luminance(it.image).toInt()}" }}")
                assertTrue("light and dark", luminance(by["Dark"]!!) < luminance(by["Light"]!!) - 60)
                assertTrue("largest text differs", dev.dockside.preview.PreviewCapture.diff(by["Light"]!!, by["Largest text"]!!).first > 0.01)
                assertTrue("narrow differs", dev.dockside.preview.PreviewCapture.diff(by["Light"]!!, by["Narrow (320 pt)"]!!).first > 0.005)
                assertTrue("landscape is wide", by["Landscape"]!!.width > by["Landscape"]!!.height)
                val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir")).also { it.mkdirs() }
                javax.imageio.ImageIO.write(capture.grid(shots), "png", File(out, "matrix-${platform.name.lowercase()}.png"))
            }

            if (part("translations")) {
                val l10n = dev.dockside.l10n.TranslationService.getInstance(project)
                val state = runBlocking { l10n.scan() }!!
                println("Translations: ${state.catalogs.map { "${it.name} ${it.languages.map { l -> l.code }}" }} in ${state.millis} ms")
                val lab = state.catalogs.single { it.name == "src/lab/i18n/locales/*.json" }
                assertEquals(listOf("en", "de", "fr"), lab.languages.map { it.code })
                fun problem(key: String, code: String) = dev.dockside.l10n.Translations.problem(lab, key, code)
                assertEquals(dev.dockside.l10n.Translations.Problem.PLACEHOLDERS, problem("lab.greeting", "fr"))
                assertEquals(dev.dockside.l10n.Translations.Problem.MISSING, problem("lab.save", "fr"))
                assertEquals(dev.dockside.l10n.Translations.Problem.SAME_AS_SOURCE, problem("lab.save", "de"))
                assertNull(problem("lab.title", "de"))
                assertEquals(setOf("lab.legacy"), state.unused[lab.id])

                // The keys of the texts on the screen.
                show("TranslationLab")
                val screen = runBlocking { l10n.onScreen() }
                println("Translations: on screen ${screen.matches.map { "${it.key}/${it.language}" }}, not found ${screen.notFound}")
                assertTrue(screen.matches.filter { it.catalog.id == lab.id }.map { it.key }.toSet().containsAll(setOf("lab.title", "lab.greeting", "lab.items", "lab.save")))
                assertTrue("Written in the code" in screen.notFound)

                // An edit: the missing French value added to the file, which keeps its formatting.
                val fr = File(appRoot, "src/lab/i18n/locales/fr.json")
                val original = fr.readText()
                try {
                    assertTrue(runBlocking { l10n.setValue(lab.id, "fr", "lab.save", "Enregistrer") })
                    assertEquals(original.replace("\"items\": \"{{count}} éléments\"", "\"items\": \"{{count}} éléments\",\n    \"save\": \"Enregistrer\""), fr.readText())
                    assertNull(dev.dockside.l10n.Translations.problem(l10n.state.value!!.catalogs.single { it.id == lab.id }, "lab.save", "fr"))
                } finally {
                    val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(fr)!!
                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
                        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                            val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf)!!
                            document.setText(original)
                            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveDocument(document)
                        }
                    }
                }
                assertEquals(original, fr.readText())
            }

            if (part("props")) {
                val card = all.first { it.title == "ThemeCard" }
                show("ThemeCard")
                val props = runBlocking { previews.props(card) }
                println("Props: ${props.map { "${it.name}:${it.type}=${it.value}" }}")
                assertEquals(setOf("title:string", "count:number", "highlighted:boolean"), props.map { "${it.name}:${it.type}" }.toSet())
                assertTrue(runBlocking { previews.setProps(card, mapOf("title" to JsonPrimitive("Pro plan"), "count" to JsonPrimitive(12))) })
                waitUntil(1_500) { false }
                val labels = runBlocking { a11y.audit() }!!.focus.map { it.label }
                println("Props: on screen $labels")
                assertTrue("the new title on the device", "Pro plan" in labels && labels.any { it.startsWith("12 items") })
                runBlocking { previews.setProps(card, mapOf("title" to kotlinx.serialization.json.JsonNull, "count" to kotlinx.serialization.json.JsonNull)) }
                waitUntil(1_000) { false }
                assertTrue("back to its own props", "Plan" in runBlocking { a11y.audit() }!!.focus.map { it.label })
            }

            if (part("visual")) {
                val labFile = File(appRoot, "src/app/dev-lab.tsx")
                val original = labFile.readText()
                val only: (dev.dockside.preview.RegisteredPreview) -> Boolean = { it.title in setOf("ThemeCard", "StyleLab") }
                try {
                    assertEquals(2, runBlocking { capture.saveBaseline(only) })
                    val same = runBlocking { capture.compare(only) }
                    println("Visual: unchanged ${same.map { "${it.preview} ${it.changedShare}" }}")
                    assertTrue("nothing changed", same.none { it.changed })
                    labFile.writeText(original.replace("dark ? '#1e3a8a' : '#dbeafe'", "dark ? '#1e3a8a' : '#fde68a'"))
                    waitUntil(4_000) { false }
                    val changed = runBlocking { capture.compare(only) }
                    println("Visual: after the edit ${changed.map { "${it.preview} ${it.changedShare}" }}")
                    assertTrue("ThemeCard changed", changed.first { it.preview == "ThemeCard" }.changed)
                    assertFalse("StyleLab did not", changed.first { it.preview == "StyleLab" }.changed)
                    val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: System.getProperty("java.io.tmpdir")).also { it.mkdirs() }
                    javax.imageio.ImageIO.write(changed.first { it.preview == "ThemeCard" }.diff, "png", File(out, "visual-diff-${platform.name.lowercase()}.png"))
                } finally {
                    restoreFile(labFile, original)
                    capture.baselineDir()?.deleteRecursively()
                }
            }
            if (part("flow")) {
                val recorder = dev.dockside.testing.FlowRecorder.getInstance(project)
                fun find(text: String? = null, id: String? = null): dev.dockside.device.TouchPoint {
                    val raw = runBlocking { bridge.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { id?.let { put("id", JsonPrimitive(it)) }; text?.let { put("text", JsonPrimitive(it)) } }) }!!.jsonObject
                    return dev.dockside.device.TouchPoint(raw["x"]!!.jsonPrimitive.content.toDouble(), raw["y"]!!.jsonPrimitive.content.toDouble())
                }
                // What the device panel does with a click and with typing (sent to the device, seen by the recorder).
                fun tap(at: dev.dockside.device.TouchPoint) {
                    for (phase in listOf(dev.dockside.device.TouchPhase.DOWN, dev.dockside.device.TouchPhase.UP)) {
                        val e = dev.dockside.device.TouchEvent(phase, listOf(at))
                        devices.input { it.touch(e) }
                        recorder.onTouch(e)
                        waitUntil(80) { false }
                    }
                    waitUntil(1_200) { false }
                }
                fun type(text: String) {
                    val k = dev.dockside.device.KeyInput.Text(text)
                    devices.input { it.key(k) }
                    recorder.onKey(k)
                    waitUntil(1_000) { false }
                }
                val dir = recorder.flowsDir()!!
                val existed = dir.exists()
                try {
                    show("FormLab")
                    val fieldAt = find(id = "name-field")
                    println("Flow: field at $fieldAt → " + runBlocking { bridge.callAsync("describeAt", kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(fieldAt.x)); put("y", JsonPrimitive(fieldAt.y)) }) })
                    println("Flow: inspect → " + runBlocking { dev.dockside.inspector.InspectorService.getInstance(project).inspectAt(fieldAt) }?.components?.map { it.name })
                    recorder.start()
                    tap(find(id = "name-field"))
                    type("Ada")
                    tap(find(text = "Save"))
                    waitUntil(1_000) { false }
                    println("Flow: after recording " + runBlocking { a11y.audit() }!!.focus.map { it.announcement })
                    recorder.stop()
                    recorder.add(dev.dockside.testing.FlowRecorder.Step.AssertVisible("Saved: Ada"))
                    val file = recorder.save("form")!!
                    println("Flow:\n${file.readText()}")
                    assertEquals(listOf(
                        dev.dockside.testing.FlowRecorder.Step.TapOn(id = "name-field"),
                        dev.dockside.testing.FlowRecorder.Step.InputText("Ada"),
                        dev.dockside.testing.FlowRecorder.Step.TapOn(text = "Save"),
                        dev.dockside.testing.FlowRecorder.Step.AssertVisible("Saved: Ada"),
                    ), recorder.parse(file.readText()))
                    // Played back on a fresh form.
                    show("PerfLab")
                    show("FormLab")
                    assertTrue("fresh form", runBlocking { a11y.audit() }!!.focus.none { it.label == "Saved: Ada" })
                    val result = runBlocking { recorder.run(dev.dockside.testing.FlowYaml.read(file.readText())) { println("Flow: $it") } }
                    println("Flow result: ${result.log}")
                    println("Flow: after the run " + runBlocking { a11y.audit() }!!.focus.map { it.announcement })
                    assertTrue("passed: ${result.log}", result.passed)
                } finally {
                    File(dir, "form.yaml").delete()
                    if (!existed) dir.delete()
                }
            }
            if (part("doctor")) {
                val report = kotlinx.coroutines.runBlocking { dev.dockside.health.ExpoDoctor.run(project.dockside) }!!
                println("Doctor: exit ${report.exitCode}, ${report.summary}")
                assertTrue("expo-doctor passes on the example: ${report.output.takeLast(500)}", report.passed && "checks passed" in report.summary)
                assertEquals(emptyList<dev.dockside.health.ProjectHealth.Issue>(), dev.dockside.health.ProjectHealth.check(appRoot))
            }
            if (part("push")) {
                val push = dev.dockside.settings.PushService.getInstance(project)
                runBlocking { deviceSettings.setPermission(dev.dockside.settings.AppPermission.NOTIFICATIONS, dev.dockside.settings.PermissionAction.GRANT) }
                // Granting it can restart the app: wait for its previews.
                waitUntil(90_000) {
                    all = runCatching { runBlocking { previews.list() } }.getOrDefault(emptyList())
                    all.any { it.title == "NotifyLab" }
                }
                show("NotifyLab")
                val sent = runBlocking { push.sendNotification("Order shipped", "Your order is on its way.", """{"orderId": "42"}""") }
                println("Push: $sent")
                assertTrue(sent.how, sent.ok)
                var labels = emptyList<String>()
                waitUntil(15_000) {
                    labels = runBlocking { a11y.audit() }?.focus?.map { it.label }.orEmpty()
                    labels.any { it == "Received: Order shipped #42" }
                }
                assertTrue("the app received it: $labels", labels.any { it == "Received: Order shipped #42" })
                // A deep link to a screen of the app.
                runBlocking { previews.close() }
                waitUntil(2_000) { false }
                val router = dev.dockside.router.RouterService.getInstance(project)
                println("Push: scheme ${push.scheme()}")
                // A screen the app's navigator shows (its tabs: Home and Explore).
                runBlocking { push.openLink("${push.scheme()}://explore") }
                waitUntil(15_000) { router.current.value?.display?.contains("explore") == true }
                println("Push: route after the link ${router.current.value?.display}")
                dev.dockside.preview.PreviewCapture.getInstance(project).screen()?.let { javax.imageio.ImageIO.write(it, "png", File(System.getenv("DOCKSIDE_TEST_OUT") ?: "/tmp", "after-link-${platform.name.lowercase()}.png")) }
                assertTrue("on /explore", router.current.value?.display?.contains("explore") == true)
                router.open("/")
            }
            if (part("adbphone") && platform == DevicePlatform.ANDROID) {
                val session = devices.session.value!!
                println("Phone path: ${session.capabilities.backend}, frame ${session.frames.value?.width}x${session.frames.value?.height}")
                assertEquals("adb (video)", session.capabilities.backend)
                // One capture per phone: another user of the same phone gets the same stream.
                val phoneAdb = devices.android.adbFor(device)!!
                val shared = dev.dockside.device.android.PhoneScreens.getInstance().acquire(phoneAdb)
                try {
                    assertEquals("video", shared.mode)
                    val seq = session.frames.value!!.seq
                    devices.input { it.touch(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.DOWN, listOf(dev.dockside.device.TouchPoint(0.5, 0.75)))) }
                    for (step in 1..10) devices.input { it.touch(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.MOVE, listOf(dev.dockside.device.TouchPoint(0.5, 0.75 - step * 0.04)))) }
                    devices.input { it.touch(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.UP, listOf(dev.dockside.device.TouchPoint(0.5, 0.35)))) }
                    waitUntil(2_000) { false }
                    println("Phone path: ${session.frames.value!!.seq - seq} frames in 2 s while dragging; mode ${shared.mode}")
                    assertTrue("frames while dragging", session.frames.value!!.seq - seq >= 5)
                } finally {
                    dev.dockside.device.android.PhoneScreens.getInstance().release(shared)
                }
                show("FormLab")
                fun find(text: String? = null, id: String? = null): dev.dockside.device.TouchPoint {
                    val raw = runBlocking { bridge.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { id?.let { put("id", JsonPrimitive(it)) }; text?.let { put("text", JsonPrimitive(it)) } }) }!!.jsonObject
                    return dev.dockside.device.TouchPoint(raw["x"]!!.jsonPrimitive.content.toDouble(), raw["y"]!!.jsonPrimitive.content.toDouble())
                }
                fun tap(at: dev.dockside.device.TouchPoint) {
                    devices.input { it.touch(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.DOWN, listOf(at))) }
                    waitUntil(80) { false }
                    devices.input { it.touch(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.UP, listOf(at))) }
                    waitUntil(1_500) { false }
                }
                tap(find(id = "name-field"))
                devices.input { it.key(dev.dockside.device.KeyInput.Text("Ada Lovelace")) }
                waitUntil(1_500) { false }
                tap(find(text = "Save"))
                val labels = runBlocking { a11y.audit() }!!.focus.map { it.label }
                println("Phone path: $labels")
                assertTrue("typed and saved through adb", "Saved: Ada Lovelace" in labels)
                val before = session.frames.value!!.seq
                waitUntil(3_000) { false }
                assertTrue("frames keep coming", session.frames.value!!.seq > before)
            }
            if (part("mirror")) {
                // The same app on the other platform's device, on the same bundler.
                val otherPlatform = if (platform == DevicePlatform.IOS) DevicePlatform.ANDROID else DevicePlatform.IOS
                val other = devices.devices.value.first { it.platform == otherPlatform && it.running && !it.id.startsWith("device:") && !it.id.startsWith("phone:") } // never a physical phone or iPad
                val port = MetroService.getInstance(project).port!!
                val identity = runner.identity!!
                val adb = if (otherPlatform == DevicePlatform.ANDROID) devices.android.adbFor(other)!! else null
                runBlocking {
                    if (adb != null) {
                        adb.reverse(port)
                        adb.setDebugHttpHost(identity.androidPackage!!, "localhost:$port")
                        adb.launch(identity.androidPackage!!)
                    } else {
                        runCatching { dev.dockside.device.ios.Simctl.terminate(other.id, identity.iosBundleId!!) }
                        dev.dockside.device.ios.Simctl.launch(other.id, identity.iosBundleId!!, listOf("-RCT_jsLocation", "127.0.0.1:$port"))
                    }
                }
                runBlocking { previews.close() }
                fun androidLabels() = runBlocking { dev.dockside.a11y.NativeAccessibility.read(other, adb) }.orEmpty().map { it.label.lowercase() }
                waitUntil(180_000) { androidLabels().any { it == "click me" } }
                println("Mirror: the other device shows ${androidLabels()}")
                // The instant replay, as the device window starts it.
                val replay = dev.dockside.recording.RecordingService.getInstance(project)
                runBlocking { devices.startMirror(other) }
                // As the device panel does when a mirror starts.
                val mirrorApp = dev.dockside.runtime.MirrorBridge.getInstance(project)
                dev.dockside.testing.MirrorService.getInstance(project)
                waitUntil(30_000) { mirrorApp.state.value is dev.dockside.runtime.BridgeState.Connected }
                waitUntil(5_000) { devices.mirror.value?.frames?.value != null }
                // The emulator stalls for a few seconds as its screen stream starts (and after a reload):
                // until the mirrored app has answered quickly for a few seconds.
                run {
                    val c = kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(0.5)); put("y", JsonPrimitive(0.3)) }
                    var fast = 0
                    waitUntil(30_000) {
                        val t = System.currentTimeMillis()
                        runBlocking { runCatching { mirrorApp.callAsync("mirrorElementAt", c) } }
                        if (System.currentTimeMillis() - t < 60) fast++ else fast = 0
                        Thread.sleep(150)
                        fast >= 12
                    }
                }
                assertTrue("the second screen streams", devices.mirror.value?.frames?.value != null)
                // Both runtimes on the direct socket, the main app reporting its presses.
                val mirrorService0 = dev.dockside.testing.MirrorService.getInstance(project)
                waitUntil(20_000) { bridge.direct && mirrorApp.direct && mirrorService0.reportsPresses }
                println("Mirror: direct sockets main ${bridge.direct} mirror ${mirrorApp.direct}; presses reported ${mirrorService0.reportsPresses}")
                println("Mirror: mirror runtime connected ${runBlocking { runCatching { mirrorApp.evaluate("globalThis.__DOCKSIDE_RUNTIME__.connected()") } }}; reverse ${runBlocking { adb?.run("reverse", "--list")?.stdout }}")
                println("Mirror: observe answers ${runBlocking { runCatching { bridge.callAsync("mirrorObserve", kotlinx.serialization.json.buildJsonObject { put("on", JsonPrimitive(true)) }) } }}")
                assertTrue("the main app is on the direct socket", bridge.direct)
                assertTrue("the mirrored app is on the direct socket", mirrorApp.direct)
                assertTrue("the main app reports its presses", mirrorService0.reportsPresses)
                // The mirror on another screen: a press waits for it to be sent to the main device's.
                runBlocking { mirrorApp.callAsync("routerOpenPath", kotlinx.serialization.json.buildJsonObject { put("path", JsonPrimitive("/explore")) }) }
                waitUntil(2_000) { false }
                val button = runBlocking { bridge.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { put("text", JsonPrimitive("click me")) }) }!!.jsonObject
                val at = dev.dockside.device.TouchPoint(button["x"]!!.jsonPrimitive.content.toDouble(), button["y"]!!.jsonPrimitive.content.toDouble())
                val before = runBlocking { a11y.audit() }!!.focus.map { it.label }
                println("Mirror: iOS before $before")
                // As the device panel does: the touch to the main device, the mirror service for the second.
                val mirrorService = dev.dockside.testing.MirrorService.getInstance(project)
                for (phase in listOf(dev.dockside.device.TouchPhase.DOWN, dev.dockside.device.TouchPhase.UP)) {
                    val e = dev.dockside.device.TouchEvent(phase, listOf(at))
                    devices.input(mirror = false) { it.touch(e) }
                    mirrorService.onTouch(e)
                    waitUntil(100) { false }
                }
                waitUntil(4_000) { false }
                println("Mirror: ${mirrorService.lastOutcome} in ${mirrorService.lastLatencyMs} ms after the finger lifted (mirror sent back to the screen first)")
                mirrorService.lastPress?.let { press ->
                    println("Mirror: pressed ${press.toString().take(1200)}")
                    println("Mirror: mirror route ${runBlocking { mirrorApp.callAsync("routerState") }.toString().take(300)}")
                    println("Mirror: mirror candidates ${runBlocking { runCatching { mirrorApp.callAsync("mirrorCandidates", kotlinx.serialization.json.buildJsonObject { put("ref", press["ref"]!!) }) } }.toString().take(800)}")
                    println("Mirror: mirror element under click me ${runBlocking { runCatching { mirrorApp.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { put("text", JsonPrimitive("click me")) }) } }}")
                }
                assertTrue("the button tap went by component", mirrorService.lastOutcome?.contains("same component") == true)
                val ios = runBlocking { a11y.audit() }!!.focus.map { it.label }
                val androidAfter = androidLabels()
                println("Mirror: iOS after $ios; Android after $androidAfter")
                assertTrue("iOS counted the tap", "1" in ios)
                assertTrue("the other device counted the same tap", "1" in androidAfter)

                // The shop: a tap by component (the heart has no label), then a flung scroll.
                assertTrue("the mirrored app is connected", mirrorApp.state.value is dev.dockside.runtime.BridgeState.Connected)
                fun find(b: dev.dockside.runtime.AppBridge, text: String) = runBlocking {
                    runCatching { b.callAsync("findElement", kotlinx.serialization.json.buildJsonObject { put("text", JsonPrimitive(text)) }) }.getOrNull()
                } as? kotlinx.serialization.json.JsonObject
                fun tapOn(b: dev.dockside.runtime.AppBridge, text: String) {
                    val at = find(b, text) ?: return
                    val p = dev.dockside.device.TouchPoint(at["x"]!!.jsonPrimitive.content.toDouble(), at["y"]!!.jsonPrimitive.content.toDouble())
                    for (phase in listOf(dev.dockside.device.TouchPhase.DOWN, dev.dockside.device.TouchPhase.UP)) {
                        val e = dev.dockside.device.TouchEvent(phase, listOf(p))
                        if (b === bridge) devices.input(mirror = false) { it.touch(e) } else runBlocking { devices.mirror.value?.touch(e) }
                        waitUntil(60) { false }
                    }
                    waitUntil(600) { false }
                }

                // Look-alikes: five accordions of the same component. Tapping "Animations" must open
                // "Animations" on the mirror too, not the one at the same place in a different order.
                for (b in listOf(bridge, mirrorApp)) runBlocking { b.callAsync("routerOpenPath", kotlinx.serialization.json.buildJsonObject { put("path", JsonPrimitive("/explore")) }) }
                waitUntil(15_000) { find(bridge, "Animations") != null && find(mirrorApp, "Animations") != null }
                // Whether a text fragment is shown (the accordions' texts are nested spans findElement does not match).
                fun shows(b: dev.dockside.runtime.AppBridge, fragment: String): Boolean = runBlocking {
                    b.evaluate("""(() => { const h = globalThis.__REACT_DEVTOOLS_GLOBAL_HOOK__; let found = false;
                        h.renderers.forEach((_, id) => h.getFiberRoots(id).forEach(r => { const s = [r.current]; while (s.length && !found) { const f = s.pop();
                        if (f.tag === 6 && typeof f.memoizedProps === 'string' && f.memoizedProps.includes(${JsonPrimitive(fragment)})) found = true;
                        if (f.sibling) s.push(f.sibling); if (f.child) s.push(f.child); } })); return found; })()""")
                }.toString() == "true"
                val animationsText = "example of an animated component"
                val platformsText = "You can open this project on Android"
                // All closed first (each device on its own; an earlier run may have left some open).
                for (b in listOf(bridge, mirrorApp)) {
                    if (shows(b, animationsText)) tapOn(b, "Animations")
                    if (shows(b, platformsText)) tapOn(b, "Android, iOS, and web support")
                }
                assertTrue("all closed", listOf(bridge, mirrorApp).all { !shows(it, animationsText) && !shows(it, platformsText) })
                val animations = find(bridge, "Animations")!!
                val animationsAt = dev.dockside.device.TouchPoint(animations["x"]!!.jsonPrimitive.content.toDouble(), animations["y"]!!.jsonPrimitive.content.toDouble())
                for (phase in listOf(dev.dockside.device.TouchPhase.DOWN, dev.dockside.device.TouchPhase.UP)) {
                    val e = dev.dockside.device.TouchEvent(phase, listOf(animationsAt))
                    devices.input(mirror = false) { it.touch(e) }
                    mirrorService.onTouch(e)
                    waitUntil(100) { false }
                }
                waitUntil(4_000) { shows(mirrorApp, animationsText) }
                println("Mirror: accordion ${mirrorService.lastOutcome}; main open ${shows(bridge, animationsText)}, mirror Animations open ${shows(mirrorApp, animationsText)}, mirror platforms open ${shows(mirrorApp, platformsText)}")
                assertTrue("main opened Animations", shows(bridge, animationsText))
                assertTrue("the mirror opened Animations", shows(mirrorApp, animationsText))
                assertTrue("and not another one", !shows(mirrorApp, platformsText))
                // Closed again, on both (mirrored).
                for (phase in listOf(dev.dockside.device.TouchPhase.DOWN, dev.dockside.device.TouchPhase.UP)) {
                    val e = dev.dockside.device.TouchEvent(phase, listOf(animationsAt))
                    devices.input(mirror = false) { it.touch(e) }
                    mirrorService.onTouch(e)
                    waitUntil(100) { false }
                }
                waitUntil(2_000) { false }

                // A screen change on the main device alone (as a native tab or back button makes, which
                // look different on each platform): the mirror follows it.
                runBlocking { bridge.callAsync("routerOpenPath", kotlinx.serialization.json.buildJsonObject { put("path", JsonPrimitive("/shop")) }) }
                waitUntil(8_000) { find(mirrorApp, "Cat Food") != null }
                println("Mirror: main alone went to the shop: ${mirrorService.lastOutcome}")
                assertTrue("the mirror followed the main device's screen change", find(mirrorApp, "Cat Food") != null)
                waitUntil(30_000) { find(bridge, "Cat Food") != null && find(mirrorApp, "Cat Food") != null }
                // Both lists from the top (an earlier run may have left them scrolled).
                for (b in listOf(bridge, mirrorApp)) runBlocking {
                    val list = runCatching { b.callAsync("mirrorScrollAt", kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(0.5)); put("y", JsonPrimitive(0.6)) }) }.getOrNull() as? kotlinx.serialization.json.JsonObject
                    if (list != null) b.callAsync("mirrorScrollLike", kotlinx.serialization.json.JsonObject(list + ("offset" to JsonPrimitive(0)) + ("anchor" to kotlinx.serialization.json.JsonNull)))
                }
                waitUntil(500) { false }
                fun send(vararg points: Pair<dev.dockside.device.TouchPhase, dev.dockside.device.TouchPoint>, gap: Long = 16) {
                    for ((phase, p) in points) {
                        val e = dev.dockside.device.TouchEvent(phase, listOf(p))
                        devices.input(mirror = false) { it.touch(e) }
                        mirrorService.onTouch(e)
                        waitUntil(gap) { false }
                    }
                }
                // No favourites left from an earlier run, on either device (taps not mirrored), so the
                // first heart is the first product's on both.
                for ((b, deviceTap) in listOf<Pair<dev.dockside.runtime.AppBridge, (dev.dockside.device.TouchEvent) -> Unit>>(
                    bridge to { e -> devices.input(mirror = false) { it.touch(e) } },
                    mirrorApp to { e -> runBlocking { devices.mirror.value?.touch(e) } },
                )) {
                    repeat(12) {
                        val on = find(b, "♥") ?: return@repeat
                        val p = dev.dockside.device.TouchPoint(on["x"]!!.jsonPrimitive.content.toDouble(), on["y"]!!.jsonPrimitive.content.toDouble())
                        deviceTap(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.DOWN, listOf(p)))
                        waitUntil(60) { false }
                        deviceTap(dev.dockside.device.TouchEvent(dev.dockside.device.TouchPhase.UP, listOf(p)))
                        waitUntil(400) { false }
                    }
                }
                assertTrue("no favourites before the heart tap", find(bridge, "♥") == null && find(mirrorApp, "♥") == null)
                val heartAt = find(bridge, "♡")!!
                val heart = dev.dockside.device.TouchPoint(heartAt["x"]!!.jsonPrimitive.content.toDouble(), heartAt["y"]!!.jsonPrimitive.content.toDouble())
                // Diagnostics: the element under the heart on the main device, and where the mirror finds it.
                val element = runBlocking { bridge.callAsync("mirrorElementAt", kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(heart.x)); put("y", JsonPrimitive(heart.y)) }) }
                println("Mirror: element ${element.toString().take(1500)}")
                val located = element?.let { runBlocking { mirrorApp.callAsync("mirrorLocate", it) } }
                println("Mirror: located $located")
                println("Mirror: routes ${runBlocking { bridge.callAsync("routerState") }.toString().take(300)} / ${runBlocking { mirrorApp.callAsync("routerState") }.toString().take(300)}")
                send(dev.dockside.device.TouchPhase.DOWN to heart, dev.dockside.device.TouchPhase.UP to heart, gap = 120)
                waitUntil(6_000) { find(bridge, "♥") != null && find(mirrorApp, "♥") != null }
                println("Mirror: heart ${mirrorService.lastOutcome} in ${mirrorService.lastLatencyMs} ms")
                assertTrue("a tap that re-renders follows quickly", mirrorService.lastLatencyMs in 0..350)
                assertTrue("main favourited", find(bridge, "♥") != null)
                assertTrue("mirror favourited the same product", find(mirrorApp, "♥") != null)
                assertEquals("the mirror confirmed the press", dev.dockside.testing.MirrorSync.InSync, mirrorService.sync.value)

                // A fast fling: the two devices scroll different distances; the mirror is then lined up.
                val from = dev.dockside.device.TouchPoint(0.5, 0.8)
                val steps = (0..8).map { dev.dockside.device.TouchPhase.MOVE to dev.dockside.device.TouchPoint(0.5, 0.8 - it * 0.06) }
                val point = kotlinx.serialization.json.buildJsonObject { put("x", JsonPrimitive(0.5)); put("y", JsonPrimitive(0.6)) }
                fun mirrorOffset() = (runBlocking { runCatching { mirrorApp.callAsync("mirrorScrollAt", point) }.getOrNull() } as? kotlinx.serialization.json.JsonObject)?.get("offset")?.jsonPrimitive?.content?.toDouble()?.toInt()
                val mirrorStart = mirrorOffset() ?: 0
                // The drag: the mirror follows while the finger is still down.
                send(dev.dockside.device.TouchPhase.DOWN to from, *steps.toTypedArray(), gap = 40)
                val whileDragging = mirrorOffset() ?: 0
                send(dev.dockside.device.TouchPhase.UP to dev.dockside.device.TouchPoint(0.5, 0.3), gap = 1)
                // The coast after the finger lifts: the mirror keeps moving with it.
                val coasting = (1..10).map { waitUntil(80) { false }; mirrorOffset() ?: -1 }
                println("Mirror: mirror offset from $mirrorStart, $whileDragging while dragging, then $coasting while coasting")
                assertTrue("the mirror follows during the drag", whileDragging - mirrorStart > 40)
                waitUntil(8_000) { mirrorService.lastOutcome == "scroll followed to the same row" }
                waitUntil(300) { false }
                val here = runBlocking { bridge.callAsync("mirrorScrollAt", point) }!!.jsonObject
                val there = runBlocking { mirrorApp.callAsync("mirrorScrollAt", point) }!!.jsonObject
                fun brief(o: kotlinx.serialization.json.JsonObject) = "offset ${o["offset"]} anchor ${(o["anchor"] as? kotlinx.serialization.json.JsonObject)?.let { a -> "${a["ref"]!!.jsonObject["path"]!!.toString().takeLast(80)} delta ${a["delta"]}" }}"
                println("Mirror: ${mirrorService.lastOutcome}; main ${brief(here)}; mirror ${brief(there)}")
                assertTrue("the main list scrolled", here["offset"]!!.jsonPrimitive.content.toDouble() > 50)
                val hereRow = here["anchor"]!!.jsonObject
                val thereRow = there["anchor"]!!.jsonObject
                // The paths differ by platform wrappers (Android's refresh control); the row is the list cell's key.
                fun cell(row: kotlinx.serialization.json.JsonObject) = (row["ref"]!!.jsonObject["path"] as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.content }.last { it.startsWith("CellRenderer#") }
                assertEquals("the same row is at the top", cell(hereRow), cell(thereRow))
                assertTrue("at the same distance from the top", kotlin.math.abs(hereRow["delta"]!!.jsonPrimitive.content.toDouble() - thereRow["delta"]!!.jsonPrimitive.content.toDouble()) < 24)

                // A flick, then another touch while the list still coasts: the mirror must not stall
                // (it used to wait for the first scroll to end, which never came).
                send(dev.dockside.device.TouchPhase.DOWN to dev.dockside.device.TouchPoint(0.5, 0.3), *(0..6).map { dev.dockside.device.TouchPhase.MOVE to dev.dockside.device.TouchPoint(0.5, 0.3 + it * 0.07) }.toTypedArray(), gap = 16)
                send(dev.dockside.device.TouchPhase.UP to dev.dockside.device.TouchPoint(0.5, 0.8), gap = 60)
                send(dev.dockside.device.TouchPhase.DOWN to dev.dockside.device.TouchPoint(0.5, 0.5), *(0..4).map { dev.dockside.device.TouchPhase.MOVE to dev.dockside.device.TouchPoint(0.5, 0.5 - it * 0.05) }.toTypedArray(), gap = 16)
                send(dev.dockside.device.TouchPhase.UP to dev.dockside.device.TouchPoint(0.5, 0.3), gap = 1)
                val queued = System.currentTimeMillis()
                runBlocking { kotlinx.coroutines.withTimeoutOrNull(10_000) { mirrorService.idle() } }
                val stall = System.currentTimeMillis() - queued
                println("Mirror: after a flick and a touch while coasting, the mirror's queue was free in $stall ms")
                assertTrue("no stall after touching a coasting list", stall < 1500)
                waitUntil(8_000) { mirrorService.lastOutcome == "scroll followed to the same row" }
                waitUntil(500) { false }

                // Resync: the mirror's list moved on its own, then brought back in line.
                runBlocking { mirrorApp.callAsync("mirrorScrollLike", kotlinx.serialization.json.JsonObject(there + ("offset" to JsonPrimitive(0)) + ("anchor" to kotlinx.serialization.json.JsonNull))) }
                waitUntil(400) { false }
                mirrorService.resync()
                waitUntil(5_000) { mirrorService.lastOutcome?.startsWith("resynced") == true }
                waitUntil(300) { false }
                val resynced = runBlocking { mirrorApp.callAsync("mirrorScrollAt", point) }!!.jsonObject
                val mainNow = runBlocking { bridge.callAsync("mirrorScrollAt", point) }!!.jsonObject
                println("Mirror: ${mirrorService.lastOutcome}; main ${brief(mainNow)}; mirror ${brief(resynced)}")
                assertEquals("resync puts the same row at the top", cell(mainNow["anchor"]!!.jsonObject), cell(resynced["anchor"]!!.jsonObject))

                // The example app's header is drawn by React, the same on both: into a product and back
                // with its back button, mirrored as the same component.
                fun path(b: dev.dockside.runtime.AppBridge) = (runBlocking { runCatching { b.callAsync("routerState") }.getOrNull() } as? kotlinx.serialization.json.JsonObject)
                    ?.get("current")?.jsonObject?.get("path")?.jsonPrimitive?.content
                fun mirroredTap(text: String) {
                    val at = find(bridge, text) ?: error("$text is not on the main screen")
                    val p = dev.dockside.device.TouchPoint(at["x"]!!.jsonPrimitive.content.toDouble(), at["y"]!!.jsonPrimitive.content.toDouble())
                    send(dev.dockside.device.TouchPhase.DOWN to p, dev.dockside.device.TouchPhase.UP to p, gap = 80)
                }
                // Both lists back at the top, where the first product is.
                for (b in listOf(bridge, mirrorApp)) runBlocking {
                    val list = runCatching { b.callAsync("mirrorScrollAt", point) }.getOrNull() as? kotlinx.serialization.json.JsonObject
                    if (list != null) b.callAsync("mirrorScrollLike", kotlinx.serialization.json.JsonObject(list + ("offset" to JsonPrimitive(0)) + ("anchor" to kotlinx.serialization.json.JsonNull)))
                }
                waitUntil(3_000) { find(bridge, "Cat Food") != null && find(mirrorApp, "Cat Food") != null }
                val product = "Cat Food"
                mirroredTap(product)
                waitUntil(6_000) { path(bridge)?.startsWith("/shop/") == true && path(mirrorApp) == path(bridge) }
                println("Mirror: into $product: ${mirrorService.lastOutcome}; main ${path(bridge)}, mirror ${path(mirrorApp)}")
                assertEquals("both on the same product", path(bridge), path(mirrorApp))
                waitUntil(1_500) { find(bridge, "‹ Back") != null }
                waitUntil(1_000) { false } // the screen slides in; the button is where it is found once it has
                mirroredTap("‹ Back")
                waitUntil(6_000) { path(bridge) == "/shop" && path(mirrorApp) == "/shop" }
                println("Mirror: back: ${mirrorService.lastOutcome}; main ${path(bridge)}, mirror ${path(mirrorApp)}")
                assertTrue("the back button went by component", mirrorService.lastOutcome?.contains("same component") == true)
                assertEquals("both back on the shop", "/shop", path(mirrorApp))
                println("Mirror: instant replay holds ${replay.replaySize / 1024} KB")
                assertTrue("the replay fills", replay.replaySize > 0)
                assertTrue("within its budget", replay.replaySize <= dev.dockside.recording.RecordingService.MAX_REPLAY_BYTES)
                devices.stopMirror()
                // No port forward left behind on the device that was mirrored to.
                if (adb != null) {
                    val socketPort = dev.dockside.runtime.RuntimeSockets.getInstance().port
                    fun forwards() = runBlocking { adb.run("reverse", "--list").stdout }
                    waitUntil(5_000) { "tcp:$socketPort " !in forwards() + " " }
                    println("Mirror: forwards after stopping (socket port $socketPort): ${forwards().lines().filter { it.isNotBlank() }}")
                    assertFalse("the socket's port forward is removed", forwards().lines().any { it.trim().endsWith("tcp:$socketPort") })
                }
            }
            if (part("l10n")) {
                val l10n = dev.dockside.l10n.LocalizationService.getInstance(project)
                show("LocaleLab")
                println("L10n: texts ${runBlocking { l10n.texts() }}")
                fun frames() = (runBlocking { bridge.callAsync("layoutSnapshot", timeoutMillis = 30_000) } as kotlinx.serialization.json.JsonObject)["texts"]!!.let { it as kotlinx.serialization.json.JsonArray }.filter { "Continue" in it.toString() || "Çöñ" in it.toString() }.toString()
                println("L10n: before ${frames()}")
                runBlocking { l10n.setPseudo(true) }
                waitUntil(1_500) { false }
                println("L10n: pseudo ${frames()}")
                runBlocking { l10n.setPseudo(false) }
                waitUntil(1_000) { false }
                val layout = runBlocking { l10n.pseudoLayout() }
                layout.forEach { println("L10n: ${it.rule} ${it.message}") }
                assertTrue("Continue is cut off with longer text", layout.any { "Continue" in it.message || "Çöñţîñûé" in it.message })
                assertTrue("pseudo text taken away", "Continue" in runBlocking { l10n.texts() })
                val before = runBlocking { deviceSettings.appLocale() }
                val same = runBlocking { l10n.untranslated("fr-FR") }
                println("L10n: not translated $same; app locale before $before after ${runBlocking { deviceSettings.appLocale() }}")
                assertTrue("Settings is not translated", "Settings" in same)
                assertFalse("the greeting is", "Good morning" in same)
                assertEquals("language put back", before, runBlocking { deviceSettings.appLocale() })
                val end = runBlocking { l10n.texts() }
                assertTrue("English again: $end", "Good morning" in end)
            }
        } finally {
            runCatching { runBlocking { previews.close() } }
            MetroService.getInstance(project).stop()
            settings.metroPort = 0
        }
    }

    /** The value [promiseExpression] resolves to (Hermes' Runtime.evaluate does not await promises). */
    private fun settled(promiseExpression: String, timeoutMs: Long = 60_000): String {
        val bridge = RuntimeBridge.getInstance(project)
        runBlocking { bridge.evaluate("globalThis.__docksideSettled = undefined; Promise.resolve($promiseExpression).then((v) => { globalThis.__docksideSettled = String(v); }, (e) => { globalThis.__docksideSettled = 'rejected ' + e; }); true") }
        var value: String? = null
        waitUntil(timeoutMs) {
            value = runBlocking { bridge.evaluate("globalThis.__docksideSettled === undefined ? null : globalThis.__docksideSettled") }?.let { (it as? JsonPrimitive)?.contentOrNull }
            value != null
        }
        return value ?: error("$promiseExpression did not settle")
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
