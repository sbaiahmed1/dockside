package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/** Whether the mirrored device still shows what the main one does; [reason] says why not. */
@Serializable
data class MirrorSyncState(val inSync: Boolean, val reason: String? = null)

/** Whether a test is being recorded, and how many steps it has so far. */
@Serializable
data class TestRecording(val recording: Boolean, val steps: Int = 0)

/** The recorded flow: its steps and its Maestro YAML. */
@Serializable
data class RecordedTest(val steps: Int, val yaml: String)

@Serializable
data class SaveTestParams(val name: String)

/** The saved flow, or why it could not be saved. [warning]: what to add to it, such as a check. */
@Serializable
data class SavedTest(val file: String? = null, val error: String? = null, val warning: String? = null)

/** A flow to play: a file, or its YAML. */
@Serializable
data class RunTestParams(val file: String? = null, val yaml: String? = null)

/** Whether the flow passed, with a line per step played (the last says why it failed). */
@Serializable
data class TestResult(val passed: Boolean, val log: List<String>, val error: String? = null)

@Serializable
data class TestProgress(val text: String)

/** The flows folder of the app (`<app root>/.maestro`), when a project is open. */
@Serializable
data class FlowsDir(val dir: String? = null)

/** Mirroring by element, and Maestro flows recorded and played through Dockside's input (docs/vscode/run-debug/mirror-and-test-recording.md). */
object TestingProtocol {
    /** Brings the mirror back to the main device's screen and scroll positions. */
    val resync = Method("mirror.resync", EMPTY, EMPTY)
    val getSync = Method("mirror.getSync", EMPTY, MirrorSyncState.serializer())

    /** Starts recording taps, swipes, typing and buttons on the device as a flow. */
    val startRecording = Method("test.startRecording", EMPTY, TestRecording.serializer())

    /** Stops recording; the steps stay until the next start, for [save]. */
    val stopRecording = Method("test.stopRecording", EMPTY, RecordedTest.serializer())

    /** Writes the recorded flow to `<app root>/.maestro/<name>.yaml`. */
    val save = Method("test.save", SaveTestParams.serializer(), SavedTest.serializer())

    /** Plays a flow on the selected device; `test/progress` reports each step. */
    val run = Method("test.run", RunTestParams.serializer(), TestResult.serializer())

    val getState = Method("test.getState", EMPTY, TestRecording.serializer())
    val flowsDir = Method("test.flowsDir", EMPTY, FlowsDir.serializer())

    val all = listOf(resync, getSync, startRecording, stopRecording, save, run, getState, flowsDir)

    val sync = Event("mirror/sync", MirrorSyncState.serializer())
    val recording = Event("test/recording", TestRecording.serializer())
    val progress = Event("test/progress", TestProgress.serializer())

    val events = listOf(sync, recording, progress)
}
