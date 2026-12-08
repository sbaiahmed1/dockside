package dev.dockside.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.dockside.core.code.Editors
import dev.dockside.core.code.TextEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The core's [Editors] on IntelliJ's documents and editors. */
class IntellijEditors(private val project: Project) : Editors {
    override suspend fun unsavedTexts(): Map<String, String> = readAction {
        FileDocumentManager.getInstance().unsavedDocuments.mapNotNull { d ->
            FileDocumentManager.getInstance().getFile(d)?.path?.let { it to d.text }
        }.toMap()
    }

    override suspend fun edit(label: String, path: String, change: (text: String) -> TextEdit?): Boolean {
        val vf = virtualFile(File(path)) ?: return false
        val write: suspend () -> Boolean = {
            com.intellij.openapi.application.writeIntentReadAction {
                val document = FileDocumentManager.getInstance().getDocument(vf) ?: return@writeIntentReadAction false
                val edit = change(document.text) ?: return@writeIntentReadAction false
                WriteCommandAction.runWriteCommandAction(project, label, null, {
                    document.replaceString(edit.offset, edit.offset + edit.length, edit.text)
                })
                // Saved once the command is done (so Fast Refresh shows it), as a save inside a command may wait.
                FileDocumentManager.getInstance().saveDocument(document)
                true
            }
        }
        // Already on the UI thread (a caller blocking it, as tests do): written here, not handed to it.
        return if (ApplicationManager.getApplication().isDispatchThread) write() else withContext(Dispatchers.EDT) { write() }
    }

    override fun written(path: String) {
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(path))
    }

    override suspend fun openAtOffset(path: String, offset: Int) {
        val vf = virtualFile(File(path)) ?: return
        withContext(Dispatchers.EDT) { OpenFileDescriptor(project, vf, offset).navigate(true) }
    }

    override suspend fun openAtLine(path: String, line: Int, column: Int) {
        val vf = virtualFile(File(path)) ?: return
        withContext(Dispatchers.EDT) { OpenFileDescriptor(project, vf, line, column).navigate(true) }
    }

    private suspend fun virtualFile(file: File): VirtualFile? = LocalFileSystem.getInstance().findFileByIoFile(file)
        ?: withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) }
}
