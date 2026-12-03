package dev.dockside.health

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction

/** Tools → Upgrade Expo / React Native…: the Dockside window's Health tab, with the newer versions listed. */
class UpgradeAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        dev.dockside.ui.DeviceWindow.showTab(project, "Health")
        HealthService.getInstance(project).checkVersions()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
