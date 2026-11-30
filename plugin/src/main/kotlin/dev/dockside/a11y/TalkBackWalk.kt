package dev.dockside.a11y

import dev.dockside.device.DeviceSession
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.device.android.Adb
import dev.dockside.inspector.NormalizedRect
import kotlinx.coroutines.delay
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * A real TalkBack run on an Android emulator: TalkBack is turned on, its focus is moved through the
 * screen with the swipe-right gesture (sent as touches on the emulator's screen, which TalkBack reads
 * as gestures; `adb shell input` swipes are not), and each element it lands on is recorded. TalkBack
 * is put back as it was. The iOS simulator has no VoiceOver.
 */
object TalkBackWalk {
    const val SERVICE = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    /** Where TalkBack's focus landed: what it reads, and the element's frame (fractions of the screen). */
    data class Step(val label: String, val className: String, val frame: NormalizedRect)

    /** [notes]: what happened at each swipe (for diagnosis). */
    data class Walk(val steps: List<Step>, val finished: Boolean, val notes: List<String> = emptyList())

    suspend fun isInstalled(adb: Adb): Boolean =
        "package:com.google.android.marvin.talkback" in adb.shell("pm", "list", "packages", "com.google.android.marvin.talkback").stdout

    /** Swipes through the screen with TalkBack on, at most [maxSteps] times; null without TalkBack. */
    suspend fun walk(adb: Adb, session: DeviceSession, appId: String? = null, maxSteps: Int = 30): Walk? {
        if (!isInstalled(adb) || !NativeAccessibility.ensureDumper(adb)) return null
        val size = Regex("""(\d+)x(\d+)""").findAll(adb.shell("wm", "size").stdout).lastOrNull() ?: return null
        val (width, height) = size.groupValues[1].toDouble() to size.groupValues[2].toDouble()
        val services = adb.shell("settings", "get", "secure", "enabled_accessibility_services").stdout.trim()
        val enabled = adb.shell("settings", "get", "secure", "accessibility_enabled").stdout.trim()
        val steps = mutableListOf<Step>()
        val notes = mutableListOf<String>()
        var finished = false
        try {
            // TalkBack asks for permission to post notifications the first time it starts: a system
            // dialog TalkBack's focus would be held in.
            adb.shell("pm", "grant", "com.google.android.marvin.talkback", "android.permission.POST_NOTIFICATIONS")
            if (SERVICE !in services) {
                val list = listOf(services).filter { it.isNotEmpty() && it != "null" } + SERVICE
                adb.shell("settings", "put", "secure", "enabled_accessibility_services", list.joinToString(":"))
            }
            adb.shell("settings", "put", "secure", "accessibility_enabled", "1")
            // TalkBack binds, then turns on touch exploration.
            for (attempt in 0 until 20) {
                if (adb.shell("settings", "get", "secure", "touch_exploration_enabled").stdout.trim() == "1") break
                delay(500)
            }
            notes += "touch exploration: " + adb.shell("settings", "get", "secure", "touch_exploration_enabled").stdout.trim()
            delay(2500)
            var repeats = 0
            for (i in 0 until maxSteps) {
                swipeRight(session)
                delay(900)
                val node = NativeAccessibility.androidFocus(adb)
                notes += "swipe ${i + 1}: " + (node?.let { "${it["text"] ?: it["contentDescription"]} ${it["bounds"]}" } ?: "no focus")
                if (node == null) continue
                // Another app's window (a system dialog): not the screen being audited.
                val owner = node["package"]?.jsonPrimitive?.content
                if (appId != null && owner != null && owner != appId) continue
                val b = node["bounds"]?.jsonArray?.map { it.jsonPrimitive.int } ?: continue
                val label = listOf("contentDescription", "text").firstNotNullOfOrNull { k -> node[k]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } } ?: ""
                val step = Step(label, node["class"]?.jsonPrimitive?.content.orEmpty().substringAfterLast('.'),
                    NormalizedRect(b[0] / width, b[1] / height, (b[2] - b[0]) / width, (b[3] - b[1]) / height))
                // At the end of the screen, swiping keeps TalkBack where it is.
                if (steps.lastOrNull() == step) {
                    if (++repeats >= 2) {
                        finished = true
                        break
                    }
                    continue
                }
                repeats = 0
                // Past the last element TalkBack starts over from the first: the screen is done.
                if (step in steps) {
                    finished = true
                    break
                }
                steps += step
            }
        } finally {
            if (services.isEmpty() || services == "null") adb.shell("settings", "delete", "secure", "enabled_accessibility_services")
            else adb.shell("settings", "put", "secure", "enabled_accessibility_services", services)
            adb.shell("settings", "put", "secure", "accessibility_enabled", if (enabled == "1") "1" else "0")
            delay(1500)
        }
        return Walk(steps, finished, notes)
    }

    /** TalkBack's "next element" gesture: one finger, left to right, quickly. */
    private suspend fun swipeRight(session: DeviceSession) {
        val y = 0.55
        session.touch(TouchEvent(TouchPhase.DOWN, listOf(TouchPoint(0.2, y))))
        for (i in 1..6) {
            delay(20)
            session.touch(TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(0.2 + 0.6 * i / 6, y))))
        }
        session.touch(TouchEvent(TouchPhase.UP, listOf(TouchPoint(0.8, y))))
    }

    /**
     * What the walk shows about the screen: elements read after something shown below them (the
     * order TalkBack users hear), and controls the model expects that TalkBack never reached.
     */
    fun issues(walk: Walk, focus: List<FocusStop>): List<A11yIssue> {
        val out = mutableListOf<A11yIssue>()
        fun stopAt(frame: NormalizedRect) = focus.filter { it.frame != null && it.frame.overlaps(frame) }
            .minByOrNull { kotlin.math.abs(it.frame!!.y - frame.y) + kotlin.math.abs(it.frame.height - frame.height) }
        fun issue(rule: String, severity: IssueSeverity, message: String, frame: NormalizedRect, stop: FocusStop?) =
            A11yIssue(rule, severity, message, stop?.id ?: 0, stop?.owners.orEmpty(), stop?.element ?: "View", frame, stop?.site)
        for (i in 1 until walk.steps.size) {
            val prev = walk.steps[i - 1]
            val step = walk.steps[i]
            val a = prev.frame
            val b = step.frame
            val sameColumn = b.x < a.x + a.width && a.x < b.x + b.width
            if (sameColumn && b.y + b.height <= a.y + 0.002) {
                out += issue("talkback-order", IssueSeverity.WARNING,
                    "TalkBack reads \"${step.label.ifEmpty { step.className }}\" after \"${prev.label.ifEmpty { prev.className }}\", which is shown below it: TalkBack users hear the screen out of order. Put it earlier in the component tree (or in a view that comes first).",
                    b, stopAt(b))
            }
        }
        // Only a walk that reached the end of the screen tells what TalkBack cannot reach.
        if (walk.finished) {
            for (stop in focus.filter { it.interactive && it.frame != null && it.frame.y >= 0 && it.frame.y + it.frame.height <= 1 }) {
                if (walk.steps.none { it.frame.overlaps(stop.frame!!) }) {
                    out += issue("talkback-unreached", IssueSeverity.ERROR,
                        "TalkBack never reached \"${stop.label.ifEmpty { stop.component }}\" when swiping through the screen: TalkBack users cannot find or activate it.",
                        stop.frame!!, stop)
                }
            }
        }
        return out
    }
}
