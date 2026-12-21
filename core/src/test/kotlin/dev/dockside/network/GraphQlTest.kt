package dev.dockside.network

import dev.dockside.core.testContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
    fun `finds the operation wherever it is in the document`() {
        fun of(document: String, name: String? = null) = GraphQl.operations(url, buildJsonObject {
            put("query", document)
            name?.let { put("operationName", it) }
        }.toString()).single()
        assertEquals(GraphQlOperation("query", "GetUser", null), of("fragment F on User { id name }\nquery GetUser { me { ...F } }"))
        // operationName picks one of several, for its type.
        assertEquals(GraphQlOperation("mutation", "B", null), of("query A { a } mutation B { b }", "B"))
        assertEquals(GraphQlOperation("query", "A", null), of("query A { a } mutation B { b }"))
        // Brackets, comments and strings in the head and the body are not definitions.
        assertEquals(GraphQlOperation("query", "Q", null), of("query Q(${'$'}f: Filter = {a: [1], s: \"} mutation X {\"}) @live { q # }\n }"))
        assertEquals(GraphQlOperation("query", null, null), of("query @live { q(s: \"\"\"a \" } b\"\"\") }"))
        assertEquals(GraphQlOperation("query", "Long", null), of("query Long { q(s: \"${"\\\"x".repeat(50_000)}\") }"))
    }

    @Test
    fun `keeps its name and its errors once the body is let go`() {
        val ctx = testContext("GraphQlDropTest")
        try {
            val service = NetworkService.getInstance(ctx)
            fun send(method: String, text: String) = service.handle(method, Json.parseToJsonElement(text).jsonObject, fromCdp = false)
            send("Network.requestWillBeSent", """{"requestId":"g","type":"Fetch","request":{"url":"$url","method":"POST","postData":"{\"query\":\"query GetUser { me { id } }\",\"variables\":{\"id\":7}}"}}""")
            val r = service.all().single()
            service.dropBodies()
            assertNull(r.requestBody)
            assertEquals("GetUser", r.name)
            assertEquals(listOf(GraphQlOperation("query", "GetUser", """{"id":7}""")), r.graphql)
            // The response came after the body went, with an HTTP error status.
            send("Network.responseReceived", """{"requestId":"g","response":{"status":400,"headers":{}}}""")
            send("Network.loadingFinished", """{"requestId":"g","body":"{\"errors\":[{\"message\":\"\"}]}"}""")
            assertEquals("", r.graphqlErrors)
            assertTrue(r.failed)
        } finally {
            ctx.close()
        }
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
        // A `query` that is not a GraphQL document: a search.
        for (words in listOf("shoes", "query", "query%20shoes", "red%20%7Bshoes%7D", "%7Bshoes")) {
            assertEquals(words, emptyList<GraphQlOperation>(), GraphQl.operations("https://api.example.com/search?query=$words", null))
        }
        assertEquals(emptyList<GraphQlOperation>(), GraphQl.operations("https://api.example.com/search", """{"query":"shoes","page":1}"""))
        assertEquals("search", NetworkRequest("s", "https://api.example.com/search?query=shoes", "GET").name)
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
