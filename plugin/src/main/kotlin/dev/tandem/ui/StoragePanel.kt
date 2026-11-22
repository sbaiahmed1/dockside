package dev.tandem.ui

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
import dev.tandem.storage.StorageService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

/** The Storage tab: the app's Async Storage, MMKV, SecureStore and SQLite databases, viewed and edited. */
class StoragePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = StorageService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())

    /** What the picker shows: a key-value store, or a database. */
    private sealed interface Source {
        data class KeyValue(val store: StorageService.Store) : Source {
            override fun toString() = "${store.label} (${store.entries.size})"
        }
        data class Database(val name: String) : Source {
            override fun toString() = "SQLite · $name"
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

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("TandemStorage", DefaultActionGroup().apply {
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
        }, true)
        toolbar.targetComponent = this
        setToolbar(JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(picker, BorderLayout.CENTER)
        })
        picker.addActionListener { showSource() }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            add(sqlRow, BorderLayout.SOUTH)
        })
        table.emptyText.text = "Refresh to read the app's storage"
        showSource()
    }

    fun refresh() {
        uiScope.launch {
            val contents = runCatching { service.list() }.getOrNull()
            if (contents == null) {
                status.text = "The app is not connected, or its storage could not be read."
                return@launch
            }
            val selected = picker.selectedItem?.toString()?.substringBefore(" (")
            val model = picker.model as DefaultComboBoxModel<Source>
            model.removeAllElements()
            contents.stores.forEach { model.addElement(Source.KeyValue(it)) }
            contents.databases.forEach { model.addElement(Source.Database(it)) }
            (0 until model.size).firstOrNull { model.getElementAt(it).toString().substringBefore(" (") == selected }?.let { picker.selectedIndex = it }
            status.text = if (model.size == 0) "No Async Storage, MMKV, SecureStore or expo-sqlite in the app." else ""
            showSource()
        }
    }

    private fun showSource() {
        when (val source = picker.selectedItem as? Source) {
            is Source.KeyValue -> {
                sqlRow.isVisible = false
                table.model = DefaultTableModel(source.store.entries.map { arrayOf(it.key, it.value ?: "(null)", it.type.orEmpty()) }.toTypedArray(), arrayOf("Key", "Value", "Type"))
            }
            is Source.Database -> {
                sqlRow.isVisible = true
                if (sql.text.isBlank()) sql.text = "SELECT name, type FROM sqlite_master WHERE type IN ('table', 'view')"
                runSql()
            }
            null -> table.model = DefaultTableModel()
        }
    }

    private fun runSql() {
        val db = (picker.selectedItem as? Source.Database)?.name ?: return
        val text = sql.text.trim().ifEmpty { return }
        uiScope.launch {
            runCatching { service.query(db, text) }
                .onSuccess { r ->
                    if (r.changes != null) {
                        status.text = "${r.changes} row(s) changed"
                        table.model = DefaultTableModel()
                    } else {
                        status.text = "${r.rows.size} row(s)"
                        table.model = DefaultTableModel(r.rows.map { row -> row.map { it ?: "NULL" }.toTypedArray<Any>() }.toTypedArray(), r.columns.toTypedArray())
                    }
                }
                .onFailure { status.text = "SQL error: ${it.message}" }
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
        val value = Messages.showMultilineInputDialog(project, "Value of $key:", store.label, current, null, null) ?: return
        uiScope.launch {
            service.set(store, key, value)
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

    override fun dispose() = uiScope.cancel()
}
