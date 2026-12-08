package dev.dockside.daemon

import java.io.File

/** The daemon's command line (docs/vscode/foundations/daemon-packaging.md, "Daemon distribution"). */
data class DaemonOptions(
    val stdio: Boolean = false,
    /** The app's folder; `daemon.hello` may give it instead. */
    val root: File? = null,
    /** `dockside-sim-helper`, which the extension ships in its own `bin/`. */
    val simHelper: File? = null,
    /** Caches and per-project state (default `~/.dockside/daemon`). */
    val dataDir: File = File(System.getProperty("user.home"), ".dockside/daemon"),
    /** Build and Metro logs (default `<data dir>/logs`). */
    val logDir: File? = null,
) {
    companion object {
        fun parse(args: List<String>): DaemonOptions {
            var options = DaemonOptions()
            val rest = args.iterator()
            fun value(name: String): String = if (rest.hasNext()) rest.next() else throw IllegalArgumentException("$name needs a value")
            while (rest.hasNext()) {
                when (val arg = rest.next()) {
                    "--stdio" -> options = options.copy(stdio = true)
                    "--root" -> options = options.copy(root = File(value(arg)).absoluteFile)
                    "--sim-helper" -> options = options.copy(simHelper = File(value(arg)).absoluteFile)
                    "--data-dir" -> options = options.copy(dataDir = File(value(arg)).absoluteFile)
                    "--log-dir" -> options = options.copy(logDir = File(value(arg)).absoluteFile)
                    else -> throw IllegalArgumentException("Unknown argument $arg")
                }
            }
            return options
        }
    }
}
