package dev.dockside.ide.l10n

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.xml.XmlTag
import com.intellij.psi.xml.XmlText
import dev.dockside.ide.a11y.JsxA11y
import java.io.File

/**
 * Text written in JSX of an app that is translated (it uses an i18n library): shown in one language
 * whatever the user's. Only in files that import from react-native.
 */
class HardcodedTextInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val file = holder.file
        // A file that imports an i18n library, or an app whose package.json lists one.
        val importsI18n = LIBRARIES.any { lib -> Regex("""from\s+['"]${Regex.escape(lib)}['"]""").containsMatchIn(file.text) }
        if (!importsI18n && !usesI18n(file.virtualFile?.path)) return PsiElementVisitor.EMPTY_VISITOR
        val imports = JsxA11y.reactNativeImports(file)
        if (imports.values.none { it == "Text" }) return PsiElementVisitor.EMPTY_VISITOR
        val textTags = imports.filterValues { it == "Text" }.keys
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is XmlText) return
                val tag = element.parent as? XmlTag ?: return
                if (tag.name !in textTags) return
                val text = element.text.trim()
                if (text.count { it.isLetter() } < 2) return
                holder.registerProblem(element, "Not translated: \"${text.take(40)}\" is shown in this language whatever the user's. Use the app's translations (t(…)).", ProblemHighlightType.WEAK_WARNING)
            }
        }
    }

    companion object {
        val LIBRARIES = listOf("i18next", "react-i18next", "i18n-js", "@lingui/react", "@lingui/core", "react-intl", "typesafe-i18n", "react-native-localize-i18n")

        /** Whether the package.json closest to [path] depends on an i18n library. */
        fun usesI18n(path: String?): Boolean {
            var dir = path?.let { File(it).parentFile }
            while (dir != null) {
                val pkg = File(dir, "package.json")
                if (pkg.isFile) {
                    val text = pkg.readText()
                    return LIBRARIES.any { "\"$it\"" in text }
                }
                dir = dir.parentFile
            }
            return false
        }
    }
}
