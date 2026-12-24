package dev.dockside.daemon

import dev.dockside.daemon.domains.StorageDomain
import dev.dockside.daemon.domains.AppToolsDomain

import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcErrors
import dev.dockside.daemon.rpc.protocolJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The handshake and the end of the process, through [serve] as `main` runs it. */
class DaemonTest {
    private val root: File = Files.createTempDirectory("app").toFile()
    private val instances: File = Files.createTempDirectory("instances").toFile()
    // A temp instances folder and any port: a test daemon never shows up in the user's ~/.dockside.
    private val options = DaemonOptions(stdio = true, dataDir = Files.createTempDirectory("daemon-data").toFile(), instancesDir = instances, mcpPort = 0)
    private val toDaemonPipe = TestPipe()
    private val fromDaemonPipe = TestPipe()
    private val toDaemon = toDaemonPipe.output
    private val fromDaemon = fromDaemonPipe.input
    private val exits = ArrayBlockingQueue<Int>(1)
    private val client = MessageWriter(toDaemon)
    private val replies = MessageReader(fromDaemon)
    /** The daemon's messages, read on a thread of their own so that a wait can give up (see [next]). */
    private val received = java.util.concurrent.LinkedBlockingQueue<String>()
    private val recent = java.util.ArrayDeque<String>()

    @Before
    fun start() {
        DaemonHost.configure(options)
        val input = toDaemonPipe.input
        val output = fromDaemonPipe.output
        thread(isDaemon = true) { serve(input, output, options) { exits.offer(it) } }
        thread(isDaemon = true) { while (true) received.put(replies.read() ?: break) }
    }

    @After
    fun tearDown() {
        runCatching { toDaemon.close() }
    }

    /**
     * The daemon's next message. A wait of 2 minutes fails with the last messages, rather than hanging the build.
     * Not less: the first `daemon.hello` on a fresh CI runner waits for its first, slow simulator listing (20 s seen).
     */
    private fun next(): JsonObject {
        val text = received.poll(120, TimeUnit.SECONDS)
            ?: throw AssertionError("No message from the daemon within 2 minutes. The last ones:\n" + recent.joinToString("\n") { it.take(300) })
        recent.addLast(text)
        if (recent.size > 8) recent.removeFirst()
        return protocolJson.parseToJsonElement(text).jsonObject
    }

    private fun hello(id: Int, protocol: Int = 1) =
        client.write("""{"jsonrpc":"2.0","id":$id,"method":"daemon.hello","params":{"protocol":$protocol,"client":{"name":"test"},"root":"${root.path}","settings":{"metroPort":8090}}}""")

