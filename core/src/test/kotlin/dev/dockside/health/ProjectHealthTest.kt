package dev.dockside.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The checks behind the editors' diagnostics (the plugin's inspection, VS Code's `dockside.health`). */
class ProjectHealthTest {
    private fun write(root: File, path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private val packageJson = """
        {
          "name": "app",
          "dependencies": { "expo": "~58.0.26", "expo-video": "~57.0.0", "expo-camera": "~58.0.3", "react-native": "0.88.1" }
        }
    """.trimIndent()

    private fun fakeApp(): File {
        val root = Files.createTempDirectory("expo-app").toFile().canonicalFile
        write(root, "package.json", packageJson)
        write(root, "app.json", """{ "expo": { "name": "app", "plugins": ["expo-router", ["expo-missing-thing", { "x": 1 }]] } }""")
        write(root, "node_modules/expo/package.json", """{"version": "58.0.26"}""")
        write(root, "node_modules/expo/bundledNativeModules.json", """{"expo-video": "~58.0.14", "expo-camera": "~58.0.3", "react-native": "0.88.1"}""")
        write(root, "node_modules/expo-video/package.json", """{"version": "58.0.14"}""")
        write(root, "node_modules/expo-camera/package.json", """{"version": "58.0.3"}""")
        write(root, "node_modules/expo-camera/app.plugin.js", "module.exports = {};")
        write(root, "node_modules/react-native/package.json", """{"version": "0.88.1"}""")
        write(root, "node_modules/expo-router/package.json", """{"version": "58.0.32"}""")
        return root
    }

    @Test
    fun semverRanges() {
        val s = ProjectHealth.Semver
        assertTrue(s.satisfies("58.0.20", "~58.0.14"))
        assertFalse(s.satisfies("58.1.0", "~58.0.14"))
        assertTrue(s.satisfies("5.2.0", "^5.1.0"))
        assertFalse(s.satisfies("6.0.0", "^5.1.0"))
        assertTrue(s.satisfies("2.3.0", ">=2.0.0 <3.0.0"))
        assertTrue(s.satisfies("1.4.0", "1.x || 2.x"))
        assertEquals("58.0.14", s.minimum("~58.0.14"))
    }

    @Test
    fun findsVersionAndPluginProblems() {
        val root = fakeApp()
        try {
            val issues = ProjectHealth.check(root)
            assertEquals(listOf(
                ProjectHealth.Kind.VERSION to "expo-video",
                ProjectHealth.Kind.PLUGIN_MISSING to "expo-missing-thing",
                ProjectHealth.Kind.PLUGIN_NOT_LISTED to "expo-camera",
            ), issues.map { it.kind to it.key })
            assertEquals("~58.0.14", issues[0].expected)
            assertTrue(issues[1].error)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unsavedTextIsReadInPlaceOfTheFiles() {
        val root = fakeApp()
        try {
            val fixed = ProjectHealth.check(root,
                packageJson = packageJson.replace("~57.0.0", "~58.0.14"),
                appJson = """{ "expo": { "plugins": ["expo-router", "expo-camera"] } }""")
            assertEquals(emptyList<ProjectHealth.Issue>(), fixed)
            // Text that does not parse (being typed) finds nothing rather than reading the file.
            assertEquals(emptyList<ProjectHealth.Issue>(), ProjectHealth.check(root, packageJson = "{ \"dependencies\": ", appJson = "{"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theExampleAppIsHealthy() {
        val example = File("../examples/expo-app").canonicalFile
        if (!File(example, "node_modules/expo").isDirectory) return
        assertEquals(emptyList<ProjectHealth.Issue>(), ProjectHealth.check(example))
    }
}
