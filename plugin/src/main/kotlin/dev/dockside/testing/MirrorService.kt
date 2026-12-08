package dev.dockside.testing

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.a11y.NativeAccessibility
import dev.dockside.cdp.str
import dev.dockside.core.host.docksideLogger
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.KeyInput
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import dev.dockside.runtime.AppBridge
import dev.dockside.runtime.MirrorBridge
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Whether the mirrored device still shows what the main one does. */
sealed interface MirrorSync {
    data object InSync : MirrorSync
    data class OutOfSync(val reason: String) : MirrorSync
}

/**
 * Repeats what is done on the main device on the mirrored one, by meaning rather than position.
 * Both run the same JavaScript, so they have the same React tree.
 *
 * - **Presses are reported by the app.** The main app says what it pressed (React Native's
 *   Pressability is hooked by the runtime), just before its handler runs. A tap that presses
 *   nothing (empty space, a tap that stops a scroll) is not repeated. The pressed element is
 *   found on the mirror by its testID, then by where in the code it was created, then by its
 *   place in the tree; the mirror is tapped there, and the mirror's own report confirms the press.
 * - **Each press waits for the mirror to be ready**: on the same screen (sent there if not) and with
 *   the element on its screen. When that cannot be had, nothing is tapped and the mirror is marked
 *   out of sync, with a way to bring it back in line ([resync]).
 * - **Scrolls are streamed by the app**: while a list moves, the main app sends its state every
 *   frame (which row is at the top, how far from it) and the mirror's list is kept the same. No
 *   gesture is replayed, so fling speed, scroll physics and screen size do not matter.
 * - What React does not draw (a native tab bar, a system alert) or does not press through
 *   Pressability (a Switch, gesture-handler buttons): taps go by component, label or position, as
 *   worked out when the finger went down; swipes that scroll nothing are replayed.
 *
 * Calls go over the direct socket to each runtime when it is open (see RuntimeSockets).
 */
@Service(Service.Level.PROJECT)
class MirrorService(private val project: Project, private val scope: CoroutineScope) {
    /** Mirrored actions, one at a time and in order: keys typed after a tap wait for that tap. */
    private val actions = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** Where a tap lands on the mirror and how it was found. */
    private class Target(val point: TouchPoint, val outcome: String, val byComponent: Boolean = false, val skip: Boolean = false) {
        val foundAt = System.currentTimeMillis()
    }

    private class Touch(val id: Int, val start: TouchPoint, val at: Long) {
        /** What is under the finger on the main device, described before the press changes the screen. */
        lateinit var element: Deferred<JsonObject?>
        /** Where that is on the mirror, worked out ahead (used when the press confirms it). */
        lateinit var target: Deferred<Target?>
        val moves = mutableListOf<TouchPoint>()
        @Volatile var liftedAt = 0L
        /** The press the main app reported for this touch. */
        val press = CompletableDeferred<JsonObject>()
        /** Whether a scroll view moved, once the scroll views under the finger are at rest. */
        val scrollEnd = CompletableDeferred<Boolean>()
        @Volatile var scrolled = false
    }

    @Volatile private var touch: Touch? = null
    @Volatile private var lastTouch: Touch? = null
    private val touches = java.util.concurrent.ConcurrentHashMap<Int, Touch>()
    private val nextTouchId = java.util.concurrent.atomic.AtomicInteger(1)

    /** When the mirror last received an action: a target found before that may be out of date. */
    @Volatile private var lastSentAt = 0L
    private var routeCheck: Job? = null
    private var warming: Job? = null

    /** Presses the mirrored app reported (to confirm that a mirrored tap pressed something). */
    private val mirrorPresses = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
    @Volatile private var mirrorHooked = false
    @Volatile private var mainHooked = false

    private val _sync = MutableStateFlow<MirrorSync>(MirrorSync.InSync)
    val sync: StateFlow<MirrorSync> = _sync.asStateFlow()

