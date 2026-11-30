package dev.dockside.overlay

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.NormalizedRect
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** What answers touches: a Gesture Handler detector or a React Native touchable, and its hit area. */
data class TouchArea(
    val id: Int,
    val frame: NormalizedRect,
    /** The view grown by hitSlop: where touches are accepted. */
    val hit: NormalizedRect,
    val kind: String,
    val gestureHandler: Boolean,
    val enabled: Boolean,
    val name: String,
    /** Its size in points, and the hit area's. */
    val width: Double,
    val height: Double,
    val hitWidth: Double,
    val hitHeight: Double,
    /** The raw creation site, mapped to the code when opened. */
    val site: JsonObject,
) {
    val grown get() = hit != frame
}

/** The animation clock on the device: Reanimated's speed, paused or not, and the frames it drew. */
data class ClockState(val speed: Double, val paused: Boolean, val frames: Long, val error: String? = null)

/**
 * The Animations tab: Reanimated's animations slowed down, paused and stepped frame by frame
 * (on Reanimated's UI runtime: every worklet animation, layout animation and keyframe), Android's
 * native animations slowed with them, and the touch areas of Gesture Handler and React Native.
 */
@Service(Service.Level.PROJECT)
class AnimationService(private val project: Project, private val scope: CoroutineScope) {
    private val _clock = MutableStateFlow(ClockState(1.0, false, 0))
    val clock: StateFlow<ClockState> = _clock.asStateFlow()

    /** Also slow Android's own animations (screen transitions, native-driven Animated). */
    @Volatile
    var slowNative = true

    private var nativeScaleSet = false

    private val _touchesShown = MutableStateFlow(false)
    val touchesShown: StateFlow<Boolean> = _touchesShown.asStateFlow()
    private val _areas = MutableStateFlow<List<TouchArea>>(emptyList())
    val areas: StateFlow<List<TouchArea>> = _areas.asStateFlow()
    private var polling: Job? = null

    init {
        // A reload starts a new UI runtime at normal speed: put the chosen speed back.
        RuntimeBridge.getInstance(project).onConnect {
            val c = _clock.value
            if (c.speed != 1.0 || c.paused) {
                delay(1500)
                apply(c.speed, c.paused, 0.0)
            }
        }
    }

    private suspend fun apply(speed: Double?, paused: Boolean, stepMillis: Double): ClockState {
        val args = buildJsonObject {
            if (speed != null) put("speed", speed)
            put("paused", paused)
            put("stepMs", stepMillis)
        }
        val raw = runCatching { RuntimeBridge.getInstance(project).call("animationClock", args) }
            .getOrElse { return _clock.value.copy(error = it.message ?: "The app is not connected.") } as? JsonObject
        val state = parseClock(raw, speed ?: _clock.value.speed, paused, _clock.value)
        _clock.value = state
        return state
    }

    /** 1 is normal speed, 0.25 four times slower. */
    suspend fun setSpeed(speed: Double): ClockState {
        val state = apply(speed, _clock.value.paused, 0.0)
        if (state.error == null) nativeScale(1.0 / speed)
        return state
    }

    suspend fun setPaused(paused: Boolean): ClockState = apply(_clock.value.speed, paused, 0.0)

    /** Moves paused animations on by [frames] frames of 60 per second. */
    suspend fun step(frames: Int = 1): ClockState {
        if (!_clock.value.paused) apply(_clock.value.speed, true, 0.0)
        return apply(null, true, frames * FRAME_MILLIS)
    }

    /** Back to normal: full speed, running, and Android's animations at their normal length. */
    suspend fun reset(): ClockState {
        val state = apply(1.0, false, 0.0)
        nativeScale(1.0)
        return state
    }

    private suspend fun nativeScale(scale: Double) {
        val android = DeviceManager.getInstance(project).selected.value?.platform == DevicePlatform.ANDROID
        if (!android) return
        if (!slowNative && !nativeScaleSet) return
        val value = if (slowNative) scale.coerceIn(0.1, 10.0) else 1.0
        runCatching { dev.dockside.settings.DeviceSettingsService.getInstance(project).setAnimationScale(value) }
        nativeScaleSet = value != 1.0
    }

    fun showTouchAreas(on: Boolean) {
        _touchesShown.value = on
        polling?.cancel()
        if (!on) {
            _areas.value = emptyList()
            return
        }
        polling = scope.launch {
            while (isActive) {
                refreshTouchAreas()
                delay(700)
            }
        }
    }

    suspend fun refreshTouchAreas(): List<TouchArea> {
        val bridge = RuntimeBridge.getInstance(project)
        val raw = runCatching { bridge.call("touchAreas") }.getOrNull() as? JsonObject ?: return _areas.value
        val size = raw["root"] as? JsonObject
        val w = size?.get("width")?.jsonPrimitive?.doubleOrNull ?: return _areas.value
        val h = size["height"]?.jsonPrimitive?.doubleOrNull ?: return _areas.value
        val areas = parseAreas(raw["areas"] as? JsonArray ?: JsonArray(emptyList()), w, h)
        if (_touchesShown.value) _areas.value = areas
        return areas
    }

    suspend fun location(area: TouchArea): StackFrame? = dev.dockside.inspector.InspectorService.getInstance(project).location(
        buildJsonObject {
            put("name", area.name)
            area.site["stack"]?.let { put("stack", it) }
            area.site["sourceLocation"]?.let { put("source", it) }
        },
    )

    companion object {
        const val FRAME_MILLIS = 1000.0 / 60

        fun getInstance(project: Project): AnimationService = project.service()

        /** The device reports speed 0 while paused: the state keeps the speed to resume at. */
        fun parseClock(raw: JsonObject?, speed: Double, paused: Boolean, previous: ClockState): ClockState {
            if (raw == null) return previous.copy(error = "The app did not answer.")
            raw["error"].str()?.let { return previous.copy(error = it) }
            val frames = (raw["frames"] as? JsonPrimitive)?.doubleOrNull?.toLong() ?: previous.frames
            return ClockState(speed, paused, frames)
        }

        fun parseAreas(raw: JsonArray, w: Double, h: Double): List<TouchArea> = raw.mapNotNull { e ->
            val a = e.jsonObject
            fun box(key: String): Pair<NormalizedRect, Pair<Double, Double>>? {
                val o = a[key] as? JsonObject ?: return null
                fun n(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                return NormalizedRect(n("x") / w, n("y") / h, n("width") / w, n("height") / h) to (n("width") to n("height"))
            }
            val (frame, size) = box("frame") ?: return@mapNotNull null
            val (hit, hitSize) = box("hit") ?: (frame to size)
            TouchArea(
                id = a["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
                frame = frame,
                hit = hit,
                kind = a["kind"].str() ?: "Touch",
                gestureHandler = a["source"].str() == "gesture-handler",
                enabled = (a["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                name = a["name"].str().orEmpty(),
                width = size.first,
                height = size.second,
                hitWidth = hitSize.first,
                hitHeight = hitSize.second,
                site = buildJsonObject {
                    a["stack"]?.let { put("stack", it) }
                    a["sourceLocation"]?.let { put("sourceLocation", it) }
                },
            )
        }
    }
}
