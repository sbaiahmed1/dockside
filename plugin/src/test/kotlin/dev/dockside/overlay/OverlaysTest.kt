package dev.dockside.overlay

import com.sun.net.httpserver.HttpServer
import dev.dockside.ui.OverlayPainters
import junit.framework.TestCase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import javax.imageio.ImageIO

class OverlaysTest : TestCase() {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    fun testLayoutOverlayIsParsedAsScreenFractions() {
        val raw = json(
            """{"root":{"width":400,"height":800},
               "boxes":[{"id":1,"frame":{"x":0,"y":0,"width":400,"height":800},"depth":0},{"id":2,"frame":{"x":8,"y":8,"width":200,"height":100},"depth":1}],
               "focus":{"id":2,"name":"Card","element":"RCTView","frame":{"x":8,"y":8,"width":200,"height":100},
                 "margin":{"top":8,"right":8,"bottom":8,"left":null},"padding":{"top":12,"right":12,"bottom":12,"left":12},"border":{"top":1,"right":1,"bottom":1,"left":1},
                 "flex":{"direction":"row","justify":"flex-start","align":"stretch","wrap":"nowrap","gap":10,"rowGap":null,"columnGap":null},
                 "children":[{"x":21,"y":21,"width":50,"height":50}],"parent":null}}""",
        )
        val overlay = LayoutOverlayService.parse(raw)!!
        assertEquals(2, overlay.boxes.size)
        assertEquals(0.02, overlay.boxes[1].rect.x, 1e-9)
        val focus = overlay.focus!!
        assertEquals(0.5, focus.frame.width, 1e-9)
        assertEquals("8 8 8 auto", focus.margin.toString())
        assertEquals("12", focus.padding.toString())
        assertEquals(10.0, focus.flex!!.mainGap)
        assertTrue(focus.flex!!.row)
        assertEquals(1, focus.children.size)
        assertNull("no root, nothing to draw", LayoutOverlayService.parse(json("""{"root":null,"boxes":[],"focus":null}""")))
    }

    fun testTouchAreasAndClock() {
        val raw = Json.parseToJsonElement(
            """[{"id":5,"frame":{"x":100,"y":100,"width":20,"height":20},"hit":{"x":90,"y":90,"width":40,"height":40},"kind":"Pressable","source":"react-native","enabled":true,"name":"Pressable","stack":"at X"},
               {"id":6,"frame":{"x":0,"y":400,"width":400,"height":80},"hit":{"x":0,"y":400,"width":400,"height":80},"kind":"Pan","source":"gesture-handler","enabled":false,"name":"GestureDetector"}]""",
        ) as JsonArray
        val areas = AnimationService.parseAreas(raw, 400.0, 800.0)
        assertEquals(listOf("Pressable", "Pan"), areas.map { it.kind })
        assertTrue(areas[0].grown)
        assertEquals(40.0, areas[0].hitWidth)
        assertFalse(areas[1].grown)
        assertTrue(areas[1].gestureHandler)
        assertFalse(areas[1].enabled)
        assertEquals("at X", (areas[0].site["stack"] as kotlinx.serialization.json.JsonPrimitive).content)

        val start = ClockState(1.0, false, 0)
        // Paused: the device says speed 0, the state keeps the speed to resume at.
        assertEquals(ClockState(0.25, true, 42), AnimationService.parseClock(json("""{"speed":0,"frames":42,"time":1}"""), 0.25, true, start))
        assertEquals("This app does not use Reanimated.", AnimationService.parseClock(json("""{"error":"This app does not use Reanimated."}"""), 0.5, false, start).error)
    }

    fun testFigmaLinks() {
        assertEquals("AbC123" to "12:34", DesignOverlayService.parseFigmaLink("https://www.figma.com/design/AbC123/My-App?node-id=12-34&t=xyz"))
        assertEquals("Key9" to "1:2", DesignOverlayService.parseFigmaLink("https://figma.com/file/Key9/Name?type=design&node-id=1%3A2"))
        assertEquals("Branch7" to "3:4", DesignOverlayService.parseFigmaLink("https://www.figma.com/design/Main1/branch/Branch7/Name?node-id=3-4"))
        assertNull("no frame", DesignOverlayService.parseFigmaLink("https://www.figma.com/design/AbC123/My-App"))
        assertNull("not Figma", DesignOverlayService.parseFigmaLink("https://example.com/design/AbC123/x?node-id=1-2"))
    }

