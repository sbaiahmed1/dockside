package dev.dockside.core.host

import java.util.logging.Level
import java.util.logging.Logger

/** The logging the core needs; the host decides where it goes (the IDE log, or the daemon's stderr). */
interface DocksideLog {
    fun debug(message: String)
    fun info(message: String, error: Throwable? = null)
    fun warn(message: String, error: Throwable? = null)
    fun error(message: String, error: Throwable? = null)
}

/** The logger of the receiver's class, like IntelliJ's `thisLogger()`. */
inline fun <reified T : Any> T.docksideLog(): DocksideLog = Dockside.host.logger(T::class.java.name)

internal class JulLog(private val logger: Logger) : DocksideLog {
    override fun debug(message: String) = logger.log(Level.FINE, message)
    override fun info(message: String, error: Throwable?) = logger.log(Level.INFO, message, error)
    override fun warn(message: String, error: Throwable?) = logger.log(Level.WARNING, message, error)
    override fun error(message: String, error: Throwable?) = logger.log(Level.SEVERE, message, error)
}
