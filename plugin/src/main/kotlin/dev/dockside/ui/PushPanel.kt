package dev.dockside.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.settings.PushService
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

/** The Push & Links tab: send notifications and deep links to the app, and keep them as presets. */
class PushPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val service = PushService.getInstance(project)
    // IntelliJ's UI dispatcher, non-modal: dialogs can be opened from these coroutines.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val presets = DefaultListModel<PushService.Preset>()
    private val list = JBList(presets)
    private val kind = ComboBox(arrayOf("push", "link"))
    private val name = JBTextField()
    private val title = JBTextField()
    private val body = JBTextField()
    private val data = JBTextArea("{}", 4, 30)
    private val url = JBTextField()
    private val status = JBLabel(" ").apply { border = JBUI.Borders.empty(4, 8) }

    init {
        Disposer.register(parent, this)
        service.presets().forEach(presets::addElement)
        list.cellRenderer = javax.swing.ListCellRenderer<PushService.Preset> { _, p, _, selected, _ ->
            JBLabel("${if (p.kind == "link") "🔗" else "🔔"} ${p.name}").apply {
                border = JBUI.Borders.empty(3, 6)
                isOpaque = selected
                if (selected) background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
            }
        }
        list.addListSelectionListener { list.selectedValue?.let(::load) }
        url.emptyText.text = service.scheme()?.let { "$it://path" } ?: "myapp://path"
        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent("Kind", kind)
            .addLabeledComponent("Name", name)
            .addLabeledComponent("Title", title)
            .addLabeledComponent("Body", body)
            .addLabeledComponent("Data (JSON)", JBScrollPane(data))
            .addLabeledComponent("Link", url)
            .addComponent(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                add(JButton("Send").apply { addActionListener { send() } })
                add(JButton("Save Preset").apply { addActionListener { save() } })
                add(JButton("Delete Preset").apply { addActionListener { delete() } })
            })
            .panel
        add(status, BorderLayout.NORTH)
        add(JBSplitter(false, 0.3f).apply {
            firstComponent = JBScrollPane(list)
            secondComponent = JBScrollPane(form.apply { border = JBUI.Borders.empty(8) })
        }, BorderLayout.CENTER)
    }

    private fun load(p: PushService.Preset) {
        kind.selectedItem = p.kind
        name.text = p.name
        title.text = p.title
        body.text = p.body
        data.text = p.data
        url.text = p.url
    }

    private fun current() = PushService.Preset(name.text.ifBlank { title.text.ifBlank { url.text } }, kind.selectedItem as String, title.text, body.text, data.text, url.text)

    private fun send() {
        val p = current()
        uiScope.launch {
            status.text = if (p.kind == "link") {
                if (p.url.isBlank()) "Type a link." else runCatching { service.openLink(p.url) }.fold({ "Opened ${p.url}" }, { "Could not open ${p.url}: ${it.message}" })
            } else {
                var sent = service.sendNotification(p.title, p.body, p.data)
                if (sent.notAllowed && askToAllow()) {
                    status.text = "Allowing notifications: the simulator restarts…"
                    val allowed = runCatching {
                        dev.dockside.settings.DeviceSettingsService.getInstance(project)
                            .setPermission(dev.dockside.settings.AppPermission.NOTIFICATIONS, dev.dockside.settings.PermissionAction.GRANT)
                    }
                    sent = allowed.fold(
                        { service.sendNotification(p.title, p.body, p.data) },
                        { PushService.Sent(false, "Could not allow notifications: ${it.message}") },
                    )
                }
                (if (sent.ok) "Sent: " else "Not sent: ") + sent.how
            }
        }
    }

    private fun askToAllow(): Boolean = Messages.showYesNoDialog(
        project,
        "The app is not allowed to show notifications on this simulator, so iOS refused the push.\n\n" +
            "Allow notifications and send again? The simulator restarts to apply it (about 30 seconds), and the app is launched again.",
        "Allow Notifications",
        "Allow and Send",
        "Cancel",
        null,
    ) == Messages.YES

    private fun save() {
        val p = current()
        val index = (0 until presets.size).firstOrNull { presets[it].name == p.name }
        if (index != null) presets.set(index, p) else presets.addElement(p)
        service.savePresets((0 until presets.size).map { presets[it] })
    }

    private fun delete() {
        val p = list.selectedValue ?: return
        if (Messages.showYesNoDialog(project, "Delete ${p.name}?", "Delete Preset", null) != Messages.YES) return
        presets.removeElement(p)
        service.savePresets((0 until presets.size).map { presets[it] })
    }

    override fun dispose() = uiScope.cancel()
}
