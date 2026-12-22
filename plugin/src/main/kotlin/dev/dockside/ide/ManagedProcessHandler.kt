package dev.dockside.ide

import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import dev.dockside.core.process.ManagedProcess
import java.io.OutputStream

/**
 * A core [ManagedProcess] as an IntelliJ [ProcessHandler], so a console can show it: its output from now on
 * (ANSI colours decoded, as KillableColoredProcessHandler did), its end, and Stop. Call [follow] once the
 * console is attached.
 */
class ManagedProcessHandler(private val process: ManagedProcess) : ProcessHandler(), AnsiEscapeDecoder.ColoredTextAcceptor {
    private val decoder = AnsiEscapeDecoder()

    fun follow() {
        startNotify()
        notifyTextAvailable(process.commandLine + "\n", ProcessOutputTypes.SYSTEM)
        process.addListener(object : ManagedProcess.Listener {
            override fun onOutput(stream: ManagedProcess.Stream, text: String) {
                // The core's own "finished" line comes as SYSTEM output; the console prints its own.
                if (stream == ManagedProcess.Stream.SYSTEM) return
                decoder.escapeText(text, if (stream == ManagedProcess.Stream.STDERR) ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT, this@ManagedProcessHandler)
            }
        })
        // Not the listener's onExit: a process that is ending while the listener is added never calls it. This comes
        // after all of the output, at once when the process has ended already.
        process.exitCode.thenAccept { notifyProcessTerminated(it) }
    }

    override fun coloredTextAvailable(text: String, attributes: Key<*>) = notifyTextAvailable(text, attributes)

    override fun destroyProcessImpl() = process.stop()

    override fun detachProcessImpl() = notifyProcessDetached()

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = null
}
