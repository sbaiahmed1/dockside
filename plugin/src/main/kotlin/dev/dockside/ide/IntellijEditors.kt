package dev.dockside.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.dockside.core.code.Editors
import dev.dockside.core.code.TextEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset

/** The core's [Editors] on IntelliJ's documents and editors. */
class IntellijEditors(private val project: Project) : Editors {
    override suspend fun unsavedTexts(): Map<String, String> = readAction {
        FileDocumentManager.getInstance().unsavedDocuments.mapNotNull { d ->
            FileDocumentManager.getInstance().getFile(d)?.path?.let { it to d.text }
        }.toMap()
    }

    override suspend fun edit(label: String, path: String, change: (text: String) -> TextEdit?): Boolean {
        val vf = virtualFile(File(path)) ?: return false
        // The saved text, or null when nothing was changed; "" stands for a save that did not happen.
        val write: suspend () -> String? = {
            com.intellij.openapi.application.writeIntentReadAction {
                val document = FileDocumentManager.getInstance().getDocument(vf) ?: return@writeIntentReadAction null
                val edit = change(document.text) ?: return@writeIntentReadAction null
                WriteCommandAction.runWriteCommandAction(project, label, null, {
                    document.replaceString(edit.offset, edit.offset + edit.length, edit.text)
                })
                // Saved once the command is done (so Fast Refresh shows it), as a save inside a command may wait.
                val documents = FileDocumentManager.getInstance()
                documents.saveDocument(document)
                if (documents.isDocumentUnsaved(document)) "" else document.text
            }
        }
        // Already on the UI thread (a caller blocking it, as tests do): written here, not handed to it.
        val saved = (if (ApplicationManager.getApplication().isDispatchThread) write() else withContext(Dispatchers.EDT) { write() })
            ?: return false
        if (saved.isNotEmpty()) awaitOnDisk(File(path), saved, vf.charset)
        return true
    }

    /**
     * Waits until [file] holds [text]: the platform writes a saved document's bytes in the background
     * (`vfs.async-content-write.enabled`), and callers read the file right after (`npm install` reads package.json,
     * the translations are scanned again). Its own flush (`AsyncableFileSystem.fsync`) is internal API.
     */
    private suspend fun awaitOnDisk(file: File, text: String, charset: Charset) = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + DISK_TIMEOUT_MS * 1_000_000
        while (true) {
            val disk = runCatching { StringUtil.convertLineSeparators(String(file.readBytes(), charset).removePrefix("\uFEFF")) }.getOrNull()
            if (disk == text) return@withContext
            if (System.nanoTime() > deadline) {
                LOG.warn("${file.name} did not hold the saved text after $DISK_TIMEOUT_MS ms")
                return@withContext
            }
            delay(10)
        }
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

    private companion object {
        val LOG = logger<IntellijEditors>()
        const val DISK_TIMEOUT_MS = 5_000L
    }
}
