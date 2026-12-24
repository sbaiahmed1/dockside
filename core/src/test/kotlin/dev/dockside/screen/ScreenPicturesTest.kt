package dev.dockside.screen

import dev.dockside.a11y.NativeElement
import dev.dockside.core.testContext
import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.NormalizedRect
import java.awt.Color
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ScreenPicturesTest {
    private val ctx = testContext("ScreenPicturesTest")
    private val pictures = ScreenPictures.getInstance(ctx)

    @After
    fun close() = ctx.close()

    private fun picture(width: Int = 400, height: Int = 800, draw: Graphics2D.() -> Unit = {}) = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also {
        it.createGraphics().apply { color = Color.WHITE; fillRect(0, 0, width, height); color = Color.BLACK; draw(); dispose() }
    }

    /** What the device shows, one after the other; the last from then on. */
    private fun shows(vararg stages: BufferedImage) {
        val left = ArrayDeque(stages.toList())
        pictures.capture = { if (left.size > 1) left.removeFirst() else left.first() }
    }

    private fun compare(name: String) = runBlocking { pictures.compare(name) }

    private fun failure(name: String): String = try {
        compare(name); fail("expected an error"); ""
    } catch (e: ScreenPictures.Unusable) {
        e.message!!
    }

    @Test
    fun `finds what changed and where, and leaves the clock out`() {
        shows(picture { fillRect(40, 100, 100, 20) })
        val (file, replaced) = runBlocking { pictures.save("Check out/1") }
        assertTrue(file.path, file.path.matches(Regex(".*\\.dockside/screens/device/Check_out_1-[0-9a-f]{8}\\.png")))
        assertFalse(replaced)
        assertEquals(listOf(file.nameWithoutExtension), pictures.names())
        assertTrue("found by the name of its file too", compare(file.nameWithoutExtension).regions.isEmpty())
        shows(picture { fillRect(40, 100, 100, 20); fillRect(10, 10, 30, 10) })
        assertTrue("only the status bar", compare("Check out/1").regions.isEmpty())
        // The heading moved down by 20, and something new is far from it.
        shows(picture { fillRect(40, 120, 100, 20); fillRect(200, 600, 20, 8) })
        val changed = compare("Check out/1")
        assertEquals(2, changed.regions.size)
        val heading = changed.regions[0]
        assertEquals(listOf(0.1, 0.125, 0.25, 0.05), listOf(heading.x, heading.y, heading.width, heading.height))
        assertEquals(0.5, changed.regions[1].x, 0.001)
        assertEquals((4000 + 160) / (400.0 * (800 - 56)), changed.share, 0.0001)
        assertEquals(Color(0xFF2020).rgb, changed.marked.getRGB(39, 98))
        assertTrue(runBlocking { pictures.save("Check out/1") }.second)
        shows(picture { fillRect(40, 120, 100, 20); fillRect(200, 600, 20, 8); color = Color(0xF0F0F3); fillRect(40, 300, 300, 200) })
        assertEquals("a light card on white", 1, compare("Check out/1").regions.size)
    }

    @Test
    fun `texts are compared also when no pixel changed, but not those that move by themselves`() {
        fun tells(vararg texts: Pair<String, Double>) { ScreenReader.getInstance(ctx).source = { texts.map { (text, y) -> NativeElement("text", text, "", NormalizedRect(0.1, y, 0.5, 0.05), 80.0, 32.0, false, false) } } }
        shows(picture { fillRect(40, 400, 100, 20) }, picture { fillRect(40, 410, 100, 20) })
        tells("Pay" to 0.2, "0:01" to 0.5)
        runBlocking { pictures.save("pay") }
        shows(picture { fillRect(40, 405, 100, 20) })
        tells("Pay now" to 0.2, "0:09" to 0.5)
        val changed = compare("pay")
        assertTrue(changed.regions.isEmpty())
        assertEquals(listOf("changed: \"Pay\" is now \"Pay now\" at 0.350,0.225"), changed.texts)
    }

    @Test
    fun `texts that changed while the picture was taken are not kept with it`() {
        var reads = 0
        ScreenReader.getInstance(ctx).source = { listOf(NativeElement("text", if (reads++ == 0) "Loading" else "Eggs", "", NormalizedRect(0.1, 0.2, 0.5, 0.05), 80.0, 32.0, false, false)) }
        shows(picture())
        runBlocking { pictures.save("list") }
        assertEquals(null, compare("list").texts)
        runBlocking { pictures.save("list") }
        assertEquals(emptyList<String>(), compare("list").texts)
    }

    @Test
    fun `without saved texts the screen's are not asked for`() {
        shows(picture())
        val (file, _) = runBlocking { pictures.save("old") }
        File(file.parentFile, "texts").deleteRecursively()
        var reads = 0
        ScreenReader.getInstance(ctx).source = { reads++; emptyList() }
        assertEquals(null, compare("old").texts)
        assertEquals(0, reads)
    }

    @Test
    fun `what moves by itself is no change`() {
        val a = picture { fillRect(100, 400, 20, 20) }
        val b = picture { fillRect(140, 400, 20, 20) }
        shows(a, b)
        runBlocking { pictures.save("spinner") }
        assertEquals("its mask is not a picture", listOf("spinner"), pictures.names())
        shows(picture { fillRect(105, 400, 10, 20) })
        val same = compare("spinner")
        assertTrue(same.regions.isEmpty())
        assertTrue(same.moving > 0)
        // Saved again while nothing moves: the same place counts.
        shows(a)
        runBlocking { pictures.save("spinner") }
        shows(b)
        assertEquals("where it was and where it is", 2, compare("spinner").regions.size)
    }

    @Test
    fun `other names and other phones have other pictures`() {
        shows(picture())
        val one = runBlocking { pictures.save("home/cart") }.first
        assertFalse(runBlocking { pictures.save("home_cart") }.second)
        assertEquals(2, one.parentFile.listFiles { f -> f.isFile }!!.size)
        val folders = listOf("phone:A" to "Pixel", "phone:B" to "Pixel", "emulator" to "Pixel").map { (id, name) ->
            pictures.device = { DeviceDescriptor(id, name, DevicePlatform.ANDROID, "API 34", running = true) }
            runBlocking { pictures.save("home") }.first.parentFile.name
        }
        assertEquals(3, folders.toSet().size)
        val names = listOf("Pixel (A)", "Pixel [A]", "Pixel A").map { name ->
            pictures.device = { DeviceDescriptor("x", name, DevicePlatform.ANDROID, "API 34", running = true) }
            runBlocking { pictures.save("home") }.first.parentFile.name
        }
        assertEquals("$names", 3, names.toSet().size)
        assertEquals("Pixel_A", names[2])
        assertEquals("shared by name", "Pixel", folders[2])
    }

    @Test
    fun `what fills the place of the status bar is compared too`() {
        shows(picture())
        runBlocking { pictures.save("video") }
        shows(picture { fillRect(0, 0, 400, 50) })
        val full = compare("video")
        assertEquals(1, full.regions.size)
        assertEquals(0.0, full.bar, 0.0)
        shows(picture { fillRect(40, 20, 40, 14) })
        assertEquals(0.07, compare("video").bar, 0.0)
    }

    @Test
    fun `a save that fails leaves the old picture with its mask`() {
        shows(picture { fillRect(100, 400, 20, 20) }, picture { fillRect(140, 400, 20, 20) })
        val (file, _) = runBlocking { pictures.save("spinner") }
        val masks = File(file.parentFile, "moving")
        shows(picture())
        masks.setWritable(false)
        try {
            assertTrue(runCatching { runBlocking { pictures.save("spinner") } }.isFailure)
        } finally {
            masks.setWritable(true)
        }
        shows(picture { fillRect(105, 400, 10, 20) })
        val same = compare("spinner")
        assertTrue(same.regions.isEmpty() && same.moving > 0)
        assertEquals("nothing half written", listOf("moving", file.name), file.parentFile.list()!!.sorted())
    }

    @Test
    fun `each saved picture has its own result`() {
        val (a, b) = listOf("Aa.png", "BB.png").map { ScreenPictures.resultOf(File("/p", it)) }
        assertEquals("the same for Java's hashCode", "Aa".hashCode(), "BB".hashCode())
        assertTrue(a != b && a.parentFile == b.parentFile)
        assertEquals(a, ScreenPictures.resultOf(File("/p", "Aa.png")))
    }

    @Test
    fun `a device selected meanwhile is not compared with the first one's picture`() {
        shows(picture())
        runBlocking { pictures.save("home") }
        val phone = DeviceDescriptor("one", "device", DevicePlatform.IOS, "27.3", running = true)
        var shown = phone
        pictures.device = { shown }
        pictures.capture = { shown = phone.copy(id = "two"); picture() }
        assertEquals("Another device was selected meanwhile: try again.", failure("home"))
    }

    @Test
    fun `says why it cannot compare`() {
        assertEquals("No picture is saved as home for this device.", failure("home"))
        shows(picture())
        runBlocking { pictures.save("home") }
        assertEquals("No picture is saved as cart for this device. There are: home.", failure("cart"))
        shows(picture(800, 400))
        assertEquals("home was saved at 400x800, and the screen is 800x400 now: turn the device back, or save it again.", failure("home"))
        shows(picture(), picture(800, 400))
        assertTrue(failure("home").startsWith("The device is turning"))
    }
}
