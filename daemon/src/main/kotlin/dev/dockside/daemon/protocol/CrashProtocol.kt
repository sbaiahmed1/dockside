package dev.dockside.daemon.protocol

import dev.dockside.crash.CrashService
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** A frame of the crashing thread; [file] (with its 1-based [line]) when it is in the project, [ours] when it is the app's code. */
@Serializable
data class CrashFrame(val text: String, val file: String? = null, val line: Int? = null, val ours: Boolean) {
    companion object {
        fun of(f: CrashService.Frame) = CrashFrame(f.text, f.file, f.line, f.ours)
    }
}

/** A native crash of the app; its whole report through `crash.report`. [time] is ISO 8601 with its offset. */
@Serializable
data class CrashSummary(val id: String, val time: String, val platform: String, val title: String, val reason: String? = null, val frames: List<CrashFrame>) {
    companion object {
        fun of(c: CrashService.Crash) = CrashSummary(c.id, c.time.toOffsetDateTime().toString(), c.platform.name.lowercase(), c.title, c.reason, c.frames.map(CrashFrame::of))
    }
}

@Serializable
data class CrashList(val crashes: List<CrashSummary>)

/** [refresh] reads the device again (dropbox, crash reports) instead of returning what was last read. */
@Serializable
data class ListCrashes(val refresh: Boolean = false)

@Serializable
data class CrashId(val id: String)

@Serializable
data class CrashReport(val raw: String)

object CrashProtocol {
    /** The app's crashes on the selected device, newest first. */
    val list = Method("crash.list", ListCrashes.serializer(), CrashList.serializer())
    val report = Method("crash.report", CrashId.serializer(), CrashReport.serializer())

    /** The list read again (by a refresh, or after the app stopped answering); a new crash also comes as a notice. */
    val changed = Event("crash/changed", CrashList.serializer())
}
