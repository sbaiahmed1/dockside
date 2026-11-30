package dev.dockside

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import java.io.File

/**
 * The plugin was called Tandem and kept its project data (baselines, size history, tours, designs) in
 * `.tandem`. On opening a project, that folder becomes `.dockside` when there is none yet.
 */
class DataFolderMigration : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.basePath?.let { migrate(File(it)) }
    }

    companion object {
        fun migrate(root: File): Boolean {
            val old = File(root, ".tandem")
            val new = File(root, ".dockside")
            if (!old.isDirectory || new.exists()) return false
            return old.renameTo(new)
        }
    }
}
