package dev.dockside.perf

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartupServiceTest {
    @Test
    fun `splits a launch into native start, bundle and first screen`() {
        // performance.now() is 10_000 when Date.now() is 1_000_000: marks are 1 ms each on both clocks.
        val raw = buildJsonObject {
            put("now", 10_000.0); put("date", 1_000_000.0)
            put("startTime", 7_000.0); put("bundleStart", 7_200.0); put("endTime", 7_700.0)
        }
        val run = StartupService.fromTiming(raw, launchedAt = 996_500, device = "iPhone")!!
        assertEquals(500L, run.nativeMs) // React Native started at 997_000
        assertEquals(200L, run.bundleMs)
        assertEquals(500L, run.screenMs)
        assertEquals(1200L, run.totalMs)
        // A launch time that does not fit (clock skew, an older launch): no native part.
        assertNull(StartupService.fromTiming(raw, launchedAt = 999_000, device = "iPhone")!!.nativeMs)
        assertNull(StartupService.fromTiming(buildJsonObject { put("now", JsonPrimitive(1)) }, 0, "x"))
    }

    @Test
    fun `compares a run with the median of the five before it on the same device`() {
        fun run(t: Long, ms: Long, device: String = "iPhone") = StartupService.Run(t, device, 100, ms / 2, ms - ms / 2)
        val earlier = listOf(run(1, 1000), run(2, 900), run(3, 1100), run(4, 5000, "Pixel"))
        assertEquals(1.5, StartupService.comparedWithBefore(run(10, 1500), earlier)!!, 0.001)
        assertNull(StartupService.comparedWithBefore(run(10, 1500, "Pixel 2"), earlier))
    }
}
