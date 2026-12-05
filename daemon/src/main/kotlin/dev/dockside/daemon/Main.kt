package dev.dockside.daemon

import dev.dockside.core.DocksideCore

/** Placeholder entry point: the JSON-RPC server comes with daemon-protocol.md. */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--version") {
        println("dockside-daemon core=${DocksideCore.VERSION}")
        return
    }
    System.err.println("dockside-daemon: no protocol yet (core ${DocksideCore.VERSION})")
}
