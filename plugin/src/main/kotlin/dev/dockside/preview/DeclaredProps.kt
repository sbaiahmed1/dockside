package dev.dockside.preview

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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * The props a previewed component declares (its props type), read from the source: the preview's
 * element only carries the props it sets, so the others (like an optional flag) would be missing
 * from the props form.
 */
object DeclaredProps {
    private val LOG = com.intellij.openapi.diagnostic.logger<DeclaredProps>()

    /** [type]: boolean, number, string or the kind of the rest (function, object). [choices]: a union of strings. */
    data class Declared(val name: String, val type: String, val optional: Boolean, val default: JsonElement?, val choices: List<String> = emptyList())

    /** Waits for indexing to finish: in dumb mode the props type can't be resolved. */
    suspend fun of(project: Project, file: String, line: Int): List<Declared> = smartReadAction(project) {
        try {
            find(project, file, line).also { if (it.isEmpty()) LOG.info("No declared props found for the preview at $file:$line") }
        } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            LOG.info("Could not read the declared props of the preview at $file:$line", e)
            emptyList()
        }
    }

    private fun find(project: Project, path: String, line: Int): List<Declared> =
        LocalFileSystem.getInstance().findFileByPath(path)?.let { find(project, it, line) }.orEmpty()

    internal fun find(project: Project, vf: com.intellij.openapi.vfs.VirtualFile, line: Int): List<Declared> {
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

    /** How many `preview(…)` calls the file at [path] has now (null: it can't be read). */
    suspend fun callCount(project: Project, path: String): Int? = readAction {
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

    private fun props(function: JSFunction): List<Declared> {
        val parameter = function.parameters.firstOrNull() ?: return emptyList()
        val record = parameter.jsType?.asRecordType(parameter) ?: return emptyList()
        val defaults = defaults(parameter.text)
        return record.properties.filter { it.memberName != "children" && it.memberName != "key" && it.memberName != "ref" }.map { p ->
            val text = p.jsType?.getTypeText(com.intellij.lang.javascript.psi.JSType.TypeTextFormat.PRESENTABLE) ?: "any"
            val (type, choices) = classify(text)
            Declared(p.memberName, type, p.isOptional, defaults[p.memberName], choices)
        }
    }

    /** The default values a destructured props parameter gives (`{ flag = false, size = 'md' }`). */
    fun defaults(parameter: String): Map<String, JsonElement> {
        val pattern = parameter.substringBefore("}: ").substringBefore("}:")
        return Regex("""(\w+)\s*=\s*('[^']*'|"[^"]*"|-?\d+(?:\.\d+)?|true|false)""").findAll(pattern).associate { m ->
            val raw = m.groupValues[2]
            m.groupValues[1] to when {
                raw.startsWith("'") || raw.startsWith("\"") -> JsonPrimitive(raw.substring(1, raw.length - 1))
                raw == "true" || raw == "false" -> JsonPrimitive(raw.toBoolean())
                else -> JsonPrimitive(raw.toDouble())
            }
        }
    }

    /** The form's type for a TypeScript type, and the strings of a union of string literals. */
    fun classify(typeText: String): Pair<String, List<String>> {
        val parts = splitUnion(typeText).filter { it != "undefined" && it != "null" }
        return when {
            parts.isEmpty() -> "string" to emptyList()
            parts.all { it == "boolean" || it == "true" || it == "false" } -> "boolean" to emptyList()
            parts.all { it == "number" || it.toDoubleOrNull() != null } -> "number" to emptyList()
            parts.all { it.length >= 2 && (it.first() == '"' || it.first() == '\'') && it.last() == it.first() } ->
                "string" to parts.map { it.substring(1, it.length - 1) }
            parts.all { it == "string" } -> "string" to emptyList()
            parts.any { "=>" in it || it.startsWith("Function") } -> "function" to emptyList()
            else -> "object" to emptyList()
        }
    }

    /** `a | (b | c) | "x|y"` split on the top-level bars. */
    private fun splitUnion(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        val current = StringBuilder()
        for (c in text) {
            when {
                quote != null -> { if (c == quote) quote = null }
                c == '"' || c == '\'' -> quote = c
                c in "(<[{" -> depth++
                c in ")>]}" -> depth--
                c == '|' && depth == 0 -> { out += current.toString().trim(); current.clear(); continue }
            }
            current.append(c)
        }
        out += current.toString().trim()
        return out.filter { it.isNotEmpty() }
    }
}
