package dev.dockside.l10n

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** The Translations view's catalogs (read with the editors' unsaved text), edits and screen matches. */
@Service(Service.Level.PROJECT)
class TranslationService(private val project: Project) {
    data class State(val root: File, val catalogs: List<Translations.Catalog>, val unused: Map<String, Set<String>>, val millis: Long)

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    fun root(): File? = (AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project))?.root

    /** The text of [file] as the IDE has it: an editor's unsaved changes, else the disk's. */
    private suspend fun reader(): (File) -> String = readerOf(com.intellij.openapi.application.readAction { unsavedTexts() })

    private fun readerOf(unsaved: Map<String, String>): (File) -> String = { f -> unsaved[f.path] ?: f.readText() }

    /** Editors' unsaved texts by path (called under a read lock). */
    private fun unsavedTexts(): Map<String, String> = FileDocumentManager.getInstance().unsavedDocuments.mapNotNull { d ->
        FileDocumentManager.getInstance().getFile(d)?.path?.let { it to d.text }
    }.toMap()

    suspend fun scan(): State? = withContext(Dispatchers.IO) {
        val root = root() ?: return@withContext null
        val started = System.currentTimeMillis()
        val read = reader()
        val catalogs = Translations.scan(root, read)
        val usage = Translations.usage(root, catalogs, read)
        val unused = catalogs.associate { it.id to Translations.unused(it, usage) }
        State(root, catalogs, unused, System.currentTimeMillis() - started).also { _state.value = it }
    }

    /**
     * Sets [key] in [code] of the catalog [catalogId] (added when missing), in the editor's document
     * (one undoable change, then saved, so Fast Refresh shows it). [raw]: [value] is code.
     */
    suspend fun setValue(catalogId: String, code: String, key: String, value: String, raw: Boolean = false): Boolean {
        val fresh = scan() ?: return false
        val catalog = fresh.catalogs.firstOrNull { it.id == catalogId } ?: return false
        val file = catalog.language(code)?.file ?: return false
        val vf = virtualFile(file) ?: return false
        val write: suspend () -> Boolean = {
            com.intellij.openapi.application.writeIntentReadAction {
                val document = FileDocumentManager.getInstance().getDocument(vf) ?: return@writeIntentReadAction false
                // Offsets come from the text just scanned: the document must still be that text.
                val text = document.text
                val read = readerOf(unsavedTexts())
                val current = if (text == read(file)) catalog else Translations.scan(fresh.root, read).firstOrNull { it.id == catalogId } ?: return@writeIntentReadAction false
                val edit = Translations.setValue(current, code, key, value, text, raw)
                WriteCommandAction.runWriteCommandAction(project, "Edit Translation", null, {
                    document.replaceString(edit.offset, edit.offset + edit.length, edit.text)
                    FileDocumentManager.getInstance().saveDocument(document)
                })
                true
            }
        }
        // Already on the UI thread (a caller blocking it, as tests do): written here, not handed to it.
        val changed = if (ApplicationManager.getApplication().isDispatchThread) write() else withContext(Dispatchers.EDT) { write() }
        scan()
        return changed
    }

    /** Opens the file at [key] in [code] (or where that language's entries are, when it has no such key). */
    suspend fun open(catalog: Translations.Catalog, code: String, key: String) {
        val language = catalog.language(code) ?: catalog.sourceLanguage ?: return
        val entry = language.entries[key]
        val vf = virtualFile(language.file) ?: return
        withContext(Dispatchers.EDT) {
            val descriptor = if (entry != null) OpenFileDescriptor(project, vf, entry.start) else OpenFileDescriptor(project, vf, maxOf(0, language.line - 1), 0)
            descriptor.navigate(true)
        }
    }

    private suspend fun virtualFile(file: File) = LocalFileSystem.getInstance().findFileByIoFile(file)
        ?: withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file) }

    data class ScreenResult(val matches: List<Translations.ScreenMatch>, val notFound: List<String>)

    /** The catalog keys whose text the device shows now, and the texts found in no catalog (written in the code?). */
    suspend fun onScreen(): ScreenResult {
        val texts = LocalizationService.getInstance(project).texts()
        val catalogs = (state.value ?: scan())?.catalogs.orEmpty()
        val matches = withContext(Dispatchers.Default) { Translations.onScreen(catalogs, texts) }
        val found = matches.map { it.text }.toSet()
        val notFound = texts.map { it.trim() }.filter { it.isNotEmpty() && it !in found && it.any(Char::isLetter) }.distinct()
        return ScreenResult(matches, notFound)
    }

    companion object {
        fun getInstance(project: Project): TranslationService = project.service()
    }
}
