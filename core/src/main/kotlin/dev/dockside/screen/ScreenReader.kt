package dev.dockside.screen

import dev.dockside.a11y.NativeAccessibility
import dev.dockside.a11y.NativeElement
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLog
import dev.dockside.core.mcp.McpSession
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.ios.Devicectl
import dev.dockside.device.ios.Simctl
import dev.dockside.project.AppRunner
import dev.dockside.secrets.Secrets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** What the device shows, as [ScreenText] lines; [settled] when two reads in a row gave the same. */
class Screen(val elements: List<NativeElement>, val settled: Boolean) {
    val lines: List<String> = ScreenText.lines(elements)
}

/**
 * Reads what is on the selected device's screen for agents: the platform's own accessibility tree, so it covers
 * any app, native views and system alerts, and needs no connection to the app's JavaScript.
 */
class ScreenReader(private val ctx: DocksideContext) {
    /** One read of the device's tree, null when it cannot be read; replaced in tests. */
    internal var source: suspend () -> List<NativeElement>? = {
        val devices = DeviceManager.getInstance(ctx)
        devices.session.value?.device?.let { NativeAccessibility.read(it, devices.android.adbFor(it), overlays = true) }
    }

    /** For a screen with nothing on it: whether the simulator kept its apps from telling, which is put right for those started next. Replaced in tests. */
    internal var exposure: suspend () -> Simctl.Exposure = {
        val device = DeviceManager.getInstance(ctx).session.value?.device
        if (device != null && device.platform == DevicePlatform.IOS && !Devicectl.isPhysical(device)) Simctl.exposeApps(device.id) else Simctl.Exposure.ON
    }
    internal var launchedAt: (String) -> Long = { AppRunner.getInstance(ctx).launchedAt(it) }
    internal var settleMs = SETTLE_MS

    /** The devices whose apps were found to tell nothing, and when: so does the one that runs until it is started again. */
    private val silent = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Why [device] shows nothing at all, when it is the simulator's doing. */
    private suspend fun whyEmpty(device: String): String? {
        val why = "Screen: the app does not tell what it shows, because the simulator had that turned off (Maestro and XCUITest leave it so)."
        val now = exposure()
        if (now != Simctl.Exposure.ON) silent[device] = System.currentTimeMillis()
        if (now == Simctl.Exposure.OFF) return "$why Dockside could not turn it on. Run: xcrun simctl spawn $device defaults write com.apple.Accessibility ApplicationAccessibilityEnabled -bool true, then start the app again with rn_run_app."
        return silent[device]?.takeIf { launchedAt(device) <= it }?.let { "$why It is on again: start the app again with rn_run_app." }
    }

    /** What keeps an Android device's screen from being read, such as a test that runs; replaced in tests. */
    internal var blocked: suspend () -> String? = {
        val devices = DeviceManager.getInstance(ctx)
        devices.session.value?.device?.let { devices.android.takeIf { _ -> it.platform == DevicePlatform.ANDROID }?.adbFor(it) }?.let { NativeAccessibility.holder(it) }
    }

    /** [blocked], or null when even that cannot be told. */
    private suspend fun blocker(): String? = try {
        blocked()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        docksideLog().info("Could not tell what keeps the screen from being read", e)
        null
    }

    private val memory = ScreenMemory()

    suspend fun read(): List<NativeElement>? = try {
        // Hidden before a long text is cut.
        source()?.let { elements ->
            val secrets = Secrets.of(ctx)
            elements.map { it.copy(label = secrets.hide(it.label), value = secrets.hide(it.value)) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        docksideLog().info("Could not read the screen", e)
        null
    }

    /** The lines last found settled: what an action started from. */
    @Volatile private var before: List<String>? = null

    /** Something was done whose effect was not looked at yet, so the next look allows for a change that starts late. */
    @Volatile private var pending = false

    fun actedWithoutLooking() { pending = true }

    /**
     * Reads until two reads in a row are the same, for about [withinMs]: the screen has taken in an action. One
     * that never stops moving is returned as last read. A screen still as it was before the action may not have
     * started to change (a button that asks a server, the way to the home screen), so it counts as settled only
     * after [LATE_MS], unless nothing was done ([acted] is false); [atLeastMs] says so of any screen, for an action
     * that goes through stages. Null when it cannot be read, for which the first read may take [firstMs].
     */
    suspend fun settled(withinMs: Long = SETTLE_MS, atLeastMs: Long = 0, firstMs: Long = withinMs, acted: Boolean = true): Screen? {
        val start = System.nanoTime()
        val end = start + withinMs * 1_000_000
        val earlier = before
        val late = acted || pending
        pending = false
        var last = Screen(withTimeoutOrNull(firstMs) { read() } ?: return null, settled = false)
        while (System.nanoTime() < end) {
            delay(BETWEEN_READS_MS)
            // A read that outlasts the time left is not waited for: the one before it is the answer. One that fails is tried again.
            val left = (end - System.nanoTime()) / 1_000_000
            val next = (withTimeoutOrNull(left.coerceAtLeast(1)) { Read(read()) } ?: return last).elements?.let { Screen(it, settled = false) } ?: continue
            // Nothing at all is what a closing alert or a starting app shows for a moment: read on.
            if (next.lines == last.lines && next.lines.isNotEmpty() &&
                (System.nanoTime() - start) / 1_000_000 >= (if (late && next.lines == earlier) maxOf(LATE_MS, atLeastMs) else atLeastMs)) {
                before = next.lines
                return Screen(next.elements, settled = true)
            }
            last = next
        }
        return last
    }

    /** The settled screen for the agent that is calling: whole, or only what changed since what it was last sent. */
    suspend fun describe(whole: Boolean = false, atLeastMs: Long = 0, acted: Boolean = true): String {
        val screen = settled(settleMs, atLeastMs = atLeastMs, firstMs = FIRST_READ_MS, acted = acted) ?: return "Screen: could not be read${blocker()?.let { ", because $it is running on the device and keeps the connection that reads it. Wait until it ends, or stop it" } ?: ""}. Use rn_screenshot."
        val device = DeviceManager.getInstance(ctx).session.value?.device?.id.orEmpty()
        if (screen.lines.isEmpty()) whyEmpty(device)?.let { return it }
        return memory.answer(currentCoroutineContext()[McpSession]?.id, device, screen, whole)
    }

    /** One read that ended; its elements are null when it failed. */
    private class Read(val elements: List<NativeElement>?)

    companion object : ServiceKey<ScreenReader>(::ScreenReader) {
        /** The first read may start the helper, or push Dockside's reader to the device. */
        const val FIRST_READ_MS = 10_000L
        const val SETTLE_MS = 2_500L
        /** How long a change may take to start. */
        const val LATE_MS = 800L
        private const val BETWEEN_READS_MS = 80L
    }
}
