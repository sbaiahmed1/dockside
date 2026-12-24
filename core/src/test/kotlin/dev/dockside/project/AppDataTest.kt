package dev.dockside.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class AppDataTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `empties the app's folders and nothing else`() {
        val root = temp.root.toPath()
        val outside = Files.createDirectory(root.resolve("outside"))
        Files.writeString(outside.resolve("mine.txt"), "keep")
        val app = Files.createDirectory(root.resolve("app"))
        for (file in listOf("Documents/a/b.db", "Library/Preferences/app.plist", "Library/Caches/x/y", "Library/Application Support/z", "tmp/t", ".metadata.plist", "SystemData/s")) {
            val path = app.resolve(file)
            Files.createDirectories(path.parent)
            Files.writeString(path, "x")
        }
        Files.createSymbolicLink(app.resolve("Documents/link"), outside)
        Files.createSymbolicLink(app.resolve("Library/linked"), outside)

        AppData.empty(app)

        val left = Files.walk(app).use { all -> all.map { app.relativize(it).toString() }.filter { it.isNotEmpty() }.sorted().toList() }
        assertEquals(listOf(".metadata.plist", "Documents", "Library", "Library/Caches", "Library/Preferences", "SystemData", "SystemData/s", "tmp"), left)
        assertTrue("a link is not followed", Files.exists(outside.resolve("mine.txt")))
        AppData.empty(root.resolve("not there"))
    }

    @Test
    fun `deletes only in the data folder of an app on that simulator`() {
        val base = "/Users/me/Library/Developer/CoreSimulator/Devices"
        assertTrue(AppData.isAppData(Path.of("$base/AAA/data/Containers/Data/Application/1-2"), "AAA"))
        for (path in listOf("$base/BBB/data/Containers/Data/Application/1-2", "$base/AAA/data/Containers/Data/Application", "$base/AAA/data/Containers/Data/Application/..", "$base/AAA/data", "/", "relative")) {
            assertFalse(path, AppData.isAppData(Path.of(path), "AAA"))
        }
    }
}
