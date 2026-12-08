package dev.dockside.project

import dev.dockside.core.testContext
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunLogTest {
    private val ctx = testContext("RunLogTest")

    @After
    fun closeContext() = ctx.close()

    @Test

    fun testABuildIsWrittenToItsLogAndThePreviousOneKept() {
        val file = RunLog.fileFor(ctx, "build")
        val previous = File(file.parentFile, file.nameWithoutExtension + ".1.log")
        file.delete(); previous.delete()

        RunLog.start(ctx, "build", "expo prebuild").apply { append("prebuild output\n"); close(0) }
        RunLog.next(ctx, "build", "expo run:ios").apply { append("error: no such module\n"); close(65) }
        val first = file.readText()
        assertTrue(first, first.contains("$ expo prebuild") && first.contains("prebuild output"))
        assertTrue(first, first.contains("$ expo run:ios") && first.contains("error: no such module") && first.contains("exit code 65"))

        RunLog.start(ctx, "build", "expo run:android").apply { append("BUILD SUCCESSFUL\n"); close(0) }
        assertEquals(first, previous.readText())
        assertTrue(file.readText().contains("BUILD SUCCESSFUL"))
        assertFalse(file.readText().contains("no such module"))
        file.delete(); previous.delete()
    }
}
