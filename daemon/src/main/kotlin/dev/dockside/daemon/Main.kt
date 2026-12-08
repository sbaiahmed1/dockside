package dev.dockside.daemon

import dev.dockside.core.DocksideCore
import dev.dockside.daemon.rpc.MessageReader
import dev.dockside.daemon.rpc.MessageWriter
import dev.dockside.daemon.rpc.RpcConnection
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.system.exitProcess

private const val USAGE = """Usage: dockside-daemon --stdio [--root <app folder>] [--sim-helper <path>] [--data-dir <dir>] [--log-dir <dir>]
       dockside-daemon a11y <project> [options]   (the accessibility audit for CI; a11y --help for its options)
       dockside-daemon --version"""

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--version") {
        println("dockside-daemon ${Daemon.VERSION} (core ${DocksideCore.VERSION})")
        return
    }
    if (args.firstOrNull() == "a11y") {
        val rest = args.drop(1)
        if (rest.any { it == "--help" || it == "-h" }) {
            println(AuditCommand.USAGE)
            return
        }
        exitProcess(AuditCommand.run(rest))
    }
    val options = try {
        DaemonOptions.parse(args.toList())
    } catch (e: IllegalArgumentException) {
        System.err.println("${e.message}\n$USAGE")
        exitProcess(64)
    }
    if (!options.stdio) {
        System.err.println(USAGE)
        exitProcess(64)
    }
    DaemonHost.configure(options)
    // stdout carries the protocol only: whatever else prints to System.out goes to stderr.
    val protocolOut = FileOutputStream(FileDescriptor.out)
    System.setOut(System.err)
    serve(System.`in`, protocolOut, options) { exitProcess(it) }
}

/**
 * Serves the protocol on [input] and [output] until `daemon.shutdown`, a protocol mismatch, or the end of
 * [input] (the extension host went away); [exit] ends the process.
 */
fun serve(input: InputStream, output: OutputStream, options: DaemonOptions, exit: (Int) -> Unit) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("Dockside daemon"))
    val connection = RpcConnection(MessageReader(BufferedInputStream(input)), MessageWriter(BufferedOutputStream(output)), scope)
    val daemon = Daemon(connection, options, scope) { code ->
        scope.cancel()
        exit(code)
    }
    connection.run()
    daemon.stop(0)
}