    /** What happened to the last mirrored action (for the panel and tests). */
    @Volatile var lastOutcome: String? = null
        private set

    /** How long after the finger lifted the last tap reached the mirror (for tests). */
    @Volatile var lastLatencyMs: Long = -1
        private set

    // Declared before init, which starts the pump.
    private sealed interface ScrollItem
    private class Follow(val state: JsonObject) : ScrollItem
    private class End(val touch: Touch?, val moved: Boolean, val states: List<JsonObject>) : ScrollItem

    /** Scroll states from the main app, in order; steps the mirror cannot keep up with are merged. */
    private val scrollItems = Channel<ScrollItem>(Channel.UNLIMITED)

    private val devices get() = DeviceManager.getInstance(project)
    private val main get() = RuntimeBridge.getInstance(project)
    private val mirrorApp get() = MirrorBridge.getInstance(project)

    init {
        scope.launch {
            for (action in actions) runCatching { action() }
        }
        scope.launch { pumpScrolls() }
        scope.launch {
            main.messages.collect { m ->
                when (m.type) {
                    // A reload installs a fresh runtime, which reports nothing until asked again.
                    "ready" -> if (devices.mirror.value != null) scope.launch { mainHooked = observe(main, true) }
                    "route" -> {
                        warmSoon(600)
                        followScreenSoon()
                    }
                    "mirrorPress" -> (m.payload as? JsonObject)?.let { onMainPress(it) }
                    "mirrorScroll" -> (m.payload as? JsonObject)?.let { onMainScroll(it) }
                    "mirrorScrollEnd" -> (m.payload as? JsonObject)?.let { onMainScrollEnd(it) }
                }
            }
        }
        scope.launch {
            mirrorApp.messages.collect { m ->
                when (m.type) {
                    "mirrorPress" -> (m.payload as? JsonObject)?.let { mirrorPresses.tryEmit(it) }
                    // A reload installs a fresh runtime, which reports nothing until asked again: until
                    // then, mirrored taps are not checked (an unchecked tap is never repeated).
                    "ready" -> scope.launch {
                        mirrorHooked = false
                        mirrorHooked = observe(mirrorApp, true)
                    }
                }
            }
        }
        // The main app reports its presses only while mirroring.
        scope.launch {
            devices.mirror.map { it != null }.distinctUntilChanged().collect { on ->
                mainHooked = observe(main, on) && on
                if (on) {
                    // Asking once starts the main app's screen-change messages (followed by the mirror).
                    currentRoute(main)
                    _sync.value = MirrorSync.InSync
                    warmSoon(500)
                }
            }
        }
        // The first call into a freshly injected runtime is slow (the engine compiles it then): done
        // once on connecting, so the first mirrored tap is not.
        mirrorApp.onConnect {
            scope.launch {
                delay(300)
                mirrorHooked = observe(mirrorApp, true)
                val element = call(mirrorApp, "mirrorElementAt", CENTER)
                call(mirrorApp, "mirrorCandidates", element?.let { buildJsonObject { put("ref", it["ref"] ?: JsonNull) } } ?: NOWHERE)
                callAny(mirrorApp, "mirrorScrollsAt", CENTER)
                warmSoon(0)
            }
        }
        main.onConnect {
            scope.launch {
                delay(300)
                if (devices.mirror.value != null) mainHooked = observe(main, true)
                call(main, "mirrorElementAt", CENTER)
                callAny(main, "mirrorScrollsAt", CENTER)
            }
        }
    }

    private suspend fun observe(bridge: AppBridge, on: Boolean): Boolean {
        val answer = runCatching { bridge.callAsync("mirrorObserve", buildJsonObject { put("on", on) }, timeoutMillis = 3000) }
        docksideLogger<MirrorService>().debug("Mirror: observe ${if (bridge === mirrorApp) "mirror" else "main"} $on -> $answer")
        return answer.getOrNull().bool()
    }

    /** Whether the main app reports its presses (for tests). */
    val reportsPresses: Boolean get() = mainHooked

