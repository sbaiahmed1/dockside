package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** Whether the device screen is being recorded (here, or by an agent's `rn_record`). */
@Serializable
data class RecordingState(val recording: Boolean)

@Serializable
data class ScreenshotParams(val copy: Boolean = false)

/**
 * A saved file, or why it could not be saved. [width] and [height] are a screenshot's; [copied] says whether it is on
 * the clipboard as an image.
 */
@Serializable
data class RecordingFile(
    val path: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val copied: Boolean = false,
    val error: String? = null,
)

@Serializable
data class RecordingStarted(val ok: Boolean, val error: String? = null)

/** Screenshots, screen recordings and the instant replay (docs/vscode/understand/recording.md). */
object RecordingProtocol {
    /** A PNG in `~/Pictures/Dockside` at the device's resolution when it can be captured; [ScreenshotParams.copy] also puts it on the clipboard (macOS). */
    val screenshot = Method("recording.screenshot", ScreenshotParams.serializer(), RecordingFile.serializer())

    /** Starts recording the screen to an MP4 in `~/Movies/Dockside` (needs the bundled helper, macOS). */
    val start = Method("recording.start", EMPTY, RecordingStarted.serializer())

    /** Stops the recording and finishes the MP4. */
    val stop = Method("recording.stop", EMPTY, RecordingFile.serializer())

    /** The last 30 seconds of the screen as an MP4 in `~/Movies/Dockside`. */
    val saveReplay = Method("recording.saveReplay", EMPTY, RecordingFile.serializer())

    val getState = Method("recording.getState", EMPTY, RecordingState.serializer())

    val all = listOf(screenshot, start, stop, saveReplay, getState)

    val state = Event("recording/state", RecordingState.serializer())

    val events = listOf(state)
}
