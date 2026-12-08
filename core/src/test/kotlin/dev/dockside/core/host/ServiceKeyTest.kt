package dev.dockside.core.host

import kotlinx.coroutines.isActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServiceKeyTest {
    private val closed = ArrayList<String>()

    private inner class Leaf(val ctx: DocksideContext) : AutoCloseable {
        override fun close() { closed += "leaf" }
    }

    private inner class Top(ctx: DocksideContext) : AutoCloseable {
        val leaf = leafKey.getInstance(ctx)
        override fun close() { closed += "top" }
    }

    private val leafKey = object : ServiceKey<Leaf>({ Leaf(it) }) {}
    private val topKey = object : ServiceKey<Top>({ Top(it) }) {}

    private fun context(name: String = "app") = DocksideContext(name, null, InMemoryKeyValueStore(), InMemorySecretStore())

    @Test
    fun aServiceIsMadeOncePerProject() {
        val a = context("a")
        val b = context("b")
        assertSame(topKey.getInstance(a), topKey.getInstance(a))
        assertSame(leafKey.getInstance(a), topKey.getInstance(a).leaf)
        assertNotSame(leafKey.getInstance(a), leafKey.getInstance(b))
    }

    @Test
    fun closingClosesServicesNewestFirstThenTheScope() {
        val ctx = context()
        topKey.getInstance(ctx)
        var after = false
        ctx.onClose { after = closed == listOf("top", "leaf") }
        ctx.close()
        assertEquals(listOf("top", "leaf"), closed)
        assertTrue("close actions run after the services", after)
        assertFalse(ctx.scope.isActive)
        assertTrue(runCatching { leafKey.getInstance(context().also { it.close() }) }.isFailure)
    }

    private inner class Loop(ctx: DocksideContext) { init { loopKey.getInstance(ctx) } }
    private val loopKey: ServiceKey<Loop> = object : ServiceKey<Loop>({ Loop(it) }) {}

    @Test
    fun aCycleIsReportedNotOverflowed() {
        try {
            loopKey.getInstance(context())
            fail("a cycle must fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("cycle"))
        }
    }
}
