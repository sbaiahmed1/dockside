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
                "# comment", "PLAIN=hunter2", """DOUBLE = "a #1 'b' \"c\" \\\\d" # note""", """SINGLE='p"w #\\x'""", "CUT=abc # note", "HASH=ab#cd", "export EXPORTED=x=y", "EMPTY=", "ODD=\"abc\\q\\d\"", "not a line",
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

    @Test
    fun `hiding twice changes nothing more`() {
        val secrets = Secrets(mapOf("APP_PASSWORD" to "password", "SECRET_WORD" to "secret"))
        val once = secrets.hide("password, secret, {{secret:APP_PASSWORD}}")
        assertEquals("{{secret:APP_PASSWORD}}, {{secret:SECRET_WORD}}, {{secret:APP_PASSWORD}}", once)
        assertEquals(once, secrets.hide(once))
        // A value that itself holds what looks like a name is still hidden whole.
        assertEquals("<{{secret:ODD}}>", Secrets(mapOf("ODD" to "{{secret:PW}}tail", "PW" to "hunter2")).hide("<{{secret:PW}}tail>"))
    }

    @Test
    fun `keys and numbers of JSON are hidden, and the rest stays as it is`() {
        val secrets = Secrets(mapOf("PW" to "hunter2", "PIN" to "123456"))
        assertEquals("""{"x":{"{{secret:PW}}":true},"level":"{{secret:PIN}}","n":12,"none":null,"a":[1.5,"{{secret:PW}}"]}""",
            secrets.hide(Json.parseToJsonElement("""{"x":{"hunter2":true},"level":123456,"n":12,"none":null,"a":[1.5,"hunter2"]}""")).toString())
    }

    @Test
    fun `keys that become the same name keep their values`() {
        assertEquals("""{"{{secret:PW}}":1,"{{secret:PW}} (2)":2,"b":3}""", Secrets(mapOf("PW" to "hunter2")).hide(Json.parseToJsonElement("""{"hunter2":1,"Hunter2":2,"b":3}""")).toString())
    }

    @Test
    fun `a value of six characters is hidden in each Base64 alignment`() {
        val secrets = Secrets(mapOf("PW" to "hunter"))
        for (user in listOf("", "a", "ab", "user:", "ada:", "admin:")) for (after in listOf("", "x", "xy")) {
            val header = Base64.getEncoder().encodeToString("${user}hunter$after".toByteArray())
            assertTrue("$header -> ${secrets.hide(header)}", "{{secret:PW}}" in secrets.hide(header))
        }
    }

    @Test(timeout = 10_000)
    fun `a value with many spaces is not slow to look for`() {
        val secrets = Secrets(mapOf("PW" to "ab      c"))
        assertEquals("{{secret:PW}}", secrets.hide("ab      c"))
        val text = "ab" + " ".repeat(5_000) + "d"
        assertEquals(text, secrets.hide(text))
    }

    @Test
    fun `a value is hidden before a text is cut`() {
        assertEquals("aaaa{{sec", Secrets(mapOf("PW" to "hunter2")).hideAndCut("aaaahunter2", 9))
        val root = folder()
        File(root, ".env.local").writeText("DOCKSIDE_SECRET_PW=hunter2\n")
        val details = call(root, "rn_network_request_details", """{"id":"1"}""") { ctx ->
            NetworkService.getInstance(ctx).receiveForTest("Network.requestWillBeSent", Json.parseToJsonElement(
                """{"requestId":"1","type":"Fetch","request":{"url":"https://api.shop.dev/x","method":"POST","postData":"${"a".repeat(19_994)}hunter2"}}""").jsonObject)
        }
        // The cURL command holds the whole body, hidden too.
        assertFalse(Regex("ahunt").containsMatchIn(details))
        val r = dev.dockside.network.NetworkRequest("1", "https://x", "POST").apply { requestBody = "a".repeat(3_996) + "hunter2" }
        assertFalse("ahunt" in dev.dockside.timeline.BugReport.requestDetail(r, null, Secrets(mapOf("PW" to "hunter2"))::hide))
    }

    @Test
    fun `a report's app, device and file name are hidden`() {
        val capture = dev.dockside.timeline.TimelineCapture(0, 0, 1, emptyList(), emptyList(), "Shop hunter2", "hunter2 phone").withTexts(Secrets(mapOf("PW" to "hunter2"))::hide)
        assertEquals("Shop {{secret:PW}}" to "{{secret:PW}} phone", capture.app to capture.device)
        assertFalse("hunter2" in dev.dockside.timeline.BugReport.defaultName(capture))
    }

    @Test
    fun `a value that was changed or removed stays hidden, and is typed no more`() {
        val root = folder()
        val file = File(root, ".env.local").apply { writeText("DOCKSIDE_SECRET_DOCKSIDE_TEST_PW=hunter2\nDOCKSIDE_SECRET_DOCKSIDE_TEST_OLD=trustno1\n") }
        val ctx = testContext("SecretsTest", root)
        try {
            assertEquals("hunter2", Secrets.of(ctx).fill("{{secret:DOCKSIDE_TEST_PW}}"))
            file.writeText("DOCKSIDE_SECRET_DOCKSIDE_TEST_PW=swordfish\n")
            Thread.sleep(300)
            val now = Secrets.of(ctx)
            assertEquals("{{secret:DOCKSIDE_TEST_PW}} {{secret:DOCKSIDE_TEST_PW}} {{secret:DOCKSIDE_TEST_OLD}}", now.hide("hunter2 swordfish trustno1"))
            assertEquals("swordfish", now.fill("{{secret:DOCKSIDE_TEST_PW}}"))
            assertTrue(error { now.fill("{{secret:DOCKSIDE_TEST_OLD}}") }.startsWith("There is no secret DOCKSIDE_TEST_OLD. There are:"))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `the env file of an app inside the project is read before its first run`() {
        val root = folder()
        val app = File(root, "apps/mobile").apply { mkdirs() }
        File(root, "package.json").writeText("""{"name":"shop","private":true,"workspaces":["apps/*"]}""")
        File(app, "package.json").writeText("""{"name":"mobile","dependencies":{"react-native":"0.81.0","expo":"54.0.0"}}""")
        File(app, "app.json").writeText("""{"expo":{"name":"mobile","slug":"mobile"}}""")
        File(app, ".env.local").writeText("DOCKSIDE_SECRET_DOCKSIDE_TEST_NESTED=hunter2\n")
        val ctx = testContext("SecretsTest", root)
        try {
            assertEquals("hunter2", Secrets.of(ctx).fill("{{secret:DOCKSIDE_TEST_NESTED}}"))
            // Another app chosen in the settings.
            val other = File(root, "apps/other").apply { mkdirs() }
            File(app, "package.json").copyTo(File(other, "package.json"))
            File(other, ".env.local").writeText("DOCKSIDE_SECRET_DOCKSIDE_TEST_NESTED=swordfish\n")
            ctx.settings.state.appRoot = "apps/other"
            Thread.sleep(300)
            assertEquals("swordfish", Secrets.of(ctx).fill("{{secret:DOCKSIDE_TEST_NESTED}}"))
        } finally {
            ctx.close()
        }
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
            ScreenReader.getInstance(ctx).source = { listOf(NativeElement("text field", "", "Hunter2 & co", NormalizedRect(0.1, 0.1, 0.2, 0.04), 80.0, 32.0, interactive = true, selected = false, identifier = "field-hunter2 & co")) }
        }
        assertFalse("nor in a test ID", "hunter2" in screen)
        assertTrue(screen, """text field #field-{{secret:APP_PASSWORD}} value "{{secret:APP_PASSWORD}}" at""" in screen && "unter2" !in screen)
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

    @Test
    fun `what a person typed is named only where it is exactly a value`() {
        val secrets = Secrets(mapOf("PASSWORD" to "hunter22", "PIN" to "42", "CODE" to "4711"), listOf("PASSWORD" to "old.pass"))
        assertEquals("{{secret:PASSWORD}}", secrets.nameTyped("hunter22"))
        assertEquals("before it was changed", "a {{secret:PASSWORD}} b", secrets.nameTyped("a old.pass b"))
        assertEquals("old_pass HUNTER22", secrets.nameTyped("old_pass HUNTER22"))
        assertEquals("a short one alone", "{{secret:PIN}}", secrets.nameTyped("42"))
        assertEquals("42 eggs, 47112", secrets.nameTyped("42 eggs, 47112"))
        assertEquals("{{secret:CODE}}!", secrets.nameTyped("4711!"))
    }
}