    fun onTouch(event: TouchEvent) {
        if (devices.mirror.value == null || event.points.size != 1) return
        val p = event.points.single()
        when (event.phase) {
            TouchPhase.DOWN -> {
                val t = Touch(nextTouchId.getAndIncrement(), p, System.currentTimeMillis())
                // Asked before the press changes the screen: what is under the finger (for what does not
                // press through Pressability), where that is on the mirror, and the scroll views to watch.
                t.element = scope.async { call(main, "mirrorElementAt", point(p), LOOKUP_TIMEOUT) }
                t.target = scope.async { t.element.await()?.let { targetFor(it, p) } }
                scope.launch {
                    val args = buildJsonObject { put("x", p.x); put("y", p.y); put("id", t.id) }
                    val watched = callAny(main, "mirrorWatchScrolls", args, LOOKUP_TIMEOUT) as? JsonArray
                    if (watched == null || watched.isEmpty()) t.scrollEnd.complete(false)
                }
                touches[t.id] = t
                touches.keys.filter { it < t.id - 8 }.forEach { touches.remove(it) }
                touch = t
            }
            TouchPhase.MOVE -> touch?.moves?.add(p)
            TouchPhase.UP -> {
                val t = touch ?: return
                touch = null
                lastTouch = t
                t.liftedAt = System.currentTimeMillis()
                scope.launch { callAny(main, "mirrorReleaseScrolls", buildJsonObject { put("id", t.id) }) }
                val held = t.liftedAt - t.at
                if (kotlin.math.hypot(p.x - t.start.x, p.y - t.start.y) > 0.03) {
                    val path = listOf(t.start) + t.moves.toList() + p
                    actions.trySend {
                        // A scroll is followed as it happens, apart from this queue: by the time the finger
                        // lifts it has usually been seen moving. Only a swipe that moved nothing is replayed;
                        // nothing waits for the list to stop coasting.
                        val moved = t.scrolled || (withTimeoutOrNull(SWIPE_WAIT) { t.scrollEnd.await() } ?: false)
                        if (!moved && !t.scrolled) swipe(t, path, held)
                    }
                } else {
                    actions.trySend { tap(t, held) }
                }
            }
        }
    }

    /** Returns once every action sent so far has reached the mirror (for tests). */
    suspend fun idle() {
        val done = CompletableDeferred<Unit>()
        actions.trySend { done.complete(Unit) }
        done.await()
    }

    fun onKey(key: KeyInput) {
        if (devices.mirror.value == null) return
        actions.trySend { devices.mirror.value?.key(key) }
    }

    /** Brings the mirror back in line: the main device's screen, with its lists scrolled the same. */
    fun resync() {
        actions.trySend {
            val here = currentRoute(main)
            if (here != null && !sameScreen(here)) {
                navigateTo(here)
                waitForScreen(here)
            }
            val states = callAny(main, "mirrorScrollsOnScreen", JsonNull, LOOKUP_TIMEOUT) as? JsonArray
            states?.forEach { state -> (state as? JsonObject)?.let { call(mirrorApp, "mirrorScrollLike", it) } }
            _sync.value = MirrorSync.InSync
            lastOutcome = "resynced: same screen and scroll positions"
            lastSentAt = System.currentTimeMillis()
            warmSoon(500)
        }
    }

    // ---- Taps ----

    /** A press the main app reported: it belongs to the touch in progress (or just lifted). */
    private fun onMainPress(payload: JsonObject) {
        val t = touch ?: lastTouch?.takeIf { System.currentTimeMillis() - it.liftedAt < 1500 } ?: return
        t.press.complete(payload)
    }

