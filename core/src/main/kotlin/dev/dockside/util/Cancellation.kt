package dev.dockside.util

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs [block], which blocks on something cancellation cannot reach (reading a process's output), and calls
 * [stop] if the coroutine is cancelled meanwhile, so the block ends. [stop] must make the block return or throw,
 * such as by killing the process it reads from.
 *
 * Without it a cancelled scope waits for the block. The IDE cancels a plugin's coroutines before it disposes the
 * plugin's services (where processes are killed), so a coroutine blocked on a helper's output kept a plugin
 * unload waiting until the helper ended on its own: never for the simulator helper.
 */
suspend fun <T> stopOnCancel(stop: () -> Unit, block: () -> T): T = coroutineScope {
    val done = AtomicBoolean()
    val watcher = launch {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) stop()
        }
    }
    try {
        block()
    } finally {
        done.set(true)
        watcher.cancel()
    }
}
