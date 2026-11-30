package dev.dockside.testing

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.a11y.NativeAccessibility
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Taps on the main device repeated on the mirrored one: on the same element (found by its label in
 * the mirrored device's accessibility tree) when there is one, since layouts differ between iOS and
 * Android; at the same place otherwise. Swipes are repeated at the same place.
 */
@Service(Service.Level.PROJECT)
class MirrorService(private val project: Project, private val scope: CoroutineScope) {
    private var down: Pair<TouchPoint, Long>? = null
    private val moves = mutableListOf<TouchPoint>()

    /** What happened to the last mirrored tap (for the panel and tests). */
    @Volatile var lastOutcome: String? = null
        private set

    fun onTouch(event: TouchEvent) {
        val devices = DeviceManager.getInstance(project)
        if (devices.mirror.value == null || event.points.size != 1) return
        val p = event.points.single()
        when (event.phase) {
            TouchPhase.DOWN -> {
                down = p to System.currentTimeMillis()
                moves.clear()
            }
            TouchPhase.MOVE -> moves += p
            TouchPhase.UP -> {
                val (start, at) = down ?: return
                down = null
                val distance = kotlin.math.hypot(p.x - start.x, p.y - start.y)
                if (distance > 0.03) {
                    val path = listOf(start) + moves.toList() + p
                    devices.mirrorInput { s ->
                        s.touch(TouchEvent(TouchPhase.DOWN, listOf(path.first())))
                        for (point in path.drop(1).dropLast(1)) {
                            delay(16)
                            s.touch(TouchEvent(TouchPhase.MOVE, listOf(point)))
                        }
                        s.touch(TouchEvent(TouchPhase.UP, listOf(path.last())))
                    }
                    lastOutcome = "swipe"
                } else {
                    val held = System.currentTimeMillis() - at
                    scope.launch { tap(start, held) }
                }
            }
        }
    }

    private suspend fun tap(point: TouchPoint, held: Long) {
        val devices = DeviceManager.getInstance(project)
        if (devices.mirror.value == null) return
        val target = elementOnMirror(point) ?: point
        lastOutcome = if (target === point) "tap at the same place" else "tap on the same element"
        devices.mirrorInput { s ->
            s.touch(TouchEvent(TouchPhase.DOWN, listOf(target)))
            delay(held.coerceIn(50, 1500))
            s.touch(TouchEvent(TouchPhase.UP, listOf(target)))
        }
    }

    /** The centre of the element with the tapped element's label on the mirrored device, or null. */
    private suspend fun elementOnMirror(point: TouchPoint): TouchPoint? {
        val raw = runCatching {
            RuntimeBridge.getInstance(project).callAsync("describeAt", buildJsonObject { put("x", point.x); put("y", point.y) })
        }.getOrNull() as? JsonObject ?: return null
        val label = listOf("label", "text", "id").firstNotNullOfOrNull { (raw[it] as? JsonPrimitive)?.contentOrNull }?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val devices = DeviceManager.getInstance(project)
        val device = devices.mirror.value?.device ?: return null
        val adb = if (device.platform == DevicePlatform.ANDROID) devices.android.adbFor(device) else null
        val elements = runCatching { NativeAccessibility.read(device, adb) }.getOrNull() ?: return null
        val match = elements.filter { it.label.equals(label, ignoreCase = true) }
            .minByOrNull { kotlin.math.abs(it.frame.y + it.frame.height / 2 - point.y) } ?: return null
        return TouchPoint(match.frame.x + match.frame.width / 2, match.frame.y + match.frame.height / 2)
    }

    companion object {
        fun getInstance(project: Project): MirrorService = project.service()
    }
}