    @Test
    fun `hello builds the project and answers the daemon's facts`() {
        File(root, ".tandem/size").mkdirs()
        hello(1)
        val result = next()["result"]!!.jsonObject
        // The old data folder of the plugin's Tandem days is renamed, as WebStorm does.
        assertTrue(File(root, ".dockside/size").isDirectory)
        assertFalse(File(root, ".tandem").exists())
        assertEquals(1, result["protocol"]!!.jsonPrimitive.int)
        val capabilities = result["capabilities"]!!.jsonArray.map { it.jsonPrimitive.content }
        if (System.getProperty("os.name").startsWith("Mac")) assertTrue(capabilities.toString(), "ios" in capabilities)
        assertNotNull(result["daemonVersion"])

        // The events start once hello is answered: the answers are picked out from them.
        hello(2)
        assertEquals(RpcErrors.INVALID_REQUEST, reply(2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)

        client.write("""{"jsonrpc":"2.0","id":3,"method":"daemon.shutdown"}""")
        assertEquals(3, reply(3)["id"]!!.jsonPrimitive.int)
        assertEquals(0, exits.poll(10, TimeUnit.SECONDS))
    }

    @Test
    fun `another protocol version is refused and the daemon exits`() {
        hello(1, protocol = 2)
        val error = next()["error"]!!.jsonObject
        assertEquals(RpcErrors.PROTOCOL_MISMATCH, error["code"]!!.jsonPrimitive.int)
        assertTrue(error["message"]!!.jsonPrimitive.content, "update the daemon" in error["message"]!!.jsonPrimitive.content)
        assertEquals(1, error["data"]!!.jsonObject["daemonProtocol"]!!.jsonPrimitive.int)
        assertEquals(Daemon.EXIT_PROTOCOL_MISMATCH, exits.poll(10, TimeUnit.SECONDS))
    }

    @Test
    fun `the daemon exits when its input closes`() {
        hello(1)
        next()
        toDaemon.close()
        assertEquals(0, exits.poll(10, TimeUnit.SECONDS))
    }

    /** The answer to request [id], past the events sent meanwhile. */
    private fun reply(id: Int): JsonObject {
        while (true) {
            val message = next()
            if (message["id"]?.jsonPrimitive?.intOrNull == id) return message
        }
    }

    @Test
    fun `settings change without a restart, and settings get shows them`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"settings.get"}""")
        val before = reply(2)["result"]!!.jsonObject
        assertEquals(8090, before["metroPort"]!!.jsonPrimitive.int)
        assertEquals("auto", before["buildMode"]!!.jsonPrimitive.content)
        assertEquals("", before["nodePath"]!!.jsonPrimitive.content)

        client.write("""{"jsonrpc":"2.0","id":3,"method":"settings.update","params":{"settings":{"metroPort":0,"buildMode":"custom","customIosBuild":"./build.sh","nodePath":"/opt/node/bin/node","metroEnv":{"A":"1"}}}}""")
        reply(3)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"settings.get"}""")
        val after = reply(4)["result"]!!.jsonObject
        assertEquals(0, after["metroPort"]!!.jsonPrimitive.int)
        assertEquals("custom", after["buildMode"]!!.jsonPrimitive.content)
        assertEquals("./build.sh", after["customIosBuild"]!!.jsonPrimitive.content)
        assertEquals("/opt/node/bin/node", after["nodePath"]!!.jsonPrimitive.content)
        assertEquals("1", after["metroEnv"]!!.jsonObject["A"]!!.jsonPrimitive.content)
        assertEquals(true, after["useFingerprintCache"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(after.toString(), "flavor" !in after)
    }

    @Test
    fun `mirroring and rotation need a selected device, and the state tells the stream rate`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"device.startMirror","params":{"id":"x"}}""")
        assertEquals(RpcErrors.NO_DEVICE, reply(2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"device.rotate","params":{"turns":1}}""")
        assertEquals(RpcErrors.NO_DEVICE, reply(3)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"device.stopMirror"}""")
        assertNotNull(reply(4)["result"])
        client.write("""{"jsonrpc":"2.0","id":5,"method":"device.getState"}""")
        val state = reply(5)["result"]!!.jsonObject
        assertNotNull(state.toString(), state["fullRate"])
        assertTrue(state.toString(), "mirror" !in state)
    }

    @Test
    fun `network lab settings, cURL and resend go through the daemon`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"network.list"}""")
        assertEquals(0, reply(2)["result"]!!.jsonObject["requests"]!!.jsonArray.size)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"network.setProfile","params":{"profile":"slow3g"}}""")
        reply(3)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"network.setRules","params":{"rules":[{"url":"/api/","method":"","action":"pause"}]}}""")
        reply(4)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"network.getLab"}""")
        val lab = reply(5)["result"]!!.jsonObject
        assertEquals("slow3g", lab["profile"]!!.jsonPrimitive.content)
        assertEquals("Slow 3G", lab["profileLabel"]!!.jsonPrimitive.content)
        val rule = lab["rules"]!!.jsonArray.single().jsonObject
        assertEquals("pause", rule["action"]!!.jsonPrimitive.content)
        assertTrue(rule.toString(), "method" !in rule)

        client.write("""{"jsonrpc":"2.0","id":6,"method":"network.release","params":{"id":42,"proceed":true}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"network.curl","params":{"draft":{"method":"POST","url":"https://example.com/a","headers":[["Accept","*/*"]],"body":"{}"}}}""")
        assertEquals("curl -X POST 'https://example.com/a' \\\n  -H 'Accept: */*' \\\n  --data-raw '{}'", reply(7)["result"]!!.jsonObject["command"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"network.resend","params":{"draft":{"method":"GET","url":"https://example.com/a","headers":[]}}}""")
        assertEquals("The app is not connected. Run it first.", reply(8)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"network.setProfile","params":{"profile":"none"}}""")
        reply(9)
        client.write("""{"jsonrpc":"2.0","id":10,"method":"network.setRules","params":{"rules":[]}}""")
        reply(10)
    }

    @Test
    fun `crashes are listed and a missing report is refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"crash.list","params":{}}""")
        assertEquals(0, reply(2)["result"]!!.jsonObject["crashes"]!!.jsonArray.size)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"crash.report","params":{"id":"2026-12-09 10:00:00 data_app_crash"}}""")
        val error = reply(3)["error"]!!.jsonObject
        assertEquals(RpcErrors.INVALID_PARAMS, error["code"]!!.jsonPrimitive.int)
        assertTrue(error.toString(), "refresh the list" in error["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun `expo router routes are listed from the files and read again on request`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.81.0","expo":"54.0.0","expo-router":"6.0.0"}}""")
        File(root, "src/app/(tabs)").mkdirs()
        File(root, "src/app/_layout.tsx").writeText("export default function Layout() { return null; }")
        File(root, "src/app/(tabs)/index.tsx").writeText("export default function Home() { return null; }")
        File(root, "src/app/(tabs)/explore.tsx").writeText("export default function Explore() { return null; }")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"router.state","params":{}}""")
        val state = reply(2)["result"]!!.jsonObject
        assertEquals(listOf("/", "/explore"), state["routes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(state.toString(), state["routesDir"]!!.jsonPrimitive.content.endsWith("src/app"))
        assertEquals(null, state["current"])
        File(root, "src/app/tmp-route.tsx").writeText("export default function Tmp() { return null; }")
        client.write("""{"jsonrpc":"2.0","id":3,"method":"router.refreshRoutes","params":{}}""")
        assertEquals(listOf("/", "/explore", "/tmp-route"), reply(3)["result"]!!.jsonObject["routes"]!!.jsonArray.map { it.jsonPrimitive.content })
        client.write("""{"jsonrpc":"2.0","id":4,"method":"router.open","params":{"target":"  "}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun `device settings list what they offer and refuse bad values before touching a device`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"deviceSettings.capabilities","params":{}}""")
        val caps = reply(2)["result"]!!.jsonObject
        assertEquals(listOf("Paris", "New York", "Tokyo", "San Francisco"), caps["locationPresets"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals(7, caps["textSizes"]!!.jsonArray.size)
        assertEquals(9, caps["permissions"]!!.jsonArray.size)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"deviceSettings.setLocale","params":{"locale":"not a locale"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(3)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"deviceSettings.openUrl","params":{"url":"explore"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"deviceSettings.setPermission","params":{"permission":"TELEPATHY","action":"GRANT"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(5)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"deviceSettings.setLocation","params":{"latitude":120,"longitude":0}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    /**
     * The answer to request [id] and the params of the first [event] sent around it that is [wanted], in whatever order
     * they come (a state's events start with its value then, which may come first).
     */
    private fun replyAndEvent(id: Int, event: String, wanted: (JsonObject) -> Boolean = { true }): Pair<JsonObject, JsonObject> {
        var answer: JsonObject? = null
        var params: JsonObject? = null
        while (answer == null || params == null) {
            val message = next()
            if (message["id"]?.jsonPrimitive?.int == id) answer = message
            else if (params == null && message["method"]?.jsonPrimitive?.content == event && wanted(message["params"]!!.jsonObject)) {
                params = message["params"]!!.jsonObject
            }
        }
        return answer to params
    }

    @Test
    fun `inspect mode is told as an event and a point off the screen is refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"inspector.setMode","params":{"on":true}}""")
        val (on, onEvent) = replyAndEvent(2, "inspector/mode") { it["on"]!!.jsonPrimitive.boolean }
        assertEquals(true, on["result"]!!.jsonObject["on"]!!.jsonPrimitive.boolean)
        assertEquals(true, onEvent["on"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"inspector.getState","params":{}}""")
        assertEquals(true, reply(3)["result"]!!.jsonObject["on"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"inspector.inspectAt","params":{"x":1.5,"y":0.5}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"inspector.setMode","params":{"on":false}}""")
        assertEquals(false, replyAndEvent(5, "inspector/mode") { !it["on"]!!.jsonPrimitive.boolean }.second["on"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `the component tree is absent without an app, and bad requests are refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"components.getTree","params":{}}""")
        val state = reply(2)["result"]!!.jsonObject
        assertEquals(null, state["tree"])
        assertEquals(false, state["includeHost"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"components.watch","params":{"owner":"","on":true}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(3)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"components.edit","params":{"id":1,"kind":"hook","path":[],"value":1}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"components.watch","params":{"owner":"panel","on":true}}""")
        assertEquals(true, reply(5)["result"]!!.jsonObject["watching"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `styles and the layout overlay answer without an app, and a blank property is refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"style.select","params":{"id":7}}""")
        reply(2)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"style.getTarget","params":{}}""")
        assertEquals(7, reply(3)["result"]!!.jsonObject["id"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"style.get","params":{"id":7}}""")
        assertEquals(null, reply(4)["result"]!!.jsonObject["styles"])
        client.write("""{"jsonrpc":"2.0","id":5,"method":"style.set","params":{"id":7,"prop":" ","value":"1"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(5)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"style.set","params":{"id":7,"prop":"padding","value":"24"}}""")
        assertEquals(false, reply(6)["result"]!!.jsonObject["applied"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"layout.setEnabled","params":{"on":true}}""")
        val on = reply(7)["result"]!!.jsonObject
        assertEquals(true, on["on"]!!.jsonPrimitive.boolean)
        assertEquals(null, on["overlay"])
        client.write("""{"jsonrpc":"2.0","id":8,"method":"layout.setEnabled","params":{"on":false}}""")
        assertEquals(false, reply(8)["result"]!!.jsonObject["on"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"layout.boxModel","params":{"id":7}}""")
        assertEquals(null, reply(9)["result"]!!.jsonObject["box"])
    }

    @Test
    fun `previews answer without an app, and an unknown preview is refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"preview.list","params":{}}""")
        val list = reply(2)["result"]!!.jsonObject
        assertEquals(0, list["previews"]!!.jsonArray.size)
        assertTrue(list["note"]!!.jsonPrimitive.content.startsWith("The app is not running"))
        client.write("""{"jsonrpc":"2.0","id":3,"method":"preview.showAt","params":{"file":"/app/a.tsx","line":4}}""")
        val shown = reply(3)["result"]!!.jsonObject
        assertEquals(false, shown["shown"]!!.jsonPrimitive.boolean)
        assertEquals("Run the app first: previews are shown in the running app.", shown["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"preview.show","params":{"id":"nope"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"preview.getTask","params":{}}""")
        assertEquals(null, reply(5)["result"]!!.jsonObject["task"])
        client.write("""{"jsonrpc":"2.0","id":6,"method":"preview.results","params":{}}""")
        assertEquals(0, reply(6)["result"]!!.jsonObject["results"]!!.jsonArray.size)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"preview.stop","params":{}}""")
        reply(7)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"preview.getOpen","params":{}}""")
        assertEquals(null, reply(8)["result"]!!.jsonObject["preview"])
    }

    @Test
    fun `the screen tour plans nothing and leaves the device alone without an app`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"tour.plan","params":{}}""")
        val plan = reply(2)["result"]!!.jsonObject
        assertEquals(0, plan["routes"]!!.jsonArray.size)
        assertEquals(0, plan["skipped"]!!.jsonArray.size)
        for ((id, method) in listOf(3 to "tour.saveBaseline", 4 to "tour.compare")) {
            client.write("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":{}}""")
            val r = reply(id)["result"]!!.jsonObject
            assertEquals("screens", r["kind"]!!.jsonPrimitive.content)
            assertEquals("Run the app first: the Screen Tour visits the routes of the running app.", r["note"]!!.jsonPrimitive.content)
        }
        client.write("""{"jsonrpc":"2.0","id":5,"method":"preview.results","params":{}}""")
        assertEquals("screens", reply(5)["result"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"preview.getTask","params":{}}""")
        assertEquals(null, reply(6)["result"]!!.jsonObject["task"])
    }

    @Test
    fun `eas lists builds and updates from the cli's json, and its failures are answers`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.81.0","expo":"54.0.0"}}""")
        File(root, "eas.json").writeText("""{"cli":{},"build":{"development":{},"preview":{}}}""")
        // A recorded EAS CLI: notices before the JSON, as the real one prints them; "update" fails as when logged out.
        File(root, "node_modules/eas-cli/bin").mkdirs()
        File(root, "node_modules/eas-cli/bin/run").writeText(
            """
            const [cmd, ...args] = process.argv.slice(2);
            if (cmd === 'whoami') console.log('jane\njane@example.com');
            else if (cmd === 'build:list') console.log('★ eas-cli@99 is now available.\n' + JSON.stringify([
              { id: 'b1', platform: 'IOS', status: 'FINISHED', buildProfile: 'development', appVersion: '1.0.0', createdAt: '2026-12-01T10:00:00Z', artifacts: { buildUrl: 'https://expo.dev/b1.tar.gz' } },
              { id: 'b2', platform: 'ANDROID', status: 'ERRORED', buildProfile: 'preview', error: { message: 'Gradle failed' } },
            ]));
            else if (cmd === 'update:list') console.log(JSON.stringify({ currentPage: [{ id: 'u1', group: 'g1', branch: 'preview', message: 'Fix', platforms: 'android, ios', runtimeVersion: '1.0.0' }] }));
            else if (cmd === 'build') console.log(JSON.stringify([{ id: 'b3', platform: args[1].toUpperCase(), status: 'NEW', buildProfile: args[3] }]));
            else { console.error('An Expo user account is required to proceed. Log in with eas login'); process.exit(1); }
            """.trimIndent(),
        )
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"eas.profiles","params":{}}""")
        assertEquals(listOf("development", "preview"), reply(2)["result"]!!.jsonObject["profiles"]!!.jsonArray.map { it.jsonPrimitive.content })
        client.write("""{"jsonrpc":"2.0","id":3,"method":"eas.whoami","params":{}}""")
        assertEquals("jane", reply(3)["result"]!!.jsonObject["account"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"eas.builds","params":{}}""")
        val builds = reply(4)["result"]!!.jsonObject
        assertEquals(true, builds["ok"]!!.jsonPrimitive.boolean)
        val (b1, b2) = builds["builds"]!!.jsonArray.map { it.jsonObject }
        assertEquals("ios", b1["platform"]!!.jsonPrimitive.content)
        assertEquals("finished", b1["status"]!!.jsonPrimitive.content)
        assertEquals("https://expo.dev/b1.tar.gz", b1["artifact"]!!.jsonPrimitive.content)
        assertEquals("Gradle failed", b2["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"eas.updates","params":{"limit":5}}""")
        val update = reply(5)["result"]!!.jsonObject["updates"]!!.jsonArray.single().jsonObject
        assertEquals("preview", update["branch"]!!.jsonPrimitive.content)
        assertEquals("android, ios", update["platform"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"eas.startBuild","params":{"platform":"android","profile":"preview"}}""")
        val started = reply(6)["result"]!!.jsonObject["builds"]!!.jsonArray.single().jsonObject
        assertEquals("b3", started["id"]!!.jsonPrimitive.content)
        assertEquals("android", started["platform"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"eas.publishUpdate","params":{"branch":"preview","message":"Fix"}}""")
        val failed = reply(7)["result"]!!.jsonObject
        assertEquals(false, failed["ok"]!!.jsonPrimitive.boolean)
        assertEquals("Not logged in to Expo: run `npx eas-cli login` in a terminal, then refresh.", failed["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"eas.startBuild","params":{"platform":"web","profile":"preview"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(8)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun `new architecture reports the project without a running app and scans an editor's text`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.84.0","old-native-lib":"1"}}""")
        File(root, "node_modules/react-native").mkdirs()
        File(root, "node_modules/react-native/package.json").writeText("""{"version":"0.84.0"}""")
        File(root, "node_modules/old-native-lib/android").mkdirs()
        File(root, "node_modules/old-native-lib/package.json").writeText("""{"version":"2.0.0"}""")
        File(root, "src").mkdirs()
        File(root, "src/Map.tsx").writeText("import { NativeModules } from 'react-native';\nNativeModules.Map.zoom(2);\n")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"arch.report","params":{}}""")
        val report = reply(2)["result"]!!.jsonObject
        assertEquals(null, report["running"]?.takeIf { it !is kotlinx.serialization.json.JsonNull })
        assertEquals(true, report["config"]!!.jsonObject["alwaysOn"]!!.jsonPrimitive.content.toBoolean())
        val lib = report["libraries"]!!.jsonArray.single().jsonObject
        assertEquals("old-native-lib", lib["name"]!!.jsonPrimitive.content)
        assertEquals("INTEROP_ONLY", lib["support"]!!.jsonPrimitive.content)
        val use = report["legacyUses"]!!.jsonArray.single().jsonObject
        assertEquals(File(root, "src/Map.tsx").absolutePath, use["file"]!!.jsonPrimitive.content)
        assertEquals(2, use["line"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, use["column"]!!.jsonPrimitive.content.toInt())
        assertEquals("NativeModules.Map", use["api"]!!.jsonPrimitive.content)
        assertEquals("The app is not running: run it to see what it uses.", report["summary"]!!.jsonArray.first().jsonPrimitive.content)
        // An editor's text: the use in a comment is skipped.
        val text = "const a = findNodeHandle(r);\n// findNodeHandle(r);\n  r.current.setNativeProps({});\n"
        client.write("""{"jsonrpc":"2.0","id":3,"method":"arch.scanText","params":{"path":${kotlinx.serialization.json.JsonPrimitive(File(root, "src/B.tsx").absolutePath)},"text":${kotlinx.serialization.json.JsonPrimitive(text)}}}""")
        val uses = reply(3)["result"]!!.jsonObject["uses"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("findNodeHandle" to (1 to 10), "setNativeProps" to (3 to 11)), uses.map { it["api"]!!.jsonPrimitive.content to (it["line"]!!.jsonPrimitive.content.toInt() to it["column"]!!.jsonPrimitive.content.toInt()) })
        client.write("""{"jsonrpc":"2.0","id":4,"method":"arch.scanText","params":{"path":"B.tsx","text":""}}""")
        assertEquals(-32602, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `push and links start from the app's scheme, keep saved presets and refuse a link without a scheme`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.84.0"}}""")
        File(root, "app.json").writeText("""{"expo":{"name":"app","scheme":"demo"}}""")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"push.presets","params":{}}""")
        val first = reply(2)["result"]!!.jsonObject
        assertEquals("demo", first["scheme"]!!.jsonPrimitive.content)
        assertEquals(listOf("Open the home screen" to "demo://", "Order shipped" to ""), first["presets"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject["url"]!!.jsonPrimitive.content })
        client.write("""{"jsonrpc":"2.0","id":3,"method":"push.savePresets","params":{"presets":[{"name":"Explore","kind":"link","url":"demo://explore"}]}}""")
        reply(3)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"push.presets","params":{}}""")
        val saved = reply(4)["result"]!!.jsonObject["presets"]!!.jsonArray.single().jsonObject
        assertEquals("demo://explore", saved["url"]!!.jsonPrimitive.content)
        assertEquals("{}", saved["data"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"push.savePresets","params":{"presets":[{"name":" ","kind":"push"}]}}""")
        assertEquals(-32602, reply(5)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
        client.write("""{"jsonrpc":"2.0","id":6,"method":"push.openLink","params":{"url":"explore"}}""")
        assertEquals(-32602, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `health checks the project, plans an upgrade from npm, and refuses what is not on offer`() {
        File(root, "package.json").writeText("""{"name":"app","dependencies":{"react-native":"0.84.0","expo":"~57.0.3","expo-video":"~56.0.0"}}""")
        File(root, "node_modules/expo").mkdirs()
        File(root, "node_modules/expo/package.json").writeText("""{"version":"57.0.3"}""")
        File(root, "node_modules/expo/bundledNativeModules.json").writeText("""{"expo-video":"~57.0.2","react-native":"0.84.0"}""")
        // npm and unpkg, served here.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val pages = mapOf(
            "/expo" to """{"versions":{"57.0.3":{},"57.0.9":{},"58.0.26":{},"58.0.2":{"deprecated":"no"}}}""",
            "/expo@58.0.26/bundledNativeModules.json" to """{"expo-video":"~58.0.14","react-native":"0.88.1"}""",
            "/expo@57.0.9/bundledNativeModules.json" to """{"expo-video":"~57.0.2","react-native":"0.84.0"}""",
        )
        server.createContext("/") { exchange ->
            val body = pages[exchange.requestURI.path]?.toByteArray()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            body?.let { exchange.responseBody.write(it) }
            exchange.close()
        }
        server.start()
        val (registry, unpkg) = dev.dockside.health.UpgradeAssistant.registry to dev.dockside.health.UpgradeAssistant.unpkg
        dev.dockside.health.UpgradeAssistant.registry = "http://127.0.0.1:${server.address.port}"
        dev.dockside.health.UpgradeAssistant.unpkg = "http://127.0.0.1:${server.address.port}"
        try {
            hello(1)
            reply(1)
            client.write("""{"jsonrpc":"2.0","id":2,"method":"health.check","params":{}}""")
            val issue = reply(2)["result"]!!.jsonObject["issues"]!!.jsonArray.single().jsonObject
            assertEquals("version", issue["kind"]!!.jsonPrimitive.content)
            assertEquals("expo-video", issue["key"]!!.jsonPrimitive.content)
            assertEquals("~57.0.2", issue["expected"]!!.jsonPrimitive.content)
            // An editor's unsaved text is read in place of the file.
            val fixed = protocolJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive("""{"dependencies":{"expo":"~57.0.3","expo-video":"~57.0.2"}}"""))
            client.write("""{"jsonrpc":"2.0","id":3,"method":"health.check","params":{"packageJson":$fixed}}""")
            assertEquals(0, reply(3)["result"]!!.jsonObject["issues"]!!.jsonArray.size)
            // Outside an Expo app: nothing.
            val plain = Files.createTempDirectory("plain").toFile().apply { File(this, "package.json").writeText("{}") }
            client.write("""{"jsonrpc":"2.0","id":4,"method":"health.check","params":{"root":"${plain.path}"}}""")
            assertEquals(0, reply(4)["result"]!!.jsonObject["issues"]!!.jsonArray.size)
            plain.deleteRecursively()

            client.write("""{"jsonrpc":"2.0","id":5,"method":"health.get","params":{}}""")
            val state = reply(5)["result"]!!.jsonObject
            assertEquals("57.0.3", state["versions"]!!.jsonObject["expo"]!!.jsonPrimitive.content)
            assertEquals("idle", state["doctor"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertEquals("none", state["upgrade"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            client.write("""{"jsonrpc":"2.0","id":6,"method":"health.plan","params":{"target":"58.0.26"}}""")
            assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            client.write("""{"jsonrpc":"2.0","id":7,"method":"health.apply","params":{}}""")
            assertEquals(false, reply(7)["result"]!!.jsonObject["started"]!!.jsonPrimitive.boolean)

            client.write("""{"jsonrpc":"2.0","id":8,"method":"health.checkVersions","params":{}}""")
            val targets = replyAndEvent(8, "health/targets") { it["state"]!!.jsonPrimitive.content != "loading" }.second
            assertEquals(targets.toString(), "loaded", targets["state"]!!.jsonPrimitive.content)
            assertEquals(listOf("57.0.9", "58.0.26"), targets["targets"]!!.jsonArray.map { it.jsonObject["version"]!!.jsonPrimitive.content })
            assertEquals("0.88.1", targets["targets"]!!.jsonArray[1].jsonObject["reactNative"]!!.jsonPrimitive.content)
            assertEquals(true, targets["targets"]!!.jsonArray[1].jsonObject["recommended"]!!.jsonPrimitive.boolean)
            client.write("""{"jsonrpc":"2.0","id":9,"method":"health.plan","params":{"target":"99.0.0"}}""")
            assertEquals(RpcErrors.INVALID_PARAMS, reply(9)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            client.write("""{"jsonrpc":"2.0","id":10,"method":"health.plan","params":{"target":"58.0.26"}}""")
            val ready = replyAndEvent(10, "health/upgrade") { it["state"]!!.jsonPrimitive.content != "planning" }.second
            assertEquals(ready.toString(), "ready", ready["state"]!!.jsonPrimitive.content)
            val changes = ready["plan"]!!.jsonObject["changes"]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject["to"]!!.jsonPrimitive.content }
            assertEquals(mapOf("react-native" to "0.88.1", "expo" to "~58.0.26", "expo-video" to "~58.0.14"), changes)
            assertEquals("https://expo.dev/changelog/sdk-58", ready["plan"]!!.jsonObject["notes"]!!.jsonPrimitive.content)
            val text = protocolJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(File(root, "package.json").readText()))
            client.write("""{"jsonrpc":"2.0","id":11,"method":"health.applied","params":{"packageJson":$text}}""")
            val after = reply(11)["result"]!!.jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(after, "\"expo\":\"~58.0.26\"" in after && "\"expo-video\":\"~58.0.14\"" in after && "\"name\":\"app\"" in after)
            client.write("""{"jsonrpc":"2.0","id":12,"method":"health.nativeDiff","params":{}}""")
            assertEquals(null, reply(12)["result"]!!.jsonObject["text"])
            client.write("""{"jsonrpc":"2.0","id":13,"method":"health.cancelPlan","params":{}}""")
            replyAndEvent(13, "health/upgrade") { it["state"]!!.jsonPrimitive.content == "none" }
        } finally {
            dev.dockside.health.UpgradeAssistant.registry = registry
            dev.dockside.health.UpgradeAssistant.unpkg = unpkg
            server.stop(0)
        }
    }

    @Test
    fun `the accessibility audit answers without an app`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"a11y.get","params":{}}""")
        val state = reply(2)["result"]!!.jsonObject
        assertEquals(null, state["result"])
        assertEquals(false, state["outlined"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"a11y.audit","params":{"scope":"full"}}""")
        assertEquals("The app is not connected. Run it first.", reply(3)["result"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"a11y.open","params":{"issue":0}}""")
        assertEquals(false, reply(4)["result"]!!.jsonObject["opened"]!!.jsonPrimitive.boolean)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"a11y.export","params":{"path":"/tmp/x.html"}}""")
        assertEquals(RpcErrors.INVALID_REQUEST, reply(5)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"a11y.saveBaseline","params":{}}""")
        assertEquals(null, reply(6)["result"]!!.jsonObject["path"])
        client.write("""{"jsonrpc":"2.0","id":7,"method":"a11y.references","params":{"rules":["missing-label"]}}""")
        val ref = reply(7)["result"]!!.jsonObject["references"]!!.jsonArray.single().jsonObject
        assertEquals("EN 11.4.1.2.1 · WCAG 4.1.2", ref["short"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"a11y.setOutlined","params":{"on":true}}""")
        replyAndEvent(8, "a11y/outline") { it["on"]!!.jsonPrimitive.boolean }
        client.write("""{"jsonrpc":"2.0","id":9,"method":"a11y.locations","params":{}}""")
        assertEquals(0, reply(9)["result"]!!.jsonObject["locations"]!!.jsonArray.size)
    }

    @Test
    fun `a design is kept for every screen, read back and removed`() {
        hello(1)
        reply(1)
        val png = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 8, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val b64 = java.util.Base64.getEncoder().encodeToString(png)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"design.setImage","params":{"everyScreen":false,"imageBase64":"$b64"}}""")
        assertEquals(RpcErrors.APP_NOT_CONNECTED, reply(2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"design.setImage","params":{"everyScreen":true,"imageBase64":"$b64"}}""")
        val (set, changed) = replyAndEvent(3, "design/changed") { it["shown"] is JsonObject }
        val file = set["result"]!!.jsonObject["file"]!!.jsonPrimitive.content
        assertEquals("*", set["result"]!!.jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals(4, set["result"]!!.jsonObject["width"]!!.jsonPrimitive.int)
        assertEquals(file, changed["shown"]!!.jsonObject["file"]!!.jsonPrimitive.content)
        assertTrue(File(root, ".dockside/design/$file").isFile)
        assertTrue(File(root, ".dockside/design/designs.json").readText().contains(file))
        client.write("""{"jsonrpc":"2.0","id":4,"method":"design.image","params":{"file":"$file"}}""")
        assertEquals(b64.length > 0, reply(4)["result"]!!.jsonObject["imageBase64"]!!.jsonPrimitive.content.isNotEmpty())
        client.write("""{"jsonrpc":"2.0","id":5,"method":"design.image","params":{"file":"../designs.json"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(5)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"design.setMode","params":{"mode":"SIDEWAYS"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"design.setOpacity","params":{"opacity":0}}""")
        replyAndEvent(7, "design/changed") { it["settings"]!!.jsonObject["opacity"]!!.jsonPrimitive.content.toFloat() == 0.05f }
        client.write("""{"jsonrpc":"2.0","id":8,"method":"design.importFigma","params":{"everyScreen":true,"link":"https://example.com/x","token":"t"}}""")
        assertEquals("Not a link to a Figma frame: it needs a node-id.", reply(8)["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"design.remove","params":{"key":"*"}}""")
        replyAndEvent(9, "design/changed") { it["shown"] == null || it["shown"] is kotlinx.serialization.json.JsonNull }
        assertTrue(!File(root, ".dockside/design/$file").exists())
    }

    @Test
    fun `the animation clock refuses bad values and reports a missing app, and touch areas are shown and hidden`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"animation.state","params":{}}""")
        val state = reply(2)["result"]!!.jsonObject
        assertEquals(1.0, state["clock"]!!.jsonObject["speed"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(false, state["touchAreas"]!!.jsonObject["shown"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(44.0, state["touchAreas"]!!.jsonObject["minimum"]!!.jsonPrimitive.content.toDouble(), 0.0)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"animation.setSpeed","params":{"speed":2}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(3)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"animation.step","params":{"frames":0}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(4)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        // No app: the clock answers with the reason, at the speed it had.
        client.write("""{"jsonrpc":"2.0","id":5,"method":"animation.setSpeed","params":{"speed":0.25}}""")
        val clock = reply(5)["result"]!!.jsonObject
        assertTrue(clock["error"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(1.0, clock["speed"]!!.jsonPrimitive.content.toDouble(), 0.0)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"touchAreas.setShown","params":{"on":true}}""")
        replyAndEvent(6, "touchAreas/list") { it["shown"]!!.jsonPrimitive.content.toBoolean() }
        client.write("""{"jsonrpc":"2.0","id":7,"method":"touchAreas.open","params":{"id":99}}""")
        val opened = reply(7)["result"]!!.jsonObject
        assertEquals(false, opened["opened"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("This touch area is no longer on the screen.", opened["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"touchAreas.setShown","params":{"on":false}}""")
        replyAndEvent(8, "touchAreas/list") { !it["shown"]!!.jsonPrimitive.content.toBoolean() }
    }

    @Test
    fun `the timeline captures without a device and refuses bad ranges, and profiling needs the app`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"timeline.capture","params":{"seconds":500}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(2)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"timeline.capture","params":{"seconds":5}}""")
        val capture = replyAndEvent(3, "timeline/captured").first["result"]!!.jsonObject
        val id = capture["captureId"]!!.jsonPrimitive.content
        assertEquals(5000L, capture["end"]!!.jsonPrimitive.long - capture["start"]!!.jsonPrimitive.long)
        assertEquals("No device", capture["device"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"timeline.current","params":{}}""")
        assertEquals(id, reply(4)["result"]!!.jsonObject["capture"]!!.jsonObject["captureId"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"timeline.frame","params":{"captureId":"1","index":0}}""")
        assertEquals("That capture was replaced by a newer one.", reply(5)["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"timeline.events","params":{"from":10,"to":5}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"timeline.events","params":{"from":0}}""")
        assertTrue(reply(7)["result"]!!.jsonObject["text"]!!.jsonPrimitive.content.isNotEmpty())
        client.write("""{"jsonrpc":"2.0","id":8,"method":"cpu.start","params":{}}""")
        val started = reply(8)["result"]!!.jsonObject
        assertEquals(false, started["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("The app is not connected. Run it first.", started["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"cpu.stop","params":{}}""")
        assertEquals("The JS thread is not being profiled.", reply(9)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a cpuprofile file opens as a flattened call tree, and bad files and profiling without the app are refused`() {
        hello(1)
        reply(1)
        val dir = java.nio.file.Files.createTempDirectory("cpu").toFile()
        fun node(id: Int, name: String, url: String, vararg children: Int) =
            """{"id":$id,"callFrame":{"functionName":"$name","url":"$url","lineNumber":9,"columnNumber":2},"children":[${children.joinToString(",")}]}"""
        // As Chrome DevTools saves it: (root) → render (ours) → layout (react-native), and (root) → (idle).
        val file = File(dir, "Chrome.cpuprofile").apply {
            writeText("""{"nodes":[${node(1, "(root)", "", 2, 4)},${node(2, "render", "/app/src/List.tsx", 3)},${node(3, "layout", "/app/node_modules/react-native/Libraries/x.js")},${node(4, "(idle)", "")}],
                "startTime":1000,"endTime":31000,"samples":[2,3,3,4],"timeDeltas":[0,10000,10000,10000]}""")
        }
        client.write("""{"jsonrpc":"2.0","id":2,"method":"cpu.load","params":{"path":${JsonPrimitive(file.path)}}}""")
        val (loaded, changed) = replyAndEvent(2, "cpu/profile")
        assertEquals(true, changed["hasProfile"]!!.jsonPrimitive.content.toBoolean())
        val view = loaded["result"]!!.jsonObject["profile"]!!.jsonObject
        assertEquals(file.path, view["file"]!!.jsonPrimitive.content)
        val frames = view["frames"]!!.jsonArray.map { it.jsonObject }
        val nodes = view["nodes"]!!.jsonArray.map { it.jsonObject }
        fun nameOf(n: JsonObject) = frames[n["frame"]!!.jsonPrimitive.int]["name"]!!.jsonPrimitive.content
        assertEquals(listOf("(root)", "render", "layout", "(idle)"), nodes.map(::nameOf))
        assertEquals(listOf(-1, 0, 1, 0), nodes.map { it["parent"]!!.jsonPrimitive.int })
        assertEquals(30.0, nodes[1]["totalMs"]!!.jsonPrimitive.double, 0.001)
        assertEquals("ours", frames[nodes[1]["frame"]!!.jsonPrimitive.int]["kind"]!!.jsonPrimitive.content)
        assertEquals("react-native", frames[nodes[2]["frame"]!!.jsonPrimitive.int]["kind"]!!.jsonPrimitive.content)
        val functions = view["functions"]!!.jsonArray.map { frames[it.jsonObject["frame"]!!.jsonPrimitive.int]["name"]!!.jsonPrimitive.content }
        assertEquals("layout", functions.first())
        assertTrue(functions.toString(), "(idle)" !in functions)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"cpu.current","params":{}}""")
        assertEquals(file.path, reply(3)["result"]!!.jsonObject["profile"]!!.jsonObject["file"]!!.jsonPrimitive.content)
        val bad = File(dir, "notes.cpuprofile").apply { writeText("not json") }
        client.write("""{"jsonrpc":"2.0","id":4,"method":"cpu.load","params":{"path":${JsonPrimitive(bad.path)}}}""")
        assertEquals("notes.cpuprofile is not a CPU profile.", reply(4)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"cpu.load","params":{"path":"x.cpuprofile"}}""")
        assertEquals("The path is not absolute.", reply(5)["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"cpu.profileFor","params":{"millis":100}}""")
        assertEquals("The app is not connected. Run it first.", reply(6)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        dir.deleteRecursively()
    }

    @Test
    fun `the performance monitor records and stops, outlines are told as state, and app-bound tools are refused without the app`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"perf.snapshot","params":{}}""")
        val snapshot = reply(2)["result"]!!.jsonObject
        assertEquals(false, snapshot["running"]!!.jsonPrimitive.boolean)
        assertEquals(0, snapshot["points"]!!.jsonArray.size)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"perf.start","params":{}}""")
        replyAndEvent(3, "perf/state") { it["running"]!!.jsonPrimitive.boolean }
        client.write("""{"jsonrpc":"2.0","id":4,"method":"perf.stop","params":{}}""")
        replyAndEvent(4, "perf/state") { !it["running"]!!.jsonPrimitive.boolean }
        client.write("""{"jsonrpc":"2.0","id":5,"method":"renders.setOutlines","params":{"on":true}}""")
        replyAndEvent(5, "perf/state") { it["outlines"]!!.jsonPrimitive.boolean }
        val notConnected = "The app is not connected. Run it first."
        client.write("""{"jsonrpc":"2.0","id":6,"method":"perf.startRenderProfile","params":{}}""")
        assertEquals(notConnected, reply(6)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"perf.stopRenderProfile","params":{}}""")
        assertEquals("Renders are not being profiled.", reply(7)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"memory.baseline","params":{}}""")
        assertEquals(notConnected, reply(8)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"memory.compare","params":{}}""")
        assertEquals(notConnected, reply(9)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":10,"method":"startup.list","params":{}}""")
        assertEquals(0, reply(10)["result"]!!.jsonObject["runs"]!!.jsonArray.size)
    }

    @Test
    fun `state tools are refused without the app, a bad query key first, and a store is told with its changes`() {
        hello(1)
        reply(1)
        val notConnected = "The app is not connected. Run it first."
        client.write("""{"jsonrpc":"2.0","id":2,"method":"state.list","params":{}}""")
        assertEquals(notConnected, reply(2)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"state.stateAt","params":{"id":"redux:0","seq":1}}""")
        assertEquals(notConnected, reply(3)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"state.jump","params":{"id":"redux:0","seq":1}}""")
        assertEquals(notConnected, reply(4)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"state.query","params":{"id":"rq:0","action":"refetch","key":"[profile"}}""")
        assertEquals("The query key is not JSON, e.g. [\"profile\"].", reply(5)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"state.query","params":{"id":"rq:0","action":"refetch","key":"[\"profile\"]"}}""")
        assertEquals(notConnected, reply(6)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)

        val change = dev.dockside.state.StateService.Change(
            listOf(JsonPrimitive("clients"), JsonPrimitive("list"), JsonPrimitive(1)), "changed", JsonNull, JsonPrimitive("Grace"),
        )
        val source = dev.dockside.state.StateService.Source(
            "redux:0", "redux", "store", false, """{"clients":{}}""",
            listOf(dev.dockside.state.StateService.Entry(3, 1000, "clients/select", false, null, listOf(change), 1)),
        )
        val told = dev.dockside.daemon.rpc.protocolJson.encodeToJsonElement(
            dev.dockside.daemon.protocol.StateSourceInfo.serializer(), dev.dockside.daemon.domains.StateDomain.sourceOf(source),
        ).jsonObject
        val c = told["history"]!!.jsonArray[0].jsonObject["changes"]!!.jsonArray[0].jsonObject
        assertEquals("clients.list[1]", c["pathText"]!!.jsonPrimitive.content)
        // A value that was null is told as null; an absent one (added or removed) is left out.
        assertEquals(JsonNull, c["before"])
        assertEquals("Grace", c["after"]!!.jsonPrimitive.content)
        assertEquals(null, told["history"]!!.jsonArray[0].jsonObject["payload"])
    }

    @Test
    fun `storage tools are refused without the app, a broken JSON edit and bad input first`() {
        hello(1)
        reply(1)
        val notConnected = "The app is not connected. Run it first."
        fun error(id: Int) = reply(id)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":2,"method":"storage.list","params":{}}""")
        assertEquals(notConnected, error(2))
        client.write("""{"jsonrpc":"2.0","id":3,"method":"storage.set","params":{"kind":"asyncStorage","key":"k","value":"[1,","original":"[1,2]"}}""")
        assertEquals("This is no longer valid JSON", error(3))
        client.write("""{"jsonrpc":"2.0","id":4,"method":"storage.set","params":{"kind":"disk","key":"k"}}""")
        assertEquals("Unknown storage: disk.", error(4))
        client.write("""{"jsonrpc":"2.0","id":5,"method":"storage.set","params":{"kind":"mmkv","id":"mmkv.default","key":"k","value":"[1]","original":"[1,2]"}}""")
        assertEquals(notConnected, error(5))
        client.write("""{"jsonrpc":"2.0","id":6,"method":"storage.watchSecureKey","params":{"key":"token"}}""")
        assertEquals(notConnected, error(6))
        client.write("""{"jsonrpc":"2.0","id":7,"method":"storage.query","params":{"db":"shop.db","sql":"  "}}""")
        assertEquals("SQL error: no statement.", error(7))
        client.write("""{"jsonrpc":"2.0","id":9,"method":"storage.files","params":{"path":"../other"}}""")
        assertEquals("../other is not a path in the app's folder.", error(9))
        client.write("""{"jsonrpc":"2.0","id":10,"method":"storage.copyFile","params":{"path":"/"}}""")
        assertEquals("Name a file.", error(10))
        client.write("""{"jsonrpc":"2.0","id":8,"method":"storage.query","params":{"db":"shop.db","sql":"SELECT 1"}}""")
        assertEquals(notConnected, error(8))

        val store = dev.dockside.storage.StorageService.Store(
            "mmkv", "mmkv.default", "MMKV · mmkv.default",
            listOf(dev.dockside.storage.StorageService.Entry("launches", "3", "number"), dev.dockside.storage.StorageService.Entry("gone", null, null)),
        )
        val told = dev.dockside.daemon.rpc.protocolJson.encodeToJsonElement(
            dev.dockside.daemon.protocol.StorageStoreInfo.serializer(), StorageDomain.storeOf(store),
        ).jsonObject
        assertEquals("mmkv.default", told["id"]!!.jsonPrimitive.content)
        val entries = told["entries"]!!.jsonArray
        assertEquals("number", entries[0].jsonObject["type"]!!.jsonPrimitive.content)
        // A key without a value is told without one.
        assertEquals(null, entries[1].jsonObject["value"])
    }

    @Test
    fun `app tools are refused without the app, and typed arguments are read as their types`() {
        hello(1)
        reply(1)
        val notConnected = "Run the app to see its commands and panels"
        fun error(id: Int) = reply(id)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":2,"method":"appTools.list","params":{}}""")
        assertEquals(notConnected, error(2))
        client.write("""{"jsonrpc":"2.0","id":3,"method":"appTools.run","params":{"name":"Fill the cart","args":{"items":"2"}}}""")
        assertEquals(notConnected, error(3))
        client.write("""{"jsonrpc":"2.0","id":4,"method":"appTools.read","params":{"name":"Cart"}}""")
        assertEquals(notConnected, error(4))

        val (commands, _) = dev.dockside.apptools.AppToolsService.parse(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"commands":[{"name":"Fill the cart","args":[{"name":"items","type":"number","default":3},{"name":"gift","type":"boolean"},{"name":"note","type":"string"}]}]}""",
            ).jsonObject,
        )
        val fill = commands.single()
        assertEquals("3", AppToolsDomain.argOf(fill.args[0]).default)
        val values = AppToolsDomain.values(fill, mapOf("items" to "2", "gift" to "", "note" to "")).getOrThrow()
        assertEquals(kotlinx.serialization.json.JsonPrimitive(2L), values["items"])
        // An empty number or boolean takes its default; an empty text is sent as it is.
        assertEquals(null, values["gift"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive(""), values["note"])
        assertEquals("items must be a number.", AppToolsDomain.values(fill, mapOf("items" to "abc")).exceptionOrNull()?.message)
        val done = AppToolsDomain.resultOf(dev.dockside.apptools.AppToolsService.answer("""{"ok":true,"result":{"lines":3}}""", "result"))
        assertEquals("""{"lines":3}""", done.value)
        assertEquals("Out of stock", AppToolsDomain.resultOf(dev.dockside.apptools.AppToolsService.answer("""{"ok":false,"error":"Out of stock"}""", "result")).error)
    }

    @Test
    fun `recording answers with errors without a device, and the clipboard script quotes the path`() {
        hello(1)
        reply(1)
        fun result(id: Int) = reply(id)["result"]!!.jsonObject
        client.write("""{"jsonrpc":"2.0","id":2,"method":"recording.getState","params":{}}""")
        assertEquals("false", result(2)["recording"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"recording.screenshot","params":{"copy":true}}""")
        assertEquals("No device frame to capture.", result(3)["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"recording.stop","params":{}}""")
        assertEquals("Not recording.", result(4)["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"recording.saveReplay","params":{}}""")
        assertEquals("There is nothing to replay yet.", result(5)["error"]!!.jsonPrimitive.content)
        assertEquals(
            "set the clipboard to (read (POSIX file \"/tmp/a \\\"b\\\".png\") as «class PNGf»)",
            dev.dockside.daemon.domains.RecordingDomain.clipboardScript(File("/tmp/a \"b\".png")),
        )
    }

    @Test
    fun `tests record and refuse to run or save without a device, and the mirror reads in sync when there is none`() {
        hello(1)
        reply(1)
        fun result(id: Int) = reply(id)["result"]!!.jsonObject
        client.write("""{"jsonrpc":"2.0","id":2,"method":"mirror.getSync","params":{}}""")
        assertEquals("true", result(2)["inSync"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"test.getState","params":{}}""")
        assertEquals("false", result(3)["recording"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":4,"method":"test.startRecording","params":{}}""")
        assertEquals("true", result(4)["recording"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"test.stopRecording","params":{}}""")
        val recorded = result(5)
        assertEquals(0, recorded["steps"]!!.jsonPrimitive.int)
        assertTrue(recorded["yaml"]!!.jsonPrimitive.content.contains("---"))
        client.write("""{"jsonrpc":"2.0","id":6,"method":"test.save","params":{"name":"check"}}""")
        assertEquals("Nothing was recorded.", result(6)["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":7,"method":"test.save","params":{"name":" "}}""")
        assertEquals("Give the flow a name.", result(7)["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"test.run","params":{"yaml":"appId: a\n---\n- tapOn: \"Go\"\n"}}""")
        val run = result(8)
        assertEquals("false", run["passed"]!!.jsonPrimitive.content)
        assertEquals("No device is running. Select one first.", run["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":9,"method":"mirror.resync","params":{}}""")
        reply(9)
    }

    @Test
    fun `a touch over the frame socket is recorded like one sent as device touch`() {
        hello(1)
        val frames = reply(1)["result"]!!.jsonObject["frames"]!!.jsonObject
        val port = frames["port"]!!.jsonPrimitive.int
        val key = java.net.URLEncoder.encode(frames["key"]!!.jsonPrimitive.content, Charsets.UTF_8)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"test.startRecording","params":{}}""")
        reply(2)
        val socket = java.net.http.HttpClient.newHttpClient().newWebSocketBuilder().header("Origin", "vscode-webview://test")
            .buildAsync(java.net.URI("ws://127.0.0.1:$port/frames/main?key=$key"), object : java.net.http.WebSocket.Listener {}).join()
        // A swipe: recorded as soon as the finger lifts, with no device to describe what is under it.
        socket.sendText("""{"t":"touch","phase":"down","points":[{"x":0.5,"y":0.8}]}""", true).join()
        socket.sendText("""{"t":"touch","phase":"up","points":[{"x":0.5,"y":0.2}]}""", true).join()
        var steps = 0
        for (id in 3..60) {
            client.write("""{"jsonrpc":"2.0","id":$id,"method":"test.getState","params":{}}""")
            steps = reply(id)["result"]!!.jsonObject["steps"]!!.jsonPrimitive.int
            if (steps > 0) break
            Thread.sleep(50)
        }
        assertEquals(1, steps)
        socket.abort()
    }

    @Test
    fun `store checks answer that there is no app, then read an Expo project in display order`() {
        hello(1)
        reply(1)
        // One at a time: two answers come in any order, and [reply] drops those it does not look for.
        client.write("""{"jsonrpc":"2.0","id":20,"method":"release.getStoreChecks","params":{}}""")
        assertEquals("", reply(20)["result"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"release.storeChecks","params":{}}""")
        assertEquals("No React Native app in this project.", reply(2)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)

        File(root, "package.json").writeText("""{"name":"shop","dependencies":{"expo":"~54.0.0","react-native":"0.81.0"}}""")
        File(root, "app.json").writeText("""{"expo":{"name":"Shop","version":"1.0.0"}}""")
        client.write("""{"jsonrpc":"2.0","id":3,"method":"release.storeChecks","params":{}}""")
        val (answer, event) = replyAndEvent(3, "release/storeChecks")
        val result = answer["result"]!!.jsonObject
        assertEquals(null, result["error"])
        val findings = result["findings"]!!.jsonArray.map { it.jsonObject }
        val noIos = findings.single { it["title"]!!.jsonPrimitive.content == "No ios folder" }
        assertEquals("info", noIos["severity"]!!.jsonPrimitive.content)
        assertEquals("ios", noIos["platform"]!!.jsonPrimitive.content)
        assertEquals("Project", noIos["area"]!!.jsonPrimitive.content)
        assertTrue(findings.any { it["title"]!!.jsonPrimitive.content == "No android folder" })
        val order = listOf("error", "warning", "info", "ok")
        val ranks = findings.map { order.indexOf(it["severity"]!!.jsonPrimitive.content) }
        assertEquals(ranks.sorted(), ranks)
        val summary = result["summary"]!!.jsonPrimitive.content
        assertTrue(summary, summary.matches(Regex("\\d+ errors?, \\d+ warnings?, \\d+ notes?, \\d+ passed")))
        assertEquals(result["findings"], event["findings"])
        client.write("""{"jsonrpc":"2.0","id":4,"method":"release.getStoreChecks","params":{}}""")
        assertEquals(result, reply(4)["result"]!!.jsonObject)
    }

    @Test
    fun `security checks read the project without the app, with secrets shortened and the not-running note`() {
        File(root, "package.json").writeText("""{"name":"shop","dependencies":{"expo":"~54.0.0","react-native":"0.81.0"}}""")
        File(root, "src").mkdirs()
        File(root, "src/keys.ts").writeText("export const a = 1;\nexport const AWS_KEY = 'AKIAIOSFODNN7EXAMPLE';\n")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"release.getSecurityChecks","params":{}}""")
        assertEquals("", reply(2)["result"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":3,"method":"release.securityChecks","params":{}}""")
        val (answer, event) = replyAndEvent(3, "release/securityChecks")
        val result = answer["result"]!!.jsonObject
        assertEquals(null, result["error"])
        val notes = result["notes"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(notes.toString(), notes.any { it.startsWith("The app is not running") })
        val key = result["findings"]!!.jsonArray.map { it.jsonObject }.single { it["file"]?.jsonPrimitive?.content?.endsWith("keys.ts") == true }
        assertEquals("Secrets", key["area"]!!.jsonPrimitive.content)
        assertEquals(2, key["line"]!!.jsonPrimitive.int)
        assertTrue(key["detail"]!!.jsonPrimitive.content, key["detail"]!!.jsonPrimitive.content.startsWith("AKIAIO…LE"))
        assertTrue("the whole key was sent", !answer.toString().contains("AKIAIOSFODNN7EXAMPLE"))
        assertEquals(result["findings"], event["findings"])
        client.write("""{"jsonrpc":"2.0","id":4,"method":"release.getSecurityChecks","params":{}}""")
        assertEquals(result, reply(4)["result"]!!.jsonObject)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"release.getStatus","params":{}}""")
        assertEquals(null, reply(5)["result"]!!.jsonObject["text"])
    }

    @Test
    fun `app size lists the project's builds, sends 200 files per category, and compares with the previous report`() {
        File(root, "package.json").writeText("""{"name":"shop","dependencies":{"expo":"~54.0.0","react-native":"0.81.0"}}""")
        fun apk(extra: Int) = File(root, "app-release.apk").also { file ->
            java.util.zip.ZipOutputStream(file.outputStream()).use { z ->
                val files = (0 until 250).associate { "assets/images/i$it.png" to ByteArray(100 + it) { b -> (b * 31 + it).toByte() } } +
                    mapOf("classes.dex" to ByteArray(4_000 + extra) { (it * 7).toByte() })
                files.forEach { (path, bytes) -> z.putNextEntry(java.util.zip.ZipEntry(path)); z.write(bytes); z.closeEntry() }
            }
        }
        val first = apk(0)
        first.setLastModified(1_000_000_000_000)
        File(root, "notes.txt").writeText("not an app")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"appSize.get","params":{}}""")
        assertEquals(null, reply(2)["result"]!!.jsonObject["report"])
        client.write("""{"jsonrpc":"2.0","id":3,"method":"appSize.builds","params":{}}""")
        val build = reply(3)["result"]!!.jsonObject["builds"]!!.jsonArray.single().jsonObject
        assertEquals(first.absolutePath, build["path"]!!.jsonPrimitive.content)
        assertEquals("apk", build["kind"]!!.jsonPrimitive.content)
        assertEquals(1_000_000_000_000, build["modified"]!!.jsonPrimitive.long)

        client.write("""{"jsonrpc":"2.0","id":4,"method":"appSize.analyze","params":{"path":${JsonPrimitive(first.absolutePath)}}}""")
        val (answer, event) = replyAndEvent(4, "appSize/result")
        val result = answer["result"]!!.jsonObject
        assertEquals(null, result["error"])
        assertEquals(null, result["previous"])
        val report = result["report"]!!.jsonObject
        assertEquals("apk", report["kind"]!!.jsonPrimitive.content)
        assertEquals("APK", report["kindLabel"]!!.jsonPrimitive.content)
        val images = report["categories"]!!.jsonArray.map { it.jsonObject }.single { it["items"]!!.jsonArray.size == 200 }
        assertEquals(50, images["more"]!!.jsonObject["count"]!!.jsonPrimitive.int)
        val sent = images["items"]!!.jsonArray.sumOf { it.jsonObject["compressed"]!!.jsonPrimitive.long } + images["more"]!!.jsonObject["compressed"]!!.jsonPrimitive.long
        assertEquals(images["compressed"]!!.jsonPrimitive.long, sent)
        assertEquals(result, event)
        assertTrue(File(root, ".dockside/size/android.json").isFile)

        // A rebuild: compared with the first report.
        apk(20_000).setLastModified(1_000_000_100_000)
        client.write("""{"jsonrpc":"2.0","id":5,"method":"appSize.analyze","params":{"path":${JsonPrimitive(first.absolutePath)}}}""")
        val again = reply(5)["result"]!!.jsonObject
        val previous = again["previous"]!!.jsonObject
        assertEquals(report["compressed"], previous["compressed"])
        assertEquals(1_000_000_000_000, previous["time"]!!.jsonPrimitive.long)
        assertTrue(again["report"]!!.jsonObject["compressed"]!!.jsonPrimitive.long > previous["compressed"]!!.jsonPrimitive.long)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"appSize.get","params":{}}""")
        assertEquals(again, reply(6)["result"]!!.jsonObject)

        client.write("""{"jsonrpc":"2.0","id":7,"method":"appSize.analyze","params":{"path":${JsonPrimitive(File(root, "notes.txt").absolutePath)}}}""")
        assertEquals("notes.txt is not an APK, AAB, IPA, .app or .xcarchive.", reply(7)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":8,"method":"appSize.analyze","params":{"path":${JsonPrimitive(File(root, "gone.apk").absolutePath)}}}""")
        assertEquals("gone.apk does not exist.", reply(8)["result"]!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `bundle analysis says to run the app first, and sends 200 files per package`() {
        File(root, "package.json").writeText("""{"name":"shop","dependencies":{"expo":"~54.0.0","react-native":"0.81.0"}}""")
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"bundle.get","params":{}}""")
        val empty = reply(2)["result"]!!.jsonObject
        assertEquals(null, empty["analysis"])
        client.write("""{"jsonrpc":"2.0","id":3,"method":"bundle.analyze","params":{}}""")
        val (answer, event) = replyAndEvent(3, "bundle/status")
        val status = answer["result"]!!.jsonObject["status"]!!.jsonPrimitive.content
        assertTrue(status, status.startsWith("Run the app first"))
        assertEquals(status, event["text"]!!.jsonPrimitive.content)

        // The wire form of an analysis: the files of a package past 200 are summed.
        val files = (0 until 250).map { dev.dockside.bundle.BundleAnalyzer.FileSize("node_modules/big/f$it.js", 1_000L + it) }
        val analysis = dev.dockside.bundle.BundleAnalyzer.Analysis("http://localhost:8081/index.bundle", 400_000, 1_000, listOf(
            dev.dockside.bundle.BundleAnalyzer.PackageSize("big", files.sumOf { it.bytes }, files),
            dev.dockside.bundle.BundleAnalyzer.PackageSize("moment", 70_000, listOf(dev.dockside.bundle.BundleAnalyzer.FileSize("/p/shop/node_modules/moment/moment.js", 70_000)), "dayjs", 2),
        ))
        val wire = dev.dockside.daemon.domains.BundleDomain.wire(analysis, "/p/shop")
        val big = wire.packages[0]
        assertEquals(200, big.files.size)
        assertEquals(250, big.fileCount)
        assertEquals(50, big.more!!.count)
        assertEquals(big.bytes, big.files.sumOf { it.bytes } + big.more!!.bytes)
        assertEquals(2, wire.packages[1].copies)
        assertEquals("dayjs", wire.packages[1].advice)
        assertEquals(null, wire.packages[1].more)
        assertEquals("node_modules/moment/moment.js", wire.packages[1].files.single().path)
    }

    /**
     * The answer to request [id], answering the daemon's reverse requests meanwhile: `editor.unsavedDocuments` with
     * [unsaved] (path → text), any other `editor.*` as unknown (core then works on the files on disk).
     */
    private fun replyAnsweringEditor(id: Int, unsaved: Map<String, String> = emptyMap()): JsonObject {
        while (true) {
            val message = next()
            val method = message["method"]?.jsonPrimitive?.content
            val requestId = message["id"]
            if (method != null && requestId != null) {
                if (method == "editor.unsavedDocuments") {
                    val wanted = message["params"]?.jsonObject?.get("paths")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                    val documents = unsaved.filterKeys { wanted.isEmpty() || it in wanted }
                        .entries.joinToString(",") { (path, text) -> """{"path":${JsonPrimitive(path)},"text":${JsonPrimitive(text)}}""" }
                    client.write("""{"jsonrpc":"2.0","id":$requestId,"result":{"documents":[$documents]}}""")
                } else {
                    client.write("""{"jsonrpc":"2.0","id":$requestId,"error":{"code":${RpcErrors.METHOD_NOT_FOUND},"message":"no"}}""")
                }
                continue
            }
            if (method == null && message["id"]?.jsonPrimitive?.intOrNull == id) return message
        }
    }

    @Test
    fun `translations are read with unsaved text, problems marked, and a missing value written with the formatting kept`() {
        File(root, "package.json").writeText("""{"name":"shop","dependencies":{"expo":"~54.0.0","react-native":"0.81.0"}}""")
        val locales = File(root, "src/i18n/locales").apply { mkdirs() }
        File(locales, "en.json").writeText("{\n  \"lab\": {\n    \"title\": \"Translations\",\n    \"greeting\": \"Hello, {{name}}!\",\n    \"save\": \"Save\",\n    \"legacy\": \"Old text\"\n  }\n}\n")
        val fr = File(locales, "fr.json").apply { writeText("{\n  \"lab\": {\n    \"title\": \"Traductions\",\n    \"greeting\": \"Bonjour, {{nom}} !\"\n  }\n}\n") }
        File(root, "src/App.tsx").writeText("export const a = [t('lab.title'), t('lab.greeting'), t('lab.save')];\n")
        hello(1)
        reply(1)
        // fr.json as an editor has it, not saved: "title" changed.
        val unsavedFr = fr.readText().replace("Traductions", "Traductions (brouillon)")
        client.write("""{"jsonrpc":"2.0","id":2,"method":"l10n.scan","params":{}}""")
        val scan = replyAnsweringEditor(2, mapOf(fr.absolutePath to unsavedFr))["result"]!!.jsonObject
        assertEquals(root.absolutePath, scan["root"]!!.jsonPrimitive.content)
        val catalog = scan["catalogs"]!!.jsonArray.single().jsonObject
        assertEquals("json", catalog["format"]!!.jsonPrimitive.content)
        assertEquals("en", catalog["source"]!!.jsonPrimitive.content)
        val french = catalog["languages"]!!.jsonArray.map { it.jsonObject }.single { it["code"]!!.jsonPrimitive.content == "fr" }
        assertEquals("Traductions (brouillon)", french["entries"]!!.jsonObject["lab.title"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        val problems = catalog["problems"]!!.jsonObject
        assertEquals("missing", problems["lab.save"]!!.jsonObject["fr"]!!.jsonObject["problem"]!!.jsonPrimitive.content)
        val placeholders = problems["lab.greeting"]!!.jsonObject["fr"]!!.jsonObject
        assertEquals("placeholders", placeholders["problem"]!!.jsonPrimitive.content)
        assertEquals("{{nom}} here, {{name}} in en", placeholders["detail"]!!.jsonPrimitive.content)
        assertEquals(listOf("lab.legacy"), catalog["unused"]!!.jsonArray.map { it.jsonPrimitive.content })

        // The missing French "save", written: the extension does not apply edits here, so core writes the file.
        val id = catalog["id"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":3,"method":"l10n.setValue","params":{"catalogId":${JsonPrimitive(id)},"language":"fr","key":"lab.save","value":"Enregistrer"}}""")
        val written = replyAnsweringEditor(3)["result"]!!.jsonObject
        assertTrue(written["written"]!!.jsonPrimitive.boolean)
        assertEquals("{\n  \"lab\": {\n    \"title\": \"Traductions\",\n    \"greeting\": \"Bonjour, {{nom}} !\",\n    \"save\": \"Enregistrer\"\n  }\n}\n", fr.readText())
        val after = written["scan"]!!.jsonObject["catalogs"]!!.jsonArray.single().jsonObject["problems"]!!.jsonObject
        assertEquals(null, after["lab.save"])
    }

    @Test
    fun `a capture is exported as one HTML file with its default name, and bad targets are refused`() {
        hello(1)
        reply(1)
        client.write("""{"jsonrpc":"2.0","id":2,"method":"timeline.capture","params":{"seconds":5}}""")
        val id = reply(2)["result"]!!.jsonObject["captureId"]!!.jsonPrimitive.content
        client.write("""{"jsonrpc":"2.0","id":3,"method":"timeline.bugReportName","params":{"captureId":"$id"}}""")
        val name = reply(3)["result"]!!.jsonObject["name"]!!.jsonPrimitive.content
        assertTrue(name, name.startsWith("Bug report ") && name.endsWith(".html"))
        val target = File(java.nio.file.Files.createTempDirectory("report").toFile(), "sub/$name")
        val path = kotlinx.serialization.json.JsonPrimitive(target.path).toString()
        client.write("""{"jsonrpc":"2.0","id":4,"method":"timeline.exportBugReport","params":{"captureId":"$id","path":$path,"note":"Cart is empty"}}""")
        assertEquals(target.path, reply(4)["result"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        val html = target.readText()
        assertTrue(html.trimStart().startsWith("<!doctype html>"))
        assertTrue(html.contains("Cart is empty"))
        client.write("""{"jsonrpc":"2.0","id":5,"method":"timeline.exportBugReport","params":{"captureId":"$id","path":"relative.html"}}""")
        assertEquals("The path is not absolute.", reply(5)["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        client.write("""{"jsonrpc":"2.0","id":6,"method":"timeline.bugReportName","params":{"captureId":"1"}}""")
        assertEquals(RpcErrors.INVALID_PARAMS, reply(6)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }

    @Test
    fun `the project key is stable and safe as a folder name`() {
        val key = Daemon.projectKey(File("/Users/me/My App"))
        assertEquals(key, Daemon.projectKey(File("/Users/me/My App")))
        assertTrue(key, key.matches(Regex("My_App-[0-9a-f]{8}")))
    }

    @Test
    fun `agents reach the daemon's MCP endpoint with its key, from loopback only, and the instance file names vscode`() {
        hello(1)
        val hello = reply(1)["result"]!!.jsonObject
        assertTrue("mcp" in hello["capabilities"]!!.jsonArray.map { it.jsonPrimitive.content })
        client.write("""{"jsonrpc":"2.0","id":2,"method":"mcp.info","params":{}}""")
        val info = reply(2)["result"]!!.jsonObject
        val url = info["url"]!!.jsonPrimitive.content
        val token = info["token"]!!.jsonPrimitive.content
        assertEquals(1, info["protocol"]!!.jsonPrimitive.int)

        val file = File(instances, "${ProcessHandle.current().pid()}.json")
        assertEquals(file.path, info["instanceFile"]!!.jsonPrimitive.content)
        val instance = protocolJson.parseToJsonElement(file.readText()).jsonObject
        assertEquals("vscode", instance["ide"]!!.jsonPrimitive.content)
        assertEquals(token, instance["token"]!!.jsonPrimitive.content)
        assertEquals(url, "http://127.0.0.1:${instance["port"]!!.jsonPrimitive.int}/mcp")
        assertEquals(instance["port"]!!.jsonPrimitive.int, hello["mcpPort"]!!.jsonPrimitive.int)
        assertEquals(root.path, instance["projects"]!!.jsonArray.single().jsonObject["path"]!!.jsonPrimitive.content)
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        }

        val http = java.net.http.HttpClient.newHttpClient()
        fun post(body: String, key: String? = token, origin: String? = null): java.net.http.HttpResponse<String> {
            val request = java.net.http.HttpRequest.newBuilder(java.net.URI(url)).POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                .header("X-Dockside-Project", root.path)
            key?.let { request.header("Authorization", "Bearer $it") }
            origin?.let { request.header("Origin", it) }
            return http.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
        }
        val init = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}""")
        assertEquals(200, init.statusCode())
        assertEquals("dockside", protocolJson.parseToJsonElement(init.body()).jsonObject["result"]!!.jsonObject["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        // The same tools, descriptions and schemas as the list dockside-mcp ships.
        val listed = protocolJson.parseToJsonElement(post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""").body()).jsonObject["result"]!!.jsonObject["tools"]!!
        val repo = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "packages/mcp/tools.json").isFile }
        assertEquals(protocolJson.parseToJsonElement(File(repo, "packages/mcp/tools.json").readText()).jsonObject["tools"], listed)

        val call = protocolJson.parseToJsonElement(post("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"rn_list_devices","arguments":{}}}""").body()).jsonObject
        assertNotNull(call.toString(), call["result"]!!.jsonObject["content"])

        assertEquals(401, post("""{"jsonrpc":"2.0","id":4,"method":"tools/list"}""", key = null).statusCode())
        assertEquals(401, post("""{"jsonrpc":"2.0","id":5,"method":"tools/list"}""", key = "0".repeat(48)).statusCode())
        assertEquals(403, post("""{"jsonrpc":"2.0","id":6,"method":"tools/list"}""", origin = "https://example.com").statusCode())
        assertEquals(200, post("""{"jsonrpc":"2.0","id":7,"method":"tools/list"}""", origin = "http://localhost:3000").statusCode())

        client.write("""{"jsonrpc":"2.0","id":3,"method":"mcp.launch","params":{}}""")
        val launch = reply(3)["result"]!!.jsonObject
        assertTrue(launch.toString(), launch["claudeCode"]!!.jsonPrimitive.content.startsWith("claude mcp add --scope user dockside -- "))

        client.write("""{"jsonrpc":"2.0","id":4,"method":"daemon.shutdown"}""")
        reply(4)
        assertEquals(0, exits.poll(10, TimeUnit.SECONDS))
        assertTrue("the instance file goes with the daemon", !file.exists())
    }
}
