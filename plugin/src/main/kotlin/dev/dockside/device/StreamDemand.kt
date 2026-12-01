package dev.dockside.device

import com.intellij.openapi.Disposable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * How fast device frames are worth decoding. While a Dockside window shows a device, every frame
 * is; when none does (the window hidden or never opened), a couple a second are enough to keep
 * the latest frame recent for what reads it then (audits, previews, screenshots, AI tools), at a
 * thirtieth of the cost. What needs every frame even then (watching for motion, a recording)
 * asks for it with [fullRate].
 */
object StreamDemand {
    /** Shown or not, per Dockside window (by project location, so no project is kept alive here). */
    private val shown = ConcurrentHashMap<String, Boolean>()
    private val holders = AtomicInteger()

    /** Frames a second while nothing shows them. */
    const val IDLE_FPS = 2

    fun setShown(window: String, visible: Boolean) {
        shown[window] = visible
    }

    fun forget(window: String) {
        shown.remove(window)
    }

    /** Every frame until the returned handle is disposed. */
    fun fullRate(): Disposable {
        holders.incrementAndGet()
        var released = false
        return Disposable {
            synchronized(this) {
                if (!released) {
                    released = true
                    holders.decrementAndGet()
                }
            }
        }
    }

    /** Whether frames are decoded at full rate now. */
    val full: Boolean get() = holders.get() > 0 || shown.values.any { it }

    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "Dockside frame gate").apply { isDaemon = true }
    }

    /**
     * Decides, per stream, when a frame is decoded. A frame that comes too soon is kept and decoded
     * once its turn comes, unless a newer one replaced it: a screen that stops changing sends no
     * more frames, and the last one must not be lost. Decoding runs under the gate's lock, on the
     * stream's thread or the gate's timer, so a stream's decoder is never used by two at once.
     */
    class Gate {
        private val lock = Any()
        private var last = 0L
        private var pending: (() -> Unit)? = null
        private var scheduled = false

        /** Runs [now] when a frame is due; else keeps what [later] returns (a copy of the frame) to run when it is. */
        fun offer(now: () -> Unit, later: () -> (() -> Unit)) {
            synchronized(lock) {
                val t = System.nanoTime()
                val wait = 1_000_000_000L / IDLE_FPS - (t - last)
                if (full || wait <= 0) {
                    last = t
                    pending = null
                    runCatching(now)
                    return
                }
                pending = later()
                if (!scheduled) {
                    scheduled = true
                    timer.schedule(::flush, wait, java.util.concurrent.TimeUnit.NANOSECONDS)
                }
            }
        }

        private fun flush() {
            synchronized(lock) {
                scheduled = false
                val frame = pending ?: return
                pending = null
                last = System.nanoTime()
                runCatching(frame)
            }
        }
    }
}
