package dev.dockside.health

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.ide.health.ProjectHealthInspection
import java.io.File
import java.nio.file.Files

class ProjectHealthTest : BasePlatformTestCase() {
    private fun write(root: File, path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun fakeApp(): File {
        val root = Files.createTempDirectory("expo-app").toFile().canonicalFile
        write(root, "package.json", """
            {
              "name": "app",
              "dependencies": {
                "expo": "~58.0.26",
                "expo-video": "~57.0.0",
                "expo-camera": "~58.0.3",
                "react-native": "0.88.1"
              }
            }
        """.trimIndent())
        write(root, "app.json", """
            {
              "expo": {
                "name": "app",
                "plugins": [
                  "expo-router",
                  ["expo-missing-thing", { "x": 1 }]
                ]
              }
            }
        """.trimIndent())
        write(root, "node_modules/expo/package.json", """{"version": "58.0.26"}""")
        write(root, "node_modules/expo/bundledNativeModules.json", """{"expo-video": "~58.0.14", "expo-camera": "~58.0.3", "react-native": "0.88.1"}""")
        write(root, "node_modules/expo-video/package.json", """{"version": "58.0.14"}""")
        write(root, "node_modules/expo-camera/package.json", """{"version": "58.0.3"}""")
        write(root, "node_modules/expo-camera/app.plugin.js", "module.exports = require('./plugin/build');")
        write(root, "node_modules/react-native/package.json", """{"version": "0.88.1"}""")
        write(root, "node_modules/expo-router/package.json", """{"version": "58.0.32"}""")
        return root
    }

    fun testSemverRanges() {
        val s = ProjectHealth.Semver
        assertTrue(s.satisfies("58.0.14", "~58.0.14"))
        assertTrue(s.satisfies("58.0.20", "~58.0.14"))
        assertFalse(s.satisfies("58.1.0", "~58.0.14"))
        assertTrue(s.satisfies("5.2.0", "^5.1.0"))
        assertFalse(s.satisfies("6.0.0", "^5.1.0"))
        assertTrue(s.satisfies("0.88.1", "0.88.1"))
        assertTrue(s.satisfies("2.3.0", ">=2.0.0 <3.0.0"))
        assertTrue(s.satisfies("1.4.0", "1.x || 2.x"))
        assertEquals("58.0.14", s.minimum("~58.0.14"))
    }

    fun testFindsAndFixesProblemsInPackageAndAppJson() {
        val root = fakeApp()
        val issues = ProjectHealth.check(root)
        assertEquals(issues.map { it.kind to it.key }.toString(), listOf(
            ProjectHealth.Kind.VERSION to "expo-video",
            ProjectHealth.Kind.PLUGIN_MISSING to "expo-missing-thing",
            ProjectHealth.Kind.PLUGIN_NOT_LISTED to "expo-camera",
        ), issues.map { it.kind to it.key })

        VfsRootAccess.allowRootAccess(testRootDisposable, root.path)
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root)!!
        PsiTestUtil.addContentRoot(myFixture.module, dir)
        myFixture.enableInspections(ProjectHealthInspection())

        myFixture.openFileInEditor(dir.findChild("package.json")!!)
        val pkg = myFixture.doHighlighting().mapNotNull { it.description }
        assertTrue(pkg.toString(), pkg.any { "expo-video ~57.0.0 does not match Expo SDK 58" in it })
        myFixture.launchAction(myFixture.getAllQuickFixes().first { it.text == "Change to ~58.0.14" })
        assertTrue(myFixture.editor.document.text, "\"expo-video\": \"~58.0.14\"" in myFixture.editor.document.text)

        myFixture.openFileInEditor(dir.findChild("app.json")!!)
        val app = myFixture.doHighlighting().mapNotNull { it.description }
        assertTrue(app.toString(), app.any { "expo-missing-thing is not installed" in it })
        assertTrue(app.toString(), app.any { "expo-camera has a config plugin" in it })
        myFixture.launchAction(myFixture.getAllQuickFixes().first { it.text == "Remove expo-missing-thing from plugins" })
        myFixture.launchAction(myFixture.getAllQuickFixes().first { it.text == "Add expo-camera to plugins" })
        val text = myFixture.editor.document.text.replace(Regex("\\s+"), "")
        assertTrue(text, "\"plugins\":[\"expo-router\",\"expo-camera\"]" in text)
        root.deleteRecursively()
    }

    fun testTheExampleAppIsHealthy() {
        val example = File("../examples/expo-app").canonicalFile
        assertEquals(emptyList<ProjectHealth.Issue>(), ProjectHealth.check(example))
    }
}
