package dev.dockside.testing

import dev.dockside.a11y.NativeElement
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.mcp.ToolError
import dev.dockside.device.DeviceManager
import dev.dockside.device.DeviceSession
import dev.dockside.device.HardwareButton
import dev.dockside.device.KeyInput
import dev.dockside.device.SpecialKey
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.inspector.NormalizedRect
import dev.dockside.network.NetworkService
import dev.dockside.network.RequestWait
import dev.dockside.project.AppRunner
import dev.dockside.project.RunState
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.screen.ElementCondition
import dev.dockside.screen.ElementQuery
import dev.dockside.screen.ElementWait
import dev.dockside.screen.ScreenReader
import dev.dockside.screen.ScreenText
import dev.dockside.secrets.Secrets
import dev.dockside.settings.DeviceSettingsService
import dev.dockside.testing.FlowRecorder.Step
import dev.dockside.timeline.Lane
import dev.dockside.timeline.TimelineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Plays flows on the selected device. Elements are looked for in what the platform's accessibility exposes, where
 * Maestro looks too, so that a flow which passes here also finds them there.
 */
class FlowPlayer internal constructor(private val ctx: DocksideContext, private val devices: DeviceManager) {
    constructor(ctx: DocksideContext) : this(ctx, DeviceManager.getInstance(ctx))

    /** The result of a run: each step and whether it passed; the last line says why it failed. */
    data class Result(val passed: Boolean, val log: List<String>)

    /** Why a step did not pass. */
    class Failed(message: String) : Exception(message)

    private val reader = ScreenReader.getInstance(ctx)
    private val recorder = FlowRecorder.getInstance(ctx)
    private val bridge = RuntimeBridge.getInstance(ctx)
    /** Made now, as it records from then on. */
    private val network = NetworkService.getInstance(ctx)

    /** Nothing is played when there is a step it cannot play: what comes after one that is left out proves nothing. */
    suspend fun run(flow: Flow, progress: (String) -> Unit = {}): Result {
        val steps = flow.steps
        if (steps.isEmpty()) return Result(false, listOf("The flow has no steps."))
        val unsupported = flow.unsupported
        if (unsupported.isNotEmpty()) return Result(false, listOf(
            "Nothing was played, because Dockside cannot play ${unsupported.joinToString { "\"${it.text.take(80)}\" (line ${it.line})" }}. Maestro can: maestro test <the file>"))
        // What another flow did is nothing to this one.
        recorder.lastAct = null
        val log = mutableListOf<String>()
        for ((index, step) in steps.withIndex()) {
            val label = "${index + 1}. ${FlowYaml.line(step)}"
            progress(label)
            val note = try {
                // As in Maestro, where the file's app is the one it starts.
                play(if (step is Step.LaunchApp && step.appId == null) step.copy(appId = flow.appId) else step)
            } catch (e: Failed) {
                return Result(false, log + "$label: ${e.message}")
            }
            log += "$label: ok" + if (step is Step.TapOn && note != null) " ($note)" else ""
        }
        return Result(true, log)
    }

    /**
     * Plays one step and waits until the screen took it in; throws [Failed] when it did not pass. Returns what is
     * worth telling about it, if anything. [strict]: names an element only as Maestro does, and only one, see [find].
     */
    suspend fun play(step: Step, strict: Boolean = false): String? = try {
        perform(step, strict)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Failed) {
        throw e
    } catch (e: Exception) {
        throw Failed(e.message ?: e.toString())
    }

    private suspend fun perform(step: Step, strict: Boolean): String? {
        TimelineService.getInstance(ctx).note(Lane.INPUT, FlowYaml.line(step), "flow")
        acting = step
        when (step) {
            is Step.TapOn -> {
                val (at, note) = step.point?.let { it to null } ?: find(query(step.text, step.id), strict)
                pressed(at) { delay(if (step.long) LONG_PRESS_MS else TAP_MS) }
                // A text field needs a moment to take focus before typing reaches it.
                settle(FOCUS_MS)
                return note
            }
            is Step.InputText -> { val text = fill(step.text); key(KeyInput.Text(text)); settle() }
            is Step.EraseText -> { repeat(step.count) { key(KeyInput.Special(SpecialKey.BACKSPACE)) }; settle() }
            is Step.PressKey -> { press(step.key); settle() }
            is Step.Swipe -> { swipe(step); settle() }
            Step.Back -> { button(HardwareButton.BACK); settle() }
            is Step.AssertVisible -> await(query(step.text, step.id), visible = true, FIND_MS)
            is Step.AssertNotVisible -> return await(query(step.text, step.id), visible = false, FIND_MS)
            is Step.WaitUntil -> return await(query(step.text, step.id), step.visible, step.timeoutMs.toLong())
            is Step.WaitForStill -> session().let {
                // Maestro goes on after the time as well.
                ElementWait(reader).idle((step.timeoutMs ?: STILL_MS).toLong())
            }
            is Step.AssertRequest -> return request(step)
            is Step.LaunchApp -> launch(step)
            is Step.OpenLink -> { session(); acts(); DeviceSettingsService.getInstance(ctx).openUrl(fill(step.link)); settle(LAUNCH_SETTLE_MS) }
            is Step.Unsupported -> throw Failed("Dockside cannot play it.")
        }
        return null
    }

