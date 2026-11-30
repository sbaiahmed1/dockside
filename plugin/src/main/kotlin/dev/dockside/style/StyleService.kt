package dev.dockside.style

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
import dev.dockside.inspector.InspectorService
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Live style editing: the selected element's style, changed on the device and written back to the
 * JSX that creates it (an inline style object, a StyleSheet.create entry, or a new style).
 */
@Service(Service.Level.PROJECT)
class StyleService(private val project: Project) {
    private val _target = MutableStateFlow<Int?>(null)

    /** The component whose style is shown (picked with the inspector, or in the Components tab). */
    val target: StateFlow<Int?> = _target.asStateFlow()

    fun select(id: Int?) {
        _target.value = id
    }

    data class Styles(val hostId: Int, val element: String, val style: Map<String, JsonElement>, val overrides: Map<String, JsonElement>, val owner: String?, val site: JsonObject?)

    suspend fun get(id: Int): Styles? {
        val raw = RuntimeBridge.getInstance(project).call("styleGet", buildJsonObject { put("id", id) }) as? JsonObject ?: return null
        return Styles(
            hostId = (raw["hostId"] as? JsonPrimitive)?.intOrNull ?: id,
            element = raw["element"]?.jsonPrimitive?.contentOrNull ?: "View",
            style = (raw["style"] as? JsonObject).orEmpty(),
            overrides = (raw["overrides"] as? JsonObject).orEmpty(),
            owner = (raw["owners"] as? kotlinx.serialization.json.JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull },
            site = raw["site"] as? JsonObject,
        )
    }

    /** Changes one property on the device (null: the app's own value again). */
    suspend fun set(id: Int, prop: String, value: String?): Boolean =
        (RuntimeBridge.getInstance(project).call("styleSet", buildJsonObject {
            put("id", id)
            put("prop", prop)
            if (value == null) put("value", JsonNull) else put("value", value)
        }) as? JsonPrimitive)?.contentOrNull == "true"

    /** Where the element is created in the project's code. */
    suspend fun location(styles: Styles): StackFrame? =
        styles.site?.let { InspectorService.getInstance(project).location(it) }?.takeIf { it.isProjectSource }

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

    private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()

    companion object {
        fun getInstance(project: Project): StyleService = project.service()

        /** A style value as JS source: numbers and booleans as they are, other text quoted. */
        fun jsValue(text: String): String {
            val t = text.trim()
            return when {
                t.matches(Regex("-?\\d+(\\.\\d+)?")) || t == "true" || t == "false" || t == "null" -> t
                t.startsWith("[") || t.startsWith("{") -> t
                t.startsWith("'") || t.startsWith("\"") -> t
                else -> "'" + t.replace("\\", "\\\\").replace("'", "\\'") + "'"
            }
        }
    }
}
