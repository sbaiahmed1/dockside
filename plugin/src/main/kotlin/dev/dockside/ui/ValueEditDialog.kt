package dev.dockside.ui

import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Edits a stored value. JSON is shown indented and highlighted, checked before saving, and saved back
 * compact when it was stored compact (as JSON.stringify writes it), so the app reads it as before.
 */
class ValueEditDialog(project: Project, title: String, private val original: String) : DialogWrapper(project) {
    private val parsed: JsonElement? = original.trim().takeIf { it.startsWith("{") || it.startsWith("[") }?.let { JsonTree.parse(it) }
    private val wasCompact = parsed != null && '\n' !in original
    private val editorField = EditorTextField(
        if (parsed != null) JsonTree.pretty(parsed) else original,
        project,
        (if (parsed != null) FileTypeManager.getInstance().getFileTypeByExtension("json") else null) ?: PlainTextFileType.INSTANCE,
    ).apply {
        setOneLineMode(false)
        addSettingsProvider { editor ->
            editor.settings.isLineNumbersShown = true
            editor.settings.isFoldingOutlineShown = true
            editor.setVerticalScrollbarVisible(true)
            editor.setHorizontalScrollbarVisible(true)
        }
        preferredSize = JBUI.size(620, 380)
    }

    init {
        this.title = title
        init()
    }

    /** The value to store. */
    val value: String
        get() {
            val text = editorField.text
            if (parsed == null) return text
            val now = JsonTree.parse(text) ?: return text
            return if (wasCompact) Json.encodeToString(JsonElement.serializer(), now) else JsonTree.pretty(now)
        }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(editorField, BorderLayout.CENTER)
        if (parsed != null) add(JBLabel("JSON, saved ${if (wasCompact) "compact as it was stored" else "as written"}.").apply {
            foreground = UIUtil.getContextHelpForeground()
        }, BorderLayout.SOUTH)
    }

    override fun getPreferredFocusedComponent(): JComponent = editorField

    override fun doValidate(): ValidationInfo? =
        if (parsed != null && JsonTree.parse(editorField.text) == null) ValidationInfo("This is no longer valid JSON", editorField) else null
}
