package dev.dockside.device.ios

import dev.dockside.device.DeviceDescriptor
import dev.dockside.device.DevicePlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** With a script in place of the simulator helper. */
class SimHelperSessionTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stop() = scope.cancel()

    private fun session(onHinge: String, panel: String = """event '{"event":"panel","screen":1,"inner":false}'""") = SimHelperSession(
        DeviceDescriptor("udid", "Phone", DevicePlatform.IOS, "27.0", true), scope,
        temp.newFile("helper").apply {
            writeText("""
                #!/bin/sh
                event() { printf "\\002\\000\\000\\000\\${'$'}(printf %03o ${'$'}{#1})%s" "${'$'}1"; }
                event '{"event":"foldable"}'
                $panel
                event '{"event":"input","ready":true}'
                while read -r line; do case "${'$'}line" in *hinge*)
                  id=${'$'}(echo "${'$'}line" | sed 's/.*"id":\([0-9]*\).*/\1/')
                  $onHinge
                ;; esac; done
            """.trimIndent())
            setExecutable(true)
        },
    )

    private fun foldError(session: SimHelperSession, during: suspend () -> Unit = {}): String? = runBlocking {
        session.start()
        withTimeout(5_000) {
            while (!session.foldable) delay(10)
            val fold = async { runCatching { session.fold(180) }.exceptionOrNull()?.message }
            during()
            fold.await()
        }
    }

    @Test
    fun `takes only the answer to its own fold`() {
        assertEquals(null, foldError(session("""event '{"event":"hinge","id":0,"problem":"late"}'; event "{\"event\":\"hinge\",\"id\":${'$'}id}"""")))
    }

    @Test
    fun `folds a phone although it is not known which screen it shows`() {
        assertEquals(null, foldError(session("""event "{\"event\":\"hinge\",\"id\":${'$'}id}"""", panel = "")))
    }

    @Test
    fun `tells why the phone did not fold`() {
        assertEquals("stuck", foldError(session("""event "{\"event\":\"hinge\",\"id\":${'$'}id,\"problem\":\"stuck\"}"""")))
    }

    @Test
    fun `gives up a fold when the helper stops`() {
        assertEquals("The connection to Phone broke.", foldError(session("exit 1")))
    }

    @Test
    fun `gives up a fold when the session closes`() {
        val session = session(":")
        assertEquals("The connection to Phone broke.", foldError(session) { delay(500); session.close() })
    }
}
