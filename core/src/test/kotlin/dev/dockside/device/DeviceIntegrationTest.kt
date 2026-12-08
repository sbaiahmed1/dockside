package dev.dockside.device

import dev.dockside.device.android.AndroidDeviceProvider
import dev.dockside.device.ios.IosDeviceProvider
import dev.dockside.device.ios.SimHelperSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Talks to real devices. Opt in with `DOCKSIDE_DEVICE_TESTS=1`; frames are written to
 * `DOCKSIDE_TEST_OUT` (default: build/device-test) for inspection.
 */
class DeviceIntegrationTest {
    private val enabled = System.getenv("DOCKSIDE_DEVICE_TESTS") == "1"
    private val out = File(System.getenv("DOCKSIDE_TEST_OUT") ?: "build/device-test").apply { mkdirs() }

    private fun save(frame: Frame, name: String) {
        ImageIO.write(frame.image, "png", File(out, "$name.png"))
    }

    private suspend fun DeviceSession.nextFrame(after: Long = 0): Frame =
        withTimeout(30.seconds) { frames.filterNotNull().first { it.seq > after } }

    @Test
    fun iosSimulatorStreamsAndAcceptsInput() = runBlocking {
        assumeTrue(enabled)
        val helper = File(System.getenv("DOCKSIDE_SIM_HELPER") ?: "../sim-helper/.build/out/Products/Release/dockside-sim-helper")
        assumeTrue("helper not built", helper.isFile)
        val provider = IosDeviceProvider()
        val device = provider.list().firstOrNull { it.running } ?: run { assumeTrue("no booted simulator", false); return@runBlocking }
        val scope = CoroutineScope(SupervisorJob())
        val session = SimHelperSession(device, scope, helper)
        try {
            session.start()
            session.setViewportSize(600, 1300)
            val first = session.nextFrame()
            save(first, "ios-first")
            // Up to the native width of the largest simulator (13-inch iPad Pro: 2064 px).
            assertTrue("first frame width ${first.width}", first.width in 100..2064)
            withTimeout(40.seconds) { while (!session.inputReady) delay(200) }
            // Home, then a left-to-right swipe opens the Today view: a deterministic screen change.
            session.button(HardwareButton.HOME)
            delay(1500)
            val home = session.frames.value!!
            save(home, "ios-home")
            horizontalSwipe(session, 0.1, 0.9)
            val moved = session.nextFrame(home.seq)
            delay(1000)
            save(session.frames.value ?: moved, "ios-after-swipe")
            horizontalSwipe(session, 0.9, 0.1)
            delay(1000)
            session.key(KeyInput.Special(SpecialKey.ESCAPE))
            session.rotate(Orientation.LANDSCAPE_LEFT)
            delay(2500)
            save(session.frames.value!!, "ios-landscape-left")
            session.rotate(Orientation.PORTRAIT)
            delay(2000)
        } finally {
            session.close()
            scope.cancel()
        }
    }

    @Test
    fun androidEmulatorStreamsAndAcceptsInput() = runBlocking {
        assumeTrue(enabled)
        val provider = AndroidDeviceProvider()
        assumeTrue(provider.unavailableReason() == null)
        val device = provider.list().firstOrNull() ?: run { assumeTrue("no AVD", false); return@runBlocking }
        val booted = withTimeout(6.minutes) { provider.boot(device) }
        val scope = CoroutineScope(SupervisorJob())
        val session = provider.openSession(booted, scope)
        try {
            session.start()
            session.setViewportSize(540, 1200)
            val first = session.nextFrame()
            save(first, "android-first")
            assertTrue("session failed: ${session.status.value}", session.status.value is SessionStatus.Streaming)
            session.button(HardwareButton.HOME)
            delay(1500)
            // Swipe up from the bottom opens the app drawer on the launcher.
            swipe(session, 0.85, 0.3)
            delay(1500)
            save(session.frames.value!!, "android-after-swipe")
            session.button(HardwareButton.HOME)
            session.rotate(Orientation.LANDSCAPE_LEFT)
            delay(3000)
            save(session.frames.value!!, "android-landscape-left")
            session.rotate(Orientation.PORTRAIT)
            delay(2000)
            save(session.frames.value!!, "android-portrait-again")
        } finally {
            session.close()
            scope.cancel()
        }
    }

    private suspend fun horizontalSwipe(session: DeviceSession, fromX: Double, toX: Double) {
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(fromX, 0.5))))
        for (i in 1..12) {
            delay(16)
            session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(fromX + (toX - fromX) * i / 12, 0.5))))
        }
        session.touch(TouchEvent(TouchPhase.UP, listOf(TouchPoint(toX, 0.5))))
    }

    private suspend fun swipe(session: DeviceSession, fromY: Double, toY: Double) {
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(0.5, fromY))))
        for (i in 1..12) {
            delay(16)
            session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(0.5, fromY + (toY - fromY) * i / 12))))
        }
        session.touch(TouchEvent(TouchPhase.UP, listOf(TouchPoint(0.5, toY))))
    }
}
