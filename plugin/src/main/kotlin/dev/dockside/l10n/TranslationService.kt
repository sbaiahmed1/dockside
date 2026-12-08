package dev.dockside.l10n

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.core.code.TextEdit
import dev.dockside.host.dockside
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

    fun root(): File? = (AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project.dockside))?.root

    /** The text of [file] as the IDE has it: an editor's unsaved changes, else the disk's. */
    private suspend fun reader(): (File) -> String = readerOf(project.dockside.editors.unsavedTexts())

    private fun readerOf(unsaved: Map<String, String>): (File) -> String = { f -> unsaved[f.path] ?: f.readText() }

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
        val unsaved = project.dockside.editors.unsavedTexts()
        val changed = project.dockside.editors.edit("Edit Translation", file.path) { text ->
            // Offsets come from the text just scanned: the document must still be that text.
            val read: (File) -> String = { f -> if (f.path == file.path) text else unsaved[f.path] ?: f.readText() }
            val current = if (text == readerOf(unsaved)(file)) catalog
                else Translations.scan(fresh.root, read).firstOrNull { it.id == catalogId } ?: return@edit null
            Translations.setValue(current, code, key, value, text, raw).let { TextEdit(it.offset, it.length, it.text) }
        }
        scan()
        return changed
    }

    /** Opens the file at [key] in [code] (or where that language's entries are, when it has no such key). */
    suspend fun open(catalog: Translations.Catalog, code: String, key: String) {
        val language = catalog.language(code) ?: catalog.sourceLanguage ?: return
        val entry = language.entries[key]
        val editors = project.dockside.editors
        if (entry != null) editors.openAtOffset(language.file.path, entry.start) else editors.openAtLine(language.file.path, maxOf(0, language.line - 1))
    }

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
