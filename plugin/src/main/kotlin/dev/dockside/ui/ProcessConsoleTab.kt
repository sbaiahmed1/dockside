package dev.dockside.ui

import com.intellij.execution.filters.TextConsoleBuilderFactory
import dev.dockside.core.process.ManagedProcess
import dev.dockside.ide.ManagedProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.JPanel

/**
 * A console that follows a changing process: each new process clears it and attaches. Until a
 * process exists it shows [placeholder]; a [note] (e.g. why there is no process) replaces the text.
 */
class ProcessConsoleTab(
    project: Project,
    process: StateFlow<ManagedProcess?>,
    parent: Disposable,
    placeholder: String? = null,
    note: StateFlow<String?>? = null,
) : JPanel(BorderLayout()), Disposable {
    private val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)

    init {
        Disposer.register(parent, this)
        Disposer.register(this, console)
        add(console.component, BorderLayout.CENTER)
        if (placeholder != null && process.value == null) {
            console.print(placeholder + "\n", com.intellij.execution.ui.ConsoleViewContentType.SYSTEM_OUTPUT)
        }
        if (note != null) scope.launch {
            note.filterNotNull().collect { text ->
                console.clear()
                console.print(text + "\n", com.intellij.execution.ui.ConsoleViewContentType.SYSTEM_OUTPUT)
            }
        }
        scope.launch {
            var attached: ManagedProcess? = null
            process.filterNotNull().collect { running ->
                if (running !== attached) {
                    attached = running
                    console.clear()
                    val handler = ManagedProcessHandler(running)
                    console.attachToProcess(handler)
                    handler.follow()
                }
            }
        }
    }

    override fun dispose() {
        scope.cancel()
    }
}
