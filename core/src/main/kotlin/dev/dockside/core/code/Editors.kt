package dev.dockside.core.code

/**
 * The IDE's editors, as the core needs them: what they hold that is not saved yet, changing a file the way a
 * user would (one undoable change, then saved, so Fast Refresh shows it), and showing a place in a file.
 * The JetBrains plugin uses its documents; the daemon asks the VS Code extension (`editor.unsavedDocuments`,
 * `editor.applyEdits`, `editor.openLocation`).
 */
interface Editors {
    /** Unsaved editor texts by absolute path. */
    suspend fun unsavedTexts(): Map<String, String>

    /**
     * Edits the file at [path]: [change] gets its current text (an editor's, else the disk's) and returns the
     * replacement to make, or null for none. Returns false when nothing was changed.
     */
    suspend fun edit(label: String, path: String, change: (text: String) -> TextEdit?): Boolean

    /** The core wrote the file at [path] itself (a baseline, a flow): the IDE should see the new file now. */
    fun written(path: String)

    /** Shows the file at [path] with the cursor at character [offset]. */
    suspend fun openAtOffset(path: String, offset: Int)

    /** Shows the file at [path] at [line] and [column] (0-based). */
    suspend fun openAtLine(path: String, line: Int, column: Int = 0)
}

/** Replaces [length] characters at [offset] with [text]. */
data class TextEdit(val offset: Int, val length: Int, val text: String)

/** For hosts without editors: files on disk, written directly; nothing is shown. */
object DiskEditors : Editors {
    override suspend fun unsavedTexts(): Map<String, String> = emptyMap()

    override suspend fun edit(label: String, path: String, change: (text: String) -> TextEdit?): Boolean {
        val file = java.io.File(path)
        val text = file.readText()
        val edit = change(text) ?: return false
        file.writeText(text.substring(0, edit.offset) + edit.text + text.substring(edit.offset + edit.length))
        return true
    }

    override fun written(path: String) {}
    override suspend fun openAtOffset(path: String, offset: Int) {}
    override suspend fun openAtLine(path: String, line: Int, column: Int) {}
}
