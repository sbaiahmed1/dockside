package dev.dockside.settings

import dev.dockside.device.android.Adb
import kotlinx.coroutines.delay

/**
 * Enrolls a fingerprint on an Android emulator the way a user would: a screen-lock PIN (fingerprints
 * require one), then the Settings enrollment screens, answering each sensor prompt with
 * `adb emu finger touch`. Removing the PIN removes the enrolled fingerprints again.
 */
object AndroidFingerprint {
    /** The PIN Dockside sets; also needed to unlock the emulator while enrolled. */
    const val PIN = "1111"

    private val buttons = listOf("I AGREE", "AGREE", "ACCEPT", "NEXT", "CONTINUE", "START", "MORE", "OK")

    suspend fun enrolledCount(adb: Adb): Int =
        Regex(""""count":(\d+)""").find(adb.shell("dumpsys", "fingerprint").stdout)?.groupValues?.get(1)?.toInt() ?: 0

    suspend fun enroll(adb: Adb) {
        if (enrolledCount(adb) > 0) return
        val pin = adb.shell("locksettings", "set-pin", PIN)
        if (!pin.stdout.contains("Pin set")) {
            // A lock already exists: only Dockside's own PIN can be reused.
            val again = adb.shell("locksettings", "set-pin", "--old", PIN, PIN)
            if (!again.stdout.contains("Pin set")) {
                error("The emulator already has a screen lock. Remove it in Settings > Security, then enroll again.")
            }
        }
        adb.shell("am", "start", "-a", "android.settings.FINGERPRINT_ENROLL")
        delay(2500)
        var unread = 0
        for (step in 1..40) {
            // Not a guess from the screen before: a tap would land on something else. While it animates it cannot be read.
            val items = screen(adb)
            if (items == null) {
                if (++unread == MAX_UNREAD) error("The fingerprint screen could not be read; finish the enrollment in the emulator's Settings app.")
                delay(1500)
                continue
            }
            unread = 0
            val texts = items.map { it.first }
            when {
                texts.any { it.equals("Fingerprint added", ignoreCase = true) } -> {
                    items.firstOrNull { it.first.equals("DONE", ignoreCase = true) }?.let { tap(adb, it.second) }
                    break
                }
                texts.any { it.contains("PIN", ignoreCase = true) } && items.none { it.first.uppercase() in buttons } -> {
                    adb.shell("input", "text", PIN)
                    adb.shell("input", "keyevent", "66")
                }
                else -> {
                    val button = buttons.firstNotNullOfOrNull { want -> items.firstOrNull { it.first.equals(want, ignoreCase = true) } }
                    if (button != null) tap(adb, button.second) else adb.run("emu", "finger", "touch", "1")
                }
            }
            delay(1500)
        }
        if (enrolledCount(adb) == 0) error("Fingerprint enrollment did not complete; finish it in the emulator's Settings app.")
        adb.shell("input", "keyevent", "3") // back to the home screen
    }

    /**
     * Unlocks the lock screen so apps can start: after a restart, Android keeps apps from running
     * until the screen lock is entered, and a fingerprint enrollment needs one (Dockside's [PIN]).
     */
    suspend fun unlock(adb: Adb) {
        suspend fun locked() = adb.shell("dumpsys", "window").stdout.contains("isKeyguardShowing=true")
        if (!locked()) return
        adb.shell("input", "keyevent", "224") // wake up
        adb.shell("wm", "dismiss-keyguard")
        delay(800)
        if (!locked()) return
        adb.shell("input", "text", PIN)
        adb.shell("input", "keyevent", "66")
        delay(1500)
    }

    suspend fun unenroll(adb: Adb) {
        // Removing the screen lock deletes enrolled fingerprints.
        adb.shell("locksettings", "clear", "--old", PIN)
    }

    /** The texts on the screen and where they are, null when it cannot be read. */
    private suspend fun screen(adb: Adb): List<Pair<String, IntArray>>? {
        dev.dockside.a11y.NativeAccessibility.makeRoom(adb)
        adb.shell("rm", "-f", "/sdcard/dockside-ui.xml")
        if ("dumped to" !in adb.shell("uiautomator", "dump", "/sdcard/dockside-ui.xml").stdout) return null
        val xml = adb.shell("cat", "/sdcard/dockside-ui.xml").stdout
        return Regex("""text="([^"]+)"[^>]*?bounds="\[(\d+),(\d+)]\[(\d+),(\d+)]"""").findAll(xml).map { m ->
            m.groupValues[1] to intArrayOf(m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].toInt(), m.groupValues[5].toInt())
        }.toList()
    }

    private const val MAX_UNREAD = 6

    private suspend fun tap(adb: Adb, bounds: IntArray) {
        adb.shell("input", "tap", ((bounds[0] + bounds[2]) / 2).toString(), ((bounds[1] + bounds[3]) / 2).toString())
    }
}
