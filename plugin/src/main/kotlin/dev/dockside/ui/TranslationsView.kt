package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.l10n.TranslationService
import dev.dockside.l10n.Translations
import dev.dockside.l10n.Translations.Problem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultCellEditor
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/**
 * The app's translation files side by side: one row per key, one column per language. Missing,
 * empty and untranslated values and differing placeholders are marked; a cell is edited in place
 * (the file keeps its formatting, and Fast Refresh shows the change); "Texts on Screen" narrows the
 * table to the keys the device shows now.
 */
class TranslationsView(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val service = TranslationService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    private enum class Filter(val label: String) {
        ALL("All keys"), PROBLEMS("Keys to fix"), MISSING("Missing"), EMPTY("Empty"), SAME("Same as the source"),
        PLACEHOLDERS("Placeholders differ"), UNUSED("Unused keys"), SCREEN("On the screen");
        override fun toString() = label
    }

    /** null: every catalog. */
    private val catalogModel = DefaultListModel<Translations.Catalog?>()
    private val catalogList = JBList(catalogModel)
    private val filter = ComboBox(Filter.entries.toTypedArray())
    private val search = SearchTextField(false)
    private val status = JBLabel("Reads the app's translation files: JSON (i18next…), catalogs in TypeScript, iOS .strings and Android strings.xml.").apply { border = JBUI.Borders.empty(4, 8) }
    private val model = Model()
    private val table = JBTable(model)
    private var screenKeys: Set<Pair<String, String>> = emptySet()
    private var scanned = false

    private data class Row(val catalog: Translations.Catalog, val key: String)

    init {
        Disposer.register(parent, this)
        fun button(text: String, icon: javax.swing.Icon? = null, tip: String, action: suspend () -> Unit) = JButton(text, icon).apply {
            toolTipText = tip
            addActionListener { uiScope.launch { runCatching { action() }.onFailure { status.text = "Failed: ${it.message}" } } }
        }
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(button("Refresh", AllIcons.Actions.Refresh, "Read the translation files again") { rescan() })
            add(JBLabel("Show"))
            add(filter)
            add(search.apply { textEditor.columns = 16 })
            add(button("Texts on Screen", AllIcons.General.Locate, "The keys of the texts the device shows now") { findOnScreen() })
            add(button("Open in Editor", AllIcons.Actions.EditSource, "Open the selected value (or key) in the editor") { openSelected() })
        }
        filter.addActionListener { refreshTable() }
        search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshTable()
        })

        catalogList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        catalogList.cellRenderer = object : ColoredListCellRenderer<Translations.Catalog?>() {
            override fun customizeCellRenderer(list: JList<out Translations.Catalog?>, value: Translations.Catalog?, index: Int, selected: Boolean, hasFocus: Boolean) {
                val state = service.state.value ?: return
                if (value == null) {
                    append("All catalogs", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    val problems = state.catalogs.sumOf { c -> issues(c, state) }
                    append("  ${state.catalogs.size} · ${state.catalogs.sumOf { it.keys.size }} keys", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    if (problems > 0) append("  $problems to fix", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, JBColor.RED))
                    return
                }
                icon = when (value.format) {
                    Translations.Format.JSON -> AllIcons.FileTypes.Json
                    Translations.Format.CODE -> AllIcons.FileTypes.JavaScript
                    Translations.Format.APPLE -> AllIcons.FileTypes.Text
                    Translations.Format.ANDROID -> AllIcons.FileTypes.Xml
                }
                append(value.name.substringBefore("  ("))
                value.name.substringAfter("  (", "").takeIf { it.isNotEmpty() }?.let { append("  (" + it, SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
                append("  ${value.languages.joinToString(" ") { it.code }} · ${value.keys.size} keys", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                val n = issues(value, state)
                if (n > 0) append("  $n to fix", SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, JBColor.RED))
            }
        }
        catalogList.addListSelectionListener { if (!it.valueIsAdjusting) refreshTable() }

        table.setShowGrid(true)
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.setDefaultRenderer(Any::class.java, CellRenderer())
        table.rowSelectionAllowed = true
        table.cellSelectionEnabled = true
        table.putClientProperty("terminateEditOnFocusLost", true)
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && table.columnAtPoint(e.point) == 0) uiScope.launch { openSelected() }
            }
        })

        add(JPanel(BorderLayout()).apply {
            add(bar, BorderLayout.NORTH)
            add(status, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBSplitter(false, 0.28f).apply {
            firstComponent = JBScrollPane(catalogList)
            secondComponent = JBScrollPane(table)
        }, BorderLayout.CENTER)
        addHierarchyListener {
            if (!scanned && isShowing) {
                scanned = true
                uiScope.launch { rescan() }
            }
        }
    }

    private fun issues(c: Translations.Catalog, state: TranslationService.State): Int =
        c.keys.sumOf { k -> c.languages.count { l -> Translations.problem(c, k, l.code).let { it != null && it != Problem.SAME_AS_SOURCE } } } +
            (state.unused[c.id]?.size ?: 0)

    private suspend fun rescan() {
        status.text = "Reading the translation files…"
        val selected = catalogList.selectedValue?.id
        val state = service.scan()
        catalogModel.clear()
        if (state == null || state.catalogs.isEmpty()) {
            model.set(emptyList(), emptyList())
            status.text = if (state == null) "No React Native app in this project." else
                "No translation files found: JSON files named by language (locales/fr.json, locales/fr/common.json), objects keyed by language in code ({ en: {…}, fr: {…} }), .lproj/*.strings or values-*/strings.xml."
            return
        }
        catalogModel.addElement(null)
        state.catalogs.forEach(catalogModel::addElement)
        val index = state.catalogs.indexOfFirst { it.id == selected }.let { if (it >= 0) it + 1 else if (state.catalogs.size == 1) 1 else 0 }
        catalogList.selectedIndex = index
        refreshTable()
        status.text = "${state.catalogs.size} catalog(s), ${state.catalogs.sumOf { it.keys.size }} keys, read in ${state.millis} ms. Double-click a value to edit it; Enter writes it to the file."
    }

    private fun refreshTable() {
        val state = service.state.value ?: return
        val catalogs = catalogList.selectedValue?.let { listOf(it) } ?: state.catalogs
        val languages = catalogs.flatMap { c -> c.languages.map { it.code } }.distinct().let { codes ->
            // Each catalog's source language first.
            val sources = catalogs.map { it.source }.distinct()
            sources + (codes - sources.toSet())
        }
        val f = filter.selectedItem as Filter
        val query = search.text.trim().lowercase()
        val rows = catalogs.flatMap { c -> c.keys.map { Row(c, it) } }.filter { r ->
            val problems = r.catalog.languages.mapNotNull { Translations.problem(r.catalog, r.key, it.code) }
            val keep = when (f) {
                Filter.ALL -> true
                Filter.PROBLEMS -> problems.any { it != Problem.SAME_AS_SOURCE } || r.key in state.unused[r.catalog.id].orEmpty()
                Filter.MISSING -> Problem.MISSING in problems || Problem.NOT_IN_SOURCE in problems
                Filter.EMPTY -> Problem.EMPTY in problems
                Filter.SAME -> Problem.SAME_AS_SOURCE in problems
                Filter.PLACEHOLDERS -> Problem.PLACEHOLDERS in problems
                Filter.UNUSED -> r.key in state.unused[r.catalog.id].orEmpty()
                Filter.SCREEN -> (r.catalog.id to r.key) in screenKeys
            }
            keep && (query.isEmpty() || query in r.key.lowercase() || r.catalog.languages.any { l -> l.entries[r.key]?.value?.lowercase()?.contains(query) == true })
        }
        model.set(rows, languages)
        table.columnModel.getColumn(0).preferredWidth = JBUI.scale(180)
        for (i in 1 until table.columnCount) table.columnModel.getColumn(i).cellEditor = ValueEditor()
    }

    private suspend fun findOnScreen() {
        status.text = "Reading the texts on the device…"
        if (service.state.value == null) rescan()
        val result = service.onScreen()
        screenKeys = result.matches.map { it.catalog.id to it.key }.toSet()
        filter.selectedItem = Filter.SCREEN
        catalogList.selectedIndex = 0
        refreshTable()
        val languages = result.matches.groupingBy { it.language }.eachCount().entries.sortedByDescending { it.value }.joinToString { "${it.key} ${it.value}" }
        status.text = "${screenKeys.size} key(s) on the screen" + (if (languages.isNotEmpty()) " (matched in $languages)" else "") +
            if (result.notFound.isEmpty()) "." else "; ${result.notFound.size} text(s) in no catalog (written in the code?): " + result.notFound.take(6).joinToString { "\"${it.take(40)}\"" }
        status.toolTipText = result.notFound.joinToString("<br>", "<html>", "</html>")
    }

    private suspend fun openSelected() {
        val row = table.selectedRow.takeIf { it >= 0 } ?: return
        val r = model.rows[row]
        val column = table.selectedColumn
        val code = if (column >= 1) model.languages[column - 1] else r.catalog.source
        service.open(r.catalog, code, r.key)
    }

    override fun dispose() = uiScope.cancel()

    private inner class Model : AbstractTableModel() {
        var rows: List<Row> = emptyList()
        var languages: List<String> = emptyList()

        fun set(rows: List<Row>, languages: List<String>) {
            val structure = languages != this.languages
            this.rows = rows
            this.languages = languages
            if (structure) fireTableStructureChanged() else fireTableDataChanged()
        }

        override fun getRowCount() = rows.size
        override fun getColumnCount() = 1 + languages.size
        override fun getColumnName(column: Int) = if (column == 0) "Key" else languages[column - 1]
        override fun getValueAt(row: Int, column: Int): Any = rows[row].let { r -> if (column == 0) r else r to languages[column - 1] }

        override fun isCellEditable(row: Int, column: Int): Boolean {
            if (column == 0) return false
            val r = rows[row]
            return r.catalog.language(languages[column - 1]) != null
        }

        override fun setValueAt(value: Any?, row: Int, column: Int) {
            val r = rows[row]
            val code = languages[column - 1]
            val text = value as? String ?: return
            val existing = r.catalog.language(code)?.entries?.get(r.key)
            val raw = r.catalog.format == Translations.Format.CODE &&
                (existing?.kind == Translations.Kind.CODE || (existing == null && r.catalog.sourceLanguage?.entries?.get(r.key)?.kind == Translations.Kind.CODE))
            if (existing != null && existing.value == text) return
            uiScope.launch {
                status.text = "Writing ${r.key} ($code)…"
                val ok = runCatching { service.setValue(r.catalog.id, code, r.key, text, raw) }.getOrElse { status.text = "Failed: ${it.message}"; return@launch }
                rescanKeepingView()
                status.text = if (ok) "Wrote ${r.key} ($code) to ${r.catalog.language(code)?.file?.name}." else "Could not write ${r.key} ($code)."
            }
        }
    }

    /** After an edit: the catalogs again, the same catalog, filter and selection. */
    private fun rescanKeepingView() {
        val state = service.state.value ?: return
        val selectedId = catalogList.selectedValue?.id
        val row = table.selectedRow
        val column = table.selectedColumn
        catalogModel.clear()
        catalogModel.addElement(null)
        state.catalogs.forEach(catalogModel::addElement)
        catalogList.selectedIndex = state.catalogs.indexOfFirst { it.id == selectedId }.let { if (it >= 0) it + 1 else 0 }
        refreshTable()
        if (row in 0 until table.rowCount && column in 0 until table.columnCount) table.changeSelection(row, column, false, false)
    }

    /**
     * Edits a value as text. It starts with the value as written (the code, for a function), or the
     * source's code for a missing one; the cell's own value (the row and language) is never shown or written.
     */
    private inner class ValueEditor : DefaultCellEditor(JTextField()) {
        init { clickCountToStart = 2 }

        override fun getTableCellEditorComponent(table: JTable, value: Any?, isSelected: Boolean, row: Int, column: Int): java.awt.Component =
            super.getTableCellEditorComponent(table, editorText(table.convertRowIndexToModel(row), table.convertColumnIndexToModel(column)), isSelected, row, column)
    }

    internal fun editorText(row: Int, column: Int): String {
        val r = model.rows.getOrNull(row) ?: return ""
        val code = model.languages.getOrNull(column - 1) ?: return ""
        val entry = r.catalog.language(code)?.entries?.get(r.key) ?: r.catalog.sourceLanguage?.entries?.get(r.key)?.takeIf { it.kind == Translations.Kind.CODE }
        return entry?.value.orEmpty()
    }

    private inner class CellRenderer : ColoredTableCellRenderer() {
        private val code = SimpleTextAttributes(SimpleTextAttributes.STYLE_ITALIC, JBColor.GRAY)
        private val error = SimpleTextAttributes(SimpleTextAttributes.STYLE_ITALIC, JBColor.RED)
        private val warning = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0xB26B00, 0xE0A040))
        private val placeholder = SimpleTextAttributes(SimpleTextAttributes.STYLE_WAVED, null, JBColor.RED)

        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            val state = service.state.value
            if (value is Row) {
                val unused = state?.unused?.get(value.catalog.id)?.contains(value.key) == true
                if (catalogList.selectedValue == null) append(value.catalog.name.substringBefore("  (") + " › ", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                append(value.key, if (unused) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (unused) append("  unused", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                toolTipText = if (unused) "No code uses this key (keys built at run time are counted as used when the code shows how)." else null
                return
            }
            @Suppress("UNCHECKED_CAST")
            val (r, code) = value as? Pair<Row, String> ?: return
            val language = r.catalog.language(code)
            if (language == null) {
                append("—", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = "${r.catalog.name.substringBefore("  (")} has no $code"
                return
            }
            val entry = language.entries[r.key]
            val problem = Translations.problem(r.catalog, r.key, code)
            when {
                entry == null -> append(if (problem == Problem.MISSING) "missing" else "", error)
                problem == Problem.EMPTY -> append("empty", error)
                entry.kind == Translations.Kind.CODE -> append("ƒ " + entry.value.replace(Regex("\\s+"), " "), this.code)
                problem == Problem.PLACEHOLDERS -> append(entry.value.replace('\n', '⏎'), placeholder)
                problem == Problem.SAME_AS_SOURCE -> append(entry.value.replace('\n', '⏎'), warning)
                problem == Problem.NOT_IN_SOURCE -> append(entry.value.replace('\n', '⏎'), warning)
                else -> append(entry.value.replace('\n', '⏎'))
            }
            toolTipText = buildString {
                append("<html>")
                problem?.let { append("<b>").append(it.label).append("</b>") }
                if (problem == Problem.PLACEHOLDERS) {
                    append(": ").append(Translations.placeholders(entry!!.value).joinToString().escape())
                    append(" here, ").append(Translations.placeholders(r.catalog.sourceLanguage?.entries?.get(r.key)?.value.orEmpty()).joinToString().escape()).append(" in ${r.catalog.source}")
                }
                if (entry != null) { if (problem != null) append("<br>"); append(entry.value.escape().replace("\n", "<br>")) }
                append("<br><small>${language.file.name}:${entry?.line ?: language.line}</small></html>")
            }
        }

        private fun String.escape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
