package dev.dockside.a11y.editor

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.a11y.StandardReference

/**
 * What can be told from the code alone, as you type: the same rules the audit applies on the device,
 * for React Native elements written directly in JSX. Components of the app (whose props decide what
 * they render) are left to the audit.
 */
class AccessibilityJsxInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val imports = JsxA11y.reactNativeImports(holder.file)
        if (imports.isEmpty()) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element is XmlTag) check(element, imports[element.name] ?: return, holder)
            }
        }
    }

    private fun check(tag: XmlTag, component: String, holder: ProblemsHolder) {
        for ((rule, message) in problems(tag, component)) {
            val reference = StandardReference.of(rule).short
            holder.registerProblem(
                JsxA11y.nameElement(tag), "$message ($reference)", ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
                *JsxA11y.fixesFor(rule, tag).toTypedArray(),
            )
        }
    }

    companion object {
        /** The problems of a React Native element ([component] is its name in react-native), as rule and message. */
        fun problems(tag: XmlTag, component: String): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            fun report(rule: String, message: String) {
                out += rule to message
            }
            val pressable = JsxA11y.has(tag, "onPress", "onLongPress")
            val hiddenFromReaders = JsxA11y.literal(JsxA11y.attr(tag, "accessible")) == "false" ||
                JsxA11y.literal(JsxA11y.attr(tag, "accessibilityElementsHidden", "aria-hidden")) == "true" ||
                JsxA11y.literal(tag.getAttribute("importantForAccessibility"))?.startsWith("no") == true
            if (component in JsxA11y.TOUCHABLES && JsxA11y.has(tag, "onPressIn") && !pressable && JsxA11y.literal(tag.getAttribute("disabled")) != "true") {
                report("pointer-down", "Acts when the finger goes down (onPressIn): people cannot slide away to cancel a wrong touch. Use onPress")
            }
            if (component == "View" && JsxA11y.has(tag, "onTouchStart") && !JsxA11y.has(tag, "onTouchEnd", "onResponderRelease", "onMoveShouldSetResponder")) {
                report("pointer-down", "Acts on onTouchStart, when the finger goes down: people cannot slide away to cancel. Act on release (onTouchEnd, or a Pressable's onPress)")
            }
            when {
                component in JsxA11y.TOUCHABLES && pressable && !hiddenFromReaders -> {
                    if (!JsxA11y.has(tag, "accessibilityRole", "role")) {
                        report("missing-role", "Pressable element without accessibilityRole: the screen reader does not say what it is")
                    }
                    if (!JsxA11y.has(tag, "accessibilityLabel", "aria-label", "accessibilityLabelledBy", "aria-labelledby") && !JsxA11y.hasContentText(tag) && !hasLabelledChild(tag)) {
                        report("missing-label", "Pressable element without text or accessibilityLabel: the screen reader announces no name")
                    }
                    if (JsxA11y.literal(tag.getAttribute("focusable")) == "false" || JsxA11y.literal(tag.getAttribute("tabIndex")) == "-1") {
                        report("keyboard-unreachable", "focusable={false} / tabIndex={-1}: on Android a keyboard, D-pad or Switch Access cannot activate it")
                    }
                }
                component == "Image" || component == "ImageBackground" -> {
                    val labelled = JsxA11y.has(tag, "accessibilityLabel", "aria-label", "alt")
                    if (!labelled && !hiddenFromReaders && JsxA11y.literal(tag.getAttribute("accessible")) == "true") {
                        report("image-label", "Accessible image without accessibilityLabel: the screen reader cannot describe it")
                    }
                }
                component == "Text" -> {
                    if (JsxA11y.literal(tag.getAttribute("allowFontScaling")) == "false") {
                        report("no-font-scaling", "allowFontScaling={false}: this text ignores the user's text size")
                    }
                    JsxA11y.literal(tag.getAttribute("maxFontSizeMultiplier"))?.toDoubleOrNull()?.let { m ->
                        if (m > 0 && m < 2) report("max-font-scale", "maxFontSizeMultiplier={$m}: this text cannot reach 200% of its size")
                    }
                }
                component == "TextInput" -> {
                    if (JsxA11y.literal(tag.getAttribute("allowFontScaling")) == "false") {
                        report("no-font-scaling", "allowFontScaling={false}: this field ignores the user's text size")
                    }
                    val named = JsxA11y.has(tag, "accessibilityLabel", "aria-label", "accessibilityLabelledBy", "aria-labelledby")
                    if (!named && JsxA11y.has(tag, "placeholder")) {
                        report("placeholder-label", "Text field named by its placeholder only: the placeholder disappears as people type")
                    }
                    val purpose = JsxA11y.purposeOf(tag)
                    if (purpose != null && !JsxA11y.has(tag, "autoComplete", "textContentType")) {
                        report("input-purpose", "This field does not declare its purpose: set autoComplete=\"$purpose\" for autofill and assistive technologies")
                    }
                }
                component == "View" -> {
                    val touch = JsxA11y.has(tag, "onStartShouldSetResponder", "onResponderRelease", "onTouchEnd")
                    val drags = JsxA11y.has(tag, "onMoveShouldSetResponder", "onMoveShouldSetResponderCapture")
                    if (touch && !drags && !JsxA11y.has(tag, "accessible", "accessibilityRole", "role")) {
                        report("touch-only", "Responds to touch but is not an accessible element: screen readers, switch control and keyboards cannot reach it")
                    }
                    val role = JsxA11y.literal(JsxA11y.attr(tag, "accessibilityRole", "role"))
                    if ((role == "adjustable" || role == "slider") && (!JsxA11y.has(tag, "accessibilityActions") || !JsxA11y.has(tag, "onAccessibilityAction"))) {
                        report("adjustable-no-actions", "Adjustable element without increment and decrement actions: screen readers cannot change its value")
                    }
                }
            }
            return out
        }

        /** A child that carries the name (an icon or image with a label). */
        private fun hasLabelledChild(tag: XmlTag) =
            PsiTreeUtil.findChildrenOfType(tag, XmlTag::class.java).any { JsxA11y.has(it, "accessibilityLabel", "aria-label", "alt") }
    }
}
