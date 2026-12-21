package dev.dockside.core.process

import dev.dockside.core.process.ManagedProcess.Stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ManagedProcessTest {
    private class Recorder : ManagedProcess.Listener {
        val out = StringBuffer()
        val err = StringBuffer()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        override fun onOutput(stream: Stream, text: String) {
            when (stream) {
                Stream.STDOUT -> out.append(text)
                Stream.STDERR -> err.append(text)
                Stream.SYSTEM -> {}
            }
            events += "output"
        }
        override fun onExit(exitCode: Int) {
            events += "exit $exitCode"
        }
    }

    private fun sh(script: String, soft: Boolean = false) = ManagedProcess(listOf("sh", "-c", script), stopSoftly = soft)

    private fun waitForText(recorder: Recorder, text: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (text !in recorder.out && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("no \"$text\" in: ${recorder.out}", text in recorder.out)
    }

    @Test
    fun aLateFollowerGetsEveryPieceOnceBetweenTheTailAndItsListener() {
        val early = Recorder()
        val process = sh("i=1; while [ \$i -le 3000 ]; do echo \$i; i=\$((i+1)); done").apply { addListener(early) }.start()
        waitForText(early, "500\n")
        val late = Recorder()
        val missed = process.follow(late)
        assertEquals(0, process.waitFor(10_000))
        assertEquals((1..3000).joinToString("") { "$it\n" }, missed + late.out.toString())
    }

    @Test
    fun outputOfAStreamArrivesInOrder() {
        val recorder = Recorder()
        val process = sh("i=1; while [ \$i -le 2000 ]; do echo \$i; i=\$((i+1)); done").apply { addListener(recorder) }.start()
        assertEquals(0, process.waitFor(10_000))
        assertEquals((1..2000).joinToString("") { "$it\n" }, recorder.out.toString())
    }

    @Test
    fun aPrefaceComesFirstAndALateConsoleGetsItToo() {
        val recorder = Recorder()
        val process = sh("echo built").apply { addListener(recorder); preface = "Warning: no scenes" }.start()
        assertEquals(0, process.waitFor(10_000))
        assertEquals("Warning: no scenes\n\nbuilt\n", process.follow(Recorder()))
        // Not in stdout, where a custom build's last line is its app path.
        assertEquals("built\n", recorder.out.toString())
    }

    @Test
    fun stdoutAndStderrAreSeparate() {
        val recorder = Recorder()
        sh("echo out; echo err >&2").apply { addListener(recorder) }.start().waitFor(10_000)
        assertEquals("out\n", recorder.out.toString())
        assertEquals("err\n", recorder.err.toString())
    }

    @Test
    fun theExitCodeComesAfterTheLastOutput() {
        val recorder = Recorder()
        val process = sh("echo a; echo b >&2; exit 3").apply { addListener(recorder) }.start()
        assertEquals(3, process.waitFor(10_000))
        assertEquals("exit 3", recorder.events.last())
        assertFalse(process.isRunning)
    }

    @Test
    fun aSoftStopSendsSigint() {
        val recorder = Recorder()
        val process = sh("trap 'echo got-int; exit 7' INT; echo ready; while :; do sleep 0.1; done", soft = true)
            .apply { addListener(recorder) }.start()
        waitForText(recorder, "ready")
        process.stop()
        assertEquals(7, process.waitFor(10_000))
        assertTrue(recorder.out.contains("got-int"))
    }

    @Test
    fun killEndsTheWholeTree() {
        val recorder = Recorder()
        val process = sh("sleep 600 & echo child=\$!; wait").apply { addListener(recorder) }.start()
        waitForText(recorder, "child=")
        val child = Regex("child=(\\d+)").find(recorder.out)!!.groupValues[1].toLong()
        assertTrue(ProcessHandle.of(child).map { it.isAlive }.orElse(false))
        process.kill()
        assertNotNull(process.waitFor(10_000))
        val deadline = System.currentTimeMillis() + 5_000
        while (ProcessHandle.of(child).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse("child $child still alive", ProcessHandle.of(child).map { it.isAlive }.orElse(false))
    }

    @Test
    fun aHardStopKillsWhenNotSoft() {
        val process = sh("sleep 600").start()
        process.stop()
        assertNotNull(process.waitFor(10_000))
    }

    @Test
    fun theTailKeepsTheEnd() {
        val process = ManagedProcess(listOf("sh", "-c", "i=0; while [ \$i -lt 500 ]; do echo line\$i; i=\$((i+1)); done"), tailLimit = 100).start()
        process.waitFor(10_000)
        val tail = process.tail()
        assertEquals(100, tail.length)
        assertTrue(tail.endsWith("line499\n"))
    }

    @Test
    fun listenersAddedBeforeStartSeeTheCommandLine() {
        val system = StringBuffer()
        val latch = CountDownLatch(1)
        ManagedProcess(listOf("sh", "-c", "exit 0")).apply {
            addListener(object : ManagedProcess.Listener {
                override fun onOutput(stream: Stream, text: String) { if (stream == Stream.SYSTEM) system.append(text) }
                override fun onExit(exitCode: Int) = latch.countDown()
            })
        }.start()
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertTrue(system.startsWith("sh -c \"exit 0\""))
        assertTrue(system.contains("Process finished with exit code 0"))
    }

    @Test(expected = java.io.IOException::class)
    fun aMissingExecutableThrowsOnStart() {
        ManagedProcess(listOf("/nonexistent/dockside-test-binary")).start()
    }
}
