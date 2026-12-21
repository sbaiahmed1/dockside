package dev.dockside.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.network.NetworkService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The Network panel's Initiator tab lists the stack that made a request and selects the project's frame. */
class NetworkInitiatorPanelTest : BasePlatformTestCase() {
    fun testTheEmptyTabSaysWhyForEachRequest() {
        val panel = NetworkPanel(project, testRootDisposable)
        val service = NetworkService.getInstance(project.dockside)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        fun shows(url: String, text: String) {
            val deadline = System.currentTimeMillis() + 5_000
            do {
                panel.showForTest(url, 4)
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(20)
            } while (System.currentTimeMillis() < deadline && panel.initiatorEmptyForTest() != text)
            assertEquals(text, panel.initiatorEmptyForTest())
        }
        service.receiveForTest("Network.requestWillBeSent", Json.parseToJsonElement(
            """{"requestId":"r","type":"Fetch","request":{"url":"https://api.example.com/plain","method":"GET"}}""").jsonObject)
        service.receiveForTest("Network.webSocketCreated", Json.parseToJsonElement("""{"requestId":"w","url":"wss://api.example.com/live"}""").jsonObject)
        // None has a stack: only the reason changes.
        shows("/plain", "No call stack for this request")
        shows("/live", "WebSocket connections show no initiator")
        shows("/plain", "No call stack for this request")
    }

    fun testTheInitiatorTabShowsTheStack() {
        val panel = NetworkPanel(project, testRootDisposable)
        val service = NetworkService.getInstance(project.dockside)
        val root = project.basePath!!
        val event = Json.parseToJsonElement("""
            {"requestId":"fetch-9","type":"Fetch","request":{"url":"https://api.example.com/users","method":"GET"},
             "initiator":{"type":"script","stack":{"callFrames":[
               {"functionName":"fetchJson","url":"$root/node_modules/ky/index.js","lineNumber":9,"columnNumber":2},
               {"functionName":"loadUsers","url":"$root/src/api/users.ts","lineNumber":41,"columnNumber":10}]}}}""").jsonObject
        // The panel starts listening on the EDT; then the request arrives.
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        service.receiveForTest("Network.requestWillBeSent", event)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && panel.initiatorForTest().first.isEmpty()) {
            panel.showForTest("api.example.com/users", 4)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(50)
        }
        val (rows, selected) = panel.initiatorForTest()
        assertEquals(listOf("fetchJson $root/node_modules/ky/index.js:10", "loadUsers $root/src/api/users.ts:42"), rows)
        assertEquals("the project's own frame is selected", 1, selected)
        System.getenv("DOCKSIDE_RENDER_DIR")?.let { dir ->
            val frame = javax.swing.JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(900, 520); addNotify(); validate() }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val image = java.awt.image.BufferedImage(900, 520, java.awt.image.BufferedImage.TYPE_INT_RGB)
            frame.contentPane.paint(image.graphics)
            javax.imageio.ImageIO.write(image, "png", java.io.File(dir, "network-initiator.png"))
            frame.dispose()
        }
    }
}
