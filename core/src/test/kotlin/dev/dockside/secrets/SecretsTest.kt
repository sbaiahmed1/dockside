package dev.dockside.secrets

import dev.dockside.a11y.NativeElement
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import dev.dockside.inspector.NormalizedRect
import dev.dockside.mcp.DocksideTools
import dev.dockside.network.NetworkService
import dev.dockside.screen.ScreenReader
import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecretsTest {
    private fun folder() = Files.createTempDirectory("secrets").toFile()

    private fun error(block: () -> Unit): String = try {
        block(); fail("expected an error"); ""
    } catch (e: ToolError) {
        e.message!!
    }

    @Test
    fun `an env file keeps a password as it was written`() {
        assertEquals(
            mapOf("PLAIN" to "hunter2", "DOUBLE" to "a #1 'b' \"c\" \\d", "SINGLE" to "p\"w #\\x", "CUT" to "abc", "HASH" to "ab#cd", "EXPORTED" to "x=y", "EMPTY" to "", "ODD" to "abc\\q\\d"),
            Secrets.parse(listOf(
                "# comment", "PLAIN=hunter2", """DOUBLE = "a #1 'b' \"c\" \\\\d" # note""", """SINGLE='p"w #\\x'""", "CUT=abc # note", "HASH=ab#cd", "export EXPORTED=x=y", "EMPTY=", """ODD="abc\\q\\d\"""", "not a line",
            ).joinToString("\n").replace("\\\\", "\\")),
        )
    }

    @Test
    fun `a name is looked for in the environment, the project and the user's file, in this order`() {
        val root = folder()
        val user = File(folder(), "secrets.env")
        File(root, ".env.local").writeText("DOCKSIDE_SECRET_A=local\nDOCKSIDE_SECRET_B=local\nAPI_URL=https://x\n")
        File(root, ".env").writeText("DOCKSIDE_SECRET_B=shared\nDOCKSIDE_SECRET_C=shared\nDOCKSIDE_SECRET_BLANK=\n")
        user.writeText("C=user\nD=user\nDOCKSIDE_SECRET_E=user\nblank=user\n")
        val secrets = Secrets.load(mapOf("DOCKSIDE_SECRET_A" to "shell", "PATH" to "/bin"), listOf(root), user)
        // Other variables are not offered.
        assertEquals(listOf("A", "B", "BLANK", "C", "D", "E"), secrets.names)
        assertEquals("shell local shared user user user", secrets.fill("{{secret:A}} {{secret:B}} {{ secret:c }} {{secret:D}} {{secret:E}} {{secret:BLANK}}"))
        assertEquals("a \$1 \\ b", Secrets(mapOf("X" to "\$1 \\")).fill("a {{secret:X}} b"))
    }

    @Test
    fun `an unknown name says which there are, and never a value`() {
        val message = error { Secrets(mapOf("APP_PASSWORD" to "hunter2", "PIN" to "4711")).fill("{{secret:PASSWORD}}") }
        assertTrue(message, message.startsWith("There is no secret PASSWORD. There are: APP_PASSWORD, PIN. Ask the user to define DOCKSIDE_SECRET_PASSWORD in .env.local"))
        assertFalse(message, "hunter2" in message || "4711" in message)
        assertTrue(error { Secrets(emptyMap()).fill("{{secret:X}}") }.contains("None is defined"))
        assertEquals("no {placeholder} {{here}}", Secrets(emptyMap()).fill("no {placeholder} {{here}}"))
    }

    @Test
    fun `a value is hidden however it is written`() {
        val value = "p@ss \"w/rd\"é+1"
        val secrets = Secrets(mapOf("PW" to value))
        val json = JsonPrimitive(value).toString()
        for (form in listOf(value, json, JsonPrimitive(json).toString(), json.replace("/", "\\/"), URLEncoder.encode(value, Charsets.UTF_8), URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20"),
            URLEncoder.encode(value, Charsets.UTF_8).lowercase(), Base64.getEncoder().encodeToString(value.toByteArray()))) {
            val hidden = secrets.hide("a=$form&b=1")
            assertTrue(hidden, "{{secret:PW}}" in hidden && "rd" !in hidden && hidden.startsWith("a=") && hidden.endsWith("&b=1"))
        }
        // For URLs, without its padding, and inside `user:password`, whatever comes before and after.
        val ask = Secrets(mapOf("PW" to "password?>~"))
        val plain = Base64.getEncoder()
        for (seen in listOf(Base64.getUrlEncoder(), Base64.getUrlEncoder().withoutPadding(), plain.withoutPadding())) assertEquals("x={{secret:PW}}", ask.hide("x=" + seen.encodeToString("password?>~".toByteArray())))
        for (user in listOf("", "a", "ab", "ada:", "admin:", "someone@shop.dev:")) for (after in listOf("", "x", "xy", "xyz")) {
            val header = "Basic " + plain.encodeToString("${user}password?>~$after".toByteArray())
            val hidden = ask.hide(header)
            assertTrue("$header -> $hidden", "{{secret:PW}}" in hidden)
            val rest = hidden.removePrefix("Basic ").replace("{{secret:PW}}", "")
            assertTrue("no more than the user's name is left: $hidden", rest.trimEnd('=').length <= (user.length + after.length) * 4 / 3 + 4)
        }
        // iOS writes the first letter of a field as a capital.
        assertEquals("text field value \"{{secret:PW}}\"", Secrets(mapOf("PW" to "hunter2")).hide("text field value \"Hunter2\""))
        // And rewrites punctuation; a list of the screen writes quotes as '.
        val typed = Secrets(mapOf("PW" to "S3cret & \"co\" it's--a...b"))
        for (seen in listOf("S3cret & “co” it’s—a…b", "S3cret & 'co' it's--a...b", "S3cret\u00A0& \"co\" it's–a...b")) assertEquals(seen, "<{{secret:PW}}>", typed.hide("<$seen>"))
        // JSON stays JSON.
        assertEquals("{{secret:PW}}", Json.parseToJsonElement(secrets.hide("""{"password":$json}""")).jsonObject["password"].toString().trim('"'))
    }

    @Test
    fun `a short value is hidden only where it stands alone`() {
        val secrets = Secrets(mapOf("PIN" to "4711", "X" to "abc", "LONG" to "4711-extra"))
        assertEquals("""{"pin":"{{secret:PIN}}","id":147113,"t":4711000}""", secrets.hide("""{"pin":"4711","id":147113,"t":4711000}"""))
        // The longer of two that share a start is hidden whole.
        assertEquals("{{secret:LONG}} {{secret:PIN}}", secrets.hide("4711-extra 4711"))
        assertEquals("too short to tell from ordinary text", "abc", secrets.hide("abc"))
    }

    private fun call(root: File, tool: String, args: String, prepare: (dev.dockside.core.host.DocksideContext) -> Unit = {}): String {
        val ctx = testContext("SecretsTest", root)
        try {
            prepare(ctx)
            return runBlocking { DocksideTools.call(ctx, tool, Json.parseToJsonElement(args).jsonObject).text }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `every tool answers with the name`() {
        val root = folder()
        File(root, ".env.local").writeText("DOCKSIDE_SECRET_APP_PASSWORD='hunter2 & co'\n")
        val details = call(root, "rn_network_request_details", """{"id":"1"}""") { ctx ->
            NetworkService.getInstance(ctx).receiveForTest("Network.requestWillBeSent", Json.parseToJsonElement(
                """{"requestId":"1","type":"Fetch","request":{"url":"https://api.shop.dev/login?p=hunter2%20%26%20co","method":"POST","postData":"{\"password\":\"hunter2 & co\"}"}}""").jsonObject)
        }
        assertFalse(details, "hunter2" in details)
        assertTrue(details, "?p={{secret:APP_PASSWORD}}" in details && """{"password":"{{secret:APP_PASSWORD}}"}""" in details)
        // On the screen, in a field that shows what is typed.
        val screen = call(root, "rn_sequence", """{"steps":"[{\"tool\":\"rn_flavors\"}]"}""") { ctx ->
            ScreenReader.getInstance(ctx).source = { listOf(NativeElement("text field", "", "Hunter2 & co", NormalizedRect(0.1, 0.1, 0.2, 0.04), 80.0, 32.0, interactive = true, selected = false)) }
        }
        assertTrue(screen, """text field value "{{secret:APP_PASSWORD}}" at""" in screen && "unter2" !in screen)
        // What the call log keeps of an agent that writes the value itself.
        val log = File(dev.dockside.core.host.Dockside.host.logDir, dev.dockside.core.mcp.McpCallLog.FILE_NAME)
        val mark = "mark-${java.util.UUID.randomUUID()}"
        call(root, "rn_logs", """{"level":"$mark hunter2 & co"}""")
        assertTrue(log.readLines().single { mark in it }, "$mark {{secret:APP_PASSWORD}}" in log.readText())
        // Also when it is refused, and deeper inside.
        val refused = "mark-${java.util.UUID.randomUUID()}"
        error { call(root, "rn_tap", """{"y":{"a":["$refused hunter2 & co"]}}""") }
        assertTrue(log.readLines().single { refused in it }.let { "{{secret:APP_PASSWORD}}" in it && "hunter2" !in it })
        // In a mistake too.
        val mistake = error { call(root, "rn_press_key", """{"key":"hunter2 & co"}""") }
        assertEquals("Unknown key {{secret:APP_PASSWORD}}", mistake)
    }
}
