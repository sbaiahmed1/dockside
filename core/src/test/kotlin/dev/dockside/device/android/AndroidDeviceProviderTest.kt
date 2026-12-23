package dev.dockside.device.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidDeviceProviderTest {
    @Test
    fun `an SDK installed while the editor is open is found`() = runBlocking {
        val root = Files.createTempDirectory("sdk").toFile()
        try {
            var sdk: AndroidSdk? = null
            val provider = AndroidDeviceProvider { sdk }
            assertEquals("Android SDK not found. Set ANDROID_HOME.", provider.unavailableReason())
            sdk = AndroidSdk(root)
            assertEquals("Android emulator is not installed in $root.", provider.unavailableReason())
            File(root, "emulator").mkdirs()
            sdk.emulator.apply { writeText(""); setExecutable(true) }
            assertEquals(null, provider.unavailableReason())
        } finally {
            root.deleteRecursively()
        }
    }
}
