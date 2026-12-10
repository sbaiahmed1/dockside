package dev.dockside.health

import junit.framework.TestCase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.nio.file.Files

class ArchitectureReportTest : TestCase() {
    fun testSummaryOfAProject() {
        val root = Files.createTempDirectory("arch-report").toFile()
        try {
            fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
            write("package.json", """{"dependencies": {"expo-camera": "1", "old-native-lib": "1"}}""")
            write("node_modules/react-native/package.json", """{"version": "0.79.2"}""")
            write("node_modules/expo-camera/package.json", """{"version": "1.0.0"}""")
            write("node_modules/expo-camera/expo-module.config.json", "{}")
            File(root, "node_modules/expo-camera/ios").mkdirs()
            write("node_modules/old-native-lib/package.json", """{"version": "2.0.0"}""")
            File(root, "node_modules/old-native-lib/android").mkdirs()
            write("android/gradle.properties", "newArchEnabled=false\n")
            write("src/A.tsx", "import { findNodeHandle } from 'react-native';\nfindNodeHandle(x);\n// findNodeHandle(y);\n")

            val report = ArchitectureReport.read(root, null)
            assertEquals(listOf("old-native-lib", "expo-camera"), report.libraries.map { it.name })
            assertEquals(
                listOf(
                    "The app is not running: run it to see what it uses.",
                    "Turned off in android/gradle.properties (React Native 0.79.2).",
                    "1 of 2 libraries with native code only run through the interop layer.",
                    "1 uses of old-architecture APIs in the app's code.",
                ),
                report.summary,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    fun testRunningLine() {
        val info = buildJsonObject { put("fabric", JsonPrimitive(true)); put("turboModules", JsonPrimitive(true)); put("bridgeless", JsonPrimitive(false)); put("reactNative", JsonPrimitive("0.88.1")) }
        assertEquals("Running React Native 0.88.1: Fabric ✓ · TurboModules ✓ · Bridgeless ✗", ArchitectureReport.runningLine(ArchitectureReport.running(info)))
        assertNull(ArchitectureReport.running(null))
    }
}
