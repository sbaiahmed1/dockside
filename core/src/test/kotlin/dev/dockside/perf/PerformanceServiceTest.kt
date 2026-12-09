package dev.dockside.perf

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.InMemoryKeyValueStore
import dev.dockside.core.host.InMemorySecretStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PerformanceServiceTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun `slow commits keep their components and sites, and malformed ones are skipped`() {
        val raw = json(
            """[{"t":1000,"ms":120.4,"components":[{"id":7,"name":"SlowList","ms":118.2,"site":{"stack":"at SlowList"}},{"id":8,"ms":1}]},
               {"ms":30},{"t":2000}]""",
        ) as JsonArray
        val slow = PerformanceService.parseSlow(raw)
        assertEquals(1, slow.size)
        assertEquals(120.4, slow[0].ms, 0.0)
        assertEquals(listOf("SlowList", "Anonymous"), slow[0].components.map { it.name })
        assertEquals("at SlowList", (slow[0].components[0].site!!["stack"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertNull(slow[0].components[1].site)
        assertEquals(emptyList<SlowCommit>(), PerformanceService.parseSlow(null))
    }

    @Test
    fun `a render profile counts each component's renders, times and reasons`() {
        val raw = json(
            """{"started":1000,"commits":[{},{},{}],"components":[
                 {"id":1,"name":"Counter","renders":3,"totalMs":2.5,"maxMs":1.1,"reasons":{"hook 1":2,"mount":1},"site":{"stack":"x"}},
                 {"id":2,"renders":1,"totalMs":0.2,"maxMs":0.2,"reasons":{}}]}""",
        ) as JsonObject
        val profile = PerformanceService.parseProfile(raw, now = 6000)
        assertEquals(5.0, profile.seconds, 0.0)
        assertEquals(3, profile.commits)
        assertEquals(mapOf("hook 1" to 2, "mount" to 1), profile.components[0].reasons)
        assertEquals("Anonymous", profile.components[1].name)
        assertNull(profile.components[1].site)
    }

    @Test
    fun `startup history is kept in the project's store and read back by the next session`() {
        val kv = InMemoryKeyValueStore()
        val first = DocksideContext("startup", null, kv, InMemorySecretStore())
        val service = StartupService.getInstance(first)
        repeat(52) { service.record(StartupService.Run(it.toLong(), "iPhone 17", 100, 200, 300)) }
        first.close()
        // A new daemon: a new context over the same store.
        val second = DocksideContext("startup", null, kv, InMemorySecretStore())
        val runs = StartupService.getInstance(second).runs.value
        assertEquals(50, runs.size)
        assertEquals(2L, runs.first().time)
        assertEquals(600L, runs.last().totalMs)
        second.close()
    }

    @Test
    fun `a point with only the device's samples keeps each in its own series`() {
        val p = PerformanceService.nativePoint(5, NativeSample(cpu = 7.0, memoryMb = 602.0, uiFps = 58.0, jank = 0.1))
        assertEquals(7.0, p.cpu)
        assertEquals(602.0, p.memoryMb)
        assertEquals(58.0, p.uiFps)
        assertEquals(0.1, p.jank)
        assertNull(p.longestFrameMs)
        assertNull(p.jsFps)
    }
}
