package dev.dockside.core.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEndpointTest {
    private fun project(name: String, path: String) = McpProject(name, path, name)

    private val tools = listOf(
        McpTool<String>("echo", "Says which project and what text.", listOf(ToolParam("text", ToolParam.Type.STRING, "Text", null), ToolParam("times", ToolParam.Type.INTEGER, null, 1))) { p, args ->
            ToolOutput("$p: ${args.string("text").repeat(args.int("times"))}")
        },
        McpTool<String>("oops", "Fails as a mistake.", emptyList(), ToolHints(readOnly = true, openWorld = false, alwaysLoad = true)) { _, _ -> throw ToolError("Select a device first.") },
        McpTool<String>("crash", "Fails.", emptyList()) { _, _ -> error("boom") },
        McpTool<String>("who", "Says whose call it is.", emptyList()) { _, _ -> kotlinx.coroutines.currentCoroutineContext()[McpSession].let { ToolOutput("${it?.id}" + it?.client?.let { c -> " of $c" }.orEmpty()) } },
    )
    private val rare = McpTool<String>("rare", "Seldom needed.", emptyList(), ToolHints(unlisted = true)) { _, _ -> ToolOutput("done") }
    private var open = listOf(project("app", "/work/app"))
    private val http = McpHttp(McpEndpoint("secret", "1.2.3", { tools + rare }, { open }, "Use echo."), 0)
    private val client = HttpClient.newHttpClient()

    @After
    fun stop() = http.stop()

    private fun post(body: String, token: String? = "secret", vararg headers: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${http.port}/mcp")).POST(HttpRequest.BodyPublishers.ofString(body))
        token?.let { request.header("Authorization", "Bearer $it") }
        headers.toList().chunked(2).forEach { (k, v) -> request.header(k, v) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun call(tool: String, arguments: String = "{}", vararg headers: String): JsonObject {
        val response = post("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""", "secret", *headers)
        assertEquals(200, response.statusCode())
        return Json.parseToJsonElement(response.body()).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.text() = this["content"]!!.jsonArray.last().jsonObject["text"]!!.jsonPrimitive.content
    private fun JsonObject.isError() = this["isError"]!!.jsonPrimitive.content.toBoolean()

    @Test
    fun `an unlisted tool is listed only when asked for, and runs by name`() {
        fun names(params: String) = Json.parseToJsonElement(post("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":$params}""").body())
            .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(tools.map { it.name }, names("{}"))
        assertEquals(tools.map { it.name } + "rare", names("""{"all":true}"""))
        assertEquals("done", call("rare").text())
    }

    @Test
    fun `initializes, lists the tools and calls them`() {
        val init = Json.parseToJsonElement(post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}""").body()).jsonObject
        assertEquals("2025-03-26", init["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)
        assertEquals("1.2.3", init["result"]!!.jsonObject["serverInfo"]!!.jsonObject["version"]!!.jsonPrimitive.content)
        assertEquals("Use echo.", init["result"]!!.jsonObject["instructions"]!!.jsonPrimitive.content)
        // An unknown version is answered with the newest.
        val newer = Json.parseToJsonElement(post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2099-01-01"}}""").body()).jsonObject
        assertEquals(McpEndpoint.MCP_VERSIONS.last(), newer["result"]!!.jsonObject["protocolVersion"]!!.jsonPrimitive.content)

        assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").statusCode())

        val list = Json.parseToJsonElement(post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""").body()).jsonObject["result"]!!.jsonObject["tools"] as JsonArray
        assertEquals(listOf("echo", "oops", "crash", "who"), list.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals("""["text"]""", list[0].jsonObject["inputSchema"]!!.jsonObject["required"].toString())
        // Hints only when the tool has them.
        assertEquals(null, list[0].jsonObject["annotations"])
        assertEquals("""{"readOnlyHint":true,"openWorldHint":false}""", list[1].jsonObject["annotations"].toString())
        assertEquals("""{"anthropic/alwaysLoad":true}""", list[1].jsonObject["_meta"].toString())

        val echo = call("echo", """{"text":"hi","times":2}""")
        assertFalse(echo.isError())
        assertEquals("app: hihi", echo.text())
        assertEquals("app: hi", call("echo", """{"text":"hi"}""").text())
    }

    @Test
    fun `a client is named by initialize, or names itself`() {
        fun init() = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""").headers().firstValue(McpEndpoint.SESSION).get()
        val session = init()
        assertTrue(session.isNotBlank() && session != init())
        assertFalse(post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""").headers().firstValue(McpEndpoint.SESSION).isPresent)
        assertEquals(session, call("who", "{}", McpEndpoint.SESSION, session).text())
        assertEquals("mine", call("who", "{}", McpEndpoint.SESSION, "mine").text())
        // Two long names are not cut into the same one: they are no names.
        assertEquals("null", call("who", "{}", McpEndpoint.SESSION, "x".repeat(300) + "1").text())
        // Its program's name, as told to initialize or passed on by dockside-mcp, in one plain line.
        val named = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"Visual Studio Code","version":"1"}}}""").headers().firstValue(McpEndpoint.SESSION).get()
        assertEquals("$named of Visual Studio Code", call("who", "{}", McpEndpoint.SESSION, named).text())
        assertEquals("mine of claude-code  v2", call("who", "{}", McpEndpoint.SESSION, "mine", McpEndpoint.CLIENT, "claude-code \"v2\"").text())
        assertEquals("cut before half a character", 59, McpSession("x", "a".repeat(59) + "𝒜b").client!!.length)
        // None is needed.
        assertEquals("null", call("who").text())
    }

    @Test
    fun `mistakes and failures come back as tool errors`() {
        call("echo").let { assertTrue(it.isError()); assertEquals("Missing argument text.", it.text()) }
        call("oops").let { assertTrue(it.isError()); assertEquals("Select a device first.", it.text()) }
        call("crash").let { assertTrue(it.isError()); assertTrue(it.text(), it.text().contains("boom")) }
        call("nope").let { assertTrue(it.isError()); assertTrue(it.text().contains("Unknown tool")) }
        val unknown = Json.parseToJsonElement(post("""{"jsonrpc":"2.0","id":3,"method":"resources/list"}""").body()).jsonObject
        assertEquals(-32601, unknown["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        assertEquals(400, post("not json").statusCode())
    }

    @Test
    fun `only local programs with the key get in`() {
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = null).statusCode())
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = "wrong").statusCode())
        assertEquals(403, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", "secret", "Origin", "https://evil.example").statusCode())
        assertEquals(200, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", "secret", "Origin", "http://localhost:3000").statusCode())
        val get = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:${http.port}/mcp")).header("Authorization", "Bearer secret").GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(405, get.statusCode())
    }

    @Test
    fun `the project is chosen by folder when several are open`() {
        open = listOf(project("app", "/work/app"), project("other", "/work/other"), project("nested", "/work/app/packages/nested"))
        call("echo", """{"text":"x"}""").let { assertTrue(it.isError()); assertTrue(it.text(), it.text().contains("DOCKSIDE_PROJECT")) }
        assertEquals("other: x", call("echo", """{"text":"x"}""", "X-Dockside-Project", "/work/other").text())
        assertEquals("app: x", call("echo", """{"text":"x"}""", "X-Dockside-Project", "/work/app/src").text())
        assertEquals("nested: x", call("echo", """{"text":"x"}""", "X-Dockside-Project", "/work/app/packages/nested/src").text())
        open = emptyList()
        call("echo", """{"text":"x"}""").let { assertTrue(it.isError()); assertTrue(it.text().contains("No project")) }
    }

    @Test
    fun `the instance file is written whole and readable only by the user`() {
        val dir = Files.createTempDirectory("dockside-instances").toFile()
        try {
            val file = File(dir, "instances/123.json")
            McpInstanceFile.writePrivately(file, """{"port":1}""")
            McpInstanceFile.writePrivately(file, """{"port":2}""")
            assertEquals("""{"port":2}""", file.readText())
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parentFile.toPath())))
            assertEquals(listOf("123.json"), file.parentFile.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the instance file lists the port, key and projects`() {
        val dir = Files.createTempDirectory("dockside-instances").toFile()
        try {
            val instance = McpInstanceFile(File(dir, "123.json"))
            instance.write(47822, "secret", 1, "1.2.3", "WebStorm 2026.3", open)
            val json = Json.parseToJsonElement(instance.file.readText()).jsonObject
            assertEquals("47822", json["port"]!!.jsonPrimitive.content)
            assertEquals("WebStorm 2026.3", json["ide"]!!.jsonPrimitive.content)
            assertEquals("""[{"name":"app","path":"/work/app"}]""", json["projects"].toString())
            instance.delete()
            assertFalse(instance.file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a screenshot is sent as a small JPEG`() {
        val png = File.createTempFile("shot", ".png")
        try {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1290, 2796, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", png)
            val data = java.util.Base64.getDecoder().decode(McpEndpoint.image(png)!!)
            val image = javax.imageio.ImageIO.read(data.inputStream())
            assertEquals(1280, image.height)
            assertEquals(590, image.width)
        } finally {
            png.delete()
        }
    }
}
