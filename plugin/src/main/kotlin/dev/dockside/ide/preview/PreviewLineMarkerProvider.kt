package dev.dockside.ide.preview

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import dev.dockside.device.DeviceManager
import dev.dockside.host.getInstance
import dev.dockside.preview.PreviewResult
import dev.dockside.preview.PreviewService
import kotlinx.coroutines.launch

/** A ▶ gutter icon on every `preview(...)` call from `dockside-preview`, showing it on the device. */
class PreviewLineMarkerProvider : LineMarkerProvider {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        // Markers belong on leaf elements: the `preview` identifier of the call.
        if (element.firstChild != null || element.text != "preview") return null
        val reference = element.parent as? JSReferenceExpression ?: return null
        if (reference.qualifier != null) return null
        val call = reference.parent as? JSCallExpression ?: return null
        if (call.methodExpression !== reference) return null
        val text = element.containingFile.text
        if (!text.contains("dockside-preview")) return null

        return LineMarkerInfo(
            element,
            element.textRange,
            AllIcons.Actions.Execute,
            { "Show this preview on the device" },
            { _, target -> show(target) },
            GutterIconRenderer.Alignment.LEFT,
            { "Show preview" },
        )
    }

    private fun show(element: PsiElement) {
        val project = element.project
        val file = element.containingFile?.virtualFile ?: return
        val document = PsiDocumentManager.getInstance(project).getDocument(element.containingFile) ?: return
        // The running app was bundled from the saved file.
        FileDocumentManager.getInstance().saveDocument(document)
        val line = document.getLineNumber(element.textRange.startOffset) + 1
        DeviceManager.getInstance(project).scope.launch {
            val result = PreviewService.getInstance(project).showAt(file.path, line)
            if (result is PreviewResult.Failed) {
                NotificationGroupManager.getInstance().getNotificationGroup("Dockside")
                    .createNotification("Could not show the preview", result.message, NotificationType.WARNING)
                    .notify(project)
            }
        }
    }
}
