package dev.dockside.ide

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import dev.dockside.DataFolderMigration
import java.io.File

/** Moves the old `.tandem` folder to `.dockside` when a project opens (see [DataFolderMigration]). */
class DataFolderMigrationActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.basePath?.let { DataFolderMigration.migrate(File(it)) }
    }
}
