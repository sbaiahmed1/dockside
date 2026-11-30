package dev.dockside.testing

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.device.DeviceManager
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale

/**
 * Records what is done on the device panel (taps, swipes, typing, buttons) as a Maestro flow
 * (https://maestro.dev), and plays flows back through Dockside's device input (or with the Maestro
 * CLI when it is installed). Taps are named by the element's test id or text when the app can tell
 * what is under the finger, by screen position otherwise.
 */
@Service(Service.Level.PROJECT)
class FlowRecorder(private val project: Project, private val scope: CoroutineScope) {
    /** One step of a flow, as Maestro writes it. */
    sealed interface Step {
        data class TapOn(val text: String? = null, val id: String? = null, val point: TouchPoint? = null, val long: Boolean = false) : Step
        data class InputText(val text: String) : Step
        data class EraseText(val count: Int) : Step
        data class PressKey(val key: String) : Step
        data class Swipe(val start: TouchPoint, val end: TouchPoint) : Step
        data object Back : Step
        data class AssertVisible(val text: String) : Step
    }

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _steps = MutableStateFlow<List<Step>>(emptyList())
    val steps: StateFlow<List<Step>> = _steps.asStateFlow()

    private var down: Pair<TouchPoint, Long>? = null
    private val order = Mutex()

    fun start() {
        _steps.value = emptyList()
        _recording.value = true
    }

    fun stop() {
        _recording.value = false
    }

    fun add(step: Step) {
        _steps.value = merged(_steps.value, step)
    }

    /** Typing follows the previous typing; erasing too. */
    private fun merged(steps: List<Step>, step: Step): List<Step> {
        val last = steps.lastOrNull()
        return when {
            step is Step.InputText && last is Step.InputText -> steps.dropLast(1) + Step.InputText(last.text + step.text)
            step is Step.EraseText && last is Step.EraseText -> steps.dropLast(1) + Step.EraseText(last.count + step.count)
            else -> steps + step
        }
    }

    /** A touch the device panel sent to the device. */
    fun onTouch(event: TouchEvent) {
        if (!_recording.value || event.points.size != 1) return
        val point = event.points.single()
        when (event.phase) {
            TouchPhase.DOWN -> down = point to System.currentTimeMillis()
            TouchPhase.MOVE -> {}
            TouchPhase.UP -> {
                val (start, at) = down ?: return
                down = null
                val distance = kotlin.math.hypot(point.x - start.x, point.y - start.y)
                val held = System.currentTimeMillis() - at
                if (distance > 0.04) {
                    add(Step.Swipe(start, point))
                } else {
                    // Named by what is under the finger (asked now, before the screen changes).
                    scope.launch {
                        order.withLock {
                            val name = describe(start)
                            add(Step.TapOn(name?.second, name?.first, if (name == null) start else null, long = held > 600))
                        }
                    }
                }
            }
        }
    }

    fun onKey(key: KeyInput) {
        if (!_recording.value) return
        when (key) {
            is KeyInput.Text -> add(Step.InputText(key.text))
            is KeyInput.Special -> when (key.key) {
                SpecialKey.BACKSPACE -> add(Step.EraseText(1))
                SpecialKey.ENTER -> add(Step.PressKey("Enter"))
                else -> {}
            }
        }
    }

    fun onButton(button: HardwareButton) {
        if (!_recording.value) return
        when (button) {
            HardwareButton.BACK -> add(Step.Back)
            HardwareButton.HOME -> add(Step.PressKey("Home"))
            else -> {}
        }
    }

    /** The test id (first) or text (second) of what is at [point], or null. */
    private suspend fun describe(point: TouchPoint): Pair<String?, String?>? {
        val raw = runCatching {
            RuntimeBridge.getInstance(project).callAsync("describeAt", buildJsonObject { put("x", point.x); put("y", point.y) })
        }.getOrNull() as? JsonObject ?: return null
        val id = (raw["id"] as? JsonPrimitive)?.contentOrNull
        val text = (raw["label"] as? JsonPrimitive)?.contentOrNull ?: (raw["text"] as? JsonPrimitive)?.contentOrNull
        return when {
            id != null -> id to null
            !text.isNullOrBlank() && text.length <= 60 -> null to text
            else -> null
        }
    }

