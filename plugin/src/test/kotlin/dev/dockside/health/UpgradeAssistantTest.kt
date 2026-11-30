package dev.dockside.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Uses the network (npm registry, unpkg, rn-diff-purge). */
class UpgradeAssistantTest {
    private fun project(pkg: String, nativeDirs: Boolean = false): File {
        val root = Files.createTempDirectory("upgrade").toFile()
        File(root, "package.json").writeText(pkg)
        if (nativeDirs) {
            File(root, "ios").mkdirs()
            File(root, "android").mkdirs()
        }
        return root
    }

    @Test
    fun `lists newer Expo SDKs`() {
        val from57 = UpgradeAssistant.expoTargets("57.0.0")
        // Live from npm: newer SDKs keep coming, so check the shape, not exact versions.
        assertTrue(from57.toString(), from57.any { it.startsWith("58.") } && from57.any { it.startsWith("57.") })
        val from58 = UpgradeAssistant.expoTargets("58.0.26")
        assertTrue(from58.toString(), from58.none { it.startsWith("57.") || it == "58.0.26" })
    }

    @Test
    fun `plans an Expo SDK upgrade from the versions the target SDK expects`() {
        val pkg = """
            {
              "dependencies": {
                "expo": "~57.0.0",
                "expo-video": "~57.0.0",
                "react-native": "0.84.0",
                "lodash": "^4.17.21"
              }
            }
        """.trimIndent()
        val root = project(pkg)
        val plan = UpgradeAssistant.expoPlan(root, "58.0.26")!!
        val changes = plan.changes.associate { it.name to it.to }
        assertEquals("~58.0.26", changes["expo"])
        assertEquals("~58.0.14", changes["expo-video"])
        assertEquals("0.88.1", changes["react-native"])
        assertNull("not an Expo package", changes["lodash"])
        assertNull("native folders are generated: no template diff", plan.nativeDiff)
        val after = UpgradeAssistant.applied(pkg, plan)
        assertTrue(after, "\"expo-video\": \"~58.0.14\"" in after && "\"lodash\": \"^4.17.21\"" in after && after.lines().size == pkg.lines().size)
        root.deleteRecursively()
    }

    @Test
    fun `shows React Native's template diff for native folders kept by hand`() {
        val root = project("""{"dependencies": {"react-native": "0.76.0"}}""", nativeDirs = true)
        val plan = UpgradeAssistant.reactNativePlan(root, "0.77.0")!!
        assertTrue(plan.nativeDiff!!.take(200), "android/build.gradle" in plan.nativeDiff!!)
        assertEquals("https://react-native-community.github.io/upgrade-helper/?from=0.76.0&to=0.77.0", plan.notes)
        root.deleteRecursively()
    }
}
