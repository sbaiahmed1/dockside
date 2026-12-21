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
        sendGraphQl(service)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(listOf("200 GetUser (failed)", "200 AddTodo"), panel.rowsForTest())
        assertEquals(listOf("200 AddTodo"), panel.rowsForTest("addto"))
        // An operation without a name is found by what its row says.
        sendNetworkEvent(service, "Network.requestWillBeSent", """{"requestId":"g3","type":"Fetch","request":{"url":"$GRAPHQL_URL","method":"POST","postData":"{\"query\":\"{ me { id } }\"}"}}""")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(listOf("- (anonymous query)"), panel.rowsForTest("(anonymous query"))
    }
}

internal const val GRAPHQL_URL = "https://api.example.com/graphql"

internal fun sendNetworkEvent(service: NetworkService, method: String, json: String) {
    // handle() is internal to core.
    NetworkService::class.java.declaredMethods.first { it.name.startsWith("handle") && it.parameterCount == 3 }
        .apply { isAccessible = true }.invoke(service, method, Json.parseToJsonElement(json).jsonObject, false)
}

/** Two GraphQL requests: GetUser, answered 200 with an error, and AddTodo, answered 200. */
internal fun sendGraphQl(service: NetworkService) {
    for ((id, body) in listOf("g1" to """{\"operationName\":\"GetUser\",\"query\":\"query GetUser(${'$'}id: ID!) { user(id: ${'$'}id) { name } }\",\"variables\":{\"id\":7}}""",
                              "g2" to """{\"query\":\"mutation AddTodo { add { id } }\"}""")) {
        sendNetworkEvent(service, "Network.requestWillBeSent", """{"requestId":"$id","type":"Fetch","request":{"url":"$GRAPHQL_URL","method":"POST","postData":"$body"}}""")
        sendNetworkEvent(service, "Network.responseReceived", """{"requestId":"$id","response":{"status":200,"statusText":"OK","headers":{},"mimeType":"application/json"}}""")
    }
    sendNetworkEvent(service, "Network.loadingFinished", """{"requestId":"g1","body":"{\"data\":{\"user\":null},\"errors\":[{\"message\":\"Not authorised\"}]}"}""")
    sendNetworkEvent(service, "Network.loadingFinished", """{"requestId":"g2","body":"{\"data\":{\"add\":{\"id\":1}}}"}""")
}
