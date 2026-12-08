package dev.dockside.core.host

import java.io.File
import java.util.ServiceLoader

/**
 * What the program running the core provides to it: the JetBrains plugin or the VS Code daemon. Each registers
 * one implementation in `META-INF/services/dev.dockside.core.host.DocksideHost`; without one (core's own tests),
 * [StandaloneHost] is used.
 */
interface DocksideHost {
    /** Caches and data that belong to no project file (build fingerprints, CPU profiles, bug reports). */
    val systemDir: File

    /** Log files written by Dockside (build and Metro output). */
    val logDir: File

    /** The folder holding the native helpers (`dockside-sim-helper`), or null when they are not installed. */
    val helperDir: File?

    /** A variable of the user's login shell (PATH as a terminal sees it), which may differ from this process's. */
    fun shellEnv(name: String): String?

    /**
     * All variables of the user's login shell: the environment child processes start from, as a terminal would
     * start them (an IDE opened from the Dock has almost none of them itself).
     */
    fun shellEnvironment(): Map<String, String>

    /** A logger for [category], usually a class name. */
    fun logger(category: String): DocksideLog

    /** Runs [action] once when Dockside stops in this process (the IDE exits or unloads the plugin, the daemon ends). */
    fun onShutdown(action: () -> Unit)
}

/** Access to the host of this process. */
object Dockside {
    val host: DocksideHost by lazy {
        ServiceLoader.load(DocksideHost::class.java, DocksideHost::class.java.classLoader).firstOrNull() ?: StandaloneHost()
    }
}

/** The host used when nothing is registered: temporary folders, the process's environment, java.util.logging. */
class StandaloneHost : DocksideHost {
    private val base = File(System.getProperty("java.io.tmpdir"), "dockside")
    override val systemDir: File = File(base, "system")
    override val logDir: File = File(base, "logs")
    override val helperDir: File? = null
    override fun shellEnv(name: String): String? = System.getenv(name)
    override fun shellEnvironment(): Map<String, String> = System.getenv()
    override fun logger(category: String): DocksideLog = JulLog(java.util.logging.Logger.getLogger(category))
    override fun onShutdown(action: () -> Unit) = Runtime.getRuntime().addShutdownHook(Thread(action, "Dockside shutdown"))
}
