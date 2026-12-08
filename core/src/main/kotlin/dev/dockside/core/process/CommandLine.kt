package dev.dockside.core.process

import dev.dockside.core.host.Dockside
import java.io.File

/**
 * A command to run: what IntelliJ's GeneralCommandLine was for the core. [env] holds only the variables the
 * command adds; [process] starts from the login shell's environment, as IntelliJ's handlers do.
 */
data class CommandLine(
    val command: List<String>,
    val workDir: File? = null,
    val env: Map<String, String> = emptyMap(),
) {
    constructor(vararg command: String) : this(command.toList())

    val commandLineString: String get() = command.joinToString(" ") { if (it.any(Char::isWhitespace)) "\"$it\"" else it }

    fun withEnv(more: Map<String, String>): CommandLine = copy(env = env + more)

    /** A process for this command, not started yet (add listeners, then start it). */
    fun process(stopSoftly: Boolean = false): ManagedProcess =
        ManagedProcess(command, workDir, Dockside.host.shellEnvironment() + env, stopSoftly)
}
