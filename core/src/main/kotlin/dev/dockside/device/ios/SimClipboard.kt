package dev.dockside.device.ios

import dev.dockside.core.host.Dockside
import dev.dockside.core.host.docksideLog
import dev.dockside.util.Cli
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Duration.Companion.seconds

/**
 * Writes a simulator's clipboard with a small program that runs in it (`sim-clipboard/`). `simctl pbcopy` of Xcode 27.3
 * answers that it worked and copies nothing, so it is only asked when the program did not do it. Both are checked.
 */
object SimClipboard {
    private const val RESOURCE = "/ios/dockside-sim-clipboard"

    /** Throws when the clipboard did not take [text]. */
    suspend fun write(udid: String, text: String) {
        val program = program()
        if (program != null) {
            val result = Cli.run(listOf("xcrun", "simctl", "spawn", udid, program.path), stdin = text.toByteArray(), timeout = 20.seconds)
            if (result.ok && holds(udid, text)) return
            docksideLog().info("The clipboard program ended with ${result.exitCode} on $udid and did not copy: ${result.stderr.trim().take(500)}")
        }
        Cli.run(listOf("xcrun", "simctl", "pbcopy", udid), stdin = text.toByteArray()).orThrow(listOf("simctl", "pbcopy"))
        if (!holds(udid, text)) throw IllegalStateException("The simulator did not take the text on its clipboard.")
    }

    private suspend fun holds(udid: String, text: String) = Cli.run("xcrun", "simctl", "pbpaste", udid).let { it.ok && it.stdout == text }

    /** The program as a file, which `simctl` needs; null when it cannot be written. */
    internal fun program(folder: File = File(Dockside.host.systemDir, "sim-clipboard")): File? {
        val bytes = SimClipboard::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes() } ?: return null
        val file = File(folder, "dockside-sim-clipboard-${bytes.contentHashCode().toUInt()}")
        if (file.length() == bytes.size.toLong() && file.canExecute()) return file
        return try {
            Files.createDirectories(folder.toPath())
            // Another Dockside may be starting it.
            val fresh = Files.createTempFile(folder.toPath(), "new", null)
            Files.write(fresh, bytes)
            fresh.toFile().setExecutable(true)
            Files.move(fresh, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            file
        } catch (e: IOException) {
            docksideLog().info("The clipboard program could not be written to $folder", e)
            null
        }
    }
}
