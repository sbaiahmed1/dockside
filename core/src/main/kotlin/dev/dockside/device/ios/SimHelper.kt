package dev.dockside.device.ios

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.docksideLog
import dev.dockside.util.Cli
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException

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

    /**
     * Has the apps of simulator [udid] that start from now on read keys with the layout of the Mac's language, which the
     * helper then types with. An app keeps the layout it started with, so without this it depended on what else had set
     * one, and on the Mac's layout then: "Ada" could come out "Qdq". Typing works as before when it fails.
     */
    suspend fun setKeyboard(udid: String) {
        val helper = locate() ?: return
        try {
            val result = Cli.run(listOf(helper.path, "--udid", udid, "--keyboard"), timeout = 5.seconds)
            if (!result.ok) docksideLog().info("The keyboard language of $udid was not set: ${result.stderr.trim()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            docksideLog().info("The keyboard language of $udid was not set", e)
        }
    }
}
