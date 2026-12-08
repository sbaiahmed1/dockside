package dev.dockside.ide.health

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.json.psi.JsonArray
import com.intellij.json.psi.JsonElementGenerator
import com.intellij.json.psi.JsonFile
import com.intellij.json.psi.JsonObject
import com.intellij.json.psi.JsonProperty
import com.intellij.json.psi.JsonStringLiteral
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.dockside.health.ProjectHealth
import java.io.File

/** Shows [ProjectHealth]'s findings in package.json and app.json, with fixes. */
class ProjectHealthInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val file = holder.file as? JsonFile ?: return PsiElementVisitor.EMPTY_VISITOR
        val name = file.name
        if (name != "package.json" && name != "app.json") return PsiElementVisitor.EMPTY_VISITOR
        val dir = file.virtualFile?.parent?.path ?: return PsiElementVisitor.EMPTY_VISITOR
        // An Expo project: expo installed next to it.
        if (!File(dir, "node_modules/expo/package.json").isFile) return PsiElementVisitor.EMPTY_VISITOR
        val issues = ProjectHealth.check(File(dir)).filter { it.file.name == name }
        if (issues.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitFile(psi: PsiFile) {
                val root = (psi as JsonFile).topLevelValue as? JsonObject ?: return
                for (issue in issues) register(root, issue, holder)
            }
        }
    }

    private fun register(root: JsonObject, issue: ProjectHealth.Issue, holder: ProblemsHolder) {
        val type = if (issue.error) ProblemHighlightType.GENERIC_ERROR else ProblemHighlightType.WARNING
        when (issue.kind) {
            ProjectHealth.Kind.VERSION -> {
                val property = listOf("dependencies", "devDependencies").firstNotNullOfOrNull { section ->
                    (root.findProperty(section)?.value as? JsonObject)?.findProperty(issue.key)
                } ?: return
                val value = property.value ?: return
                holder.registerProblem(value, issue.message, type, *listOfNotNull(issue.expected?.let { SetVersionFix(it) }).toTypedArray())
            }
            ProjectHealth.Kind.PLUGIN_MISSING -> {
                val plugins = plugins(root) ?: return
                val literal = PsiTreeUtil.findChildrenOfType(plugins, JsonStringLiteral::class.java).firstOrNull { it.value == issue.key } ?: return
                holder.registerProblem(literal, issue.message, type, RemovePluginFix(issue.key))
            }
            ProjectHealth.Kind.PLUGIN_NOT_LISTED -> {
                val anchor = plugins(root)?.parent as? JsonProperty ?: expoObject(root)?.parent as? JsonProperty ?: return
                holder.registerProblem(anchor.nameElement, issue.message, type, AddPluginFix(issue.key))
            }
        }
    }

    companion object {
        fun expoObject(root: JsonObject): JsonObject? = root.findProperty("expo")?.value as? JsonObject ?: root
        fun plugins(root: JsonObject): JsonArray? = expoObject(root)?.findProperty("plugins")?.value as? JsonArray
    }

    class SetVersionFix(private val version: String) : LocalQuickFix {
        override fun getFamilyName() = "Use the version the Expo SDK expects"
        override fun getName() = "Change to $version"
        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val literal = descriptor.psiElement as? JsonStringLiteral ?: return
            literal.replace(JsonElementGenerator(project).createStringLiteral(version))
        }
    }

    class RemovePluginFix(private val plugin: String) : LocalQuickFix {
        override fun getFamilyName() = "Remove config plugin"
        override fun getName() = "Remove $plugin from plugins"
        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val literal = descriptor.psiElement
            // ["plugin", { options }] goes as a whole; a plain "plugin" by itself.
            val entry = (literal.parent as? JsonArray)?.takeIf { it.parent is JsonArray } ?: literal
            val array = entry.parent as? JsonArray ?: return
            val values = array.valueList
            val index = values.indexOf(entry)
            // The comma before or after it too.
            val comma = if (index > 0) PsiTreeUtil.skipWhitespacesBackward(entry) else PsiTreeUtil.skipWhitespacesForward(entry)
            if (comma?.text == ",") comma.delete()
            entry.delete()
        }
    }

    class AddPluginFix(private val plugin: String) : LocalQuickFix {
        override fun getFamilyName() = "Add config plugin"
        override fun getName() = "Add $plugin to plugins"
        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val file = descriptor.psiElement.containingFile as? JsonFile ?: return
            val root = file.topLevelValue as? JsonObject ?: return
            val generator = JsonElementGenerator(project)
            val plugins = plugins(root)
            if (plugins == null) {
                val expo = expoObject(root) ?: return
                val property = generator.createProperty("plugins", "[\"$plugin\"]")
                val last = expo.propertyList.lastOrNull()
                if (last != null) {
                    expo.addAfter(property, last)
                    expo.addAfter(generator.createComma(), last)
                } else expo.add(property)
                return
            }
            val value = generator.createStringLiteral(plugin)
            val last = plugins.valueList.lastOrNull()
            if (last != null) {
                plugins.addAfter(value, last)
                plugins.addAfter(generator.createComma(), last)
            } else plugins.add(value)
        }
    }
}
