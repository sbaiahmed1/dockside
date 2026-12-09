package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RunPhase { @SerialName("idle") IDLE, @SerialName("working") WORKING, @SerialName("launched") LAUNCHED, @SerialName("failed") FAILED }

/** core's RunState: [step] while working, [device] and [appId] once launched, [message] when failed. */
@Serializable
data class RunStatus(val state: RunPhase, val step: String? = null, val device: Device? = null, val appId: String? = null, val message: String? = null)

@Serializable
enum class MetroPhase { @SerialName("stopped") STOPPED, @SerialName("starting") STARTING, @SerialName("running") RUNNING, @SerialName("failed") FAILED }

/** core's MetroState; [external] when the bundler was started outside Dockside and is reused, with [note] saying so. */
@Serializable
data class MetroStatus(val state: MetroPhase, val port: Int? = null, val external: Boolean = false, val note: String? = null, val message: String? = null)

@Serializable
data class BuildNote(val text: String?)

/** The app's native log (unified log, logcat) has no log file: it is a log already. */
@Serializable
enum class ProcessKind { @SerialName("metro") METRO, @SerialName("build") BUILD, @SerialName("nativeLog") NATIVE_LOG }

@Serializable
data class ProcessStarted(val id: String, val kind: ProcessKind, val commandLine: String, val logFile: String? = null)

@Serializable
enum class OutputStream { @SerialName("stdout") STDOUT, @SerialName("stderr") STDERR, @SerialName("system") SYSTEM }

/** A piece of a process's output; not split at line ends. `system` is Dockside's own lines (the exit code). */
@Serializable
data class ProcessOutput(val id: String, val stream: OutputStream, val text: String)

/** [exitCode] is null when the process could not be followed to its end. */
@Serializable
data class ProcessExited(val id: String, val exitCode: Int?)

@Serializable
data class RunStart(val forceRebuild: Boolean = false)

@Serializable
data class RunSnapshot(val run: RunStatus, val metro: MetroStatus, val buildNote: String?, val processes: List<ProcessStarted>)

@Serializable
data class Delivered(val delivered: Boolean)

@Serializable
data class Relaunched(val relaunched: Boolean)

/** Running the app (docs/vscode/run-debug/run.md): requests `run.…`, events `run/…`, `metro/…` and `process/…`. */
object RunProtocol {
    /** The run, Metro, the build note and the processes alive now; then follow the events. */
    val getState = Method("run.getState", EMPTY, RunSnapshot.serializer())

    /** Starts the pipeline and returns; progress comes as `run/state`. */
    val start = Method("run.start", RunStart.serializer(), EMPTY)

    /** Cancels the pipeline and its build, and stops the bundler Dockside started. */
    val stop = Method("run.stop", EMPTY, EMPTY)

    /** Asks every app connected to the bundler to reload; `delivered` is false without a bundler. */
    val reload = Method("run.reload", EMPTY, Delivered.serializer())
    val openDevMenu = Method("run.openDevMenu", EMPTY, Delivered.serializer())

    /** Relaunches the launched app (for settings it reads at start). */
    val relaunch = Method("run.relaunch", EMPTY, Relaunched.serializer())

    /** Back to App: closes the component preview shown on the device. */
    val closePreview = Method("run.closePreview", EMPTY, EMPTY)

    val state = Event("run/state", RunStatus.serializer())
    val buildNote = Event("run/buildNote", BuildNote.serializer())
    val metroState = Event("metro/state", MetroStatus.serializer())
    val processStarted = Event("process/started", ProcessStarted.serializer())

    /** Only while subscribed. */
    val processOutput = Event("process/output", ProcessOutput.serializer())
    val processExited = Event("process/exited", ProcessExited.serializer())
}
