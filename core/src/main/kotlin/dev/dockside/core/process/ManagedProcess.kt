package dev.dockside.core.process

import dev.dockside.core.host.Os
import dev.dockside.core.host.docksideLog
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A long-running child process (Metro, a native build, a log stream) with its output as text, a soft stop
 * and a kill of its whole process tree. It replaces IntelliJ's KillableColoredProcessHandler in the core
 * (docs/vscode/foundations/core-extraction.md); the plugin wraps it in a ProcessHandler for its consoles.
 *
 * Like IntelliJ's handlers it is created first and started with [start], so listeners added in between see
 * all of the output. [Listener.onExit] comes after the last output.
 */
class ManagedProcess(
    val command: List<String>,
    val workDir: File? = null,
    /** Variables added to (or replacing) this process's environment. */
    val env: Map<String, String> = emptyMap(),
    /** True: [stop] sends SIGINT to the tree first (Metro shuts down cleanly). False: [stop] kills the tree. */
    val stopSoftly: Boolean = false,
    /** How much of the output [tail] keeps. */
    private val tailLimit: Int = 64 * 1024,
) {
    enum class Stream { STDOUT, STDERR, SYSTEM }

    interface Listener {
        fun onOutput(stream: Stream, text: String) {}
        fun onExit(exitCode: Int) {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val tailText = StringBuilder()
    private var process: Process? = null

    /** Completes with the exit code once the process has ended and all of its output was delivered. */
    val exitCode: CompletableFuture<Int> = CompletableFuture()

    val commandLine: String get() = command.joinToString(" ") { if (it.any(Char::isWhitespace)) "\"$it\"" else it }
    val pid: Long? get() = process?.pid()
    val isRunning: Boolean get() = process != null && !exitCode.isDone
    /** The process has ended and all of its output was delivered. */
    val isTerminated: Boolean get() = exitCode.isDone

    fun addListener(listener: Listener) {
        listeners += listener
    }

    /**
     * Adds [listener] and returns the output it missed (the [tail]), as one step: each piece of output is either in
     * the returned text or given to the listener, never both, never neither. For consoles that attach late.
     */
    fun follow(listener: Listener): String = synchronized(tailText) {
        listeners += listener
        tailText.toString()
    }

    /** Text shown first in the output, before the process prints anything, such as a warning about what it will do. */
    @Volatile var preface: String? = null

    /** Starts the process. Throws if it cannot be started (missing executable, bad folder). */
    @Synchronized
    fun start(): ManagedProcess {
        check(process == null) { "Already started: $commandLine" }
        val builder = ProcessBuilder(command).apply {
            workDir?.let(::directory)
            environment().putAll(env)
        }
        emit(Stream.SYSTEM, commandLine + "\n")
        // Not SYSTEM: a console that attaches later gets it with the rest of the output.
        preface?.let { emit(Stream.STDERR, it.trimEnd() + "\n\n") }
        val started = builder.start()
        process = started
        started.outputStream.close()
        val out = reader("stdout", started.inputStream, Stream.STDOUT)
        val err = reader("stderr", started.errorStream, Stream.STDERR)
        Thread({
            val code = started.waitFor()
            out.join()
            err.join()
            emit(Stream.SYSTEM, "\nProcess finished with exit code $code\n")
            listeners.forEach { runCatching { it.onExit(code) }.onFailure { e -> docksideLog().warn("Exit listener failed", e) } }
            exitCode.complete(code)
        }, "dockside-process-wait-${started.pid()}").apply { isDaemon = true }.start()
        return this
    }

    /** Stops the process: SIGINT to the tree when [stopSoftly], otherwise (or on Windows) a kill of the tree. */
    fun stop() {
        val running = process ?: return
        if (stopSoftly && !Os.isWindows) signalTree(running, "INT") else kill()
    }

    /** Kills the process and every process it started. */
    fun kill() {
        val running = process ?: return
        val tree = descendants(running)
        if (tree == null) killChildren(running)
        running.destroyForcibly()
        tree?.forEach { it.destroyForcibly() }
    }

    /** Waits for the exit code; null when [timeoutMs] passes first. */
    fun waitFor(timeoutMs: Long): Int? = runCatching { exitCode.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()

    /** The last [tailLimit] characters of stdout and stderr. */
    fun tail(): String = synchronized(tailText) { tailText.toString() }

    private fun signalTree(root: Process, signal: String) {
        // Children first, so a parent that waits for them still sees them end.
        val tree = descendants(root)
        if (tree == null) {
            // Without the tree a soft stop could leave its children running: end them all.
            kill()
            return
        }
        val pids = tree.map { it.pid() }.reversed() + root.pid()
        runCatching {
            ProcessBuilder(listOf("kill", "-$signal") + pids.map(Long::toString)).redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
        }.onFailure { docksideLog().warn("Could not send SIG$signal to $pids", it) }
    }

    /**
     * The processes [root] started, or null when the system's process list does not answer within
     * [DESCENDANTS_TIMEOUT_MS]. On macOS that list (`ProcessHandle.descendants`, a sysctl) was seen to block for
     * good, which kept a Stop, and the IDE unloading the plugin, waiting with it. The lookup runs on a thread of its
     * own, so one that never returns costs that thread only.
     */
    private fun descendants(root: Process): List<ProcessHandle>? {
        val result = CompletableFuture<List<ProcessHandle>>()
        Thread({ result.complete(runCatching { root.toHandle().descendants().toList() }.getOrDefault(emptyList())) }, "dockside-process-tree")
            .apply { isDaemon = true; start() }
        return runCatching { result.get(DESCENDANTS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            .onFailure { docksideLog().warn("The process list did not answer: stopping ${root.pid()} and its direct children only") }
            .getOrNull()
    }

    /** Kills [root]'s direct children with pkill, which is given a few seconds, then left. */
    private fun killChildren(root: Process) {
        if (Os.isWindows) return
        runCatching {
            val pkill = ProcessBuilder("pkill", "-KILL", "-P", root.pid().toString()).redirectErrorStream(true).start()
            if (!pkill.waitFor(3, TimeUnit.SECONDS)) pkill.destroyForcibly()
        }
    }

    private fun reader(name: String, input: InputStream, stream: Stream): Thread =
        Thread({
            InputStreamReader(input, Charsets.UTF_8).use { reader ->
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (count > 0) emit(stream, String(buffer, 0, count))
                }
            }
        }, "dockside-process-$name").apply { isDaemon = true; start() }

    private fun emit(stream: Stream, text: String) {
        // The listeners that get this text are fixed with the tail it goes into (see follow).
        val receivers = synchronized(tailText) {
            if (stream != Stream.SYSTEM) {
                tailText.append(text)
                if (tailText.length > tailLimit) tailText.delete(0, tailText.length - tailLimit)
            }
            listeners.toList()
        }
        receivers.forEach { runCatching { it.onOutput(stream, text) }.onFailure { e -> docksideLog().warn("Output listener failed", e) } }
    }

    private companion object {
        const val DESCENDANTS_TIMEOUT_MS = 2000L
    }
}
