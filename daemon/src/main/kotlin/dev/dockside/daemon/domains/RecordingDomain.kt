package dev.dockside.daemon.domains

import dev.dockside.core.host.DocksideContext
import dev.dockside.daemon.events.EventHub
import dev.dockside.daemon.protocol.RecordingFile
import dev.dockside.daemon.protocol.RecordingProtocol
import dev.dockside.daemon.protocol.RecordingStarted
import dev.dockside.daemon.protocol.RecordingState
import dev.dockside.daemon.rpc.RpcConnection
import dev.dockside.recording.RecordingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * Screenshots, recordings and the instant replay (docs/vscode/understand/recording.md), over core [RecordingService].
 * Failures are answered as `error` text, like the other domains. The image goes to the clipboard here, with
 * `osascript`, because VS Code's clipboard holds text only.
 */
class RecordingDomain(private val context: () -> DocksideContext) : Domain {
    private fun service() = RecordingService.getInstance(context())

    override fun register(connection: RpcConnection) {
        connection.handle(RecordingProtocol.screenshot) { p ->
            saved {
                val file = service().screenshot()
                val size = withContext(Dispatchers.IO) { ImageIO.read(file) }
                RecordingFile(file.path, size?.width, size?.height, copied = p.copy && copyImage(file))
            }
        }
        connection.handle(RecordingProtocol.start) {
            runCatching { service().startRecording() }
                .fold({ RecordingStarted(true) }, { RecordingStarted(false, it.message ?: "Could not record.") })
        }
        connection.handle(RecordingProtocol.stop) { saved { RecordingFile(service().stopRecording().path) } }
        connection.handle(RecordingProtocol.saveReplay) { saved { RecordingFile(service().saveReplay().path) } }
        connection.handle(RecordingProtocol.getState) { RecordingState(service().recording.value) }
    }

    override fun start(ctx: DocksideContext, events: EventHub) {
        // The instant replay fills from the start, whether or not anything asks for it.
        RecordingService.getInstance(ctx).recording.onEach { events.send(RecordingProtocol.state, RecordingState(it)) }.launchIn(ctx.scope)
    }

    private suspend fun saved(block: suspend () -> RecordingFile): RecordingFile =
        try {
            block()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            RecordingFile(error = e.message ?: "Could not save.")
        }

    companion object {
        /** Puts a PNG on the macOS clipboard as an image; false elsewhere or when it fails. */
        suspend fun copyImage(file: File): Boolean = withContext(Dispatchers.IO) {
            if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return@withContext false
            runCatching {
                val process = ProcessBuilder("osascript", "-e", clipboardScript(file)).redirectErrorStream(true).start()
                process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
            }.getOrDefault(false)
        }

        /** The AppleScript that reads [file] as PNG data onto the clipboard. */
        fun clipboardScript(file: File): String {
            val quoted = file.path.replace("\\", "\\\\").replace("\"", "\\\"")
            return "set the clipboard to (read (POSIX file \"$quoted\") as «class PNGf»)"
        }
    }
}
