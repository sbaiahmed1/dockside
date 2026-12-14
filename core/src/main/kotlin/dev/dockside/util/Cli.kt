package dev.dockside.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Runs short-lived command-line tools (simctl, adb, xcodebuild queries) off the EDT. */
object Cli {
    class Result(val exitCode: Int, val stdoutBytes: ByteArray, val stderr: String) {
        val ok: Boolean get() = exitCode == 0
        val stdout: String get() = stdoutBytes.toString(Charsets.UTF_8)

        fun orThrow(command: List<String>): Result {
            if (!ok) throw CliException(command, this)
            return this
        }
    }

    class CliException(val command: List<String>, val result: Result) :
        RuntimeException("`${command.joinToString(" ")}` exited with ${result.exitCode}: ${result.stderr.trim().take(2000)}")

    suspend fun run(
        command: List<String>,
        timeout: Duration = 60.seconds,
        workDir: File? = null,
        env: Map<String, String> = emptyMap(),
        stdin: ByteArray? = null,
    ): Result = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(command)
        if (workDir != null) builder.directory(workDir)
        builder.environment().putAll(env)
        val process = builder.start()
        try {
            coroutineScope {
                if (stdin != null) {
                    process.outputStream.use { it.write(stdin) }
                } else {
                    process.outputStream.close()
                }
                val out = async(Dispatchers.IO) { process.inputStream.readAllBytes() }
                val err = async(Dispatchers.IO) { process.errorStream.readAllBytes() }
                // Cancelled: kill it now, as the readers above (waited for when this scope ends) only end with it.
                val exit = try {
                    withTimeoutOrNull(timeout) {
                        runInterruptible { process.waitFor() }
                    }
                } catch (e: CancellationException) {
                    process.destroyForcibly()
                    throw e
                }
                if (exit == null) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                    Result(-1, out.await(), "timed out after $timeout\n" + err.await().toString(Charsets.UTF_8))
                } else {
                    Result(exit, out.await(), err.await().toString(Charsets.UTF_8))
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    suspend fun run(vararg command: String, timeout: Duration = 60.seconds): Result =
        run(command.toList(), timeout)

    suspend fun runOrThrow(vararg command: String, timeout: Duration = 60.seconds): Result =
        run(command.toList(), timeout).orThrow(command.toList())
}
