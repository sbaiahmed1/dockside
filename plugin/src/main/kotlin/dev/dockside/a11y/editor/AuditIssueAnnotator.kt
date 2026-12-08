package dev.dockside.a11y.editor

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.a11y.A11yIssue
import dev.dockside.a11y.AccessibilityService
import dev.dockside.a11y.IssueSeverity
import dev.dockside.host.getInstance

/**
 * The last audit's issues, shown on the JSX elements that created them, with fixes (Alt+Enter).
 * Locations come from the app (creation sites mapped through Metro's source maps).
 */
class AuditIssueAnnotator : ExternalAnnotator<AuditIssueAnnotator.Info, AuditIssueAnnotator.Info>() {
    class Info(val file: PsiFile, val issues: List<Pair<A11yIssue, Int>>)

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Info? = collect(file)

    override fun collectInformation(file: PsiFile): Info? = collect(file)

    private fun collect(file: PsiFile): Info? {
        val path = file.virtualFile?.path ?: return null
        val located = AccessibilityService.getInstance(file.project).locations.value
            .filter { (_, location) -> location.file == path }
            .map { (issue, location) -> issue to location.line }
        return if (located.isEmpty()) null else Info(file, located)
    }

    override fun doAnnotate(info: Info): Info = info

    override fun apply(file: PsiFile, info: Info, holder: AnnotationHolder) {
        val seen = mutableSetOf<Pair<String, Int>>()
        val imports = JsxA11y.reactNativeImports(file)
        for ((issue, line) in info.issues) {
            val tag = tagAt(file, line) ?: continue
            if (!seen.add(issue.rule to tag.textOffset)) continue // the same rule on the same element (repeated elements)
            // Already reported as you type (with the same fixes).
            val component = imports[tag.name]
            if (component != null && AccessibilityJsxInspection.problems(tag, component).any { it.first == issue.rule }) continue
            val severity = when (issue.severity) {
                IssueSeverity.ERROR -> HighlightSeverity.ERROR
                IssueSeverity.WARNING -> HighlightSeverity.WARNING
                IssueSeverity.INFO -> HighlightSeverity.WEAK_WARNING
            }
            var builder = holder.newAnnotation(severity, "Accessibility: ${issue.title}. ${issue.message} (${issue.reference.short})")
                .range(JsxA11y.nameElement(tag))
            for (fix in JsxA11y.fixesFor(issue.rule, tag, issue.message)) builder = builder.withFix(fix)
            builder.create()
        }
    }

    companion object {
        /** The JSX element that starts on [line] (1-based). */
        fun tagAt(file: PsiFile, line: Int): XmlTag? {
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
            if (line < 1 || line > document.lineCount) return null
            val start = document.getLineStartOffset(line - 1)
            val end = document.getLineEndOffset(line - 1)
            val text = document.charsSequence
            var offset = start
            while (offset < end) {
                if (text[offset] == '<') {
                    val tag = PsiTreeUtil.getParentOfType(file.findElementAt(offset + 1), XmlTag::class.java, false)
                    if (tag != null && tag.textRange.startOffset == offset) return tag
                }
                offset++
            }
            return null
        }
    }
}
