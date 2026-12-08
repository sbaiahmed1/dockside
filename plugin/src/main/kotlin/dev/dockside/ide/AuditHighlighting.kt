package dev.dockside.ide

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.project.Project
import dev.dockside.a11y.AccessibilityService
import dev.dockside.host.dockside
import dev.dockside.host.getInstance
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Re-highlights the editors when an audit's issue locations change (AuditIssueAnnotator shows them). */
object AuditHighlighting {
    private val following = ConcurrentHashMap.newKeySet<Project>()

    fun follow(project: Project) {
        if (!following.add(project)) return
        val ctx = project.dockside
        ctx.onClose { following.remove(project) }
        ctx.scope.launch {
            AccessibilityService.getInstance(ctx).locations.drop(1).collect {
                if (!project.isDisposed) DaemonCodeAnalyzer.getInstance(project).restart()
            }
        }
    }
}
