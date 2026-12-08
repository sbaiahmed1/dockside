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

/** The core's file watching on IntelliJ's file system events. */
class IntellijFileWatcher(private val project: Project) : dev.dockside.core.host.FileWatcher {
    override fun watchNames(scope: kotlinx.coroutines.CoroutineScope, dir: () -> java.io.File?, onChange: () -> Unit) {
        project.messageBus.connect(scope).subscribe(
            com.intellij.openapi.vfs.VirtualFileManager.VFS_CHANGES,
            object : com.intellij.openapi.vfs.newvfs.BulkFileListener {
                override fun after(events: List<com.intellij.openapi.vfs.newvfs.events.VFileEvent>) {
                    val path = dir()?.path ?: return
                    val changed = events.any { e ->
                        (e is com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent || e is com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent ||
                            e is com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent ||
                            (e is com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent && e.propertyName == com.intellij.openapi.vfs.VirtualFile.PROP_NAME)) &&
                            e.path.startsWith(path)
                    }
                    if (changed) onChange()
                }
            },
        )
    }
}
