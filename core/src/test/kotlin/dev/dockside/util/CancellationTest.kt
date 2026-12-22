package dev.dockside.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** A cancelled coroutine blocked on a process ends at once, as the IDE waits for it before unloading the plugin. */
class CancellationTest {
    @Test
    fun testCancellingAReadKillsTheProcess() = runBlocking {
        val process = ProcessBuilder("/bin/sleep", "30").start()
        val job = launch(Dispatchers.IO) {
            stopOnCancel({ process.destroyForcibly() }) { process.inputStream.read() }
        }
        delay(300)
        val started = System.nanoTime()
        withTimeout(5.seconds) { job.cancelAndJoin() }
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 3_000_000_000L)
        // The read ends when the process lets go of its output, a moment before the process itself is gone.
        assertTrue("still running", process.waitFor(10, TimeUnit.SECONDS))
    }

    @Test
    fun testAReadThatEndsDoesNotStopAnything() = runBlocking {
        var stopped = false
        val value = stopOnCancel({ stopped = true }) { 42 }
        assertEquals(42, value)
        assertFalse(stopped)
    }

    @Test
    fun testCancellingACommandKillsIt() = runBlocking {
        val job = launch { Cli.run(listOf("/bin/sleep", "30"), timeout = 60.seconds) }
        delay(300)
        val started = System.nanoTime()
        withTimeout(5.seconds) { job.cancelAndJoin() }
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 3_000_000_000L)
    }
}