    private suspend fun tap(t: Touch, held: Long) {
        val element = withTimeoutOrNull(TAP_BUDGET) { t.element.await() }
        // A Pressability element under the finger reports its press: wait for it. Anything else goes
        // by what was under the finger.
        val expectsPress = mainHooked && element?.get("pressability").bool()
        val press = withTimeoutOrNull(if (expectsPress) PRESS_WAIT else 40) { t.press.await() }
        when {
            press != null -> pressOnMirror(t, press, held)
            expectsPress -> lastOutcome = "not sent: the main device did not press it (a tap that stopped a scroll, or a disabled button)"
            else -> tapLikeMain(t, element, held)
        }
    }

    /** Presses on the mirror what the main app pressed, once the mirror is ready for it. */
    /** The last press the main app reported (for tests). */
    @Volatile var lastPress: JsonObject? = null
        private set

    private suspend fun pressOnMirror(t: Touch, press: JsonObject, held: Long) {
        lastPress = press
        val name = press["name"].str() ?: "the element"
        // 1. The same screen first.
        val route = press["route"] as? JsonObject
        var navigated = false
        if (route != null && !sameScreen(route)) {
            navigated = true
            navigateTo(route)
            if (!waitForScreen(route)) {
                lastOutcome = "skipped: the mirror is not on the screen where $name was pressed"
                outOfSync(lastOutcome!!)
                return
            }
        }
        // 2. The same element, on the mirror's screen (worked out ahead when it is the one under the finger).
        val ahead = t.target.takeIf { it.isCompleted }?.getCompleted()
            ?.takeIf { it.byComponent && it.foundAt >= lastSentAt && t.element.getCompleted()?.get("ref") == press["ref"] }
        var target = ahead ?: targetFor(press, t.start)
        // A screen just shown takes a moment to render.
        val until = System.currentTimeMillis() + if (navigated) SHOWN_WAIT else VISIBLE_WAIT
        while ((target.skip || !target.byComponent) && System.currentTimeMillis() < until) {
            // Still scrolling or showing the screen: look again shortly.
            delay(100)
            target = targetFor(press, t.start)
        }
        if (target.skip || !target.byComponent) {
            lastOutcome = if (target.outcome.startsWith("skipped")) "skipped: $name is off the mirror's screen" else "skipped: $name is not on the mirror's screen"
            outOfSync(lastOutcome!!)
            return
        }
        // A screen just shown may still be moving in: tapped once the element stays put.
        if (navigated) {
            while (System.currentTimeMillis() < until) {
                delay(120)
                val again = targetFor(press, t.start)
                if (!again.byComponent || again.skip) continue
                val still = kotlin.math.abs(again.point.x - target.point.x) < 0.005 && kotlin.math.abs(again.point.y - target.point.y) < 0.005
                target = again
                if (still) break
            }
        }
        // 3. Tap it, and see that the mirrored app pressed it too. When it did not (a tap that landed
        // during an animation), once more: no press happened, so none is doubled.
        val long = press["kind"].str() == "longPress"
        var attempts = 0
        while (true) {
            attempts++
            val confirmed = if (mirrorHooked) scope.async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(VERIFY_WAIT) { mirrorPresses.first() } } else null
            send(target.point, if (long) held.coerceIn(800, 1500) else 40)
            if (attempts == 1) lastLatencyMs = System.currentTimeMillis() - t.liftedAt
            lastOutcome = target.outcome + (if (long) " (long press)" else "") + (if (attempts > 1) " (tapped again: the first tap pressed nothing)" else "")
            if (confirmed == null) break
            if (confirmed.await() != null) {
                if (_sync.value is MirrorSync.OutOfSync) _sync.value = MirrorSync.InSync
                break
            }
            if (attempts >= 2) {
                outOfSync("the tap on $name did not press it on the mirror")
                break
            }
            target = targetFor(press, t.start).takeIf { it.byComponent && !it.skip } ?: target
        }
        checkRouteSoon()
    }

    /** For what the app does not report: the same component, label or place as under the finger on the main device. */
    private suspend fun tapLikeMain(t: Touch, element: JsonObject?, held: Long) {
        val ready = if (element != null) withTimeoutOrNull(TAP_BUDGET) { t.target.await() }?.takeIf { it.foundAt >= lastSentAt } else null
        val target = ready
            ?: withTimeoutOrNull(TAP_BUDGET) { if (element != null) targetFor(element, t.start) else byLabelOrPlace(t.start) }
            ?: Target(t.start, "tap at the same place (lookup too slow)")
        lastOutcome = target.outcome
        if (target.skip) {
            checkRouteSoon()
            return
        }
        send(target.point, if (held >= 400) held.coerceAtMost(1500) else 40)
        lastLatencyMs = System.currentTimeMillis() - t.liftedAt
        checkRouteSoon()
    }

    private suspend fun send(point: TouchPoint, hold: Long) {
        val mirror = devices.mirror.value ?: return
        mirror.touch(TouchEvent(TouchPhase.DOWN, listOf(point)))
        delay(hold)
        mirror.touch(TouchEvent(TouchPhase.UP, listOf(point)))
        lastSentAt = System.currentTimeMillis()
    }

    /** Where [element] (described by the main app) is on the mirror, and how it was found. */
    private suspend fun targetFor(element: JsonObject, start: TouchPoint): Target {
        val args = buildJsonObject { put("ref", element["ref"] ?: JsonNull); put("at", element["at"] ?: JsonNull) }
        val found = call(mirrorApp, "mirrorCandidates", args, LOOKUP_TIMEOUT)
        val candidates = (found?.get("candidates") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        if (candidates.isEmpty()) return Target(start, "not sent: ${element["name"].str() ?: "the element"} is not on the mirror's screen", skip = true)
        val guess = (found?.get("pick") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it in candidates.indices }
        // Look-alikes: the one created by the same line of code (and the same lines above it).
        val bySite = if (candidates.size > 1) withTimeoutOrNull(SITE_TIMEOUT) { bySite(element, candidates, guess) } else null
        val chosen = candidates[bySite ?: guess ?: 0]
        val how = when {
            (element["ref"] as? JsonObject)?.get("testID") != null -> "by testID"
            bySite != null -> "by source location"
            else -> "by tree"
        }
        if (chosen["visible"].bool()) return Target(chosen.point(), "tap on the same component (${element["name"].str()}, $how)", byComponent = true)
        // On the mirror but scrolled out of sight: tapping the same place would hit something else.
        return Target(start, "skipped: the same component is off the mirror's screen", skip = true)
    }

    /**
     * Something React does not draw (a native header or tab bar, a system alert): the element with the
     * same label on the mirror, if there is one. Never a tap at the same place, which on the other
     * platform's different UI hits something else: when the tap changes the screen, the mirror follows
     * the screen change instead ([followScreenSoon]).
     */
    private suspend fun byLabelOrPlace(start: TouchPoint): Target {
        val byLabel = withTimeoutOrNull(LABEL_TIMEOUT) { elementByLabel(start) }
        return if (byLabel != null) Target(byLabel, "tap on the same label")
        else Target(start, "not sent: nothing the mirror can match there (a screen change is followed instead)", skip = true)
    }

    /**
     * Of the mirror's look-alikes, the one whose JSX (and its owners' JSX) is at the same lines of
     * code as the pressed element's; null when that does not settle it. Both apps run the same
     * source, so the lines are the same whatever each platform wraps around them.
     */
    private suspend fun bySite(element: JsonObject, candidates: List<JsonObject>, guess: Int?): Int? {
        val tapped = element["sites"] as? JsonArray ?: return null
        val all = listOf(tapped) + candidates.map { it["sites"] as? JsonArray ?: JsonArray(emptyList()) }
        val chains = sourceChains(all)
        val wanted = chains.first().filterNotNull()
        if (wanted.isEmpty()) return null
        val scores = chains.drop(1).map { chain -> wanted.count { it in chain } }
        val best = scores.maxOrNull() ?: return null
        if (best == 0) return null
        val top = scores.indices.filter { scores[it] == best }
        return when {
            top.size == 1 -> top.single()
            // Still several (a list's rows come from one line): the tree's choice, which is one of them.
            guess != null && guess in top -> null
            else -> top.first()
        }
    }

    /**
     * For each list of creation sites, the source location of each (`file:line:column`), or null.
     * Metro maps the frames; the symbolicator keeps them, and the frames of what is on screen are
     * mapped ahead of time ([warmSoon]), so a tap rarely waits for Metro.
     */
    private suspend fun sourceChains(lists: List<JsonArray>): List<List<String?>> {
        val parsed = lists.map { sites ->
            sites.map { site ->
                val o = site as? JsonObject
                val source = o?.get("source") as? JsonObject
                if (source != null) {
                    listOf(dev.dockside.cdp.StackFrame("", source["file"].str().orEmpty(), source["line"].str()?.toIntOrNull() ?: 0, source["column"].str()?.toIntOrNull() ?: 0))
                } else {
                    dev.dockside.inspector.StackParsing.parse(o?.get("stack").str().orEmpty())
                }
            }
        }
        val frames = parsed.flatten().flatten().distinct()
        val mapped = main.symbolicator?.symbolicate(frames)?.let { frames.zip(it).toMap() } ?: return lists.map { emptyList() }
        return parsed.map { sites ->
            sites.map { site -> site.map { mapped[it] ?: it }.firstOrNull { it.isProjectSource }?.let { "${it.file}:${it.line}:${it.column}" } }
        }
    }

    /** Maps, in the background, where the pressable elements on both screens were created. */
    private fun warmSoon(delayMs: Long) {
        warming?.cancel()
        warming = scope.launch {
            delay(delayMs)
            for (bridge in listOf(mirrorApp, main)) {
                val lists = (callAny(bridge, "mirrorSitesOnScreen", JsonNull, 2000) as? JsonArray)?.mapNotNull { it as? JsonArray }.orEmpty()
                if (lists.isNotEmpty()) runCatching { sourceChains(lists) }
            }
        }
    }

    // ---- Screens ----

    private suspend fun currentRoute(bridge: AppBridge): JsonObject? =
        (callAny(bridge, "routerState", JsonNull, LOOKUP_TIMEOUT) as? JsonObject)?.get("current") as? JsonObject

    private suspend fun sameScreen(route: JsonObject): Boolean {
        val there = currentRoute(mirrorApp) ?: return true // no router to compare with
        return there["names"] == route["names"] && params(there) == params(route)
    }

    private suspend fun navigateTo(route: JsonObject) {
        // Expo Router: by path, as a <Link> would (navigating by route names does not switch tabs there).
        route["path"].str()?.let { path ->
            if (callAny(mirrorApp, "routerOpenPath", buildJsonObject { put("path", path) }).bool()) return
        }
        callAny(mirrorApp, "routerNavigate", buildJsonObject {
            put("names", route["names"] ?: JsonNull)
            put("params", params(route))
        })
    }

    private suspend fun waitForScreen(route: JsonObject): Boolean {
        val until = System.currentTimeMillis() + SCREEN_WAIT
        while (System.currentTimeMillis() < until) {
            if (sameScreen(route)) return true
            delay(100)
        }
        return sameScreen(route)
    }

    private var screenFollow: Job? = null

    /**
     * The main device changed screen: the mirror goes to the same one, whatever changed it there.
     * That covers what is drawn by the platform rather than by React, which looks different on each
     * (the back button: a titled chevron on iOS, an arrow on Android; native tab bars): the mirror
     * copies the screen change, not the tap. Queued behind the press that may have caused it, which
     * usually brings the mirror there by itself; then nothing is done.
     */
    private fun followScreenSoon() {
        if (devices.mirror.value == null) return
        screenFollow?.cancel()
        screenFollow = scope.launch {
            delay(FOLLOW_DELAY)
            actions.trySend {
                val here = currentRoute(main) ?: return@trySend
                if (sameScreen(here)) return@trySend
                navigateTo(here)
                lastOutcome = "followed the main device to ${here["path"].str() ?: here["names"].toString()}"
                lastSentAt = System.currentTimeMillis()
                if (!waitForScreen(here)) outOfSync("the mirror could not follow the main device to its screen")
            }
        }
    }

    /** After an action, the mirror should be on the same screen; if it is not, it is sent there. */
    private fun checkRouteSoon() {
        routeCheck?.cancel()
        routeCheck = scope.launch {
            delay(900)
            val here = currentRoute(main) ?: return@launch
            if (sameScreen(here)) return@launch
            navigateTo(here)
            lastOutcome = (lastOutcome ?: "") + ", then sent to the same screen"
            if (!waitForScreen(here)) outOfSync("the mirror could not be sent to the main device's screen")
        }
    }

    private fun outOfSync(reason: String) {
        _sync.value = MirrorSync.OutOfSync(reason)
    }

    /** A route's own parameters, without the router's internal ones (`__internal_…`, which differ between devices). */
    private fun params(route: JsonObject): JsonElement =
        (route["params"] as? JsonObject)?.let { p -> JsonObject(p.filterKeys { !it.startsWith("__") }) } ?: JsonObject(emptyMap())

    // ---- Scrolls ----

    private fun onMainScroll(payload: JsonObject) {
        touches[payload["id"].str()?.toIntOrNull() ?: -1]?.scrolled = true
        (payload["states"] as? JsonArray)?.forEach { s -> (s as? JsonObject)?.let { scrollItems.trySend(Follow(it)) } }
    }

    private fun onMainScrollEnd(payload: JsonObject) {
        val t = touches[payload["id"].str()?.toIntOrNull() ?: -1]
        val states = (payload["states"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        scrollItems.trySend(End(t, payload["moved"].bool(), states))
    }

    private suspend fun pumpScrolls() {
        while (true) {
            var item: ScrollItem? = scrollItems.receive()
            while (item != null) {
                when (val current = item) {
                    is End -> {
                        if (current.moved) {
                            // Once more at rest, so the mirror ends exactly lined up.
                            var missing = false
                            for (state in current.states) {
                                if (!callAny(mirrorApp, "mirrorScrollLike", state, LOOKUP_TIMEOUT).bool()) missing = true
                            }
                            lastSentAt = System.currentTimeMillis()
                            lastOutcome = "scroll followed to the same row"
                            if (missing) outOfSync("a list that scrolled on the main device is not on the mirror's screen")
                        }
                        current.touch?.scrollEnd?.complete(current.moved)
                        item = null
                    }
                    is Follow -> {
                        // Everything that has arrived meanwhile, one step per list (their moves added up).
                        val merged = LinkedHashMap<String, JsonObject>()
                        var next: ScrollItem? = current
                        while (next is Follow) {
                            val key = next.state["ref"].toString()
                            val before = merged[key]
                            merged[key] = if (before == null) next.state
                            else JsonObject(next.state + ("delta" to JsonPrimitive(before.number("delta") + next.state.number("delta"))))
                            next = scrollItems.tryReceive().getOrNull()
                        }
                        for (state in merged.values) callAny(mirrorApp, "mirrorScrollFollow", state, LOOKUP_TIMEOUT)
                        lastSentAt = System.currentTimeMillis()
                        lastOutcome = "scroll followed"
                        item = next
                    }
                }
            }
        }
    }

    private suspend fun swipe(t: Touch, path: List<TouchPoint>, held: Long) {
        val mirror = devices.mirror.value ?: return
        // Nothing scrolled (a swipe on a row, a pager, a drawer): the same gesture, from the same element.
        val target = withTimeoutOrNull(TAP_BUDGET) { t.target.await() }?.takeIf { it.byComponent }
        val shift = target?.let { TouchPoint(it.point.x - t.start.x, it.point.y - t.start.y) } ?: TouchPoint(0.0, 0.0)
        lastOutcome = if (shift.x != 0.0 || shift.y != 0.0) "swipe from the same component" else "swipe at the same place"
        val moved = path.map { TouchPoint((it.x + shift.x).coerceIn(0.0, 1.0), (it.y + shift.y).coerceIn(0.0, 1.0)) }
        val step = (held / moved.size.coerceAtLeast(1)).coerceIn(8, 40)
        mirror.touch(TouchEvent(TouchPhase.DOWN, listOf(moved.first())))
        for (point in moved.drop(1).dropLast(1)) {
            delay(step)
            mirror.touch(TouchEvent(TouchPhase.MOVE, listOf(point)))
        }
        mirror.touch(TouchEvent(TouchPhase.UP, listOf(moved.last())))
        lastSentAt = System.currentTimeMillis()
        checkRouteSoon()
    }

    /** The centre of the element with the tapped element's label on the mirrored device, or null. */
    private suspend fun elementByLabel(point: TouchPoint): TouchPoint? {
        val raw = call(main, "describeAt", point(point)) ?: return null
        val label = listOf("label", "text", "id").firstNotNullOfOrNull { (raw[it] as? JsonPrimitive)?.contentOrNull }?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val device = devices.mirror.value?.device ?: return null
        val adb = if (device.platform == DevicePlatform.ANDROID) devices.android.adbFor(device) else null
        val elements = runCatching { NativeAccessibility.read(device, adb) }.getOrNull() ?: return null
        val match = elements.filter { it.label.equals(label, ignoreCase = true) }
            .minByOrNull { kotlin.math.abs(it.frame.y + it.frame.height / 2 - point.y) } ?: return null
        return TouchPoint(match.frame.x + match.frame.width / 2, match.frame.y + match.frame.height / 2)
    }

    private suspend fun call(bridge: AppBridge, name: String, args: JsonElement, timeout: Long = 3000): JsonObject? =
        callAny(bridge, name, args, timeout) as? JsonObject

    private suspend fun callAny(bridge: AppBridge, name: String, args: JsonElement, timeout: Long = 3000): JsonElement? =
        runCatching { bridge.callAsync(name, args, timeoutMillis = timeout) }.getOrNull()

    private fun point(p: TouchPoint) = buildJsonObject { put("x", p.x); put("y", p.y) }

    private fun JsonObject.point() = TouchPoint(number("x"), number("y"))
    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0
    private fun JsonElement?.bool() = (this as? JsonPrimitive)?.contentOrNull == "true"

    companion object {
        private const val LOOKUP_TIMEOUT = 800L
        private const val LABEL_TIMEOUT = 1200L
        /** The longest a tap waits, once the finger lifts, for what was under it. */
        private const val TAP_BUDGET = 600L
        /** The longest a tap on a pressable element waits for the main app to report the press. */
        private const val PRESS_WAIT = 600L
        /** The longest the source locations may take before the tree's own choice is used. */
        private const val SITE_TIMEOUT = 400L
        /** How long a press waits for its element to come into view on the mirror. */
        private const val VISIBLE_WAIT = 500L
        /** How long a swipe waits, once the finger lifts, to see whether it scrolled anything. */
        private const val SWIPE_WAIT = 700L
        /** How long after the main device changes screen the mirror is checked (and sent there). */
        private const val FOLLOW_DELAY = 350L
        /** The same, when the mirror was first sent to the right screen. */
        private const val SHOWN_WAIT = 2500L
        /** How long a press waits for the mirror to show the right screen. */
        private const val SCREEN_WAIT = 1500L
        /** How long the mirrored app has to report the press a mirrored tap caused. */
        private const val VERIFY_WAIT = 800L

        private val CENTER = buildJsonObject { put("x", 0.5); put("y", 0.5) }
        private val NOWHERE = buildJsonObject {
            put("ref", buildJsonObject { put("path", JsonArray(listOf(JsonPrimitive("-")))); put("ordinal", 0) })
        }

        fun getInstance(project: Project): MirrorService = project.service()
    }
}
