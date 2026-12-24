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
        val found = AppFiles.parse("directory|4096|1798081346|./files\r\nregular file|6|1798089501|./files/a|b it's.bin\nregular empty file|0|1798089501|./cache/none\nstat: no\n")
        assertEquals(
            listOf(AppFiles.Entry("files", true, 4096, 1798081346000), AppFiles.Entry("files/a|b it's.bin", false, 6, 1798089501000), AppFiles.Entry("cache/none", false, 0, 1798089501000)),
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
    fun `tells text from other files`() {
        assertEquals("é\n", DebugTools.textOf("é\n".toByteArray()))
        assertNull("a picture", DebugTools.textOf(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)))
        assertNull("a database", DebugTools.textOf("SQLite format 3\u0000".toByteArray()))
    }
}