    /** The step being played, until it does something. */
    @Volatile private var acting: Step? = null

    /** Called before the step's first input: not what was sent while an element was looked for, nor by a step that did nothing. */
    private fun acts() {
        acting?.let { recorder.lastAct = FlowRecorder.Act(it, System.currentTimeMillis(), bridge.client) }
        acting = null
    }

    private suspend fun request(step: Step.AssertRequest): String {
        val client = bridge.client ?: throw Failed("the app is not connected, so its requests are not known.")
        val act = recorder.lastAct
        // Passing here would prove nothing.
        if (step.absent && act?.step is Step.LaunchApp) throw Failed("what the app sends while it starts is not seen, so this cannot be checked right after launchApp.")
        val query = step.query.let { it.copy(url = fill(it.url), body = fill(it.body)) }
        val waited = RequestWait(network, ctx.root).request(query, step.absent, act?.let { System.currentTimeMillis() - it.at } ?: 0,
            (step.timeoutMs ?: if (step.absent) ABSENT_MS else FIND_MS.toInt()).toLong())
        if (!waited.met) throw Failed(waited.why)
        // Another connection, also one that is back by now, leaves a time in which nothing was seen.
        if (step.absent && (bridge.client !== client || act != null && act.client !== client)) throw Failed("the connection to the app was interrupted meanwhile, so not all of its requests are known.")
        return waited.why
    }

    private fun session(): DeviceSession = devices.session.value ?: throw Failed("no device is running.")

