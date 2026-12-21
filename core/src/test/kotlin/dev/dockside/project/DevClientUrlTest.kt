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
            AppRunner.devClientUrl("shop", "http://127.0.0.1:8083", 58))
        assertEquals(AppRunner.devClientUrl("shop", "http://127.0.0.1:8083", 58), AppRunner.devClientUrl("shop", "http://127.0.0.1:8083", 59))
        // A bundler with server.tls is named with its scheme.
        assertEquals("exp+shop://expo-development-client/?url=https%3A%2F%2F127.0.0.1%3A8083" +
            "&__expo_disable_onboarding=1&__expo_disable_fab=1&__expo_disable_auto_launch=1",
            AppRunner.devClientUrl("shop", "https://127.0.0.1:8083", 58))
        // Older launchers get the link they know.
        assertEquals("exp+shop://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081", AppRunner.devClientUrl("shop", "http://localhost:8081", 57))
        assertEquals("exp+shop://expo-development-client/?url=http%3A%2F%2Flocalhost%3A8081", AppRunner.devClientUrl("shop", "http://localhost:8081", null))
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

    @Test
    fun `an Expo hoisted to a folder above the app counts, the app's own first`() {
        val repo = Files.createTempDirectory("dockside-monorepo").toFile()
        try {
            val root = File(repo, "apps/mobile").apply { mkdirs() }
            val app = RnProject(root, ProjectKind.EXPO, "0.88.1", "*", hasIosDir = false, hasAndroidDir = false, devClient = true)
            assertNull(AppRunner.expoMajor(app))
            File(repo, "node_modules/expo").mkdirs()
            File(repo, "node_modules/expo/package.json").writeText("""{"name": "expo", "version": "58.0.3"}""")
            assertEquals(58, AppRunner.expoMajor(app))
            File(root, "node_modules/expo").mkdirs()
            File(root, "node_modules/expo/package.json").writeText("""{"name": "expo", "version": "57.0.4"}""")
            assertEquals(57, AppRunner.expoMajor(app))
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `only a range that fixes one major names the SDK`() {
        mapOf("58.0.1" to 58, "~58.0.26" to 58, "^59.0.0-preview.3" to 59, "58.x" to 58, "=58.0.0" to 58, "v58" to 58, " ^58 " to 58)
            .forEach { (spec, major) -> assertEquals(spec, major, AppRunner.declaredMajor(spec)) }
        listOf(">=57 <59", "<59 >=57", ">=57", "*", "latest", "58.0.0 || 59.0.0", "57 - 59",
            "git+https://github.com/expo/expo.git#1234abc", "file:../expo-58", "link:../expo", "npm:expo@58")
            .forEach { spec -> assertNull(spec, AppRunner.declaredMajor(spec)) }
    }

    @Test
    fun `a link goes to the device's shell as one word`() {
        assertEquals("'exp+shop://x/?url=a&b=1'", dev.dockside.device.android.AdbShell.quote("exp+shop://x/?url=a&b=1"))
    }
}
