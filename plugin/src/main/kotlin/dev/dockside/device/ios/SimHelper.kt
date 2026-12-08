package dev.dockside.device.ios

import dev.dockside.core.host.Dockside
import java.io.File

/** Locates the bundled `dockside-sim-helper` executable. */
object SimHelper {
    const val EXECUTABLE = "dockside-sim-helper"

    /** Explicit override for development: `-Ddockside.simHelper=/path` or `DOCKSIDE_SIM_HELPER`. */
    fun locate(): File? {
        val override = System.getProperty("dockside.simHelper") ?: System.getenv("DOCKSIDE_SIM_HELPER")
        if (override != null) return File(override).takeIf { it.isFile }
        val binary = File(Dockside.host.helperDir ?: return null, EXECUTABLE)
        if (!binary.isFile) return null
        // ZIP extraction may drop the executable bit.
        if (!binary.canExecute()) binary.setExecutable(true)
        return binary
    }
}
