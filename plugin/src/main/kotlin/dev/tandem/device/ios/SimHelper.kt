package dev.tandem.device.ios

import com.intellij.openapi.application.PathManager
import java.io.File

/** Locates the bundled `tandem-sim-helper` executable. */
object SimHelper {
    const val EXECUTABLE = "tandem-sim-helper"

    /** Explicit override for development: `-Dtandem.simHelper=/path` or `TANDEM_SIM_HELPER`. */
    fun locate(): File? {
        val override = System.getProperty("tandem.simHelper") ?: System.getenv("TANDEM_SIM_HELPER")
        if (override != null) return File(override).takeIf { it.isFile }
        // <plugin>/lib/<jar> -> <plugin>
        val jar = PathManager.getJarPathForClass(SimHelper::class.java)?.let(::File) ?: return null
        val pluginDir = jar.parentFile?.parentFile ?: return null
        val binary = File(pluginDir, "bin/$EXECUTABLE")
        if (!binary.isFile) return null
        // ZIP extraction may drop the executable bit.
        if (!binary.canExecute()) binary.setExecutable(true)
        return binary
    }
}
