package dev.dockside.ui

import com.intellij.ide.dnd.DnDSupport
import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import dev.dockside.host.getInstance
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.swing.JComponent

/** Files dropped on the device screen, from the Finder or the Project view, go to the device. */
internal object DeviceDrop {
    fun install(project: Project, screen: JComponent, parent: Disposable, scope: CoroutineScope, status: (String) -> Unit) {
        DnDSupport.createBuilder(screen)
            .enableAsNativeTarget()
            .setDisposableParent(parent)
            .setTargetChecker { event ->
                val files = files(event.attachedObject).isNotEmpty()
                event.setDropPossible(files, if (files) "Add to the device" else null)
                !files
            }
            .setDropHandler { event -> send(project, scope, files(event.attachedObject), status) }
            .install()
    }

    internal fun files(dragged: Any?): List<File> = FileCopyPasteUtil.getFileListFromAttachedObject(dragged)

    fun send(project: Project, scope: CoroutineScope, files: List<File>, status: (String) -> Unit) {
        if (files.isEmpty()) return
        status("Adding ${files.singleOrNull()?.name ?: "${files.size} files"} to the device…")
        scope.launch {
            val said = try {
                DeviceSettingsService.getInstance(project).sendFiles(files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            withContext(Dispatchers.EDT) { status(said) }
        }
    }
}
