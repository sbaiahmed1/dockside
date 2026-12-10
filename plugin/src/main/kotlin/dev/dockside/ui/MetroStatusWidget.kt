package dev.dockside.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.CustomStatusBarWidget
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.dockside.host.getInstance
import dev.dockside.project.MetroService
import dev.dockside.project.MetroState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent

/** What the Metro widget shows: hidden while no bundler runs (as the VS Code extension's Metro item). */
internal data class MetroWidgetView(val kind: Kind, val text: String, val tooltip: String) {
    enum class Kind { RUNNING, STARTING, FAILED }

    companion object {
        private const val CLICK = "Click to show the Metro output."

        /** [external]: the bundler was started outside Dockside and is reused; [note] says so. */
        fun of(state: MetroState, external: Boolean, note: String?): MetroWidgetView? = when (state) {
            MetroState.Stopped -> null
            is MetroState.Starting -> MetroWidgetView(Kind.STARTING, "Metro :${state.port}", "Metro starting on port ${state.port}.\n$CLICK")
            is MetroState.Running -> MetroWidgetView(Kind.RUNNING, "Metro :${state.port}",
                if (external) "Metro on port ${state.port}, started outside Dockside: Stop leaves it running.\n${note ?: CLICK}"
                else "Metro on port ${state.port}.\n$CLICK")
            is MetroState.Failed -> MetroWidgetView(Kind.FAILED, "Metro", "Metro failed: ${state.message.ifBlank { "see its output" }}.\n$CLICK")
        }
    }
}

/** The bundler in the status bar: its port while it runs; a click opens the Metro tab of the Dockside window. */
class MetroStatusWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = ID
    override fun getDisplayName(): String = "Dockside Metro"
    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = MetroStatusWidget(project, scope)

    companion object {
        const val ID = "dev.dockside.metro"
    }
}

private class MetroStatusWidget(private val project: Project, scope: CoroutineScope) : CustomStatusBarWidget {
    private val label = JBLabel().apply {
        isVisible = false
        border = JBUI.Borders.empty(0, 4)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = DeviceWindow.showTab(project, "Metro")
        })
    }

    init {
        val metro = MetroService.getInstance(project)
        scope.launch(Dispatchers.EDT) {
            // The process is null for a bundler started outside Dockside, as in the daemon's MetroStatus.
            combine(metro.state, metro.process, metro.note) { state, process, note -> MetroWidgetView.of(state, process == null, note) }
                .collect { view ->
                    label.isVisible = view != null
                    if (view == null) return@collect
                    label.text = view.text
                    label.toolTipText = view.tooltip.replace("\n", "<br>").let { "<html>$it</html>" }
                    label.icon = when (view.kind) {
                        MetroWidgetView.Kind.RUNNING -> AllIcons.Actions.Execute
                        MetroWidgetView.Kind.STARTING -> AnimatedIcon.Default.INSTANCE
                        MetroWidgetView.Kind.FAILED -> AllIcons.General.Warning
                    }
                }
        }
    }

    override fun ID(): String = MetroStatusWidgetFactory.ID
    override fun getComponent(): JComponent = label
}
