package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.dockside.device.DeviceManager
import dev.dockside.host.getInstance
import dev.dockside.storage.AppFiles
import dev.dockside.storage.StorageService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

/** The Storage tab: the app's Async Storage, MMKV, SecureStore and SQLite databases, viewed and edited, and its files. */
class StoragePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = StorageService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())

    /** What the picker shows: a key-value store, a database, or the app's files. */
    private sealed interface Source {
        data class KeyValue(val store: StorageService.Store) : Source {
            override fun toString() = "${store.label} (${store.entries.size})"
        }
        data class Database(val name: String) : Source {
            override fun toString() = "SQLite · $name"
        }
        data object Files : Source {
            override fun toString() = "Files"
        }
    }

    private val picker = com.intellij.openapi.ui.ComboBox(DefaultComboBoxModel<Source>())
    private val table = JBTable(DefaultTableModel())
    private val sql = JBTextField().apply { emptyText.text = "SQL, e.g. SELECT * FROM notes" }
    private val sqlRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        border = JBUI.Borders.empty(4, 8)
        add(JBLabel("SQL"), BorderLayout.WEST)
        add(sql, BorderLayout.CENTER)
        add(JButton("Run").apply { addActionListener { runSql() } }, BorderLayout.EAST)
    }
    private val status = JBLabel().apply { border = JBUI.Borders.empty(2, 8) }

    /** The selected key's value: a JSON tree (JSON inside strings decoded) or text. */
    private val valueView = BodyView(project, this)
    private val details = valueView.apply { onClose = { table.clearSelection() } }
    /** The database's tables and views: a click shows the first rows. */
    private val tables = javax.swing.DefaultListModel<String>()
    private val tableList = com.intellij.ui.components.JBList(tables).apply {
        emptyText.text = "No tables"
        cellRenderer = com.intellij.ui.SimpleListCellRenderer.create("") { it }
    }
    private val tablesPane = JPanel(BorderLayout()).apply {
        add(JBLabel("Tables").apply {
            border = JBUI.Borders.empty(4, 8)
            foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
        }, BorderLayout.NORTH)
        add(JBScrollPane(tableList), BorderLayout.CENTER)
    }
    private var shownStore: String? = null

    /** The folder shown, and what is in it: the rows after the one that leads back up. */
    private var folder = ""
    private var files = emptyList<AppFiles.Entry>()
    /** Whose they are. */
    private var source: String? = null
    private var reading: Job? = null
    private var filesShown = false

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideStorage", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Read the app's storage again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
            add(object : DumbAwareAction("Add", "Add a key (SecureStore: look up a key by name)", AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) = add()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = picker.selectedItem is Source.KeyValue
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Edit Value", "Change the selected key's value", AllIcons.Actions.Edit) {
                override fun actionPerformed(e: AnActionEvent) = edit()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = picker.selectedItem is Source.KeyValue && table.selectedRow >= 0
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Delete", "Remove the selected key", AllIcons.General.Remove) {
                override fun actionPerformed(e: AnActionEvent) = delete()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = picker.selectedItem is Source.KeyValue && table.selectedRow >= 0
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Save File As…", "Copy the selected file of the app to this computer", AllIcons.Actions.Download) {
                override fun actionPerformed(e: AnActionEvent) = saveFile()
                override fun update(e: AnActionEvent) {
                    e.presentation.isVisible = picker.selectedItem is Source.Files
                    e.presentation.isEnabled = selectedFile()?.folder == false
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(picker, BorderLayout.CENTER)
        })
        picker.addActionListener { showSource() }
        val left = JPanel(BorderLayout()).apply {
            add(com.intellij.ui.OnePixelSplitter(false, "Dockside.Storage.tables", 0.22f).apply {
                firstComponent = tablesPane
                secondComponent = JBScrollPane(table)
            }, BorderLayout.CENTER)
            add(sqlRow, BorderLayout.SOUTH)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            // The details under the table, shown only while a row is selected.
            add(com.intellij.ui.OnePixelSplitter(true, "Dockside.Storage.detailsBelow", 0.45f).apply {
                firstComponent = left
                secondComponent = details
            }, BorderLayout.CENTER)
        })
        table.emptyText.text = "Refresh to read the app's storage"
        table.setShowGrid(false)
        table.rowHeight = JBUI.scale(24)
        table.setDefaultRenderer(Any::class.java, CellRenderer())
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showDetails() }
        // Double-click a value: edit it. A folder or a file: open it.
        table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount != 2 || table.selectedRow < 0) return
                if (picker.selectedItem is Source.KeyValue) edit() else if (picker.selectedItem is Source.Files) openFile()
            }
            // A click below the rows clears the selection (and hides the details).
            override fun mousePressed(e: java.awt.event.MouseEvent) {
                if (table.rowAtPoint(e.point) < 0) table.clearSelection()
            }
        })
        // Esc too.
        table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke("ESCAPE"), "docksideClearSelection")
        table.actionMap.put("docksideClearSelection", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = table.clearSelection()
        })
        val enter = javax.swing.KeyStroke.getKeyStroke("ENTER")
        val usual = table.getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(enter)?.let(table.actionMap::get)
        table.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).put(enter, "docksideOpenFile")
        table.actionMap.put("docksideOpenFile", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                if (picker.selectedItem is Source.Files) openFile() else usual?.actionPerformed(e)
            }
        })
        // Clicks below the last row reach the table, not only its viewport.
        table.fillsViewportHeight = true
        tableList.addListSelectionListener {
            if (it.valueIsAdjusting) return@addListSelectionListener
            val name = tableList.selectedValue ?: return@addListSelectionListener
            sql.text = "SELECT * FROM \"${name.replace("\"", "\"\"")}\" LIMIT 100"
            runSql()
        }
        showSource()
        // Another device has other files, which may have the same names.
        uiScope.launch {
            DeviceManager.getInstance(project).selected.map { it?.id }.distinctUntilChanged().drop(1).collect {
                reading?.cancel()
                if (picker.selectedItem is Source.Files) {
                    listFiles("", emptyList())
                    showFiles("")
                } else {
                    folder = ""
                    files = emptyList()
                }
            }
        }
    }

    fun refresh() {
        uiScope.launch {
            val contents = runCatching { service.list() }.getOrNull()
            val model = picker.model as DefaultComboBoxModel<Source>
            if (contents == null) {
                status.text = "The app is not connected, or its storage could not be read."
                // Its files are read without it.
                if (model.getIndexOf(Source.Files) < 0) model.addElement(Source.Files) else if (picker.selectedItem is Source.Files) showFiles(folder)
                return@launch
            }
            val selected = picker.selectedItem?.toString()?.substringBefore(" (")
            model.removeAllElements()
            contents.stores.forEach { model.addElement(Source.KeyValue(it)) }
            contents.databases.forEach { model.addElement(Source.Database(it)) }
            model.addElement(Source.Files)
            (0 until model.size).firstOrNull { model.getElementAt(it).toString().substringBefore(" (") == selected }?.let { picker.selectedIndex = it }
            status.text = if (model.size == 1) "No Async Storage, MMKV, SecureStore or expo-sqlite in the app." else ""
            showSource()
        }
    }

    private fun showSource() {
        reading?.cancel()
        when (val source = picker.selectedItem as? Source) {
            is Source.KeyValue -> {
                if (filesShown) status.text = ""
                sqlRow.isVisible = false
                tablesPane.isVisible = false
                val selected = selectedKey()
                val same = shownStore == source.store.label
                shownStore = source.store.label
                table.model = readOnly(arrayOf("Key", "Value", "Type"), source.store.entries.map { arrayOf<Any?>(it.key, it.value, it.type.orEmpty()) })
                sizeColumns(listOf(0.3, 0.55, 0.15))
                // The same key stays selected after a refresh.
                val row = if (same) (0 until table.rowCount).firstOrNull { table.getValueAt(it, 0) == selected } else null
                if (row != null) table.selectionModel.setSelectionInterval(row, row) else showDetails()
            }
            is Source.Database -> {
                if (filesShown) status.text = ""
                sqlRow.isVisible = true
                tablesPane.isVisible = true
                shownStore = null
                loadTables(source.name)
            }
            is Source.Files -> {
                sqlRow.isVisible = false
                tablesPane.isVisible = false
                shownStore = null
                showFiles(folder)
            }
            null -> {
                table.model = DefaultTableModel()
                showDetails()
            }
        }
        filesShown = picker.selectedItem is Source.Files
        revalidate()
    }

    private fun showFiles(path: String) {
        reading?.cancel()
        // The rows of another source are not files, whatever their columns are called.
        if (path != folder || !filesShown) listFiles(path, emptyList())
        reading = uiScope.launch {
            try {
                val listing = AppFiles.getInstance(project).listing(path)
                source = listing.source
                listFiles(path, listing.entries)
                status.text = "${path.ifEmpty { "The app's data folder" }} · ${files.size} item(s)"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listFiles(path, emptyList())
                status.text = e.message
            }
        }
    }

    private fun listFiles(path: String, found: List<AppFiles.Entry>) {
        val selected = selectedFile()?.path
        folder = path
        files = found
        val up = if (path.isEmpty()) emptyList() else listOf(arrayOf<Any?>("..", "", ""))
        table.model = readOnly(FILE_COLUMNS, up + found.map {
            arrayOf<Any?>(it.name + if (it.folder) "/" else "", if (it.folder) "" else NetworkPanel.formatSize(it.size), com.intellij.util.text.DateFormatUtil.formatDateTime(it.modifiedMillis))
        })
        sizeColumns(listOf(0.6, 0.15, 0.25))
        val row = found.indexOfFirst { it.path == selected }
        if (row >= 0) (row + up.size).let { table.selectionModel.setSelectionInterval(it, it) }
        showDetails()
    }

    /** The file or folder selected; null for the row that leads back up too. */
    private fun selectedFile(): AppFiles.Entry? =
        if (picker.selectedItem is Source.Files) files.getOrNull(table.selectedRow - if (folder.isEmpty()) 0 else 1) else null

    private fun openFile() {
        val file = selectedFile()
        when {
            file == null -> if (table.selectedRow == 0 && folder.isNotEmpty()) showFiles(folder.substringBeforeLast('/', ""))
            file.folder -> showFiles(file.path)
            else -> copyFile(file, null, source) { copy ->
                val opened = withContext(Dispatchers.IO) { com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(copy) }
                // Read again: an open editor shows what the app has now.
                opened?.refresh(true, false)
                if (opened != null) com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(opened, true)
            }
        }
    }

    private fun saveFile() {
        val file = selectedFile()?.takeIf { !it.folder } ?: return
        val descriptor = com.intellij.openapi.fileChooser.FileSaverDescriptor("Save File of the App", "Copies ${file.name} to this computer")
        val from = source
        val target = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save(null as java.nio.file.Path?, file.name)?.file ?: return
        copyFile(file, target, from) { status.text = "Saved ${it.path}" }
    }

    private fun copyFile(file: AppFiles.Entry, target: java.io.File?, from: String?, then: suspend (java.io.File) -> Unit) {
        uiScope.launch {
            try {
                then(AppFiles.getInstance(project).copy(file.path, target, from))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = e.message
            }
        }
    }

    private fun loadTables(db: String) {
        uiScope.launch {
            val result = runCatching { service.query(db, "SELECT name FROM sqlite_master WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY name") }.getOrNull()
            if ((picker.selectedItem as? Source.Database)?.name != db) return@launch
            tables.clear()
            result?.rows?.mapNotNull { it.firstOrNull() }?.forEach(tables::addElement)
            if (sql.text.isBlank() && tables.size() > 0) tableList.selectedIndex = 0 else runSql()
        }
    }

    private fun runSql() {
        val db = (picker.selectedItem as? Source.Database)?.name ?: return
        val text = sql.text.trim().ifEmpty { return }
        uiScope.launch {
            val answer = runCatching { service.query(db, text) }
            if ((picker.selectedItem as? Source.Database)?.name != db) return@launch
            answer
                .onSuccess { r ->
                    if (r.changes != null) {
                        status.text = "${r.changes} row(s) changed"
                        table.model = DefaultTableModel()
                    } else {
                        status.text = "${r.rows.size} row(s)"
                        table.model = readOnly(r.columns.toTypedArray(), r.rows.map { it.toTypedArray<Any?>() })
                    }
                    showDetails()
                }
                .onFailure { status.text = "SQL error: ${it.message}" }
        }
    }

    /** The selected key's value, or the selected row as fields. */
    private fun showDetails() {
        // A file opens in the editor.
        val row = if (picker.selectedItem is Source.Files) -1 else table.selectedRow
        if (details.isVisible != (row >= 0)) {
            details.isVisible = row >= 0
            details.parent?.revalidate()
        }
        when (val source = picker.selectedItem as? Source) {
            is Source.KeyValue -> {
                if (row < 0) return
                val entry = source.store.entries.firstOrNull { it.key == table.getValueAt(row, 0) }
                val value = entry?.value
                valueView.setTitle(entry?.key.orEmpty(), listOfNotNull(
                    source.store.label.substringBefore(" ("),
                    entry?.type?.takeIf { it.isNotEmpty() },
                    value?.let { NetworkPanel.formatSize(it.toByteArray().size.toLong()) },
                ).joinToString(" · "))
                when (value) {
                    null -> valueView.showMessage("No value (null)")
                    "" -> valueView.showMessage("Empty string")
                    else -> valueView.showBody(value)
                }
            }
            is Source.Database -> {
                if (row < 0) return
                val tableName = Regex("""(?i)\bFROM\s+["`\[]?([A-Za-z0-9_]+)""").find(sql.text)?.groupValues?.get(1)
                valueView.setTitle("Row ${row + 1}", listOfNotNull(tableName, (picker.selectedItem as Source.Database).name).joinToString(" · "))
                valueView.showFields(kotlinx.serialization.json.JsonObject((0 until table.columnCount).associate { c ->
                    val v = table.getValueAt(row, c) as String?
                    table.getColumnName(c) to (if (v == null) kotlinx.serialization.json.JsonNull else JsonTree.decodeNested(kotlinx.serialization.json.JsonPrimitive(v)))
                }))
            }
            is Source.Files, null -> valueView.showMessage("")
        }
    }

    private fun readOnly(columns: Array<String>, rows: List<Array<Any?>>) = object : DefaultTableModel(rows.toTypedArray(), columns) {
        override fun isCellEditable(row: Int, column: Int) = false
    }

    private fun sizeColumns(shares: List<Double>) {
        val total = table.width.takeIf { it > 0 } ?: JBUI.scale(600)
        shares.forEachIndexed { i, share -> if (i < table.columnCount) table.columnModel.getColumn(i).preferredWidth = (total * share).toInt() }
    }

    /**
     * Values on one line: JSON summed up (`{ token: "…", user: {…} }`, with JSON inside strings decoded),
     * NULL greyed, numbers to the right.
     */
    private inner class CellRenderer : com.intellij.ui.ColoredTableCellRenderer() {
        override fun customizeCellRenderer(table: javax.swing.JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            border = JBUI.Borders.empty(0, 6)
            setTextAlign(javax.swing.SwingConstants.LEFT)
            val keyValue = picker.selectedItem is Source.KeyValue
            val text = value as String?
            when {
                picker.selectedItem is Source.Files -> append(text.orEmpty(), if (column == 0) com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
                text == null -> append(if (keyValue) "null" else "NULL", com.intellij.ui.SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                keyValue && column == 0 -> append(text, com.intellij.ui.SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                keyValue && column == 2 -> append(text, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
                else -> {
                    val trimmed = text.trim()
                    val json = if (trimmed.startsWith("{") || trimmed.startsWith("[")) JsonTree.parse(trimmed) else null
                    when {
                        json != null -> append(JsonTree.summary(JsonTree.decodeNested(json), 200))
                        !keyValue && text.toDoubleOrNull() != null -> {
                            setTextAlign(javax.swing.SwingConstants.RIGHT)
                            append(text, JsonTree.attributes(com.intellij.openapi.editor.DefaultLanguageHighlighterColors.NUMBER))
                        }
                        text.isEmpty() -> append("empty", com.intellij.ui.SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                        else -> append(text.replace('\n', ' ').take(300))
                    }
                }
            }
            toolTipText = text?.take(500)
        }
    }

    private fun selectedKey(): String? = table.selectedRow.takeIf { it >= 0 }?.let { table.getValueAt(it, 0) as String }

    private fun add() {
        val store = (picker.selectedItem as? Source.KeyValue)?.store ?: return
        val key = Messages.showInputDialog(project, "Key:", "Add to ${store.label}", null) ?: return
        uiScope.launch {
            if (store.kind == "secureStore") {
                service.watchSecureKey(key)
            } else {
                val value = Messages.showInputDialog(project, "Value of $key:", "Add to ${store.label}", null) ?: return@launch
                service.set(store, key, value)
            }
            refresh()
        }
    }

    private fun edit() {
        val store = (picker.selectedItem as? Source.KeyValue)?.store ?: return
        val key = selectedKey() ?: return
        val current = store.entries.firstOrNull { it.key == key }?.value.orEmpty()
        val dialog = ValueEditDialog(project, "$key · ${store.label}", current)
        if (!dialog.showAndGet()) return
        uiScope.launch {
            service.set(store, key, dialog.value)
            refresh()
        }
    }

    private fun delete() {
        val store = (picker.selectedItem as? Source.KeyValue)?.store ?: return
        val key = selectedKey() ?: return
        if (Messages.showYesNoDialog(project, "Remove $key from ${store.label}?", "Delete Key", null) != Messages.YES) return
        uiScope.launch {
            service.set(store, key, null)
            refresh()
        }
    }

    /** For tests: shows the source whose name starts with [name], the row whose first cell is [key] (or row [row]). */
    internal fun showForTest(name: String, key: String? = null, row: Int? = null, sqlText: String? = null) {
        (0 until picker.itemCount).firstOrNull { picker.getItemAt(it).toString().startsWith(name) }?.let { if (picker.selectedIndex != it) picker.selectedIndex = it }
        if (sqlText != null) {
            sql.text = sqlText
            runSql()
        }
        val index = row ?: (0 until table.rowCount).firstOrNull { table.getValueAt(it, 0) == key } ?: return
        if (index < table.rowCount) table.selectionModel.setSelectionInterval(index, index)
    }

    override fun dispose() = uiScope.cancel()

    private companion object {
        val FILE_COLUMNS = arrayOf("Name", "Size", "Modified")
    }
}
