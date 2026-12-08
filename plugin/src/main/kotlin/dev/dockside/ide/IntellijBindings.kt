package dev.dockside.ide

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import dev.dockside.core.host.NodeLocator
import dev.dockside.core.host.NoticeAction
import dev.dockside.core.host.NoticeLevel
import dev.dockside.core.host.Notifier
import dev.dockside.core.host.UiRequests

/** The core's notices as balloons of the "Dockside" notification group. */
class IntellijNotifier(private val project: Project) : Notifier {
    override fun notify(title: String, text: String, level: NoticeLevel, actions: List<NoticeAction>) {
        val type = when (level) {
            NoticeLevel.INFO -> NotificationType.INFORMATION
            NoticeLevel.WARNING -> NotificationType.WARNING
            NoticeLevel.ERROR -> NotificationType.ERROR
        }
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("Dockside").createNotification(title, text, type)
        for (a in actions) notification.addAction(NotificationAction.createSimpleExpiring(a.label) { a.run() })
        notification.notify(project)
    }
}

/** The core's UI requests, made of the device window (on the UI thread). */
class IntellijUiRequests(private val project: Project) : UiRequests {
    override fun showTab(title: String) {
        ApplicationManager.getApplication().invokeLater({ dev.dockside.ui.DeviceWindow.showTab(project, title) }, project.disposed)
    }
}

/** The Node interpreter of Settings | Languages & Frameworks | Node.js. */
class IntellijNodeLocator(private val project: Project) : NodeLocator {
    // Read reflectively: the accessor is not part of the published API surface.
    override fun configuredNode(): String? = runCatching {
        val manager = Class.forName(
            "com.intellij.javascript.nodejs.interpreter.NodeJsInterpreterManager", true, javaClass.classLoader,
        ).getMethod("getInstance", Project::class.java).invoke(null, project)
        manager.javaClass.getMethod("getInterpreterSystemDependentPath").invoke(manager) as String?
    }.getOrNull()
}
