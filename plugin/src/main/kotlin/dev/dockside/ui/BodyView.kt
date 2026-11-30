package dev.dockside.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.serialization.json.JsonElement
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.datatransfer.StringSelection
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * A request or response body: JSON (and form fields) as a foldable [JsonTree], or as text with the
 * editor's highlighting (Raw); anything else as highlighted text. A message when there is no body.
 */
class BodyView(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val tree = JsonTree()
    private val formTree = JsonTree(plainStrings = true)
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor = (EditorFactory.getInstance().createViewer(document, project) as EditorEx).apply {
        settings.isLineNumbersShown = false
        settings.isFoldingOutlineShown = false
        settings.additionalLinesCount = 0
        settings.isUseSoftWraps = true
        settings.isCaretRowShown = false
        setBorder(JBUI.Borders.empty())
    }
    private val message = JBLabel("", SwingConstants.CENTER).apply { foreground = UIUtil.getContextHelpForeground() }
    private val cards = CardLayout()
    private val content = JPanel(cards)

    private var text: String = ""
    private var json: JsonElement? = null
    private var form = false
    private var raw = false

    private val title = com.intellij.ui.SimpleColoredComponent().apply { isOpaque = false }
    /** Set to show a close button (×) in the header; called when it is pressed. */
    var onClose: (() -> Unit)? = null

    init {
        Disposer.register(parent, this)
        content.add(JBScrollPane(tree), TREE)
        content.add(JBScrollPane(formTree), FORM)
        content.add(editor.component, RAW)
        content.add(message, MESSAGE)
        val actions = DefaultActionGroup().apply {
            add(object : DumbAwareToggleAction("Raw", "Show the body as text", com.intellij.icons.AllIcons.FileTypes.Text) {
                override fun isSelected(e: AnActionEvent) = raw
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    raw = state
                    showCard()
                }
                override fun update(e: AnActionEvent) {
                    super.update(e)
                    e.presentation.isEnabled = json != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Expand All", null, com.intellij.icons.AllIcons.Actions.Expandall) {
                override fun actionPerformed(e: AnActionEvent) = (if (form) formTree else tree).expandAllNodes()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = json != null && !raw
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Collapse All", null, com.intellij.icons.AllIcons.Actions.Collapseall) {
                override fun actionPerformed(e: AnActionEvent) = (if (form) formTree else tree).collapseAllNodes()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = json != null && !raw
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Copy", "Copy the value as text", com.intellij.icons.AllIcons.Actions.Copy) {
                override fun actionPerformed(e: AnActionEvent) = CopyPasteManager.getInstance().setContents(StringSelection(text))
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = text.isNotEmpty()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Close", "Hide the details", com.intellij.icons.AllIcons.Actions.Close) {
                override fun actionPerformed(e: AnActionEvent) {
                    onClose?.invoke()
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = onClose != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideBody", actions, true)
        toolbar.targetComponent = this
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()
        // A header like the IDE's own panes: the title on the left, the actions on the right, a line under it.
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(0, 10, 0, 2))
            background = com.intellij.util.ui.JBUI.CurrentTheme.ToolWindow.headerBackground()
            add(title, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
            preferredSize = java.awt.Dimension(0, JBUI.scale(30))
        }
        for (t in listOf(tree, formTree)) t.border = JBUI.Borders.empty(4, 6)
        add(header, BorderLayout.NORTH)
        add(content, BorderLayout.CENTER)
        showMessage("")
    }

    /** The header's title in bold, then [detail] greyed (`theme   Async Storage · string · 42 B`). */
    fun setTitle(name: String, detail: String = "") {
        title.clear()
        if (name.isNotEmpty()) title.append(name, com.intellij.ui.SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
        if (detail.isNotEmpty()) title.append((if (name.isNotEmpty()) "   " else "") + detail, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
        title.repaint()
    }

    /** Shows [fields] (a database row: one per column) as a tree, its text as Raw. */
    fun showFields(fields: kotlinx.serialization.json.JsonObject) {
        text = JsonTree.pretty(fields)
        json = fields
        form = true
        setText(text, "json")
        formTree.show(fields, keepFolds = false)
        showCard()
    }

    /** Shows [body] ([mimeType] picks the highlighting); a form-encoded body as its fields. */
    fun showBody(body: String, mimeType: String = "", keepFolds: Boolean = false) {
        text = body
        val trimmed = body.trim()
        val parsed = if (trimmed.startsWith("{") || trimmed.startsWith("[")) JsonTree.parse(trimmed) else null
        val fields = if (parsed == null && "x-www-form-urlencoded" in mimeType) formFields(trimmed) else null
        json = parsed ?: fields
        form = fields != null
        val shown = if (parsed != null) JsonTree.pretty(parsed) else body
        setText(shown, if (parsed != null) "json" else extensionFor(mimeType))
        parsed?.let { tree.show(JsonTree.decodeNested(it), keepFolds = keepFolds) }
        fields?.let { formTree.show(it, keepFolds = false) }
        showCard()
    }

    /** A message in place of a body ("No body", "Loading…"). */
    fun showMessage(text: String) {
        this.text = ""
        json = null
        message.text = text
        cards.show(content, MESSAGE)
    }

    private fun showCard() = cards.show(content, if (json == null || raw) RAW else if (form) FORM else TREE)

    private fun setText(value: String, extension: String) {
        val fileType = FileTypeManager.getInstance().getFileTypeByExtension(extension).takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE
        editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, fileType)
        ApplicationManager.getApplication().runWriteAction { document.setText(StringUtil.convertLineSeparators(value)) }
        editor.scrollingModel.scrollVertically(0)
    }

    override fun dispose() = EditorFactory.getInstance().releaseEditor(editor)

    companion object {
        private const val TREE = "tree"
        private const val FORM = "form"
        private const val RAW = "raw"
        private const val MESSAGE = "message"

        fun extensionFor(mimeType: String): String = when {
            "json" in mimeType -> "json"
            "html" in mimeType -> "html"
            "xml" in mimeType -> "xml"
            "javascript" in mimeType -> "js"
            "css" in mimeType -> "css"
            else -> "txt"
        }

        /** `a=1&b=two` as {"a": "1", "b": "two"} (null when it is not form data). */
        fun formFields(body: String): JsonElement? {
            if (body.isEmpty() || '=' !in body || body.contains('\n')) return null
            return kotlinx.serialization.json.buildJsonObject {
                for (pair in body.split('&')) {
                    val key = decode(pair.substringBefore('='))
                    if (key.isNotEmpty()) put(key, kotlinx.serialization.json.JsonPrimitive(decode(pair.substringAfter('=', ""))))
                }
            }
        }

        fun decode(text: String): String = runCatching { java.net.URLDecoder.decode(text, Charsets.UTF_8) }.getOrDefault(text)
    }
}
