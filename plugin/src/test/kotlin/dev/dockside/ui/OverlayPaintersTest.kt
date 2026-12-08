package dev.dockside.ui

import dev.dockside.overlay.LayoutOverlayService
import junit.framework.TestCase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage

/** The layout overlay's painting (moved out of core's OverlaysTest: the painter is UI). */
class OverlayPaintersTest : TestCase() {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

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
