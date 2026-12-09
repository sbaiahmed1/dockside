package dev.dockside.daemon.protocol

import dev.dockside.cdp.StackFrame
import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import dev.dockside.logs.LogEntry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable
enum class LogLevel { @SerialName("debug") DEBUG, @SerialName("log") LOG, @SerialName("info") INFO, @SerialName("warn") WARN, @SerialName("error") ERROR }

/** A stack frame; [line] is 1-based as Metro reports it, [column] 0-based. */
@Serializable
data class Frame(val functionName: String, val file: String, val line: Int, val column: Int, val projectSource: Boolean) {
    companion object {
        fun of(f: StackFrame) = Frame(f.functionName, f.file, f.line, f.column, f.isProjectSource)
    }
}

@Serializable
data class LogLine(val level: LogLevel, val text: String, val location: Frame? = null, val stack: List<Frame>, val timestamp: Long) {
    companion object {
        fun of(e: LogEntry) = LogLine(LogLevel.valueOf(e.level.name), e.text, e.location?.let(Frame::of), e.stack.map(Frame::of), e.timestamp)
    }
}

@Serializable
data class LogLines(val entries: List<LogLine>, val nativeNote: String? = null)

/** Why there is no native log (a physical iPhone, an app not found), or null. */
@Serializable
data class NativeNote(val text: String?)

object LogProtocol {
    /** The lines kept so far (a webview shown again reads them, then follows `log/entries`). */
    val get = Method("log.get", EMPTY, LogLines.serializer())
    val clear = Method("log.clear", EMPTY, EMPTY)

    /** New lines, in batches; only while subscribed. */
    val entries = Event("log/entries", ListSerializer(LogLine.serializer()))
    val cleared = Event("log/cleared", EMPTY)
    val nativeNote = Event("log/nativeNote", NativeNote.serializer())
}
