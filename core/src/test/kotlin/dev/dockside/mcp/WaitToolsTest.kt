package dev.dockside.mcp

import dev.dockside.a11y.NativeElement
import dev.dockside.core.mcp.ToolError
import dev.dockside.core.testContext
import dev.dockside.inspector.NormalizedRect
import dev.dockside.network.NetworkService
import dev.dockside.network.RequestQuery
import dev.dockside.network.RequestWait
import dev.dockside.screen.ElementCondition
import dev.dockside.screen.ElementQuery
import dev.dockside.screen.ElementWait
import dev.dockside.screen.ScreenReader
import dev.dockside.screen.Waited
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WaitToolsTest {
    private val ctx = testContext("WaitToolsTest")
    private val reader = ScreenReader.getInstance(ctx)

    @After
    fun close() = ctx.close()

    private fun element(label: String, y: Double = 0.1, role: String = "button", id: String = "", value: String = "") =
        NativeElement(role, label, value, NormalizedRect(0.1, y, 0.2, 0.04), 80.0, 32.0, interactive = true, selected = false, identifier = id)

    /** What the screen shows at each time since now, the last from then on. */
    private fun shows(vararg stages: Pair<Long, List<NativeElement>?>) {
        val start = System.nanoTime()
        reader.source = { stages.last { (System.nanoTime() - start) / 1_000_000 >= it.first }.second }
    }

    private fun await(query: ElementQuery, condition: ElementCondition = ElementCondition.VISIBLE, expected: String = "", timeout: Long = 2_000): Waited =
        runBlocking { ElementWait(reader).element(query, condition, expected, timeout) }

    @Test
    fun `waits until an element is visible, by text, test ID or role`() {
        shows(0L to listOf(element("Loading")), 400L to listOf(element("Pay €12", id = "pay", role = "AXButton")))
        val waited = await(ElementQuery(text = "pay"))
        assertTrue(waited.why, waited.met)
        assertTrue(waited.why, waited.why.matches(Regex("""Found after \d+\.\d s: axbutton "Pay €12" #pay at 0.200,0.120 size 0.200x0.040""")))
        assertTrue(await(ElementQuery(id = "#PAY", role = "button")).met)
        assertFalse(await(ElementQuery(id = "pay", text = "Cancel"), timeout = 100).met)
        assertFalse("an ID is whole", await(ElementQuery(id = "pa"), timeout = 100).met)
    }

    @Test
    fun `says what was there when the time is up`() {
        shows(0L to listOf(element("Total", value = "€12"), element("Terms", y = 1.4)))
        assertEquals("Not found in 0.2 s: text \"Pay\", role button.", await(ElementQuery(text = "Pay", role = "button"), timeout = 200).why)
        assertEquals("There, but outside the screen after 0.2 s: button \"Terms\" (outside the screen). Scroll to it.", await(ElementQuery(text = "Terms"), timeout = 200).why)
        assertTrue(await(ElementQuery(text = "Terms"), ElementCondition.EXISTS).met)
        assertTrue(await(ElementQuery(text = "Total"), ElementCondition.TEXT, "12").met)
        assertEquals("Does not hold \"€15\" after 0.2 s: button \"Total\" value \"€12\" at 0.200,0.120 size 0.200x0.040", await(ElementQuery(text = "Total"), ElementCondition.TEXT, "€15", 200).why)
        assertTrue(await(ElementQuery(text = "Total"), ElementCondition.HIDDEN, timeout = 200).why.startsWith("Still on the screen after 0.2 s: button \"Total\""))
        shows(0L to null)
        assertEquals("The screen could not be read in 0.2 s, so nothing is known about text \"Pay\".", await(ElementQuery(text = "Pay"), timeout = 200).why)
    }

    @Test
    fun `what the keyboard covers is not visible, and a sliver at the edge is`() {
        val letters = ('a'..'z').mapIndexed { i, c -> element("$c", y = 0.7 + 0.05 * (i / 10)).let { it.copy(frame = NormalizedRect(0.1 * (i % 10), it.frame.y, 0.1, 0.05)) } }
        shows(0L to letters + element("space", y = 0.9, id = "space") + element("Checkout", y = 0.92))
        assertTrue(await(ElementQuery(text = "Checkout"), timeout = 100).why.startsWith("There, but under the on-screen keyboard after 0.1 s: button \"Checkout\""))
        assertTrue(await(ElementQuery(text = "Checkout"), ElementCondition.HIDDEN, timeout = 100).met)
        shows(0L to listOf(element("Toast", y = 0.999)))
        assertFalse(await(ElementQuery(text = "Toast"), ElementCondition.HIDDEN, timeout = 100).met)
    }

    @Test
    fun `tells an element that went from one that was never there`() {
        // Empty for a moment between two screens: not gone yet.
        shows(0L to listOf(element("Loading…")), 300L to emptyList(), 600L to listOf(element("Loading…")), 900L to listOf(element("Eggs")))
        val gone = await(ElementQuery(text = "loading"), ElementCondition.HIDDEN)
        assertTrue(gone.why, gone.met && gone.why.matches(Regex("""Gone after \d+\.\d s: text "loading"\.""")))
        val never = await(ElementQuery(text = "Lodaing"), ElementCondition.HIDDEN)
        assertTrue(never.why, never.met && never.why.contains("It was not there when the wait began either"))
    }

    @Test
    fun `a read that hangs does not outlast the wait`() {
        var n = 0
        reader.source = { if (n++ > 0) delay(60_000); listOf(element("Home")) }
        val start = System.nanoTime()
        assertEquals("Not found in 0.5 s: text \"Pay\".", await(ElementQuery(text = "Pay"), timeout = 500).why)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
        // No time to wait still means one look.
        reader.source = { delay(100); listOf(element("Home")) }
        assertTrue(await(ElementQuery(text = "Home"), timeout = 0).met)
    }

    @Test
    fun `idle is a screen that stays the same for a while`() {
        val stages = (0..5).map { it * 150L to listOf(element("Card", y = 0.1 + it * 0.05)) }
        shows(*stages.toTypedArray())
        val waited = runBlocking { ElementWait(reader).idle(5_000) }
        assertTrue(waited.why, waited.met && waited.why.matches(Regex("""Still after \d+\.\d s\.""")))
        var n = 0
        reader.source = { listOf(element("${n++}")) }
        assertEquals("Still moving after 0.5 s.", runBlocking { ElementWait(reader).idle(500) }.why)
        reader.source = { null }
        n = 0
        reader.source = { if (n++ < 2) listOf(element("$n")) else null }
        assertTrue(runBlocking { ElementWait(reader).idle(500) }.why.startsWith("The screen could no longer be read after 0.5 s"))
        reader.source = { null }
        assertEquals("The screen could not be read in 0.2 s.", runBlocking { ElementWait(reader).idle(200) }.why)
    }

    private val network = NetworkService.getInstance(ctx)

    private fun event(method: String, json: String) = network.receiveForTest(method, Json.parseToJsonElement(json).jsonObject)

    private fun send(id: String, url: String, method: String = "GET", body: String? = null) = event("Network.requestWillBeSent",
        """{"requestId":"$id","type":"Fetch","request":{"url":"$url","method":"$method"${body?.let { ""","postData":${kotlinx.serialization.json.JsonPrimitive(it)}""" }.orEmpty()}}}""")

    private fun answer(id: String, status: Int, body: String = "{}") {
        event("Network.responseReceived", """{"requestId":"$id","response":{"status":$status,"headers":{}}}""")
        event("Network.loadingFinished", """{"requestId":"$id","body":${kotlinx.serialization.json.JsonPrimitive(body)}}""")
    }

    private fun request(query: RequestQuery, absent: Boolean = false, since: Long = 3_000, timeout: Long = 2_000): Waited =
        runBlocking { RequestWait(network, null).request(query, absent, since, timeout) }

    @Test
    fun `waits for a request to be answered`() {
        send("1", "https://api.shop.dev/orders", "POST", """{"item":"egg"}""")
        val waited = runBlocking {
            launch { delay(400); answer("1", 201, """{"order":7}""") }
            RequestWait(network, null).request(RequestQuery(url = "/orders", method = "post", status = "2xx", body = "\"order\":7"), false, 3_000, 5_000)
        }
        assertTrue(waited.why, waited.met && waited.why.startsWith("Answered: 1\tPOST\t201\t"))
        // One sent before the call counts, unless it is older than asked.
        assertTrue(request(RequestQuery(url = "orders")).met)
        Thread.sleep(60)
        assertFalse(request(RequestQuery(url = "orders"), since = 10, timeout = 100).met)
        send("2", "https://api.shop.dev/graphql", "POST", """{"query":"query GetUser { me { id } }"}""")
        answer("2", 200)
        assertTrue("by its GraphQL operation", request(RequestQuery(url = "getuser")).met)
        assertFalse("not by its type", request(RequestQuery(url = "query getuser"), timeout = 100).met)
        // One that failed on the way was not answered.
        send("3", "https://api.shop.dev/pay", "POST")
        event("Network.loadingFailed", """{"requestId":"3","errorText":"Network request failed"}""")
        assertTrue(request(RequestQuery(url = "/pay"), timeout = 100).why.lines().any { it.startsWith("3\tPOST\tNetwork request failed") })
    }

    @Test
    fun `lists what was sent instead`() {
        assertEquals("""No request with URL or operation "/orders", status 201 was answered in 3.1 s. The app sent none.""", request(RequestQuery(url = "/orders", status = "201"), timeout = 100).why)
        send("1", "https://api.shop.dev/products"); answer("1", 200)
        send("2", "https://api.shop.dev/orders", "POST"); answer("2", 500)
        val lines = request(RequestQuery(url = "/orders", status = "201"), timeout = 100).why.lines()
        assertTrue("the one that came closest first: $lines", lines[1].startsWith("2\tPOST\t500") && lines[2].startsWith("1\tGET\t200"))
    }

    @Test
    fun `checks that a request is not sent`() {
        send("1", "https://api.shop.dev/products"); answer("1", 200)
        val none = request(RequestQuery(url = "analytics"), absent = true, timeout = 300)
        assertTrue(none.why, none.met)
        assertEquals("""None was sent in 3.3 s: URL or operation "analytics". The app sent 1 other request in that time.""", none.why)
        // Sent is enough: it does not have to be answered. Known at once, not when the time is up.
        val start = System.nanoTime()
        val sent = runBlocking {
            launch { delay(200); send("2", "https://t.example/analytics", "POST", "open") }
            RequestWait(network, null).request(RequestQuery(url = "analytics", body = "open"), true, 3_000, 10_000)
        }
        assertFalse(sent.met)
        assertTrue(sent.why, sent.why.startsWith("It was sent: 2\tPOST\tpending"))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
    }

    @Test
    fun `a body that was not kept is no proof that it was not sent`() {
        send("1", "https://t.example/analytics", "POST", "open")
        network.all().single().dropBody()
        val unknown = request(RequestQuery(url = "analytics", body = "open"), absent = true, timeout = 100)
        assertFalse(unknown.met)
        assertTrue(unknown.why, unknown.why.startsWith("It may have been sent"))
        assertTrue("another address", request(RequestQuery(url = "orders", body = "open"), absent = true, timeout = 100).met)
    }

    private fun error(tool: String, args: String): String = try {
        runBlocking { DocksideTools.call(ctx, tool, Json.parseToJsonElement(args).jsonObject) }; fail("expected an error"); ""
    } catch (e: ToolError) {
        e.message!!
    }

    @Test
    fun `mistakes are told before anything is waited for`() {
        assertEquals("Give text, id or role: which element to wait for.", error("rn_await_element", "{}"))
        assertEquals("Unknown condition gone: use visible, hidden, exists or text.", error("rn_await_element", """{"text":"a","condition":"gone"}"""))
        assertEquals("Condition text needs expected: what the element must hold.", error("rn_await_element", """{"text":"a","condition":"text"}"""))
        assertEquals("timeout_ms must be from 0 to 120000.", error("rn_await_idle", """{"timeout_ms":200000}"""))
        assertEquals("timeout_ms is out of range.", error("rn_await_idle", """{"timeout_ms":4294967296}"""))
        assertEquals("Give url, method, status or body: which request to wait for.", error("rn_await_request", "{}"))
        assertEquals("status must be a code such as 404, or a class such as 4xx.", error("rn_await_request", """{"status":"ok"}"""))
        assertEquals("absent looks at what the app sends: leave status out.", error("rn_await_request", """{"url":"a","status":"200","absent":true}"""))
    }
}
