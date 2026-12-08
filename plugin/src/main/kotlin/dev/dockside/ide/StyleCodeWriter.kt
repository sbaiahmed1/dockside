package dev.dockside.ide

import com.intellij.lang.javascript.psi.JSArrayLiteralExpression
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.cdp.StackFrame

/**
 * Writes style changes made on the device back to the JSX that creates the element: an inline style object, a
 * StyleSheet.create entry, or a new style. The IDE half of StyleService (it edits code through PSI).
 */
@Service(Service.Level.PROJECT)
class StyleCodeWriter(private val project: Project) {
    /**
     * Writes [changes] (property → JS value text, null to remove) into the JSX at [location]. Returns
     * what was edited, or null when the element's style could not be found in the code.
     */
    suspend fun writeToCode(location: StackFrame, changes: Map<String, String?>): String? {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByPath(location.file) ?: return null
        return com.intellij.openapi.application.writeIntentReadAction {
            var result: String? = null
            WriteCommandAction.runWriteCommandAction(project, "Write Style", null, {
                val psi = PsiManager.getInstance(project).findFile(vf) ?: return@runWriteCommandAction
                val documents = PsiDocumentManager.getInstance(project)
                val document = documents.getDocument(psi) ?: return@runWriteCommandAction
                val tag = dev.dockside.a11y.editor.AuditIssueAnnotator.tagAt(psi, location.line) ?: return@runWriteCommandAction
                result = edit(tag, changes)
                documents.commitDocument(document)
                FileDocumentManager.getInstance().saveDocument(document)
            })
            result
        }
    }

    private fun edit(tag: XmlTag, changes: Map<String, String?>): String? {
        val attribute = tag.getAttribute("style")
        val expression = attribute?.valueElement?.let { PsiTreeUtil.findChildOfType(it, JSExpression::class.java) }
        val target: JSObjectLiteralExpression? = when (expression) {
            null -> null
            is JSObjectLiteralExpression -> expression
            is JSArrayLiteralExpression -> expression.expressions.lastOrNull() as? JSObjectLiteralExpression
            is JSReferenceExpression -> styleSheetEntry(expression)
            else -> null
        }
        if (target != null) {
            setProperties(target, changes)
            return if (expression is JSReferenceExpression) "StyleSheet entry ${expression.text}" else "inline style"
        }
        val additions = changes.filterValues { it != null }
        if (additions.isEmpty()) return null
        val literal = additions.entries.joinToString(", ", "{ ", " }") { "${it.key}: ${it.value}" }
        val document = PsiDocumentManager.getInstance(tag.project).getDocument(tag.containingFile)!!
        when {
            attribute == null -> {
                val name = com.intellij.xml.util.XmlTagUtil.getStartTagNameElement(tag) ?: return null
                document.insertString(name.textRange.endOffset, " style={$literal}")
                return "new style"
            }
            expression is JSArrayLiteralExpression -> {
                val end = expression.textRange.endOffset - 1
                document.insertString(end, if (expression.expressions.isEmpty()) literal else ", $literal")
                return "style array"
            }
            expression != null -> {
                document.replaceString(expression.textRange.startOffset, expression.textRange.endOffset, "[${expression.text}, $literal]")
                return "style array"
            }
            else -> return null
        }
    }

    /** `styles.card` → the `card` object of `const styles = StyleSheet.create({ card: { … } })`. */
    private fun styleSheetEntry(reference: JSReferenceExpression): JSObjectLiteralExpression? {
        val name = reference.referenceName ?: return null
        val qualifier = reference.qualifier as? JSReferenceExpression ?: return null
        val variable = qualifier.resolve() as? JSVariable ?: return null
        val call = variable.initializer as? JSCallExpression ?: return null
        val sheet = call.arguments.firstOrNull() as? JSObjectLiteralExpression ?: return null
        return sheet.findProperty(name)?.value as? JSObjectLiteralExpression
    }

    private fun setProperties(literal: JSObjectLiteralExpression, changes: Map<String, String?>) {
        val document = PsiDocumentManager.getInstance(literal.project).getDocument(literal.containingFile)!!
        // From the end, so earlier offsets stay valid.
        val edits = mutableListOf<Triple<Int, Int, String>>()
        val missing = mutableListOf<String>()
        for ((prop, value) in changes) {
            val property = literal.findProperty(prop)
            when {
                property != null && value != null -> property.value?.let { edits += Triple(it.textRange.startOffset, it.textRange.endOffset, value) }
                property != null -> {
                    // Remove the property and its comma.
                    var end = property.textRange.endOffset
                    val text = document.charsSequence
                    while (end < text.length && text[end].isWhitespace()) end++
                    if (end < text.length && text[end] == ',') end++
                    edits += Triple(property.textRange.startOffset, end, "")
                }
                value != null -> missing += "$prop: $value"
            }
        }
        if (missing.isNotEmpty()) {
            // Right after the last property (before any trailing comma and space), or inside an empty {}.
            val last = literal.properties.lastOrNull()
            edits += if (last != null) Triple(last.textRange.endOffset, last.textRange.endOffset, ", " + missing.joinToString(", "))
            else (literal.textRange.endOffset - 1).let { Triple(it, it, " " + missing.joinToString(", ") + " ") }
        }
        edits.sortedByDescending { it.first }.forEach { (start, end, text) -> document.replaceString(start, end, text) }
    }

    companion object {
        fun getInstance(project: Project): StyleCodeWriter = project.service()
    }
}
