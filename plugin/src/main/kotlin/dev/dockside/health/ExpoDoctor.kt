package dev.dockside.health

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.DocksideContext
import dev.dockside.project.AppRunner
import dev.dockside.project.NodeCommands
import dev.dockside.project.RnProjectDetector
import dev.dockside.util.Cli
import kotlin.time.Duration.Companion.minutes

/** Expo's own project checks (`npx expo-doctor`), run from the IDE. */
object ExpoDoctor {
    data class Report(val exitCode: Int, val output: String) {
        val passed: Boolean get() = exitCode == 0
        /** "20/20 checks passed" or "2 checks failed", from the output. */
        val summary: String get() = Regex("""\d+/\d+ checks passed[^\n]*|\d+ checks? failed[^\n]*""").find(output)?.value ?: if (passed) "No issues found" else "Issues found"
    }

    /** Runs expo-doctor in the app's folder (it downloads expo-doctor the first time). */
    suspend fun run(ctx: DocksideContext): Report? {
        val app = AppRunner.getInstance(ctx).app ?: RnProjectDetector.detect(ctx) ?: return null
        if (app.expoVersion == null) return null
        val line = NodeCommands(ctx, app).shell("npx --yes expo-doctor", mapOf("EXPO_NO_TELEMETRY" to "1", "CI" to "1"))
        // From the login shell's environment, as IntelliJ's process handlers start commands.
        val output = Cli.run(line.getCommandLineList(null), 5.minutes, line.workDirectory, Dockside.host.shellEnvironment() + line.environment)
        return Report(output.exitCode, (output.stdout + output.stderr).replace(Regex("\u001B\\[[0-9;]*m"), "").trim())
    }
}