    // ---- Maestro YAML ----

    fun yaml(appId: String?, steps: List<Step> = _steps.value): String = buildString {
        appendLine("# Recorded with Dockside. Run it from the IDE, or with Maestro: maestro test <this file>")
        appendLine("appId: ${appId ?: "com.example.app"}")
        appendLine("---")
        for (step in steps) appendLine(stepYaml(step))
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    private fun percent(p: TouchPoint) = "\"${(p.x * 100).toInt()}%,${(p.y * 100).toInt()}%\""

    private fun stepYaml(step: Step): String = when (step) {
        is Step.TapOn -> {
            val command = if (step.long) "longPressOn" else "tapOn"
            when {
                step.id != null -> "- $command:\n    id: ${quote(step.id)}"
                step.text != null -> "- $command: ${quote(step.text)}"
                else -> "- $command:\n    point: ${percent(step.point!!)}"
            }
        }
        is Step.InputText -> "- inputText: ${quote(step.text)}"
        is Step.EraseText -> "- eraseText: ${step.count}"
        is Step.PressKey -> "- pressKey: ${step.key}"
        is Step.Swipe -> "- swipe:\n    start: ${percent(step.start)}\n    end: ${percent(step.end)}"
        Step.Back -> "- back"
        is Step.AssertVisible -> "- assertVisible: ${quote(step.text)}"
    }

    /** Reads the flows Dockside writes (and simple hand-written ones): the steps it knows. */
    fun parse(yaml: String): List<Step> {
        val steps = mutableListOf<Step>()
        val lines = yaml.substringAfter("\n---").lines()
        var i = 0
        fun unquote(s: String) = s.trim().removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\").removeSurrounding("'")
        fun point(s: String): TouchPoint {
            val (x, y) = unquote(s).split(',').map { it.trim().removeSuffix("%").toDouble() / 100 }
            return TouchPoint(x, y)
        }
        fun nested(key: String): String? {
            var j = i + 1
            while (j < lines.size && lines[j].startsWith("    ")) {
                val line = lines[j].trim()
                if (line.startsWith("$key:")) return line.substringAfter(':')
                j++
            }
            return null
        }
        while (i < lines.size) {
            val line = lines[i].trimEnd()
            if (!line.startsWith("- ")) { i++; continue }
            val command = line.removePrefix("- ").substringBefore(':').trim()
            val value = line.substringAfter(':', "").trim()
            when (command) {
                "tapOn", "longPressOn" -> steps += if (value.isNotEmpty()) Step.TapOn(text = unquote(value), long = command == "longPressOn")
                    else Step.TapOn(id = nested("id")?.let(::unquote), text = nested("text")?.let(::unquote), point = nested("point")?.let(::point), long = command == "longPressOn")
                "inputText" -> steps += Step.InputText(unquote(value))
                "eraseText" -> steps += Step.EraseText(value.toIntOrNull() ?: 50)
                "pressKey" -> steps += Step.PressKey(unquote(value))
                "swipe" -> steps += Step.Swipe(point(nested("start")!!), point(nested("end")!!))
                "back" -> steps += Step.Back
                "assertVisible" -> steps += Step.AssertVisible(unquote(value))
            }
            i++
        }
        return steps
    }

    fun flowsDir(): File? = project.basePath?.let { File(AppRunner.getInstance(project).app?.root ?: File(it), ".maestro") }

    fun save(name: String): File? {
        val dir = flowsDir() ?: return null
        dir.mkdirs()
        val appId = (AppRunner.getInstance(project).state.value as? RunState.Launched)?.appId
        val file = File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "-").removeSuffix(".yaml") + ".yaml")
        file.writeText(yaml(appId))
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)
        return file
    }

    // ---- Playback ----

    /** The result of a run: each step and whether it passed. */
    data class Result(val passed: Boolean, val log: List<String>)

    /** Plays [steps] on the selected device through Dockside's input. */
    suspend fun run(steps: List<Step>, progress: (String) -> Unit = {}): Result {
        val devices = DeviceManager.getInstance(project)
        val bridge = RuntimeBridge.getInstance(project)
        val log = mutableListOf<String>()
        suspend fun find(step: Step.TapOn): TouchPoint? {
            step.point?.let { return it }
            // Waits for the element to appear (screens change after taps).
            repeat(20) {
                val raw = runCatching { bridge.callAsync("findElement", buildJsonObject { step.id?.let { put("id", it) }; step.text?.let { put("text", it) } }) }.getOrNull() as? JsonObject
                val x = (raw?.get("x") as? JsonPrimitive)?.doubleOrNull
                val y = (raw?.get("y") as? JsonPrimitive)?.doubleOrNull
                if (x != null && y != null) return TouchPoint(x, y)
                delay(250)
            }
            return null
        }
        suspend fun touch(vararg events: TouchEvent, gap: Long = 60) {
            for (e in events) {
                devices.input { it.touch(e) }
                delay(gap)
            }
        }
        for ((index, step) in steps.withIndex()) {
            val label = "${index + 1}. ${stepYaml(step).lines().joinToString(" ") { it.trim() }.removePrefix("- ")}"
            progress(label)
            when (step) {
                is Step.TapOn -> {
                    val at = find(step) ?: return Result(false, log + "$label: not found (${step.id ?: step.text})")
                    touch(TouchEvent(TouchPhase.DOWN, listOf(at)), TouchEvent(TouchPhase.UP, listOf(at)), gap = if (step.long) 900 else 60)
                    // A text field needs a moment to take focus before typing reaches it.
                    delay(700)
                }
                is Step.InputText -> devices.input { it.key(KeyInput.Text(step.text)) }
                is Step.EraseText -> repeat(step.count) { devices.input { it.key(KeyInput.Special(SpecialKey.BACKSPACE)) } }
                is Step.PressKey -> when (step.key.lowercase(Locale.ROOT)) {
                    "enter" -> devices.input { it.key(KeyInput.Special(SpecialKey.ENTER)) }
                    "home" -> devices.input { it.button(HardwareButton.HOME) }
                    "back" -> devices.input { it.button(HardwareButton.BACK) }
                }
                is Step.Swipe -> {
                    val moves = (1..8).map { k ->
                        val t = k / 8.0
                        TouchEvent(TouchPhase.MOVE, listOf(TouchPoint(step.start.x + (step.end.x - step.start.x) * t, step.start.y + (step.end.y - step.start.y) * t)))
                    }
                    touch(TouchEvent(TouchPhase.DOWN, listOf(step.start)), *moves.toTypedArray(), TouchEvent(TouchPhase.UP, listOf(step.end)), gap = 25)
                }
                Step.Back -> devices.input { it.button(HardwareButton.BACK) }
                is Step.AssertVisible -> if (find(Step.TapOn(text = step.text)) == null) return Result(false, log + "$label: \"${step.text}\" is not on the screen")
            }
            log += "$label: ok"
            delay(500)
        }
        return Result(true, log)
    }

    /** The Maestro CLI, when installed (~/.maestro/bin or on the PATH). */
    fun maestro(): File? = listOfNotNull(
        File(System.getProperty("user.home"), ".maestro/bin/maestro"),
        System.getenv("PATH")?.split(File.pathSeparator)?.map { File(it, "maestro") }?.firstOrNull { it.canExecute() },
    ).firstOrNull { it.canExecute() }

    companion object {
        fun getInstance(project: Project): FlowRecorder = project.service()
    }
}
