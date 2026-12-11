package dev.dockside.daemon.frames

import dev.dockside.cdp.MiniWebSocketServer
import dev.dockside.core.host.docksideLogger
import dev.dockside.device.DeviceSession
import dev.dockside.device.Frame
import dev.dockside.device.StreamDemand
import dev.dockside.device.TouchEvent
import dev.dockside.device.TouchPhase
import dev.dockside.device.TouchPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** The device screens shown in the webview: `main`, and `mirror` (a second device side by side). */
enum class Slot { MAIN, MIRROR }

/**
 * The frame socket (docs/vscode/foundations/daemon-protocol.md, "Frame socket"): a loopback WebSocket that sends
 * each frame of a slot's session as one binary message, a 20-byte header and the JPEG. The newest frame wins:
 * a slow socket skips frames instead of queuing them. The webview sends its input back as text messages.
 */
class FrameServer(
    private val scope: CoroutineScope,
    /** The session shown in a slot, as it changes. */
    private val sessions: (Slot) -> Flow<DeviceSession?>,
    /** Applies input to a slot's device, in order (DeviceManager.input / mirrorInput). */
    private val input: (Slot, suspend (DeviceSession) -> Unit) -> Unit,
    private val setViewport: (width: Int, height: Int) -> Unit,
    /** Each touch sent to a slot's device, as it is applied (the timeline's Input lane). */
    private val onTouch: (Slot, TouchEvent) -> Unit = { _, _ -> },
    private val allowOrigin: (String?) -> Boolean = ::isWebviewOrigin,
) : AutoCloseable {
    private val log = docksideLogger<FrameServer>()
    private val connections = AtomicInteger()

    /** The main screen's size in the webview, applied again to each new session (as the plugin's panel does). */
    @Volatile
    private var viewport: Pair<Int, Int>? = null

    /** Required in the URL (`?key=`), so other local programs can't watch the screen. */
    val key: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private val server = MiniWebSocketServer(httpHandler = { null }, accept = ::accept, onConnect = ::serve)
    val port: Int get() = server.port

    private fun accept(path: String, headers: Map<String, String>): Boolean {
        val ok = slotOf(path) != null && keyMatches(path) && allowOrigin(headers["origin"])
        if (!ok) log.info("Refused a frame connection to ${path.substringBefore('?')} from ${headers["origin"]}")
        return ok
    }

    private fun keyMatches(path: String): Boolean {
        val given = path.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("key=") }?.removePrefix("key=")?.let { URLDecoder.decode(it, Charsets.UTF_8) } ?: return false
        return MessageDigest.isEqual(given.toByteArray(), key.toByteArray())
    }

    /** What each socket's page says of itself ("visible" messages); a socket counts only with the panel shown too. */
    private val pageShown = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** The panel as the extension sees it (`device.setPanelVisible`); shown until it says otherwise. */
    @Volatile
    private var panelShown = true

    /** The panel shown or hidden: every socket's demand follows. */
    fun setPanelVisible(visible: Boolean) {
        panelShown = visible
        pageShown.keys.forEach(::demand)
        log.info("Panel ${if (visible) "shown" else "hidden"}; full rate: ${StreamDemand.full}")
    }

    /** Whether each open socket counts as showing the device (for tests). */
    internal fun countedAsShown(): List<Boolean> = pageShown.values.map { it && panelShown }

    private fun demand(window: String) {
        val page = pageShown[window] ?: return
        StreamDemand.setShown(window, page && panelShown)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun serve(connection: MiniWebSocketServer.Connection) {
        val slot = slotOf(connection.path) ?: return connection.close()
        // Each connection is a window for StreamDemand: a shown webview gets the full rate.
        val window = "vscode-frames-${connections.incrementAndGet()}"
        pageShown[window] = true
        demand(window)
        log.info("Frame socket $window opened (${slot.name.lowercase()})")
        val job = scope.launch(Dispatchers.IO) {
            FrameEncoder().use { encoder ->
                var current: DeviceSession? = null
                var start = 0L
                sessions(slot)
                    .flatMapLatest { session -> session?.frames?.filterNotNull()?.map { session to it } ?: emptyFlow() }
                    .conflate()
                    .collect { (session, frame) ->
                        if (session !== current) {
                            current = session
                            start = frame.timestampNanos
                            if (slot == Slot.MAIN) viewport?.let { (w, h) -> setViewport(w, h) }
                        }
                        connection.sendBinary(message(frame, start, frame.jpeg ?: encoder.encode(frame.image)))
                    }
            }
        }
        connection.onMessage = { text -> runCatching { handle(slot, window, text) }.onFailure { log.info("Bad frame-socket message: $text") } }
        connection.onClose = {
            job.cancel()
            pageShown.remove(window)
            StreamDemand.forget(window)
            log.info("Frame socket $window closed")
        }
    }

    private fun handle(slot: Slot, window: String, text: String) {
        val message = Json.parseToJsonElement(text).jsonObject
        when (message["t"]?.jsonPrimitive?.contentOrNull) {
            "touch" -> {
                val phase = TouchPhase.valueOf(message["phase"]!!.jsonPrimitive.content.uppercase())
                val points = message["points"]!!.jsonArray.map { p ->
                    val o = p.jsonObject
                    TouchPoint(o.number("x").coerceIn(0.0, 1.0), o.number("y").coerceIn(0.0, 1.0))
                }
                val event = TouchEvent(phase, points)
                input(slot) { it.touch(event) }
                onTouch(slot, event)
            }
            "viewport" -> if (slot == Slot.MAIN) {
                val size = (message["w"]!!.jsonPrimitive.intOrNull ?: 0) to (message["h"]!!.jsonPrimitive.intOrNull ?: 0)
                viewport = size
                setViewport(size.first, size.second)
            }
            "visible" -> {
                val shown = message["v"]?.jsonPrimitive?.booleanOrNull ?: true
                if (pageShown.replace(window, shown) == null) return
                demand(window)
                log.info("Frame socket $window ${if (shown) "shown" else "hidden"} by its page; full rate: ${StreamDemand.full}")
            }
            else -> log.info("Unknown frame-socket message: $text")
        }
    }

    private fun JsonObject.number(name: String) = this[name]!!.jsonPrimitive.doubleOrNull ?: error("$name is not a number")

    override fun close() = server.close()

    companion object {
        const val HEADER_SIZE = 20
        const val FORMAT_VERSION = 1

        fun slotOf(path: String): Slot? = when (path.substringBefore('?')) {
            "/frames/main" -> Slot.MAIN
            "/frames/mirror" -> Slot.MIRROR
            else -> null
        }

        /** A VS Code webview's origin (`vscode-webview://<id>`). */
        fun isWebviewOrigin(origin: String?): Boolean = origin != null && origin.startsWith("vscode-webview://")

        /** The header, then the JPEG: version, rotation, 2 reserved bytes, sequence, width, height, ms since the session's first frame. */
        fun message(frame: Frame, sessionStartNanos: Long, jpeg: ByteArray): ByteArray =
            ByteBuffer.allocate(HEADER_SIZE + jpeg.size)
                .put(FORMAT_VERSION.toByte())
                .put(Math.floorMod(frame.rotation, 4).toByte())
                .putShort(0)
                .putInt(frame.seq.toInt())
                .putInt(frame.width)
                .putInt(frame.height)
                .putInt(((frame.timestampNanos - sessionStartNanos) / 1_000_000).toInt())
                .put(jpeg)
                .array()
    }
}
