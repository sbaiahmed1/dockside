package dev.dockside.ide

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.host.getInstance
import dev.dockside.inspector.ElementLocator
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge

/** The IDE half of "Follow Editor Cursor": finds the JSX tag under the cursor and hands it to [ElementLocator]. */
@Service(Service.Level.PROJECT)
class EditorCursorFollower(private val project: Project) {
    private var installed = false

    /** Starts listening to the editors' cursors (once per project). */
    fun install() {
        if (installed) return
        installed = true
        EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) = onCaret(event)
        }, project)
    }

    private fun onCaret(event: CaretEvent) {
        val locator = ElementLocator.getInstance(project)
        if (!locator.following) return
        val editor = event.editor
        if (editor.project != project) return
        // Nothing to select without the app: skip reading the file's structure.
        if (RuntimeBridge.getInstance(project).state.value !is BridgeState.Connected) return
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        if (file.extension?.lowercase() !in setOf("js", "jsx", "ts", "tsx")) return
        val offset = editor.caretModel.offset
        // The JSX tag under the cursor; reading the file's structure needs IntelliJ's read lock.
        val (tagName, start) = runReadAction {
            val psi = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) ?: return@runReadAction null
            val tag = PsiTreeUtil.getParentOfType(psi.findElementAt(offset), XmlTag::class.java, false) ?: return@runReadAction null
            tag.name to tag.textRange.startOffset
        } ?: return
        val line = editor.document.getLineNumber(start)
        val column = start - editor.document.getLineStartOffset(line)
        locator.tagAtCursor(file.path, tagName, line, column)
    }

    companion object {
        fun getInstance(project: Project): EditorCursorFollower = project.service()
    }
}
