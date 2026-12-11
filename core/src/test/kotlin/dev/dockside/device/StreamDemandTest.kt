package dev.dockside.device

import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamDemandTest {
    @Test
    fun `with no window showing, a burst decodes its first frame now and its last when due`() {
        val decoded = CopyOnWriteArrayList<Int>()
        val gate = StreamDemand.Gate()
        // One burst, well within a frame interval of the idle rate whatever the machine's speed.
        for (i in 1..10) gate.offer(now = { decoded += i }, later = { { decoded += i } })
        assertEquals(listOf(1), decoded.toList())
        // The last frame is not lost: decoded when its turn comes (a screen that stopped changing). Waited for
        // rather than slept on, so a slow machine (a CI runner) only makes it later.
        val deadline = System.nanoTime() + 3_000_000_000L
        while (decoded.size < 2 && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(listOf(1, 10), decoded.toList())
    }

    @Test
    fun `what needs every frame gets every frame`() {
        val decoded = CopyOnWriteArrayList<Int>()
        val gate = StreamDemand.Gate()
        val demand = StreamDemand.fullRate()
        try {
            for (i in 1..5) gate.offer(now = { decoded += i }, later = { { decoded += -i } })
        } finally {
            demand.close()
            demand.close() // twice is harmless
        }
        assertEquals(listOf(1, 2, 3, 4, 5), decoded.toList())
        StreamDemand.setShown("window", true)
        try {
            gate.offer(now = { decoded += 6 }, later = { { decoded += -6 } })
        } finally {
            StreamDemand.forget("window")
        }
        assertEquals(6, decoded.last())
    }
}
