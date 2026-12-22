package dev.dockside.core.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpHostTest {
    @Test
    fun `a host serves the tools with its key, names its IDE in the instance file and deletes it when it stops`() {
        val dir = Files.createTempDirectory("mcp-host").toFile()
        try {
            val host = McpHost("vscode", "9.9.9", { emptyList() }, port = 0, instance = McpInstanceFile(File(dir, "1.json")))
            val other = McpHost("vscode", "9.9.9", { emptyList() }, port = 0, instance = McpInstanceFile(File(dir, "2.json")))
            try {
                assertEquals(48, host.token.length)
                assertNotEquals(host.token, other.token)
                assertEquals("http://127.0.0.1:${host.port}/mcp", host.url)
                host.update()
                val json = Json.parseToJsonElement(host.instanceFile.readText()).jsonObject
                assertEquals("vscode", json["ide"]!!.jsonPrimitive.content)
                assertEquals("9.9.9", json["version"]!!.jsonPrimitive.content)
                assertEquals(host.port, json["port"]!!.jsonPrimitive.content.toInt())
                assertEquals(host.token, json["token"]!!.jsonPrimitive.content)
                assertTrue(json["projects"]!!.jsonArray.isEmpty())

                val client = HttpClient.newHttpClient()
                fun list(token: String) = client.send(
                    HttpRequest.newBuilder(URI(host.url)).header("Authorization", "Bearer $token")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(401, list(other.token).statusCode())
                val tools = Json.parseToJsonElement(list(host.token).body()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                assertEquals(dev.dockside.mcp.DocksideTools.all.count { !it.hints.unlisted }, tools.size)
            } finally {
                host.stop()
                other.stop()
            }
            assertFalse(File(dir, "1.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
