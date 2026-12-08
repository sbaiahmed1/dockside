package dev.dockside.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.l10n.LocalizationService
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JPanel

/** The Localization tab: the app's language, untranslated text and layouts with longer text (Screen), and its translation files (Translations). */
class LocalizationPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val service = LocalizationService.getInstance(project)
    private val settings = DeviceSettingsService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val language = ComboBox(arrayOf("fr-FR", "de-DE", "es-ES", "it-IT", "pt-BR", "ar-SA", "he-IL", "ja-JP", "zh-CN", "ru-RU")).apply { isEditable = true }
    private val results = DefaultListModel<String>()
    private val status = JBLabel("Checks the screen shown on the device.").apply { border = JBUI.Borders.empty(4, 8) }

    init {
        Disposer.register(parent, this)
        fun button(text: String, action: suspend () -> Unit) = JButton(text).apply {
            addActionListener { uiScope.launch { runCatching { action() }.onFailure { status.text = "Failed: ${it.message}" } } }
        }
        val pseudo = JBCheckBox("Pseudo-localize the screen").apply {
            toolTipText = "Accented, 40% longer text on the device (until unchecked)"
            addActionListener { uiScope.launch { service.setPseudo(isSelected) } }
        }
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(JBLabel("Language"))
            add(language)
            add(button("Switch Language") {
                settings.setLocale(language.selectedItem as String)
                status.text = "The app now runs in ${language.selectedItem}."
            })
            add(button("System Language") {
                settings.resetLocale()
                status.text = "The app follows the system's language again."
            })
            add(button("Find Untranslated Text") {
                status.text = "Comparing the screen in ${language.selectedItem} with now (the app restarts twice)…"
                val same = service.untranslated(language.selectedItem as String)
                results.clear()
                same.forEach { results.addElement("Not translated: \"$it\"") }
                status.text = if (same.isEmpty()) "Every text of the screen changes in ${language.selectedItem}." else "${same.size} text(s) stay the same in ${language.selectedItem}."
            })
            add(button("Check Layout (Pseudo)") {
                status.text = "Lengthening every text by 40%…"
                val issues = service.pseudoLayout()
                results.clear()
                issues.forEach { results.addElement("${it.title}: ${it.message.removePrefix(LocalizationService.CONTEXT + ": ")}") }
                status.text = if (issues.isEmpty()) "No text is cut off or overlaps with 40% longer text." else "${issues.size} problem(s) with longer text."
            })
            add(pseudo)
        }
        val screen = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(bar, BorderLayout.NORTH)
                add(status, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(JBScrollPane(JBList(results).apply { emptyText.text = "Results appear here" }), BorderLayout.CENTER)
        }
        add(com.intellij.ui.components.JBTabbedPane().apply {
            addTab("Screen", screen)
            addTab("Translations", TranslationsView(project, this@LocalizationPanel))
        }, BorderLayout.CENTER)
    }

    override fun dispose() = uiScope.cancel()
}
