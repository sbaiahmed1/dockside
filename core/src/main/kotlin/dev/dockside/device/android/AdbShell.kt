package dev.dockside.device.android

import dev.dockside.device.EditKey
import dev.dockside.core.host.docksideLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * One `adb shell` kept open: commands are written to it, so each one does not pay for a new adb
 * process and connection (input on a busy phone answered late). Commands run one at a time, in order.
 */
class AdbShell(private val adb: Adb) : AutoCloseable {
    private val mutex = Mutex()
    private var process: Process? = null
    private var output: BufferedReader? = null
    private var counter = 0L

    /** Runs [command] (a shell command line) and waits until it finished, at most [timeoutSeconds]. Fails when the command does. */
    suspend fun run(command: String, timeoutSeconds: Long = 15) = mutex.withLock {
        withContext(Dispatchers.IO) {
            for (attempt in 1..2) {
                try {
                    runOnce(command, timeoutSeconds)
                    return@withContext
                } catch (e: IOException) {
                    stop()
                    if (attempt == 2) throw e
                }
            }
        }
    }

    private fun runOnce(command: String, timeoutSeconds: Long) {
        val p = process?.takeIf { it.isAlive } ?: start()
        val marker = "__dockside_done_${++counter}__"
        // A command that never ends (a phone gone unresponsive) must not block input forever.
        var done = false
        CompletableFuture.delayedExecutor(timeoutSeconds, TimeUnit.SECONDS).execute { if (!done && p.isAlive) p.destroyForcibly() }
        try {
            p.outputStream.write("$command; echo $marker \$?\n".toByteArray())
            p.outputStream.flush()
            val reader = output ?: throw IOException("no shell output")
            while (true) {
                val line = reader.readLine() ?: throw IOException("the shell ended")
                val status = line.trim().takeIf { it.startsWith("$marker ") }?.removePrefix("$marker ")?.toIntOrNull()
                if (status != null) {
                    // No IOException: the shell is fine, and trying again could do half of it twice.
                    if (status != 0) throw IllegalStateException("the device refused it (exit code $status)")
                    return
                }
                if (line.isNotBlank()) docksideLog().info("adb shell: $line")
            }
        } finally {
            done = true
        }
    }

    private fun start(): Process {
        // -T: no terminal; the shell reads command lines from stdin.
        val started = ProcessBuilder(adb.command("shell", "-T"))
            .also { it.environment().putAll(Adb.ENV) }
            .redirectErrorStream(true)
            .start()
        process = started
        output = started.inputStream.bufferedReader()
        return started
    }

    private fun stop() {
        process?.let { p -> runCatching { p.outputStream.close() }; p.destroyForcibly() }
        process = null
        output = null
    }

    override fun close() = stop()

    companion object {
        /** [text] as one single-quoted shell word. */
        fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
    }
}

/**
 * A shell command line that empties the focused text field: Ctrl+A and Delete. Android 11 and older cannot press two
 * keys at once, and its End key goes to the end of the line only, so there it deletes up to [CLEARED_AT_MOST] characters
 * after the cursor, then as many before it.
 */
internal val CLEAR_FIELD = "if [ \$(getprop ro.build.version.sdk) -ge 31 ]; then input keycombination KEYCODE_CTRL_LEFT KEYCODE_A && input keyevent KEYCODE_DEL; " +
    "else input keyevent" + " 112".repeat(CLEARED_AT_MOST) + " 67".repeat(CLEARED_AT_MOST) + "; fi"

private const val CLEARED_AT_MOST = 300

/** How many characters [CLEAR_FIELD] deletes at most on each side of the cursor, null for all. */
internal suspend fun clearedAtMost(adb: Adb): Int? = CLEARED_AT_MOST.takeIf { (adb.sdkLevel() ?: 0) < 31 }

/** The shell command of a clipboard shortcut. Throws for Select All on Android 11 and older, which cannot press two keys at once. */
internal suspend fun editCommand(adb: Adb, key: EditKey): String = when (key) {
    EditKey.COPY -> "input keyevent KEYCODE_COPY"
    EditKey.CUT -> "input keyevent KEYCODE_CUT"
    EditKey.PASTE -> "input keyevent KEYCODE_PASTE"
    EditKey.SELECT_ALL ->
        if ((adb.sdkLevel() ?: 0) >= 31) "input keycombination KEYCODE_CTRL_LEFT KEYCODE_A"
        else throw UnsupportedOperationException("Android 11 and older cannot select all from here.")
}
