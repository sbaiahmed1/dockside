package dev.dockside.ui

import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import dev.dockside.device.DeviceManager
import dev.dockside.host.getInstance
import dev.dockside.recording.RecordingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File

/** Screenshot, record and instant-replay actions for the device toolbar. */
object RecordingActions {
    fun create(project: Project, scope: CoroutineScope): List<AnAction> {
        val service = RecordingService.getInstance(project)
        val hasFrames = { DeviceManager.getInstance(project).session.value?.frames?.value != null }

        val screenshot = object : DumbAwareAction("Screenshot", "Save a screenshot and copy it to the clipboard", DocksideIcons.Screenshot) {
            override fun actionPerformed(e: AnActionEvent) {
                // Straight to the system clipboard: the IDE's clipboard history keeps text only.
                service.currentImage()?.let { image ->
                    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(ImageTransferable(image), null) }
                }
                scope.launch { report(project, "Screenshot saved and copied") { service.screenshot() } }
            }
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = hasFrames() }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

        val record = object : ToggleAction("Record Screen", "Start or stop recording the device screen", DocksideIcons.Record) {
            override fun isSelected(e: AnActionEvent) = service.recording.value
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (state) {
                    runCatching { service.startRecording() }.onFailure { notify(project, "Could not record", it.message, NotificationType.WARNING) }
                } else {
                    scope.launch { report(project, "Recording saved") { service.stopRecording() } }
                }
            }
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabled = hasFrames() || service.recording.value
                val recording = service.recording.value
                e.presentation.text = if (recording) "Stop Recording" else "Record Screen"
                e.presentation.icon = if (recording) DocksideIcons.StopRecording else DocksideIcons.Record
            }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

        val replay = object : DumbAwareAction("Save Replay", "Save the last 30 seconds of the device screen as a video", DocksideIcons.Replay) {
            override fun actionPerformed(e: AnActionEvent) {
                scope.launch { report(project, "Replay saved (last 30 seconds)") { service.saveReplay() } }
            }
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = hasFrames() }
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }
        return listOf(screenshot, record, replay)
    }

    private suspend fun report(project: Project, title: String, produce: suspend () -> File) {
        runCatching { produce() }
            .onSuccess { file ->
                NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                    .createNotification(title, file.name, NotificationType.INFORMATION)
                    .addAction(NotificationAction.createSimpleExpiring(RevealFileAction.getActionName()) { RevealFileAction.openFile(file) })
                    .notify(project)
            }
            .onFailure { notify(project, "Could not save", it.message, NotificationType.WARNING) }
    }

    private fun notify(project: Project, title: String, message: String?, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
            .createNotification(title, message.orEmpty(), type).notify(project)
    }

    private class ImageTransferable(private val image: Image) : Transferable {
        override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
        override fun getTransferData(flavor: DataFlavor): Any =
            if (flavor == DataFlavor.imageFlavor) image else throw UnsupportedFlavorException(flavor)
    }
}
