package dev.dockside.daemon

import dev.dockside.core.host.DocksideHost
import dev.dockside.core.host.DocksideLog
import java.io.File
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The core's host in the daemon. Found through ServiceLoader like the plugin's; [configure] sets it up from
 * the command line before anything reads `Dockside.host`.
 *
 * Child processes start from the daemon's own environment: the extension starts the daemon with the
 * environment VS Code resolved from the login shell, so there is no shell to ask again.
 */
class DaemonHost : DocksideHost {
    private val options get() = configured

    override val systemDir: File get() = File(options.dataDir, "system")
    override val logDir: File get() = options.logDir ?: File(options.dataDir, "logs")
    override val helperDir: File? get() = options.simHelper?.parentFile

    override fun shellEnv(name: String): String? = System.getenv(name)
    override fun shellEnvironment(): Map<String, String> = System.getenv()
    override fun logger(category: String): DocksideLog = StderrLog(category.substringAfterLast('.'))

    override fun onShutdown(action: () -> Unit) {
        shutdownActions += action
    }

    companion object {
        @Volatile
        private var configured = DaemonOptions()
        private val shutdownActions = CopyOnWriteArrayList<() -> Unit>()

        fun configure(options: DaemonOptions) {
            configured = options
            // SimHelper.locate() takes an explicit path first.
            options.simHelper?.let { System.setProperty("dockside.simHelper", it.path) }
        }

        /** Runs the actions registered with [onShutdown], newest first, once. */
        fun runShutdownActions() {
            val actions = shutdownActions.toList().asReversed()
            shutdownActions.clear()
            for (action in actions) runCatching(action).onFailure { System.err.println("Shutdown action failed: $it") }
        }
    }
}

/**
 * Log lines on stderr, which the extension shows in its output channel; stdout is the protocol's.
 * `DOCKSIDE_LOG=debug` adds debug lines.
 */
class StderrLog(private val category: String, private val out: PrintStream = System.err) : DocksideLog {
    private fun write(level: String, message: String, error: Throwable?) {
        val text = buildString {
            append(LocalTime.now().format(TIME)).append(' ').append(level).append(' ').append(category).append(": ").append(message)
            if (error != null) append('\n').append(StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString().trimEnd())
        }
        synchronized(out) { out.println(text) }
    }

    override fun debug(message: String, error: Throwable?) {
        if (DEBUG) write("DEBUG", message, error)
    }

    override fun info(message: String, error: Throwable?) = write("INFO", message, error)
    override fun warn(message: String, error: Throwable?) = write("WARN", message, error)
    override fun error(message: String, error: Throwable?) = write("ERROR", message, error)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        val DEBUG = System.getenv("DOCKSIDE_LOG").equals("debug", ignoreCase = true)
    }
}
