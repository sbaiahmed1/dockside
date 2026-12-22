package dev.dockside.ide

import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.core.process.ManagedProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ManagedProcessHandlerTest : BasePlatformTestCase() {
    fun testAConsoleSeesTheOutputDecodedAndTheExitCode() {
        val process = ManagedProcess(listOf("/bin/sh", "-c", "sleep 0.3; printf '\\033[31mred\\033[0m\\n'; echo oops >&2; exit 3"))
        val handler = ManagedProcessHandler(process)
        val stdout = StringBuffer()
        val stderr = StringBuffer()
        val system = StringBuffer()
        var exit = -1
        val ended = CountDownLatch(1)
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                when {
                    outputType == ProcessOutputTypes.STDERR -> stderr.append(event.text)
                    outputType == ProcessOutputTypes.SYSTEM -> system.append(event.text)
                    else -> stdout.append(event.text) // a colour key for the red part
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                exit = event.exitCode
                ended.countDown()
            }
        })
        process.start()
        handler.follow()
        assertTrue("the process ended", ended.await(10, TimeUnit.SECONDS))
        assertEquals("red\n", stdout.toString())
        assertEquals("oops\n", stderr.toString())
        assertTrue(system.toString(), system.startsWith("/bin/sh -c"))
        assertEquals(3, exit)
        assertTrue(handler.isProcessTerminated)
    }

    fun testAConsoleAttachedWhileTheProcessEndsSeesItEnd() {
        val process = ManagedProcess(listOf("/bin/sh", "-c", "exit 4"))
        val handler = ManagedProcessHandler(process)
        process.addListener(object : ManagedProcess.Listener {
            // Attached now, it is too late for its listeners, and the process does not count as ended yet.
            override fun onExit(exitCode: Int) = handler.follow()
        })
        process.start()
        assertEquals(4, process.waitFor(10_000))
        assertTrue("the console sees the end", handler.waitFor(10_000))
        assertEquals(4, handler.exitCode)
    }

    fun testStopEndsTheProcess() {
        val process = ManagedProcess(listOf("/bin/sh", "-c", "sleep 30"))
        val handler = ManagedProcessHandler(process)
        process.start()
        handler.follow()
        handler.destroyProcess()
        assertNotNull("stopped", process.waitFor(10_000))
        assertTrue(handler.waitFor(10_000))
    }
}
