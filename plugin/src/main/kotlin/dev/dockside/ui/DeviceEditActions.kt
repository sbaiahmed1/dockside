package dev.dockside.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import dev.dockside.device.EditKey
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import javax.swing.JComponent

/** The IDE's Select All, Copy, Cut and Paste shortcuts on the device screen: they act in the app, with the Mac's clipboard. */
internal class DeviceEditAction(
    private val key: EditKey,
    private val scope: CoroutineScope,
    private val edit: suspend (EditKey, String) -> DeviceSettingsService.Edited,
    private val status: (String) -> Unit,
) : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val text = if (key == EditKey.PASTE) CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor).orEmpty() else ""
        scope.launch {
            val done = edit(key, text)
            withContext(Dispatchers.EDT) {
                done.text?.let {
                    CopyPasteManager.getInstance().setContents(StringSelection(it))
                    status("Copied from the device (${it.length} characters)")
                }
                done.problem?.let(status)
            }
        }
    }

    companion object {
        private val IDE_ACTIONS = mapOf(
            EditKey.SELECT_ALL to IdeActions.ACTION_SELECT_ALL, EditKey.COPY to IdeActions.ACTION_COPY,
            EditKey.CUT to IdeActions.ACTION_CUT, EditKey.PASTE to IdeActions.ACTION_PASTE,
        )

        fun install(
            screen: JComponent, parent: Disposable, scope: CoroutineScope,
            edit: suspend (EditKey, String) -> DeviceSettingsService.Edited, status: (String) -> Unit,
        ) = IDE_ACTIONS.forEach { (key, id) ->
            val shortcuts = ActionManager.getInstance().getAction(id).shortcutSet
            DeviceEditAction(key, scope, edit, status).registerCustomShortcutSet(shortcuts, screen, parent)
        }
    }
}