    fun testDifferenceIsBlackWhereTheyMatch() {
        val device = BufferedImage(100, 200, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 100, 200); color = Color.BLUE; fillRect(10, 10, 30, 30); dispose() }
        }
        // The design at twice the size, with the square 10 points lower.
        val design = BufferedImage(200, 400, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { color = Color.WHITE; fillRect(0, 0, 200, 400); color = Color.BLUE; fillRect(20, 40, 60, 60); dispose() }
        }
        val diff = DesignOverlayService.difference(device, design)
        assertEquals(0, diff.getRGB(80, 150) and 0xFFFFFF)
        assertEquals("same blue", 0, diff.getRGB(25, 30) and 0xFFFFFF)
        assertTrue("only the device has the top of the square", diff.getRGB(25, 12) and 0xFFFFFF != 0)
        assertTrue("only the design has its bottom", diff.getRGB(25, 45) and 0xFFFFFF != 0)
    }

    fun testFigmaFrameIsRenderedThroughTheApi() {
        val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(786, 1704, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var token: String? = null
        var query: String? = null
        server.createContext("/v1/images/File1") { ex ->
            token = ex.requestHeaders.getFirst("X-Figma-Token")
            query = ex.requestURI.rawQuery
            val body = """{"err":null,"images":{"12:34":"http://127.0.0.1:${server.address.port}/render.png"}}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.createContext("/render.png") { ex -> ex.sendResponseHeaders(200, png.size.toLong()); ex.responseBody.use { it.write(png) } }
        server.createContext("/v1/images/Denied") { ex ->
            val body = """{"status":403,"err":"Invalid token"}""".toByteArray()
            ex.sendResponseHeaders(403, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        System.setProperty("dockside.figmaApi", "http://127.0.0.1:${server.address.port}")
        try {
            val image = runBlocking { figma("https://www.figma.com/design/File1/App?node-id=12-34", "secret") }
            assertEquals(786, image.width)
            assertEquals("secret", token)
            assertEquals("ids=12%3A34&format=png&scale=2", query)
            val denied = runCatching { runBlocking { figma("https://www.figma.com/design/Denied/App?node-id=1-2", "bad") } }.exceptionOrNull()
            assertTrue(denied?.message, denied?.message?.contains("403") == true)
        } finally {
            System.clearProperty("dockside.figmaApi")
            server.stop(0)
        }
    }

    private suspend fun figma(link: String, token: String): BufferedImage = DesignOverlayService.renderFigma(link, token)

    fun testBoxModelIsPaintedInItsColors() {
        val overlay = LayoutOverlayService.parse(
            json(
                """{"root":{"width":100,"height":100},"boxes":[],
                   "focus":{"id":1,"name":"Card","element":"RCTView","frame":{"x":20,"y":20,"width":60,"height":60},
                     "margin":{"top":10,"right":10,"bottom":10,"left":10},"padding":{"top":10,"right":10,"bottom":10,"left":10},"border":{"top":0,"right":0,"bottom":0,"left":0},
                     "flex":null,"children":[],"parent":null}}""",
            ),
        )
        val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, 100, 100)
        OverlayPainters.paintLayout(g, Rectangle(0, 0, 100, 100), overlay)
        g.dispose()
        fun tint(x: Int, y: Int) = Color(image.getRGB(x, y))
        assertTrue("margin is orange: ${tint(15, 50)}", tint(15, 50).let { it.red > it.blue + 40 })
        assertTrue("padding is green: ${tint(25, 50)}", tint(25, 50).let { it.green > it.blue + 20 && it.green > it.red - 10 })
        assertTrue("content is blue: ${tint(50, 50)}", tint(50, 50).let { it.blue > it.red + 20 })
        assertEquals("outside is untouched", Color.WHITE, tint(5, 95))
    }
}
