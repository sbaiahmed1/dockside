package dev.dockside.storage

import dev.dockside.mcp.DebugTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class AppFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `a path stays in the app's folder`() {
        assertEquals("", AppFiles.clean("/"))
        assertEquals("files/a b/it's.txt", AppFiles.clean("/files//./a b/it's.txt"))
        for (path in listOf("..", "files/../../other", "files/\u0000")) assertThrows(path, AppFiles.Unreadable::class.java) { AppFiles.clean(path) }
    }

    @Test
    fun `reads what Android's stat prints`() {
        val found = AppFiles.parse("\u001edirectory|4096|1798081346|./files\n\u001eregular file|6|1798089501|./files/a|b it's.bin\n\u001eregular empty file|0|1798089501|./cache/two\nlines\n")
        assertEquals(
            listOf(AppFiles.Entry("files", true, 4096, 1798081346000), AppFiles.Entry("files/a|b it's.bin", false, 6, 1798089501000), AppFiles.Entry("cache/two\nlines", false, 0, 1798089501000)),
            found,
        )
        assertEquals("a|b it's.bin", found[1].name)
    }

    @Test
    fun `lists a simulator's folders without what iOS adds`() {
        val app = temp.newFolder("app").toPath()
        Files.createDirectories(app.resolve("Documents/a b"))
        Files.createDirectories(app.resolve("SystemData"))
        Files.writeString(app.resolve(".com.apple.mobile_container_manager.metadata.plist"), "x")
        Files.writeString(app.resolve("Documents/.hidden"), "1234")
        assertEquals(listOf("Documents"), AppFiles.onMac(app, "").map { it.path })
        assertEquals(listOf("Documents/.hidden" to 4L, "Documents/a b" to null), AppFiles.onMac(app, "Documents").map { it.path to it.size.takeIf { _ -> !it.folder } }.sortedBy { it.first })
        assertThrows(AppFiles.Unreadable::class.java) { AppFiles.onMac(app, "Documents/.hidden") }
        assertThrows(AppFiles.Unreadable::class.java) { AppFiles.onMac(app, "Library") }
    }

    @Test
    fun `does not follow a link out of the app's folder`() {
        val app = temp.newFolder("app").toPath()
        val mine = Files.writeString(app.resolve("mine"), "x")
        val other = Files.writeString(temp.newFile("other").toPath(), "x")
        Files.createSymbolicLink(app.resolve("in"), mine)
        Files.createSymbolicLink(app.resolve("out"), other)
        assertEquals(mine.toRealPath(), AppFiles.inside(app, "in"))
        assertThrows(AppFiles.Unreadable::class.java) { AppFiles.inside(app, "out") }
    }

    @Test
    fun `finds the package that is installed`() {
        val id = "com.example.app"
        assertEquals(id, AppFiles.installed(id, "package:com.example.app.debug\npackage:com.example.app\n"))
        assertEquals("$id.debug", AppFiles.installed(id, "package:com.example.apple\npackage:com.example.app.debug\npackage:com.example.app.debug.test\n"))
        assertEquals("which one is not known", id, AppFiles.installed(id, "package:com.example.app.debug\npackage:com.example.app.qa\n"))
        assertEquals(id, AppFiles.installed(id, ""))
    }

    @Test
    fun `keeps to the folder on Android too`() {
        assertEquals(listOf(true, true, false, false), listOf("/data/user/0/app", "/data/user/0/app/files/a", "/data/user/0/app2/a", "/sdcard/a").map { AppFiles.within("/data/user/0/app", it) })
        assertEquals("a folder that could not be read", false, AppFiles.within("", "/sdcard/a"))
    }

    @Test
    fun `tells text from other files`() {
        assertEquals("é\n", DebugTools.textOf("é\n".toByteArray()))
        assertNull("a picture", DebugTools.textOf(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)))
        assertNull("a database", DebugTools.textOf("SQLite format 3\u0000".toByteArray()))
    }
}
