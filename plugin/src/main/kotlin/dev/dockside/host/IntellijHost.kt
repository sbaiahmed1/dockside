package dev.dockside.host

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.EnvironmentUtil
import dev.dockside.core.host.DocksideHost
import dev.dockside.core.host.DocksideLog
import java.io.File

/** The core's host inside a JetBrains IDE (registered in META-INF/services). */
class IntellijHost : DocksideHost {
    override val systemDir: File get() = File(PathManager.getSystemPath())
    override val logDir: File get() = File(PathManager.getLogPath())

    // <plugin>/lib/<jar> -> <plugin>/bin, where the build puts the helpers.
    override val helperDir: File?
        get() = PathManager.getJarPathForClass(IntellijHost::class.java)?.let(::File)?.parentFile?.parentFile?.let { File(it, "bin") }

    override fun shellEnv(name: String): String? = EnvironmentUtil.getValue(name)
    override fun shellEnvironment(): Map<String, String> = EnvironmentUtil.getEnvironmentMap()

    // Same category as thisLogger() ("#" + class name), so existing debug log settings still apply.
    override fun logger(category: String): DocksideLog = IntellijLog(Logger.getInstance("#$category"))
}

private class IntellijLog(private val logger: Logger) : DocksideLog {
    override fun debug(message: String, error: Throwable?) = logger.debug(message, error)
    override fun info(message: String, error: Throwable?) = logger.info(message, error)
    override fun warn(message: String, error: Throwable?) = logger.warn(message, error)
    override fun error(message: String, error: Throwable?) = logger.error(message, error)
}
