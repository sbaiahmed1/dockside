package dev.dockside.ide

import com.intellij.lang.ecmascript6.psi.ES6ImportExportSpecifier
import com.intellij.lang.ecmascript6.psi.ES6ImportedBinding
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.core.code.CodeModel
import dev.dockside.core.code.DeclaredProp
import dev.dockside.preview.DeclaredProps

/**
 * The core's [CodeModel] from IntelliJ's PSI: the `preview(…)` calls of a file and the props a previewed
 * component declares (its props type). The preview's element only carries the props it sets, so the others
 * (like an optional flag) would be missing from the props form.
 */
class PsiCodeModel(private val project: Project) : CodeModel {
    /** Waits for indexing to finish: in dumb mode the props type can't be resolved. */
    override suspend fun declaredProps(path: String, line: Int): List<DeclaredProp> = smartReadAction(project) {
        try {
            find(path, line).also { if (it.isEmpty()) LOG.info("No declared props found for the preview at $path:$line") }
        } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.info("Could not read the declared props of the preview at $path:$line", e)
            emptyList()
        }
    }

    private fun find(path: String, line: Int): List<DeclaredProp> =
        LocalFileSystem.getInstance().findFileByPath(path)?.let { find(it, line) }.orEmpty()

    internal fun find(vf: com.intellij.openapi.vfs.VirtualFile, line: Int): List<DeclaredProp> {
        val psi = PsiManager.getInstance(project).findFile(vf) ?: return emptyList()
        val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return emptyList()
        // The preview() call that starts on (or around) the call site's line.
        val call = PsiTreeUtil.findChildrenOfType(psi, JSCallExpression::class.java)
            .filter { it.methodExpression?.text == "preview" }
            .minByOrNull { kotlin.math.abs(document.getLineNumber(it.textRange.startOffset) + 1 - line) }
            ?: return emptyList()
        val argument = call.arguments.firstOrNull() ?: return emptyList()
        val component = when (argument) {
            is JSReferenceExpression -> argument.resolve()
            else -> PsiTreeUtil.findChildOfType(argument, XmlTag::class.java, false)
                ?.let(::target)
                ?.let { tag -> tag.references.firstNotNullOfOrNull { it.resolve() } }
        } ?: return emptyList()
        val function = function(component, 0) ?: return emptyList()
        return props(function)
    }

    override suspend fun spreadsProps(path: String, line: Int): Boolean = readAction {
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(path) ?: return@readAction false
        val psi = com.intellij.psi.PsiManager.getInstance(project).findFile(file) ?: return@readAction false
        val tag = dev.dockside.a11y.editor.AuditIssueAnnotator.tagAt(psi, line) ?: return@readAction false
        tag.attributes.any { it.text.trim().startsWith("{...") } || Regex("\\{\\s*\\.\\.\\.").containsMatchIn(tag.text.substringBefore('>'))
    }

    override suspend fun previewCallCount(path: String): Int? = readAction {
        val vf = LocalFileSystem.getInstance().findFileByPath(path) ?: return@readAction null
        val psi = PsiManager.getInstance(project).findFile(vf) ?: return@readAction null
        PsiTreeUtil.findChildrenOfType(psi, JSCallExpression::class.java).count { it.methodExpression?.text == "preview" }
    }

    /**
     * The tag the props form edits: [tag], or the one its wrappers wrap (a single child tag, and no
     * attribute the form could edit), as dockside-preview picks it at run time.
     */
    fun target(tag: XmlTag): XmlTag {
        var current = tag
        repeat(10) {
            val children = current.subTags
            val text = current.value.textElements.any { it.text.isNotBlank() }
            if (children.size != 1 || text) return current
            val editable = current.attributes.any { attribute ->
                val value = attribute.valueElement ?: return@any true // `flag` alone is true
                val expression = PsiTreeUtil.findChildOfType(value, com.intellij.lang.javascript.psi.JSExpression::class.java)
                expression == null || expression is JSLiteralExpression // "text" or {1} / {true}
            }
            if (editable) return current
            current = children[0]
        }
        return current
    }

    /** The component's function, through imports, `const X = (…) => …` and memo / forwardRef. */
    private fun function(element: PsiElement, depth: Int): JSFunction? {
        if (depth > 6) return null
        return when (element) {
            is JSFunction -> element
            is ES6ImportedBinding -> element.findReferencedElements().firstNotNullOfOrNull { function(it, depth + 1) }
            is ES6ImportExportSpecifier -> element.resolveOverAliases(HashSet()).firstNotNullOfOrNull { it.element?.let { e -> function(e, depth + 1) } }
            is JSVariable -> when (val init = element.initializer) {
                is JSFunction -> init
                is JSCallExpression -> init.arguments.firstOrNull()?.let { function(it, depth + 1) }
                is JSReferenceExpression -> init.resolve()?.let { function(it, depth + 1) }
                else -> null
            }
            is JSCallExpression -> element.arguments.firstOrNull()?.let { function(it, depth + 1) }
            is JSReferenceExpression -> element.resolve()?.let { function(it, depth + 1) }
            else -> null
        }
    }

    private fun props(function: JSFunction): List<DeclaredProp> {
        val parameter = function.parameters.firstOrNull() ?: return emptyList()
        val record = parameter.jsType?.asRecordType(parameter) ?: return emptyList()
        val defaults = DeclaredProps.defaults(parameter.text)
        return record.properties.filter { it.memberName != "children" && it.memberName != "key" && it.memberName != "ref" }.map { p ->
            val text = p.jsType?.getTypeText(com.intellij.lang.javascript.psi.JSType.TypeTextFormat.PRESENTABLE) ?: "any"
            val (type, choices) = DeclaredProps.classify(text)
            DeclaredProp(p.memberName, type, p.isOptional, defaults[p.memberName], choices)
        }
    }

    private companion object {
        val LOG = com.intellij.openapi.diagnostic.logger<PsiCodeModel>()
    }
}
