package dev.dockside.logs

import dev.dockside.cdp.CdpEvent
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.Symbolicator
import dev.dockside.cdp.str
import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.secrets.Secrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.ArrayDeque

enum class LogLevel { DEBUG, LOG, INFO, WARN, ERROR }

data class LogEntry(
    val level: LogLevel,
    val text: String,
    /** First frame in the project's own sources, if any. */
    val location: StackFrame?,
    val stack: List<StackFrame>,
    val timestamp: Long = System.currentTimeMillis(),
)

/** Collects JavaScript console output and uncaught exceptions from the running app. */
class LogService(private val ctx: DocksideContext) {
    private val scope: CoroutineScope get() = ctx.scope

    private val history = ArrayDeque<LogEntry>()
    private val _entries = MutableSharedFlow<LogEntry>(extraBufferCapacity = 2048, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val entries: SharedFlow<LogEntry> = _entries.asSharedFlow()
    private val _cleared = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val cleared: SharedFlow<Unit> = _cleared.asSharedFlow()

    /**
     * Entries waiting for their stack to be mapped through Metro, in order: the event collector only
     * reads the event, so a slow symbolication never holds up (and fills) the app's event buffer.
     */
    private val toSymbolicate = kotlinx.coroutines.channels.Channel<suspend () -> LogEntry?>(capacity = 4096, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        val bridge = RuntimeBridge.getInstance(ctx)
        scope.launch {
            // The secrets are read before the first event, so that a value changed later is still hidden in what is recorded here.
            bridge.events.onSubscription { runCatching { Secrets.of(ctx) } }.collect { event -> read(event, bridge.symbolicator)?.let { toSymbolicate.trySend(it) } }
        }
        scope.launch {
            for (next in toSymbolicate) runCatching { next() }.getOrNull()?.let(::add)
        }
    }

    fun snapshot(): List<LogEntry> = synchronized(history) { history.toList() }

    fun clear() {
        synchronized(history) { history.clear() }
        _cleared.tryEmit(Unit)
    }

    fun add(entry: LogEntry) {
        synchronized(history) {
            history.addLast(entry)
            while (history.size > MAX_ENTRIES) history.removeFirst()
        }
        _entries.tryEmit(entry)
    }

    /** What an event says, read now; its stack is mapped when the returned step runs. */
    private fun read(event: CdpEvent, symbolicator: Symbolicator?): (suspend () -> LogEntry?)? = when (event.method) {
        "Runtime.consoleAPICalled" -> {
            val params = event.params
            val level = when (params["type"].str()) {
                "debug" -> LogLevel.DEBUG
                "info" -> LogLevel.INFO
                "warning", "warn" -> LogLevel.WARN
                "error", "assert" -> LogLevel.ERROR
                else -> LogLevel.LOG
            }
            val argObjects = (params["args"] as? JsonArray).orEmpty().map { it.jsonObject }
            val args = argObjects.map(::formatRemoteObject)
            val frames = Symbolicator.fromCdp(params["stackTrace"] as? JsonObject).take(MAX_STACK)
            val client = RuntimeBridge.getInstance(ctx).client
            stripAnsi(capped(args.joinToString(" "))).takeUnless(::isDebuggerNotice)?.let { text ->
                suspend {
                    // An error logged (React's render errors come through console.error from ExceptionsManager):
                    // its own stack says where it was thrown; the console call's says only who logged it.
                    val thrown = argObjects.indexOfFirst(::isErrorLike).takeIf { it >= 0 }?.let { i ->
                        client?.let { errorStack(it, argObjects[i]) }?.let { i to it }
                    }
                    val shownText = thrown?.let { (i, stack) ->
                        val first = stack.lineSequence().first().trim()
                        stripAnsi(capped(args.mapIndexed { j, a -> if (j == i) first else a }.joinToString(" ")))
                    } ?: text
                    val thrownFrames = thrown?.let { parseJsStack(it.second).take(MAX_STACK) }.orEmpty()
                    val stack = resolve(thrownFrames.ifEmpty { frames }, symbolicator)
                    LogEntry(level, shownText, stack.firstOrNull { f -> f.isProjectSource }, stack)
                }
            }
        }
        "Runtime.exceptionThrown" -> {
            val details = event.params["exceptionDetails"]?.jsonObject
            val exception = details?.get("exception") as? JsonObject
            val text = exception?.get("description").str() ?: details?.get("text").str() ?: "Uncaught exception"
            val frames = Symbolicator.fromCdp(details?.get("stackTrace") as? JsonObject).take(MAX_STACK)
            val line = stripAnsi(capped(text.lineSequence().first()))
            suspend {
                val stack = resolve(frames, symbolicator)
                LogEntry(LogLevel.ERROR, line, stack.firstOrNull { it.isProjectSource }, stack)
            }
        }
        "Log.entryAdded" -> {
            val entry = event.params["entry"]?.jsonObject
            val level = when (entry?.get("level").str()) {
                "error" -> LogLevel.ERROR
                "warning" -> LogLevel.WARN
                "verbose" -> LogLevel.DEBUG
                else -> LogLevel.INFO
            }
            entry?.get("text").str()?.let { stripAnsi(capped(it)) }?.takeUnless(::isDebuggerNotice)?.let { text -> suspend { LogEntry(level, text, null, emptyList()) } }
        }
        else -> null
    }

    /** The full `stack` string of a logged error object (its preview holds only the start of it). */
    private suspend fun errorStack(client: dev.dockside.cdp.CdpClient, o: JsonObject): String? = runCatching {
        val id = o["objectId"].str() ?: return null
        val result = client.send("Runtime.getProperties", kotlinx.serialization.json.buildJsonObject {
            put("objectId", JsonPrimitive(id))
            put("ownProperties", JsonPrimitive(true))
        }, timeoutSeconds = 3)
        (result["result"] as? JsonArray).orEmpty().map { it.jsonObject }
            .firstOrNull { it["name"].str() == "stack" }?.get("value")?.jsonObject?.get("value").str()
    }.getOrNull()

    private suspend fun resolve(frames: List<StackFrame>, symbolicator: Symbolicator?): List<StackFrame> =
        if (frames.isEmpty() || symbolicator == null) frames else symbolicator.symbolicate(frames)

    companion object : ServiceKey<LogService>(::LogService) {
        const val MAX_ENTRIES = 5000
        /** Characters kept of one log line (a logged response or a huge object). */
        const val MAX_TEXT = 16 * 1024
        /** Stack frames kept per entry. */
        const val MAX_STACK = 30

        /** An `Error`, or an object shaped like one (`message` and `stack`), as a CDP `RemoteObject`. */
        fun isErrorLike(o: JsonObject): Boolean {
            if (o["type"].str() != "object") return false
            if (o["subtype"].str() == "error") return true
            val names = ((o["preview"] as? JsonObject)?.get("properties") as? JsonArray).orEmpty().map { it.jsonObject["name"].str() }
            return "stack" in names
        }

        // `    at name (file:line:column)` or `    at file:line:column` (Hermes, V8); `(native)` and
        // `(address at …)` frames carry no location and are skipped.
        private val jsFrame = Regex("""^\s*at (?:(.+?) \()?((?:https?|file)://.+?|/.+?):(\d+):(\d+)\)?\s*$""")

        /** The frames of a JavaScript `Error.stack` string; lines 1-based, columns 0-based as in [Symbolicator.fromCdp]. */
        fun parseJsStack(stack: String): List<StackFrame> = stack.lineSequence().mapNotNull { line ->
            val m = jsFrame.matchEntire(line) ?: return@mapNotNull null
            val (name, file, row, column) = m.destructured
            StackFrame(name.ifEmpty { "<anonymous>" }, file, row.toInt(), (column.toInt() - 1).coerceAtLeast(0))
        }.toList()

        fun capped(text: String): String =
            if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT) + "… (${text.length - MAX_TEXT} more characters)"

        // Terminal color codes; some arrive without their escape character, so `[30m`-style
        // color sequences are removed with or without it.
        private val ansi = Regex("""\u001B\[[0-9;]*[A-Za-z]|\[(?:\d{1,3};)*\d{1,3}m""")

        /**
         * Notices React Native's debugger host sends to each debugging client about the connection
         * itself (not the app): "unsupported debugging client" (any client other than React Native
         * DevTools), "Welcome to React Native DevTools", and "Debugger integration: …" on each
         * Log.enable (Dockside's and the attached IDE debugger's).
         */
        fun isDebuggerNotice(text: String): Boolean =
            text.startsWith("NOTE: You are using an unsupported debugging client") ||
                text.startsWith("Welcome to React Native DevTools") ||
                text.startsWith("Debugger integration: ")

        /** Removes terminal color codes (React Native colors some of its own log lines). */
        fun stripAnsi(text: String): String = text.replace(ansi, "")

        /** Renders a CDP `RemoteObject` the way a console would. */
        fun formatRemoteObject(o: JsonObject): String {
            val type = o["type"].str()
            val value = o["value"]
            if (value is JsonPrimitive) return if (value.isString) value.content else value.toString()
            if (value != null && type != "undefined") return value.toString()
            o["unserializableValue"].str()?.let { return it }
            if (type == "undefined") return "undefined"
            val preview = o["preview"] as? JsonObject
            if (preview != null) return formatPreview(preview)
            return o["description"].str() ?: o["className"].str() ?: type ?: "?"
        }

        private fun formatPreview(preview: JsonObject): String {
            val properties = (preview["properties"] as? JsonArray).orEmpty().map { it.jsonObject }
            val array = preview["subtype"].str() == "array"
            val body = properties.joinToString(", ") { p ->
                val v = p["value"].str() ?: p["type"].str() ?: ""
                val shown = if (p["type"].str() == "string") "\"$v\"" else v
                if (array) shown else "${p["name"].str()}: $shown"
            }
            val overflow = if (preview["overflow"]?.let { (it as? JsonPrimitive)?.content == "true" } == true) ", …" else ""
            return if (array) "[$body$overflow]" else "{$body$overflow}"
        }

        private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this?.toList() ?: emptyList()
    }
}
