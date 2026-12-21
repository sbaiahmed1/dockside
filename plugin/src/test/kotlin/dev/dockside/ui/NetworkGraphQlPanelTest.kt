package dev.dockside.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.network.NetworkService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** The Network panel names GraphQL requests by operation, finds them by it, and shows GraphQL errors as failures. */
class NetworkGraphQlPanelTest : BasePlatformTestCase() {
    fun testGraphQlRequests() {
        val panel = NetworkPanel(project, testRootDisposable)
        val service = NetworkService.getInstance(project.dockside)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val handle = NetworkService::class.java.declaredMethods.first { it.name.startsWith("handle") && it.parameterCount == 3 }.apply { isAccessible = true }
        fun send(method: String, json: String) = handle.invoke(service, method, Json.parseToJsonElement(json).jsonObject, false)
        val url = "https://api.example.com/graphql"
        for ((id, body) in listOf("g1" to """{\"operationName\":\"GetUser\",\"query\":\"query GetUser(${'$'}id: ID!) { user(id: ${'$'}id) { name } }\",\"variables\":{\"id\":7}}""",
                                  "g2" to """{\"query\":\"mutation AddTodo { add { id } }\"}""")) {
            send("Network.requestWillBeSent", """{"requestId":"$id","type":"Fetch","request":{"url":"$url","method":"POST","postData":"$body"}}""")
            send("Network.responseReceived", """{"requestId":"$id","response":{"status":200,"statusText":"OK","headers":{},"mimeType":"application/json"}}""")
        }
        send("Network.loadingFinished", """{"requestId":"g1","body":"{\"data\":{\"user\":null},\"errors\":[{\"message\":\"Not authorised\"}]}"}""")
        send("Network.loadingFinished", """{"requestId":"g2","body":"{\"data\":{\"add\":{\"id\":1}}}"}""")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(listOf("200 GetUser (failed)", "200 AddTodo"), panel.rowsForTest())
        assertEquals(listOf("200 AddTodo"), panel.rowsForTest("addto"))
        panel.rowsForTest("")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        System.getenv("DOCKSIDE_RENDER_DIR")?.let { dir ->
            panel.showForTest(url, 0)
            val frame = javax.swing.JFrame().apply { rootPane.glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane); contentPane.add(panel); setSize(900, 560); addNotify(); validate() }
            repeat(3) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(100) }
            panel.rowsForTest("GetUser")
            panel.showForTest("graphql", 0)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val image = java.awt.image.BufferedImage(900, 560, java.awt.image.BufferedImage.TYPE_INT_RGB)
            frame.contentPane.paint(image.graphics)
            javax.imageio.ImageIO.write(image, "png", java.io.File(dir, "network-graphql.png"))
            frame.dispose()
        }
    }
}
