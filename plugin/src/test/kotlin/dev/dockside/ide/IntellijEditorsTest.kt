package dev.dockside.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.core.code.TextEdit
import kotlinx.coroutines.runBlocking
import java.io.File

class IntellijEditorsTest : BasePlatformTestCase() {
    fun testAnEditStartsFromTheEditorsUnsavedTextAndIsSaved() {
        val file = File.createTempFile("dockside-editors", ".json").apply { writeText("""{ "a": "1" }"""); deleteOnExit() }
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)!!
        val document = FileDocumentManager.getInstance().getDocument(vf)!!
        // An unsaved change in the editor: the edit must be computed on it, not on the disk's text.
        WriteCommandAction.runWriteCommandAction(project) { document.setText("""{ "a": "1", "b": "2" }""") }
        val editors = IntellijEditors(project)
        assertEquals("""{ "a": "1", "b": "2" }""", runBlocking { editors.unsavedTexts() }[vf.path])

        var seen: String? = null
        val changed = runBlocking {
            editors.edit("Test Edit", file.path) { text ->
                seen = text
                TextEdit(text.indexOf("\"2\""), 3, "\"3\"")
            }
        }
        assertTrue(changed)
        assertEquals("""{ "a": "1", "b": "2" }""", seen)
        assertEquals("""{ "a": "1", "b": "3" }""", document.text)
        assertEquals("saved to disk", """{ "a": "1", "b": "3" }""", file.readText())
        assertFalse(ApplicationManager.getApplication().runReadAction<Boolean> { FileDocumentManager.getInstance().isDocumentUnsaved(document) })
    }

    fun testNoEditChangesNothing() {
        val file = File.createTempFile("dockside-editors", ".json").apply { writeText("x"); deleteOnExit() }
        assertFalse(runBlocking { IntellijEditors(project).edit("Test Edit", file.path) { null } })
        assertEquals("x", file.readText())
    }
}
