package dev.dockside.network

import dev.dockside.core.testContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphQlTest {
    private val url = "https://api.example.com/graphql"

    @Test
    fun `reads the operation from a POST body`() {
        assertEquals(listOf(GraphQlOperation("query", "GetUser", """{"id":7}""")),
            GraphQl.operations(url, """{"operationName":"GetUser","query":"query GetUser(${'$'}id: ID!) { user(id: ${'$'}id) { name } }","variables":{"id":7}}"""))
        // The name from the document when operationName is left out; comments before it are skipped.
        assertEquals(GraphQlOperation("mutation", "AddTodo", null), GraphQl.operations(url, """{"query":"# add one\nmutation AddTodo { add { id } }"}""").single())
        assertEquals("query (anonymous)", GraphQl.operations(url, """{"query":"{ me { id } }"}""").single().label)
        assertEquals("subscription OnMessage", GraphQl.operations(url, """{"query":"subscription OnMessage { m }","variables":null}""").single().label)
    }

    @Test
    fun `reads batches, GET requests and persisted queries`() {
        assertEquals(listOf("GetA", "GetB"), GraphQl.operations(url, """[{"query":"query GetA { a }"},{"query":"query GetB { b }"}]""").map { it.name })
        assertEquals(GraphQlOperation("query", "Feed", """{"first":10}"""),
            GraphQl.operations("$url?query=query%20Feed%20%7B%20items%20%7D&variables=%7B%22first%22%3A10%7D", null).single())
        assertEquals(GraphQlOperation(null, "Feed", null),
            GraphQl.operations(url, """{"operationName":"Feed","extensions":{"persistedQuery":{"version":1,"sha256Hash":"abc"}}}""").single())
        assertEquals("Feed", GraphQl.operations("$url?operationName=Feed&extensions=%7B%7D", null).single().label)
    }

    @Test
    fun `other requests are not GraphQL`() {
        assertEquals(emptyList<GraphQlOperation>(), GraphQl.operations("https://api.example.com/users", """{"name":"Ada"}"""))
        assertEquals(emptyList<GraphQlOperation>(), GraphQl.operations("https://api.example.com/search?q=query", null))
        assertEquals(emptyList<GraphQlOperation>(), GraphQl.operations(url, "not json"))
        assertEquals(emptyList<GraphQlOperation>(), GraphQl.operations(url, """{"operationName":"Feed"}"""))
    }

    @Test
    fun `reads errors from a response`() {
        assertEquals("Not authorised", GraphQl.errors("""{"data":null,"errors":[{"message":"Not authorised","path":["me"]}]}"""))
        assertEquals("A (and 1 more)", GraphQl.errors("""[{"errors":[{"message":"A"}]},{"data":{},"errors":[{"message":"B"}]}]"""))
        assertNull(GraphQl.errors("""{"data":{"me":{"id":1}}}"""))
        assertNull(GraphQl.errors("""{"data":{},"errors":[]}"""))
        assertNull(GraphQl.errors(null))
    }

    @Test
    fun `a GraphQL request is named by its operation and fails on errors`() {
        val ctx = testContext("GraphQlTest")
        try {
            val service = NetworkService.getInstance(ctx)
            fun event(text: String) = Json.parseToJsonElement(text).jsonObject
            service.handle("Network.requestWillBeSent", event("""{"requestId":"g1","type":"Fetch","request":{"url":"$url","method":"POST","postData":"{\"query\":\"query GetUser { me { id } }\"}"}}"""), fromCdp = false)
            service.handle("Network.responseReceived", event("""{"requestId":"g1","response":{"status":200,"statusText":"OK","headers":{},"mimeType":"application/json"}}"""), fromCdp = false)
            val r = service.all().single { it.id == "g1" }
            assertEquals("GetUser", r.name)
            assertFalse(r.failed)
            service.handle("Network.loadingFinished", event("""{"requestId":"g1","body":"{\"errors\":[{\"message\":\"Not authorised\"}]}"}"""), fromCdp = false)
            assertEquals("Not authorised", r.graphqlErrors)
            assertTrue(r.failed)
            service.handle("Network.requestWillBeSent", event("""{"requestId":"r1","type":"Fetch","request":{"url":"https://api.example.com/users?page=2","method":"GET"}}"""), fromCdp = false)
            assertEquals("users", service.all().single { it.id == "r1" }.name)
        } finally {
            ctx.close()
        }
    }
}
