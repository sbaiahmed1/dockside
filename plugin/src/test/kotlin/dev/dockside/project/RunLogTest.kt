package dev.dockside.project

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

class RunLogTest : BasePlatformTestCase() {
    fun testABuildIsWrittenToItsLogAndThePreviousOneKept() {
        val file = RunLog.fileFor(project, "build")
        val previous = File(file.parentFile, file.nameWithoutExtension + ".1.log")
        file.delete(); previous.delete()

        RunLog.start(project, "build", "expo prebuild").apply { append("prebuild output\n"); close(0) }
        RunLog.next(project, "build", "expo run:ios").apply { append("error: no such module\n"); close(65) }
        val first = file.readText()
        assertTrue(first, first.contains("$ expo prebuild") && first.contains("prebuild output"))
        assertTrue(first, first.contains("$ expo run:ios") && first.contains("error: no such module") && first.contains("exit code 65"))

        RunLog.start(project, "build", "expo run:android").apply { append("BUILD SUCCESSFUL\n"); close(0) }
        assertEquals(first, previous.readText())
        assertTrue(file.readText().contains("BUILD SUCCESSFUL"))
        assertFalse(file.readText().contains("no such module"))
        file.delete(); previous.delete()
    }
}
