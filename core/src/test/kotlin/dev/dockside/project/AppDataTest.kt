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

        Files.delete(app.resolve("Documents"))
        Files.createSymbolicLink(app.resolve("Documents"), outside)
        AppData.empty(app)
        assertTrue("a link in place of a folder goes", Files.isDirectory(app.resolve("Documents"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(outside.resolve("mine.txt")))
    }

    @Test
    fun `goes on only when a step worked or had nothing to do`() {
        val nothing = "found nothing to terminate"
        assertTrue(AppData.done(dev.dockside.util.Cli.Result(0, ByteArray(0), ""), nothing))
        assertTrue(AppData.done(dev.dockside.util.Cli.Result(3, ByteArray(0), "Simulator device failed to terminate a.b.\nfound nothing to terminate"), nothing))
        assertFalse(AppData.done(dev.dockside.util.Cli.Result(1, ByteArray(0), "Unable to lookup in current state: Shutdown"), nothing))
    }

    @Test
    fun `deletes only in the data folder of an app on that simulator`() {
        val base = "/Users/me/Library/Developer/CoreSimulator/Devices"
        assertTrue(AppData.isAppData(Path.of("$base/AAA/data/Containers/Data/Application/1-2"), "AAA", Path.of(base)))
        for (path in listOf("/tmp$base/AAA/data/Containers/Data/Application/1-2", "/Volumes/x/Devices/AAA/data/Containers/Data/Application/1-2", "$base/AAA/data/Containers/Data/Application/1-2/Documents", "$base/BBB/data/Containers/Data/Application/1-2", "$base/AAA/data/Containers/Data/Application", "$base/AAA/data/Containers/Data/Application/..", "$base/AAA/data", "/", "relative")) {
            assertFalse(path, AppData.isAppData(Path.of(path), "AAA", Path.of(base)))
        }
        val disk = Files.createDirectories(temp.root.toPath().toRealPath().resolve("disk"))
        val link = Files.createSymbolicLink(temp.root.toPath().resolve("Devices"), disk)
        for (root in listOf(disk, link)) assertTrue("simulators kept on another disk", AppData.isAppData(root.resolve("AAA/data/Containers/Data/Application/1"), "AAA", link))
        val apps = Files.createDirectories(disk.resolve("AAA/data/Containers/Data/Application"))
        val linked = Files.createSymbolicLink(apps.resolve("2"), Files.createDirectory(temp.root.toPath().resolve("elsewhere")))
        assertFalse("a link in place of the app's folder", AppData.isAppData(linked, "AAA", disk))
    }
}
