package dev.dockside.device

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.awt.image.BufferedImage
import org.junit.Assert.assertEquals
import org.junit.Test

class FullCaptureTest {
    /** A session streaming small portrait frames turned [turns] times, whose full capture is [full]. */
    private class Session(private val full: BufferedImage?, private val likeStream: Boolean) :
        BaseDeviceSession(DeviceDescriptor("id", "Test", DevicePlatform.IOS, "1", true), CoroutineScope(Dispatchers.Default)) {
        override val capabilities = SessionCapabilities(false, false, false, emptySet(), "test")
        override suspend fun start() {}
        override suspend fun touch(event: TouchEvent) {}
        override suspend fun key(input: KeyInput) {}
        override suspend fun button(button: HardwareButton) {}
        override suspend fun rotate(orientation: Orientation) {}
        fun stream(width: Int, height: Int, turns: Int) = publish(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), turns)
        override suspend fun captureFull(): Frame? = full?.let { captured(it, likeStream) }
    }

    private fun capture(session: Session) = kotlinx.coroutines.runBlocking { session.captureFull() }

    @Test
    fun `a full capture in the framebuffer's shape is turned like the stream`() {
        // Simulator in landscape: the stream is the portrait framebuffer turned once; simctl gives the framebuffer.
        val portrait = Session(BufferedImage(1640, 2360, BufferedImage.TYPE_INT_RGB), likeStream = true)
        portrait.stream(382, 550, turns = 1)
        assertEquals(1, capture(portrait)!!.rotation)
        assertEquals(2360, capture(portrait)!!.height)

        // A capture already upright (landscape) is not turned again.
        val landscape = Session(BufferedImage(2360, 1640, BufferedImage.TYPE_INT_RGB), likeStream = true)
        landscape.stream(382, 550, turns = 1)
        assertEquals(0, capture(landscape)!!.rotation)

        // Captures that are always upright (Android) keep no turn.
        val android = Session(BufferedImage(1080, 2400, BufferedImage.TYPE_INT_RGB), likeStream = false)
        android.stream(270, 600, turns = 1)
        assertEquals(0, capture(android)!!.rotation)
    }
}