    /**
     * Sends input to the device, in order; fails when the device does not take it. With [mirror] the mirrored device
     * gets the same, else [mirrored], called once it is queued, tells [MirrorService], which finds the same element there.
     */
    private suspend fun send(mirror: Boolean = false, mirrored: (MirrorService) -> Unit = {}, action: suspend (DeviceSession) -> Unit) {
        if (!session().capabilities.interactive) throw Failed("${session().device.name} is shown view only.")
        val done = CompletableDeferred<Unit>()
        devices.input(mirror) { session ->
            // The step failed or was stopped while this waited for its turn.
            if (!done.isActive) return@input
            // Now that it is its turn: what was sent while it waited is not its doing.
            acts()
            try {
                action(session)
                done.complete(Unit)
            } catch (e: Exception) {
                done.completeExceptionally(e)
                throw e
            }
        }
        if (devices.mirror.value != null) mirrored(MirrorService.getInstance(ctx))
        try {
            withTimeoutOrNull(INPUT_MS) { done.await() } ?: throw Failed("the device did not take the input.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Failed) {
            throw e
        } catch (e: Exception) {
            throw Failed("the device did not take the input: ${e.message ?: e}")
        } finally {
            done.cancel()
        }
    }

    private suspend fun key(key: KeyInput) = send(mirrored = { it.onKey(key) }) { it.key(key) }

    private suspend fun touch(event: TouchEvent) = send(mirrored = { it.onTouch(event) }) { it.touch(event) }

    private suspend fun swipe(step: Step.Swipe) {
        val total = step.durationMs ?: SWIPE_MS
        val moves = (total / FRAME_MS).coerceIn(4, 200)
        pressed(step.start) { move ->
            val began = System.nanoTime()
            for (k in 1..moves) {
                val t = k.toDouble() / moves
                delay((total * t).toLong() - (System.nanoTime() - began) / 1_000_000)
                move(TouchPoint(step.start.x + (step.end.x - step.start.x) * t, step.start.y + (step.end.y - step.start.y) * t))
            }
        }
    }

    /** A finger down at [start] while [hold] runs, which may move it. It goes up where it is then, also when that is stopped. */
    private suspend fun pressed(start: TouchPoint, hold: suspend (move: suspend (TouchPoint) -> Unit) -> Unit) {
        var at = start
        try {
            touch(TouchEvent(TouchPhase.DOWN, listOf(at)))
            hold { to -> at = to; touch(TouchEvent(TouchPhase.MOVE, listOf(to))) }
        } finally {
            withContext(NonCancellable) { touch(TouchEvent(TouchPhase.UP, listOf(at))) }
        }
    }

    private suspend fun button(button: HardwareButton) {
        if (button !in session().capabilities.buttons) throw Failed("${session().device.name} has no ${button.label.lowercase(Locale.ROOT)} button.")
        send(mirror = true) { it.button(button) }
    }

    private suspend fun press(key: String) = when (key.lowercase(Locale.ROOT)) {
        "enter" -> key(KeyInput.Special(SpecialKey.ENTER))
        "tab" -> key(KeyInput.Special(SpecialKey.TAB))
        "backspace" -> key(KeyInput.Special(SpecialKey.BACKSPACE))
        "home" -> button(HardwareButton.HOME)
        "back" -> button(HardwareButton.BACK)
        "lock" -> button(HardwareButton.LOCK)
        "volume up" -> button(HardwareButton.VOLUME_UP)
        "volume down" -> button(HardwareButton.VOLUME_DOWN)
        else -> throw Failed("Dockside cannot press $key.")
    }

    private suspend fun settle(atLeastMs: Long = MIN_SETTLE_MS) {
        val start = System.nanoTime()
        reader.settled()
        delay(atLeastMs - (System.nanoTime() - start) / 1_000_000)
    }

    /** `${NAME}` as the value of the secret NAME. */
    private fun fill(text: String, pattern: Boolean = false): String = try {
        FlowYaml.VARIABLE.replace(text) { "{{secret:${it.groupValues[1]}}}" }
            .let { if (it == text) text else if (pattern) Secrets.of(ctx).fillPattern(it) else Secrets.of(ctx).fill(it) }
    } catch (e: ToolError) {
        throw Failed(e.message.orEmpty())
    }

    /** The text as the screen is read: with the name of a secret where its value stands, unless that is too short to be hidden. */
    private fun query(text: String?, id: String?) = ElementQuery(Secrets.of(ctx).hide(fill(text.orEmpty())), fill(id.orEmpty(), pattern = true), whole = true)

    private suspend fun await(query: ElementQuery, visible: Boolean, timeoutMs: Long): String {
        session()
        val waited = ElementWait(reader).element(query, if (visible) ElementCondition.VISIBLE else ElementCondition.HIDDEN, "", timeoutMs)
        if (!waited.met) throw Failed(waited.why)
        return waited.why
    }

    /**
     * Where to tap [query], once it is there and stands still (screens change after taps), and what to tell about it.
     * Unless [strict], a text may also be one part of an element's label: the platforms join the texts inside a button
     * ("Forward, Settings"), and flows recorded by hand have the one that was tapped.
     */
    private suspend fun find(query: ElementQuery, strict: Boolean): Pair<TouchPoint, String?> {
        session()
        val start = System.nanoTime()
        fun ms() = (System.nanoTime() - start) / 1_000_000
        var before: NativeElement? = null
        var severalBefore: List<NormalizedRect>? = null
        while (true) {
            val elements = withTimeoutOrNull(ScreenReader.FIRST_READ_MS) { reader.read() }
            val visible = ScreenText.visible(elements.orEmpty())
            val whole = pick(visible.filter(query::matches))
            val part = if (whole == null && ms() >= PART_AFTER_MS) pick(visible.filter { hasPart(it, query) }) else null
            if (strict) {
                val several = ScreenText.apart(visible.filter(query::matches))
                // Two screens may both show for a moment while one replaces the other.
                val stay = several.map { it.frame } == severalBefore
                severalBefore = several.map { it.frame }
                if (several.size > 1 && !stay && ms() < FIND_MS) { delay(EVERY_MS); continue }
                if (several.size > 1) throw Failed("${several.size} elements match $query, so it is not certain which one is tapped:\n" +
                    several.take(MAX_TOLD).joinToString("\n") { "  " + ScreenText.describe(it) } + (if (several.size > MAX_TOLD) "\n  …" else "") +
                    "\nName it by a test ID only it has, or give both its text and its ID. Without one, add a testID to the component.")
            }
            if (strict && part != null) throw Failed("no element is called just \"${query.text}\". There is ${ScreenText.describe(part)}: give all of its text, or a test ID.")
            val hit = whole ?: part
            if (hit != null && (hit.frame == before?.frame || ms() >= FIND_MS)) {
                if (hit.covered) throw Failed("covered by a LogBox notification: ${ScreenText.describe(hit)}")
                return ScreenText.middle(hit) to part?.let { "Maestro only finds it as \"${it.label.replace('\n', ' ')}\"" }
            }
            before = hit
            // Only then: React also finds what lies on a screen under this one, where a tap would hit something else.
            // It takes the first of several, which a recording must not.
            if (elements == null && !strict) byReact(query)?.let { return it to null }
            if (ms() >= FIND_MS) break
            delay(EVERY_MS)
        }
        // Says why: outside the screen, under the keyboard, or not there at all.
        throw Failed(ElementWait(reader).element(query, ElementCondition.VISIBLE, "", 0).let { if (it.met) "not found" else it.why.replace(" in 0.0 s", "").replace(" after 0.0 s", "") }
            .replaceFirst("Not found", "not found"))
    }

    private fun hasPart(e: NativeElement, query: ElementQuery) =
        query.id.isBlank() && query.text.isNotBlank() && ", ${e.label}, ".contains(", ${query.text}, ", ignoreCase = true)

    /** Of several, what can be tapped goes first, as in Maestro. */
    private fun pick(found: List<NativeElement>): NativeElement? = found.firstOrNull { it.interactive } ?: found.firstOrNull()

    /** Where the app's React tree has it, for a device whose own tree cannot be read. */
    private suspend fun byReact(query: ElementQuery): TouchPoint? {
        // It takes a text or an ID, and would tap one that has only half of what is asked.
        if (query.id.isNotBlank() && query.text.isNotBlank()) return null
        val raw = try {
            RuntimeBridge.getInstance(ctx).callAsync("findElement", buildJsonObject {
                if (query.id.isNotBlank()) put("id", query.id) else {
                    put("text", Secrets.of(ctx).fill(query.text))
                    put("pattern", Secrets.of(ctx).fillPattern(query.text))
                }
            }) as? JsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        fun at(key: String) = (raw?.get(key) as? JsonPrimitive)?.doubleOrNull
        return TouchPoint(at("x") ?: return null, at("y") ?: return null)
    }

    private suspend fun launch(step: Step.LaunchApp) {
        val shown = session().device
        val runner = AppRunner.getInstance(ctx)
        val launched = runner.state.value as? RunState.Launched
        val running = launched?.appId ?: throw Failed("Dockside can only start the app again once it ran it: use Run App first.")
        if (launched.device.id != shown.id) throw Failed("Dockside ran the app on ${launched.device.name}, and ${shown.name} is shown: use Run App on it first.")
        // The same app on the other platform too: its flows are played on both.
        val ours = setOfNotNull(running, runner.identity?.iosBundleId, runner.identity?.androidPackage)
        val asked = step.appId?.takeIf { "\${" !in it }
        if (asked != null && asked !in ours) throw Failed("the flow is for $asked, and Dockside runs $running. Change appId in the file if it is meant for this app.")
        acts()
        if (!runner.relaunch(step.arguments.map { Secrets.of(ctx).fill(it) })) throw Failed("the app could not be started again: is the bundler running?")
        // The old connection ends first.
        withTimeoutOrNull(DISCONNECT_MS) { while (bridge.state.value is BridgeState.Connected) delay(EVERY_MS) }
        withTimeoutOrNull(LAUNCH_MS) { while (bridge.state.value !is BridgeState.Connected) delay(EVERY_MS); true } ?: throw Failed("the app did not connect again within ${LAUNCH_MS / 1000} s.")
        settle(LAUNCH_SETTLE_MS)
    }

    private companion object {
        /** How long an element may take to appear. */
        const val FIND_MS = 10_000L
        /** An element with the whole text may still be on its way. */
        const val PART_AFTER_MS = 2_000L
        const val EVERY_MS = 100L
        /** How much longer a request that must not be sent is looked for. */
        const val ABSENT_MS = 3_000
        const val MAX_TOLD = 5
        const val TAP_MS = 60L
        const val LONG_PRESS_MS = 900L
        const val FOCUS_MS = 700L
        const val MIN_SETTLE_MS = 500L
        const val SWIPE_MS = 400
        const val FRAME_MS = 16
        const val STILL_MS = 15_000
        const val INPUT_MS = 15_000L
        const val DISCONNECT_MS = 5_000L
        const val LAUNCH_MS = 60_000L
        const val LAUNCH_SETTLE_MS = 1_500L
    }
}
