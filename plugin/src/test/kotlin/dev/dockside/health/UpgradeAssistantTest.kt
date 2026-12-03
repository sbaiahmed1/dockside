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
    fun `offers every newer SDK at its newest patch, and recommends the next one`() {
        val npm = mapOf(
            "53.0.27" to false, "54.0.12" to false, "54.0.38" to false,
            "55.0.31" to false, "55.0.32" to false, "56.0.24" to false,
            "57.0.34" to false, "57.0.35" to true, // deprecated: never offered
            "58.1.1" to false, "59.0.0-canary-20261202" to false, // prereleases: never offered
        )
        val targets = UpgradeAssistant.newerReleases(npm, "~54.0.12") { it.major.toString() }
        assertEquals(listOf("54.0.38", "55.0.32", "56.0.24", "57.0.34", "58.1.1"), targets.map { it.version })
        assertEquals("55", targets.single { it.recommended }.series)
        assertEquals("58.1.1", targets.single { it.latest }.version)

        // On the newest SDK's latest patch: nothing to offer.
        assertEquals(emptyList<String>(), UpgradeAssistant.newerReleases(npm, "58.1.1") { it.major.toString() })
        // Only a patch of the current SDK is newer: that one is recommended.
        assertEquals(listOf("58.1.1" to true), UpgradeAssistant.newerReleases(npm, "58.0.3") { it.major.toString() }.map { it.version to it.recommended })

        // React Native without Expo: one series per 0.NN.
        val rn = mapOf("0.81.4" to false, "0.81.6" to false, "0.82.0" to false, "0.82.3" to false, "0.83.1" to false)
        val rnTargets = UpgradeAssistant.newerReleases(rn, "0.81.4") { "${it.major}.${it.minor}" }
        assertEquals(listOf("0.81.6", "0.82.3", "0.83.1"), rnTargets.map { it.version })
        assertEquals("0.82", rnTargets.single { it.recommended }.series)
    }

    @Test
    fun `lists newer Expo SDKs from npm`() {
        // Live from npm: newer SDKs keep coming, so check the shape, not exact versions.
        val from54 = UpgradeAssistant.expoTargets("54.0.0")
        val majors = from54.map { it.series.toInt() }
        assertTrue(from54.toString(), majors.containsAll(listOf(55, 56, 57, 58)) && majors == majors.sorted())
        assertEquals("55", from54.single { it.recommended }.series)
        assertEquals("0.83.10", UpgradeAssistant.reactNativeForExpo("55.0.32"))
        val from58 = UpgradeAssistant.expoTargets("58.0.26")
        assertTrue(from58.toString(), from58.none { it.series == "57" || it.version == "58.0.26" })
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
