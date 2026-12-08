package dev.dockside.components

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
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
 * The Components tab against `examples/expo-app`: the tree, a component's details, editing hook
 * state and props (checked on what the app renders), highlighting, and picking on the device.
 * Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest).
 */
class ComponentsIntegrationTest : BasePlatformTestCase() {
    fun testTreeDetailsAndEditing() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        val settings = DocksideSettings.getInstance(project).state
        settings.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        settings.metroPort = 8093
        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }
        DebugService.getInstance(project).autoAttach = false
        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        val bridge = RuntimeBridge.getInstance(project)
        val components = ComponentTreeService.getInstance(project)
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}", runner.state.value is RunState.Launched)
            waitUntil(120_000) { bridge.state.value is BridgeState.Connected && runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            dev.dockside.router.RouterService.getInstance(project).open("/")
            waitUntil(3_000) { false }

            // The tree.
            components.setWatching(this, true)
            waitUntil(20_000) { components.tree.value?.let { find(it.roots, "HomeScreen") } != null }
            val tree = components.tree.value
            assertNotNull("component tree", tree)
            val home = find(tree!!.roots, "HomeScreen")
            assertNotNull("HomeScreen in ${tree.roots.map { it.name }}", home)
            val hintRows = all(home!!.children, "HintRow")
            assertEquals("HintRow components", 3, hintRows.size)
            println("Tree: ${count(tree.roots)} components; HomeScreen has ${hintRows.size} HintRows")

            // Details: hooks and source.
            val homeDetails = runBlocking { components.details(home.id) }!!
            val state = homeDetails.hooks.firstOrNull { it.kind == "State" }
            assertNotNull("HomeScreen state hook in ${homeDetails.hooks.map { it.kind }}", state)
            println("HomeScreen: hooks=${homeDetails.hooks.map { "${it.kind}=${it.value.preview}" }} source=${homeDetails.location}")
            assertTrue("HomeScreen source: ${homeDetails.location}", homeDetails.location?.file?.endsWith("src/app/index.tsx") == true)
            val countText = findCountText(components, home)
            assertNotNull("the Text rendering the count", countText)
            assertEquals(state!!.value.preview, textChildren(components, countText!!))

            // Edit hook state: the rendered count follows.
            assertTrue("hook state edited", runBlocking { components.edit(home.id, EditTarget.Hook(state.index), emptyList(), JsonPrimitive(5)) })
            waitUntil(5_000) { textChildren(components, countText) == "5" }
            assertEquals("count shown after editing state", "5", textChildren(components, countText))

            // Edit a prop: the rendered title follows.
            val firstRow = hintRows.first()
            val rowDetails = runBlocking { components.details(firstRow.id) }!!
            assertEquals("\"Try editing\"", rowDetails.props.first { it.name == "title" }.preview)
            assertTrue("prop edited", runBlocking { components.edit(firstRow.id, EditTarget.Prop, listOf(JsonPrimitive("title")), JsonPrimitive("Edited from Dockside")) })
            waitUntil(5_000) { renderedText(components, firstRow).contains("Edited from Dockside") }
            assertTrue("title shown after editing the prop: ${renderedText(components, firstRow)}", renderedText(components, firstRow).contains("Edited from Dockside"))
            waitUntil(1_500) { false } // let the device stream show the new frame
            devices.session.value?.frames?.value?.let {
                javax.imageio.ImageIO.write(it.image, "png", File(File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }, "components-edited-${platform.name.lowercase()}.png"))
            }

            // Highlight: a frame inside the screen.
            components.highlight(firstRow.id)
            waitUntil(5_000) { components.highlight.value != null }
            val rect = components.highlight.value
            assertNotNull("highlight", rect)
            assertTrue("highlight inside the screen: $rect", rect!!.x >= 0 && rect.y > 0.3 && rect.width in 0.3..1.0 && rect.height in 0.01..0.2)
            println("HintRow frame: $rect")

            // Picking on the device gives tree ids.
            val inspection = runBlocking {
                dev.dockside.inspector.InspectorService.getInstance(project).inspectAt(dev.dockside.device.TouchPoint(rect.x + rect.width / 2, rect.y + rect.height / 2))
            }
            val picked = inspection?.components?.mapNotNull { it.id }.orEmpty()
            assertTrue("picked ids include the HintRow: ${inspection?.components?.map { "${it.name}#${it.id}" }}", firstRow.id in picked)
        } finally {
            components.setWatching(this, false)
            // Edits live in the running app only: reload it.
            runCatching { runner.reload() }
            waitUntil(3_000) { false }
            metro.stop()
            settings.metroPort = 0
        }
    }

    /** By name; Expo Router names route components after their file, e.g. `HomeScreen(./index.tsx)`. */
    private fun find(nodes: List<ComponentNode>, name: String): ComponentNode? {
        for (node in nodes) {
            if (node.name == name || node.name.startsWith("$name(")) return node
            find(node.children, name)?.let { return it }
        }
        return null
    }

    private fun all(nodes: List<ComponentNode>, name: String): List<ComponentNode> =
        nodes.flatMap { node -> (if (node.name == name) listOf(node) else emptyList()) + all(node.children, name) }

    private fun count(nodes: List<ComponentNode>): Int = nodes.sumOf { 1 + count(it.children) }

    /** The `Text` directly rendered by HomeScreen whose children are a number (the count). */
    private fun findCountText(components: ComponentTreeService, home: ComponentNode): ComponentNode? =
        all(home.children, "Text").firstOrNull { text -> textChildren(components, text)?.toIntOrNull() != null }

    private fun textChildren(components: ComponentTreeService, text: ComponentNode): String? =
        runBlocking { components.details(text.id) }?.props?.firstOrNull { it.name == "children" }?.preview

    /** The texts rendered under a component. */
    private fun renderedText(components: ComponentTreeService, node: ComponentNode): String =
        all(node.children, "Text").mapNotNull { textChildren(components, it) }.joinToString(" | ")

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
