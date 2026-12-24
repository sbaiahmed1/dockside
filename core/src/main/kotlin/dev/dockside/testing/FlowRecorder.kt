package dev.dockside.testing

import dev.dockside.a11y.NativeElement
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.device.DeviceManager
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.network.RequestQuery
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.project.RunState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.screen.ElementQuery
import dev.dockside.screen.ScreenReader
import dev.dockside.screen.ScreenText
import dev.dockside.secrets.Secrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Records what is done on the device panel (taps, swipes, typing, buttons) as a Maestro flow
 * (https://maestro.dev), and plays flows back through Dockside's device input (or with the Maestro
 * CLI when it is installed). Taps are named by the element's test id or text, as the platform tells them, when only
 * that element has it, by screen position otherwise.
 */
class FlowRecorder(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    /** One step of a flow, as Maestro writes it. */
    sealed interface Step {
        /** [text] and [id] are whole, or regular expressions, as in Maestro. */
        data class TapOn(val text: String? = null, val id: String? = null, val point: TouchPoint? = null, val long: Boolean = false) : Step
        /** `${NAME}` in it is a variable: a secret's value is never written to a flow. */
        data class InputText(val text: String) : Step
        data class EraseText(val count: Int) : Step
        /** One of [FlowYaml.KEYS]. */
        data class PressKey(val key: String) : Step
        data class Swipe(val start: TouchPoint, val end: TouchPoint, val durationMs: Int? = null) : Step
        data object Back : Step
        data class AssertVisible(val text: String? = null, val id: String? = null) : Step
        data class AssertNotVisible(val text: String? = null, val id: String? = null) : Step
        data class WaitUntil(val visible: Boolean, val text: String?, val id: String?, val timeoutMs: Int) : Step
        data class WaitForStill(val timeoutMs: Int? = null) : Step
        /** Quits the app and starts it again. */
        data class LaunchApp(val appId: String? = null, val arguments: dev.dockside.project.LaunchArguments = dev.dockside.project.LaunchArguments.NONE) : Step
        data class OpenLink(val link: String) : Step
        /**
         * That the app sent a request with [query] since the last step that did something, or that it did not
         * ([absent]). Dockside's own: a comment in the file, which Maestro skips.
         */
        data class AssertRequest(val query: RequestQuery, val absent: Boolean = false, val timeoutMs: Int? = null) : Step
        /** What a file has at [line] that Dockside cannot play. */
        data class Unsupported(val text: String, val line: Int) : Step
    }

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _steps = MutableStateFlow<List<Step>>(emptyList())
    val steps: StateFlow<List<Step>> = _steps.asStateFlow()

    private class Down(val point: TouchPoint, val at: Long, val screen: List<NativeElement>?)
    private var down: Down? = null
    /** What the device showed, and when that was asked. */
    @Volatile private var seen: Pair<List<NativeElement>, Long>? = null
    @Volatile private var changedAt = 0L
    private var looking: Job? = null
    private val order = Mutex()

    fun start() {
        _steps.value = emptyList()
        _recording.value = true
        looking?.cancel()
        // All the time, as the screen must be known before a tap changes it.
        looking = scope.launch(Dispatchers.IO) {
            while (true) {
                val at = System.currentTimeMillis()
                // Nothing rather than the screen before, when it cannot be read.
                seen = ScreenReader.getInstance(ctx).read()?.let { it to at }
                delay(LOOK_EVERY_MS)
            }
        }
    }

    fun stop() {
        _recording.value = false
        looking?.cancel()
        seen = null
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
            // A screen read while the last action was still changing it is not the one that is tapped.
            TouchPhase.DOWN -> System.currentTimeMillis().let { now ->
                down = Down(point, now, seen?.takeIf { it.second > changedAt + SETTLE_MS && now - it.second < STALE_MS }?.first)
            }
            TouchPhase.MOVE -> {}
            TouchPhase.UP -> {
                val (start, at, screen) = down?.let { Triple(it.point, it.at, it.screen) } ?: return
                down = null
                changedAt = System.currentTimeMillis()
                val distance = kotlin.math.hypot(point.x - start.x, point.y - start.y)
                val held = System.currentTimeMillis() - at
                if (distance > 0.04) {
                    add(Step.Swipe(start, point))
                } else {
                    // Named by what is under the finger (asked now, before the screen changes).
                    scope.launch {
                        order.withLock {
                            val name = if (screen == null) describe(start) else name(start, screen)
                            add(Step.TapOn(name?.second, name?.first, if (name == null) start else null, long = held > 600))
                        }
                    }
                }
            }
        }
    }

    fun onKey(key: KeyInput) {
        if (!_recording.value) return
        changedAt = System.currentTimeMillis()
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
        changedAt = System.currentTimeMillis()
        when (button) {
            HardwareButton.BACK -> add(Step.Back)
            HardwareButton.HOME -> add(Step.PressKey("Home"))
            else -> {}
        }
    }

    /**
     * The test id (first) or text (second) that only the element at [point] of [screen] has, or null. As the platform
     * tells it, since that is where the flow is played from, by Maestro too.
     */
    internal fun name(point: TouchPoint, screen: List<NativeElement>): Pair<String?, String?>? {
        // A LogBox notification takes the tap on what it covers.
        val visible = ScreenText.visible(screen).filterNot { it.covered }
        val under = visible.filter { ScreenText.contains(it, point) }.sortedBy { it.frame.width * it.frame.height }
        fun only(query: ElementQuery) = ScreenText.apart(visible.filter(query::matches)).size == 1
        // The button rather than the text in it, but not what lies behind it all.
        fun button(e: NativeElement) = e.interactive && e.frame.width * e.frame.height < 0.25
        val asked = under.filter(::button) + under.filterNot(::button)
        // What lies around it may have a name that it has not, but is tapped in its own middle, which must be on it.
        for (e in asked.filter { ScreenText.contains(asked.first(), ScreenText.middle(it)) }) {
            val id = e.identifier.takeIf { it.isNotBlank() }?.let(FlowYaml::idPattern)
            if (id != null && only(ElementQuery(id = id, whole = true))) return id to null
            val text = e.label.replace('\n', ' ').trim()
            if (text.isNotEmpty() && text.length <= MAX_NAME && only(ElementQuery(text = text, whole = true))) return null to FlowYaml.withVariables(text)
        }
        return null
    }

    /** The same from the app's React tree, for a screen that was not read yet. */
    private suspend fun describe(point: TouchPoint): Pair<String?, String?>? {
        val raw = runCatching {
            RuntimeBridge.getInstance(ctx).callAsync("describeAt", buildJsonObject { put("x", point.x); put("y", point.y) })
        }.getOrNull() as? JsonObject ?: return null
        val id = (raw["id"] as? JsonPrimitive)?.contentOrNull
        // Hidden as in what the platform tells.
        val text = ((raw["label"] as? JsonPrimitive)?.contentOrNull ?: (raw["text"] as? JsonPrimitive)?.contentOrNull)?.let { Secrets.of(ctx).hide(it) }
        return when {
            id != null -> id to null
            !text.isNullOrBlank() && text.length <= MAX_NAME -> null to FlowYaml.withVariables(text)
            else -> null
        }
    }

    // ---- An agent's recording ----

    /** The steps an agent played and kept, for the flow it is recording; null when it records none. Apart from what a person records. */
    @Volatile var draft: List<Step>? = null

    /** Held while [draft] is worked on: an agent may send its next steps before the last are done. */
    val drafting = Mutex()

    /** [step] did something to the app from [at] on, which was connected through [client] then. */
    internal class Act(val step: Step, val at: Long, val client: Any?)

    /** The last step played that did something: what a request is counted from. */
    @Volatile internal var lastAct: Act? = null

    /** What [lastAct] was after each step of [draft]. */
    internal var draftActs: List<Act?> = emptyList()

    /** Requests count from the last step that is still in [draft], as they will when the flow is played. */
    internal fun countFromDraft() {
        draftActs = draftActs.take(draft.orEmpty().size)
        lastAct = draftActs.lastOrNull()
    }

    // ---- Files ----

    fun yaml(appId: String?, steps: List<Step> = _steps.value): String {
        val secrets = Secrets.of(ctx)
        fun named(text: String) = secrets.nameTyped(text) { "\${$it}" }
        return FlowYaml.write(appId, steps.map {
            when (it) {
                is Step.InputText -> Step.InputText(named(it.text))
                is Step.LaunchApp -> it.copy(arguments = it.arguments.map(::named))
                else -> it
            }
        })
    }

    /** The steps of a flow, with [Step.Unsupported] for each that Dockside cannot play. */
    fun parse(yaml: String): List<Step> = FlowYaml.read(yaml).steps

    fun flowsDir(): File? = ctx.root?.path?.let { File(AppRunner.getInstance(ctx).app?.root ?: RnProjectDetector.detect(ctx)?.root ?: File(it), ".maestro") }

    /** Where a flow called [name] is kept. */
    fun file(name: String): File? = flowsDir()?.let { dir ->
        val plain = name.replace(Regex("[^A-Za-z0-9._-]"), "-").removeSuffix(".yaml").removeSuffix(".yml")
        // One written by hand may have the shorter ending: it is the same flow.
        File(dir, "$plain.yml").takeIf { it.isFile && !File(dir, "$plain.yaml").isFile } ?: File(dir, "$plain.yaml")
    }

    /** The app's flows, by name. */
    fun files(): List<File> = flowsDir()?.listFiles { f -> f.isFile && f.extension in setOf("yaml", "yml") }?.sortedBy { it.name }.orEmpty()

    /** The app a flow is for: the one that runs, else the project's. */
    private fun appId(): String? {
        val runner = AppRunner.getInstance(ctx)
        return (runner.state.value as? RunState.Launched)?.appId
            ?: DeviceManager.getInstance(ctx).selected.value?.let { runner.identity?.idFor(it.platform) }
    }

    /** Throws a [FileAlreadyExistsException] when there is a flow of that name and [overwrite] is false. */
    fun save(name: String, steps: List<Step> = _steps.value, overwrite: Boolean = true): File? {
        val file = file(name) ?: return null
        file.parentFile.mkdirs()
        // At once, so that nobody reads half of it.
        val whole = File(file.parentFile, ".flow-${UUID.randomUUID()}.tmp").toPath()
        try {
            // Never over something that is there, and for whom the user lets read their files.
            Files.write(whole, yaml(appId(), steps).toByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            if (overwrite) Files.move(whole, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            // Unlike a move, a link is refused when somebody saved one of that name meanwhile.
            else Files.createLink(file.toPath(), whole)
        } finally {
            Files.deleteIfExists(whole)
        }
        ctx.editors.written(file.path)
        return file
    }

    /** Plays a flow on the selected device through Dockside's input. */
    suspend fun run(flow: Flow, progress: (String) -> Unit = {}): FlowPlayer.Result = FlowPlayer(ctx).run(flow, progress)

    /** The Maestro CLI, when installed (~/.maestro/bin or on the PATH). */
    fun maestro(): File? = listOfNotNull(
        File(System.getProperty("user.home"), ".maestro/bin/maestro"),
        System.getenv("PATH")?.split(File.pathSeparator)?.map { File(it, "maestro") }?.firstOrNull { it.canExecute() },
    ).firstOrNull { it.canExecute() }

    companion object : ServiceKey<FlowRecorder>(::FlowRecorder) {
        private const val LOOK_EVERY_MS = 250L
        /** How long an action may take to change the screen. */
        private const val SETTLE_MS = 300L
        /** A screen read longer ago may be another one by now. */
        private const val STALE_MS = 3_000L
        private const val MAX_NAME = 100
    }
}
