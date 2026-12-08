package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.dockside.health.NewArchitecture
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import dev.dockside.project.AppRunner
import dev.dockside.project.RnProjectDetector
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.awt.BorderLayout
import javax.swing.DefaultListModel
import javax.swing.JPanel

/** The New Arch tab: what the app runs, what the project asks for, its libraries and old APIs in its code. */
class ArchitecturePanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.EDT + com.intellij.openapi.application.ModalityState.nonModal().asContextElement())
    private val summary = JBLabel().apply { border = JBUI.Borders.empty(6, 8) }
    private val libraries = DefaultListModel<NewArchitecture.Library>()
    private val uses = DefaultListModel<NewArchitecture.LegacyUse>()

    init {
        Disposer.register(parent, this)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideArchitecture", DefaultActionGroup().apply {
            add(object : DumbAwareAction("Check Again", "Read the project and ask the running app again", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = refresh()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
            })
        }, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        val libraryList = JBList(libraries).apply {
            emptyText.text = "No library with native code"
            cellRenderer = object : ColoredListCellRenderer<NewArchitecture.Library>() {
                override fun customizeCellRenderer(list: javax.swing.JList<out NewArchitecture.Library>, value: NewArchitecture.Library, index: Int, selected: Boolean, hasFocus: Boolean) {
                    icon = if (value.support.ok) AllIcons.General.InspectionsOK else AllIcons.General.Warning
                    append(value.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    value.version?.let { append(" $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    append("  ${value.support.label}", if (value.support.ok) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
            }
        }
        val useList = JBList(uses).apply {
            emptyText.text = "No old-architecture API in the app's code"
            cellRenderer = object : ColoredListCellRenderer<NewArchitecture.LegacyUse>() {
                override fun customizeCellRenderer(list: javax.swing.JList<out NewArchitecture.LegacyUse>, value: NewArchitecture.LegacyUse, index: Int, selected: Boolean, hasFocus: Boolean) {
                    icon = AllIcons.General.Warning
                    append(value.api, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${value.file.name}:${value.line}", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES)
                    toolTipText = value.message
                }
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent) {
                    val use = selectedValue ?: return
                    LocalFileSystem.getInstance().findFileByIoFile(use.file)?.let { OpenFileDescriptor(project, it, use.line - 1, use.column).navigate(true) }
                }
            })
        }
        fun section(title: String, body: javax.swing.JComponent) = JPanel(BorderLayout()).apply {
            add(JBLabel(title).apply { border = JBUI.Borders.empty(4, 8); font = com.intellij.util.ui.JBFont.label().asBold() }, BorderLayout.NORTH)
            add(JBScrollPane(body), BorderLayout.CENTER)
        }
        setContent(JPanel(BorderLayout()).apply {
            add(summary, BorderLayout.NORTH)
            add(OnePixelSplitter(true, "dockside.archSplit", 0.55f).apply {
                firstComponent = section("Libraries with native code", libraryList)
                secondComponent = section("Old-architecture APIs in the app's code (click to open)", useList)
            }, BorderLayout.CENTER)
        })
        addHierarchyListener { if (it.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) refresh() }
    }

    private fun refresh() {
        uiScope.launch {
            val root = (AppRunner.getInstance(project).app ?: RnProjectDetector.detect(project.dockside))?.root ?: run {
                summary.text = "No React Native app in this project."
                return@launch
            }
            val (config, libs, legacy) = withContext(Dispatchers.IO) {
                Triple(NewArchitecture.config(root), NewArchitecture.libraries(root), NewArchitecture.legacyUses(root))
            }
            val running = runCatching { RuntimeBridge.getInstance(project).call("archInfo") }.getOrNull() as? JsonObject
            libraries.clear()
            libs.sortedWith(compareBy({ it.support.ok }, { it.name })).forEach(libraries::addElement)
            uses.clear()
            legacy.forEach(uses::addElement)
            summary.text = "<html>" + listOf(
                runningLine(running),
                configLine(config),
                libs.count { !it.support.ok }.let { n -> if (n == 0) "All ${libs.size} libraries with native code support the New Architecture." else "<b>$n of ${libs.size}</b> libraries with native code only run through the interop layer." },
                if (legacy.isEmpty()) "No old-architecture API in the app's code." else "<b>${legacy.size}</b> uses of old-architecture APIs in the app's code.",
            ).joinToString("<br>") + "</html>"
        }
    }

    private fun runningLine(info: JsonObject?): String {
        if (info == null) return "The app is not running: run it to see what it uses."
        fun on(key: String) = (info[key] as? JsonPrimitive)?.booleanOrNull == true
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        val version = (info["reactNative"] as? JsonPrimitive)?.contentOrNull
        return "Running${version?.let { " React Native $it" }.orEmpty()}: Fabric ${mark(on("fabric"))} · TurboModules ${mark(on("turboModules"))} · Bridgeless ${mark(on("bridgeless"))}"
    }

    private fun configLine(config: NewArchitecture.Config): String = when {
        config.alwaysOn -> "React Native ${config.reactNative}: the old architecture was removed in 0.82, the New Architecture is always on."
        config.disabledSomewhere.isNotEmpty() -> "<b>Turned off in ${config.disabledSomewhere.joinToString { it.where }}</b> (React Native ${config.reactNative ?: "?"})."
        else -> "React Native ${config.reactNative ?: "?"}: the New Architecture is on" + (if (config.settings.isEmpty()) " (its default)." else ".")
    }

    override fun dispose() = uiScope.cancel()
}
