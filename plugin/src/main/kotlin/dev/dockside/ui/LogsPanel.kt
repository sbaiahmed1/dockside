package dev.dockside.ui

import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import dev.dockside.host.getInstance
import dev.dockside.logs.ErrorReport
import dev.dockside.logs.LogEntry
import dev.dockside.logs.LogLevel
import dev.dockside.logs.LogService
import dev.dockside.project.AppRunner
import dev.dockside.router.RouterService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.datatransfer.StringSelection
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/** JavaScript logs with links to the source line that logged them. */
class LogsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true), Disposable {
    private val service = LogService.getInstance(project)
    internal val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).apply { setViewer(true) }.console
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val time = SimpleDateFormat("HH:mm:ss.SSS")
    private var minimumLevel = LogLevel.DEBUG
    private var showTimestamps = false

    init {
        Disposer.register(parent, this)
        Disposer.register(this, console)
        setContent(console.component)
        val toolbar = ActionManager.getInstance().createActionToolbar("DocksideLogs", actions(), true)
        toolbar.targetComponent = console.component
        setToolbar(toolbar.component)
        rerender()
        scope.launch { service.entries.collect { if (it.level >= minimumLevel) print(it) } }
        scope.launch { service.cleared.collect { console.clear() } }
    }

    private fun rerender() {
        console.clear()
        service.snapshot().filter { it.level >= minimumLevel }.forEach(::print)
    }

    private fun print(entry: LogEntry) {
        val type = when (entry.level) {
            LogLevel.ERROR -> ConsoleViewContentType.ERROR_OUTPUT
            LogLevel.WARN -> ConsoleViewContentType.LOG_WARNING_OUTPUT
            LogLevel.DEBUG -> ConsoleViewContentType.LOG_DEBUG_OUTPUT
            else -> ConsoleViewContentType.NORMAL_OUTPUT
        }
        if (showTimestamps) console.print(time.format(Date(entry.timestamp)) + " ", ConsoleViewContentType.LOG_DEBUG_OUTPUT)
        console.print(entry.text, type)
        val location = entry.location
        if (location != null) {
            val file = LocalFileSystem.getInstance().findFileByPath(location.file)
            console.print("  ", type)
            val label = "${File(location.file).name}:${location.line}"
            if (file != null) {
                console.printHyperlink(label, OpenFileHyperlinkInfo(project, file, (location.line - 1).coerceAtLeast(0), location.column))
            } else {
                console.print(label, ConsoleViewContentType.LOG_DEBUG_OUTPUT)
            }
        }
        if (entry.level == LogLevel.ERROR) {
            console.print("  ", type)
            console.printHyperlink("Copy error", HyperlinkInfo { copyError(entry) })
            console.print(" · ", ConsoleViewContentType.LOG_DEBUG_OUTPUT)
            console.printHyperlink("Fix in chat", HyperlinkInfo { fixInChat(entry) })
        }
        console.print("\n", type)
        if (entry.level == LogLevel.ERROR) {
            entry.stack.filter { it.isProjectSource }.drop(1).take(8).forEach { frame ->
                console.print("    at ${frame.functionName} ", ConsoleViewContentType.LOG_DEBUG_OUTPUT)
                val file = LocalFileSystem.getInstance().findFileByPath(frame.file)
                val label = "${File(frame.file).name}:${frame.line}"
                if (file != null) console.printHyperlink(label, OpenFileHyperlinkInfo(project, file, frame.line - 1, frame.column))
                else console.print(label, ConsoleViewContentType.LOG_DEBUG_OUTPUT)
                console.print("\n", ConsoleViewContentType.LOG_DEBUG_OUTPUT)
            }
        }
    }

    private fun lastError(): LogEntry? = service.snapshot().lastOrNull { it.level == LogLevel.ERROR }

    private fun report(entry: LogEntry, prompt: Boolean): String {
        val root = AppRunner.getInstance(project).app?.root
        val route = RouterService.getInstance(project).current.value?.display
        return if (prompt) ErrorReport.fixPrompt(entry, root, route) else ErrorReport.text(entry, root, route)
    }

    private fun tell(text: String) {
        WindowManager.getInstance().getStatusBar(project)?.info = text
    }

    private fun copyError(entry: LogEntry) {
        CopyPasteManager.getInstance().setContents(StringSelection(report(entry, prompt = false)))
        tell("Dockside: error copied")
    }

    /**
     * The JetBrains AI chat has no public way to fill in a request, so it goes on the clipboard and the chat
     * (`air.chat`, when installed) opens to paste it in.
     */
    private fun fixInChat(entry: LogEntry) {
        CopyPasteManager.getInstance().setContents(StringSelection(report(entry, prompt = true)))
        val chat = ToolWindowManager.getInstance(project).getToolWindow(AI_CHAT)
        if (chat != null) {
            chat.activate(null)
            tell("Dockside: a request to fix the error is on the clipboard. Paste it into the chat.")
        } else {
            tell("Dockside: a request to fix the error is on the clipboard. Paste it into your AI chat.")
        }
    }

    private fun actions() = DefaultActionGroup().apply {
        add(object : DumbAwareAction("Clear Logs", null, AllIcons.Actions.GC) {
            override fun actionPerformed(e: AnActionEvent) = service.clear()
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        })
        addSeparator()
        add(object : DumbAwareAction("Copy Last Error", "Copy the latest error, its project frames and the screen", AllIcons.Actions.Copy) {
            override fun actionPerformed(e: AnActionEvent) { lastError()?.let(::copyError) }
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = lastError() != null }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction("Fix Last Error in Chat", "Put a request to fix the latest error on the clipboard and open the AI chat", AllIcons.Actions.IntentionBulb) {
            override fun actionPerformed(e: AnActionEvent) { lastError()?.let(::fixInChat) }
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = lastError() != null }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        addSeparator()
        // One choice among levels: a dropdown showing the current one.
        add(object : com.intellij.openapi.actionSystem.ex.ComboBoxAction(), com.intellij.openapi.project.DumbAware {
            override fun createPopupActionGroup(button: javax.swing.JComponent, dataContext: com.intellij.openapi.actionSystem.DataContext) =
                DefaultActionGroup().apply {
                    for (level in listOf(LogLevel.DEBUG, LogLevel.INFO, LogLevel.WARN, LogLevel.ERROR)) {
                        add(object : ToggleAction(levelLabel(level)) {
                            override fun isSelected(e: AnActionEvent) = minimumLevel == level
                            override fun setSelected(e: AnActionEvent, state: Boolean) {
                                minimumLevel = level
                                rerender()
                            }
                            override fun getActionUpdateThread() = ActionUpdateThread.EDT
                        })
                    }
                }

            override fun update(e: AnActionEvent) {
                e.presentation.text = "Show: ${levelLabel(minimumLevel)}"
                e.presentation.description = "Which log levels to show"
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        addSeparator()
        add(object : ToggleAction("Show Timestamps", null, AllIcons.Vcs.History) {
            override fun isSelected(e: AnActionEvent) = showTimestamps
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                showTimestamps = state
                rerender()
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
    }

    private fun levelLabel(level: LogLevel) = when (level) {
        LogLevel.DEBUG -> "All levels"
        LogLevel.INFO -> "Info and above"
        LogLevel.WARN -> "Warnings and errors"
        else -> "Errors only"
    }

    override fun dispose() {
        scope.cancel()
    }

    private companion object {
        /** The JetBrains AI chat's tool window (the bundled `com.intellij.air` plugin). */
        const val AI_CHAT = "air.chat"
    }
}
