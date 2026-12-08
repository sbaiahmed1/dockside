package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.dockside.eas.EasService
import dev.dockside.host.getInstance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.DefaultListModel
import javax.swing.JPanel

/** The EAS tab: the project's builds and updates on Expo Application Services. */
class EasPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = EasService.getInstance(project)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val builds = DefaultListModel<EasService.Build>()
    private val updates = DefaultListModel<EasService.Update>()
    private val status = JBLabel("Refresh to read the project's builds and updates (needs an Expo account).").apply { border = JBUI.Borders.empty(4, 8) }

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideEas", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Refresh", "Read the builds and updates from EAS", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
            })
            add(object : DumbAwareAction("Start Build…", "Build the app on EAS", AllIcons.Actions.Compile) {
                override fun actionPerformed(e: AnActionEvent) {
                    val platform = Messages.showEditableChooseDialog("Platform:", "Start EAS Build", null, arrayOf("ios", "android", "all"), "ios", null) ?: return
                    val profiles = service.profiles().ifEmpty { listOf("development", "preview", "production") }
                    val profile = Messages.showEditableChooseDialog("Build profile (eas.json):", "Start EAS Build", null, profiles.toTypedArray(), profiles.first(), null) ?: return
                    uiScope.launch {
                        status.text = "Starting the $platform build ($profile)…"
                        status.text = when (val r = service.startBuild(platform, profile)) {
                            is EasService.Result.Ok -> "Started: ${r.value.joinToString { "${it.platform} ${it.id.take(8)}" }}".also { refresh() }
                            is EasService.Result.Failed -> r.message
                        }
                    }
                }
            })
            add(object : DumbAwareAction("Publish Update…", "Publish the JavaScript as an over-the-air update (EAS Update)", AllIcons.Actions.Upload) {
                override fun actionPerformed(e: AnActionEvent) {
                    val branch = Messages.showInputDialog(project, "Branch:", "Publish EAS Update", null, "preview", null) ?: return
                    val message = Messages.showInputDialog(project, "Message:", "Publish EAS Update", null) ?: return
                    uiScope.launch {
                        status.text = "Publishing to $branch…"
                        status.text = when (val r = service.publishUpdate(branch, message)) {
                            is EasService.Result.Ok -> "Published ${r.value.size} update(s) to $branch.".also { refresh() }
                            is EasService.Result.Failed -> r.message
                        }
                    }
                }
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        val buildList = JBList(builds).apply {
            emptyText.text = "No builds"
            cellRenderer = javax.swing.ListCellRenderer<EasService.Build> { _, b, _, selected, _ ->
                JBLabel("<html><b>${b.platform}</b> ${b.profile.orEmpty()} · ${b.status}${b.appVersion?.let { " · $it" }.orEmpty()} · ${b.createdAt?.take(16)?.replace('T', ' ').orEmpty()}" +
                    (b.error?.let { "<br>&nbsp;&nbsp;$it" }.orEmpty()) + "</html>").apply {
                    border = JBUI.Borders.empty(2, 6)
                    isOpaque = selected
                    if (selected) background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
                }
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    if (e.clickCount == 2) selectedValue?.artifact?.let { com.intellij.ide.BrowserUtil.browse(it) }
                }
            })
            toolTipText = "Double-click to download a finished build"
        }
        val updateList = JBList(updates).apply {
            emptyText.text = "No updates"
            cellRenderer = javax.swing.ListCellRenderer<EasService.Update> { _, u, _, selected, _ ->
                JBLabel("${u.branch.orEmpty()} · ${u.message.orEmpty()} · ${u.platform.orEmpty()} · runtime ${u.runtimeVersion.orEmpty()} · ${u.createdAt?.take(16)?.replace('T', ' ').orEmpty()}").apply {
                    border = JBUI.Borders.empty(2, 6)
                    isOpaque = selected
                    if (selected) background = com.intellij.util.ui.UIUtil.getListSelectionBackground(true)
                }
            }
        }
        setContent(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.NORTH)
            add(JBSplitter(true, 0.6f).apply {
                firstComponent = JBScrollPane(buildList)
                secondComponent = JBScrollPane(updateList)
            }, BorderLayout.CENTER)
        })
    }

    fun refresh() {
        uiScope.launch {
            status.text = "Reading from EAS…"
            val account = service.whoami()
            if (account == null) {
                status.text = "Not logged in to Expo: run `npx eas-cli login` in a terminal, then refresh."
                return@launch
            }
            builds.clear()
            updates.clear()
            when (val b = service.builds()) {
                is EasService.Result.Ok -> b.value.forEach(builds::addElement)
                is EasService.Result.Failed -> status.text = b.message
            }
            when (val u = service.updates()) {
                is EasService.Result.Ok -> u.value.forEach(updates::addElement)
                is EasService.Result.Failed -> if (builds.isEmpty) status.text = u.message
            }
            if (status.text == "Reading from EAS…") status.text = "Logged in as $account · ${builds.size()} builds · ${updates.size()} updates"
        }
    }

    override fun dispose() = uiScope.cancel()
}
