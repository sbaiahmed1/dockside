package dev.dockside.ide.health

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import dev.dockside.health.NewArchitecture
import java.io.File

/** Old-architecture React Native APIs in the app's code (not in node_modules), as you type. */
class LegacyArchitectureInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val path = holder.file.virtualFile?.path ?: return PsiElementVisitor.EMPTY_VISITOR
        if ("/node_modules/" in path) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitFile(file: PsiFile) {
                val text = file.text
                if (!text.contains("react-native")) return
                val lineStarts = mutableListOf(0).apply { text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
                for (use in NewArchitecture.scan(File(path), text)) {
                    val offset = lineStarts[use.line - 1] + use.column
                    val element = file.findElementAt(offset) ?: continue
                    holder.registerProblem(element, "Old architecture: ${use.message}", ProblemHighlightType.WEAK_WARNING)
                }
            }
        }
    }
}
