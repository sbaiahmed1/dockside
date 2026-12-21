package dev.dockside.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DevClientUrlTest {
    @Test
    fun `SDK 58 and later launch without the onboarding, the Tools button and the dev menu`() {
        assertEquals("exp+shop://expo-development-client/?url=http%3A%2F%2F127.0.0.1%3A8083" +
            "&__expo_disable_onboarding=1&__expo_disable_fab=1&__expo_disable_auto_launch=1",
            AppRunner.devClientUrl("shop", "127.0.0.1:8083", 58))
        // Older launchers get the link they know.
        assertEquals("exp+shop://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081", AppRunner.devClientUrl("shop", "localhost:8081", 57))
        assertEquals("exp+shop://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081", AppRunner.devClientUrl("shop", "localhost:8081", null))
    }

    @Test
    fun `the installed Expo comes before the range package json asks for`() {
        val root = Files.createTempDirectory("dockside-devclient").toFile()
        try {
            fun app(range: String?) = RnProject(root, ProjectKind.EXPO, "0.88.1", range, hasIosDir = false, hasAndroidDir = false, devClient = true)
            assertEquals(58, AppRunner.expoMajor(app("~58.0.26")))
            assertEquals(59, AppRunner.expoMajor(app("^59.0.0-preview.3")))
            assertNull(AppRunner.expoMajor(app(null)))
            File(root, "node_modules/expo").mkdirs()
            File(root, "node_modules/expo/package.json").writeText("""{"name": "expo", "version": "57.0.4"}""")
            assertEquals(57, AppRunner.expoMajor(app("~58.0.26")))
        } finally {
            root.deleteRecursively()
        }
    }
}
