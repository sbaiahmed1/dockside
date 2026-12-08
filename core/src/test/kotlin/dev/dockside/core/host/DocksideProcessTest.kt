package dev.dockside.core.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DocksideProcessTest {
    private class Shared(val made: Int)

    @Test
    fun aSingletonIsMadeOnceEvenWhenAskedForAtOnce() {
        val made = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val results = (1..8).map { pool.submit<Shared> { start.await(); DocksideProcess.single { Shared(made.incrementAndGet()) } } }
        start.countDown()
        val shared = results.map { it.get() }
        pool.shutdown()
        assertEquals(1, made.get())
        shared.forEach { assertSame(shared[0], it) }
    }
}
