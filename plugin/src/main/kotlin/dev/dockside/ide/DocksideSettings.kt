package dev.dockside.ide

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.core.settings.ProjectSettings

/** The core's [ProjectSettings], stored in the workspace file (machine-specific), as before the core existed. */
@Service(Service.Level.PROJECT)
@State(name = "DocksideSettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class DocksideSettings : PersistentStateComponent<ProjectSettings> {
    private var state = ProjectSettings()

    override fun getState(): ProjectSettings = state

    override fun loadState(state: ProjectSettings) {
        this.state = state.migrated()
    }

    companion object {
        fun getInstance(project: Project): DocksideSettings = project.service()
    }
}
