package dev.dockside.device.ios

import com.intellij.openapi.application.PathManager
import java.io.File

/** Locates the bundled `dockside-sim-helper` executable. */
object SimHelper {
    const val EXECUTABLE = "dockside-sim-helper"

    /** Explicit override for development: `-Ddockside.simHelper=/path` or `DOCKSIDE_SIM_HELPER`. */
    fun locate(): File? {
        val override = System.getProperty("dockside.simHelper") ?: System.getenv("DOCKSIDE_SIM_HELPER")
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
