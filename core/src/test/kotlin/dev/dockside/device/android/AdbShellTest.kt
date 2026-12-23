package dev.dockside.device.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class AdbShellTest {
    @Test
    fun `a command the device refuses fails, once, and the shell goes on`() = runBlocking {
        val root = Files.createTempDirectory("sdk").toFile()
        val sdk = AndroidSdk(root)
        // This Mac's shell in place of the device's.
        sdk.adb.apply { parentFile.mkdirs(); writeText("#!/bin/sh\nexec /bin/sh\n"); setExecutable(true) }
        val log = File(root, "log")
        AdbShell(Adb(sdk, "serial")).use { shell ->
            shell.run("echo a >> $log")
            try {
                shell.run("echo b >> $log; false")
                fail("expected an error")
            } catch (e: IllegalStateException) {
                assertEquals("the device refused it (exit code 1)", e.message)
            }
            shell.run("echo c >> $log")
        }
        assertEquals(listOf("a", "b", "c"), log.readLines())
        root.deleteRecursively()
        Unit
    }
}
