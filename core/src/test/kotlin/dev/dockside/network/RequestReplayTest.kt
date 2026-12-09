package dev.dockside.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestReplayTest {
    private val post = RequestReplay.Draft(
        "POST", "https://api.example.com/users?name=O'Brien",
        listOf("Content-Type" to "application/json", "Authorization" to "Bearer abc", "Content-Length" to "17"),
        """{"name":"O'Brien"}""",
    )

    @Test
    fun `cURL quotes for the shell and leaves the length to curl`() {
        assertEquals(
            """curl -X POST 'https://api.example.com/users?name=O'\''Brien' \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer abc' \
  --data-raw '{"name":"O'\''Brien"}'""",
            RequestReplay.curl(post),
        )
        assertEquals("curl 'https://example.com/'", RequestReplay.curl(RequestReplay.Draft("GET", "https://example.com/", emptyList(), null)))
    }

    @Test
    fun `the app's fetch gets the method, the headers it may set and the body`() {
        val js = RequestReplay.script(post)
        assertTrue(js, js.contains("""fetch("https://api.example.com/users?name=O'Brien", {"method":"POST","headers":{"Content-Type":"application/json","Authorization":"Bearer abc"},"body":"{\"name\":\"O'Brien\"}"})"""))
        assertFalse(js.contains("Content-Length"))
        // A GET has no body, whatever was captured.
        assertFalse(RequestReplay.script(post.copy(method = "GET")).contains("\"body\""))
        assertTrue(js, js.contains("typeof fetch !== 'function'") && js.contains(RequestReplay.STILL_LOADING))
    }

    @Test
    fun `headers are edited as lines`() {
        assertEquals(post.headers, RequestReplay.parseHeaders(post.headerText))
        assertEquals(listOf("X-A" to "1:2", "X-B" to ""), RequestReplay.parseHeaders("X-A: 1:2\nnot a header\n\nX-B:"))
    }
}
