package dev.dockside.a11y.editor

import com.intellij.codeInspection.LocalQuickFixAndIntentionActionOnPsiElement
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttribute
import com.intellij.psi.xml.XmlTag
import com.intellij.xml.util.XmlTagUtil

/** Reading and editing React Native JSX elements for the accessibility checks and their fixes. */
object JsxA11y {
    val TOUCHABLES = setOf("Pressable", "TouchableOpacity", "TouchableHighlight", "TouchableWithoutFeedback", "TouchableNativeFeedback")

    fun attr(tag: XmlTag, vararg names: String): XmlAttribute? = names.firstNotNullOfOrNull { tag.getAttribute(it) }

    fun has(tag: XmlTag, vararg names: String): Boolean = attr(tag, *names) != null

    /** An attribute's value as written: `"header"` or `{false}`. */
    fun raw(a: XmlAttribute?): String? = a?.valueElement?.text

    /** A literal value: `"x"`, `{'x'}`, `{false}`, `{-1}` give x, x, false, -1; other expressions null. */
    fun literal(a: XmlAttribute?): String? {
        val text = raw(a)?.trim() ?: return null
        val inner = if (text.startsWith("{") && text.endsWith("}")) text.substring(1, text.length - 1).trim() else text
        return when {
            inner.length >= 2 && (inner.first() == '"' || inner.first() == '\'' || inner.first() == '`') && inner.last() == inner.first() -> inner.substring(1, inner.length - 1)
            inner.matches(Regex("-?\\d+(\\.\\d+)?|true|false|null")) -> inner
            else -> null
        }
    }

    /** Whether the element has text (or an expression that may render text) between its tags. */
    fun hasContentText(tag: XmlTag): Boolean {
        val content = tag.value.text
        val withoutTags = content.replace(Regex("<[^<>]*>"), " ")
        return withoutTags.isNotBlank()
    }

    /** "share-alt" or "icons/share_alt.png" as a label: "Share alt". */
    fun humanize(name: String): String {
        val base = name.substringAfterLast('/').substringBefore('@').substringBeforeLast('.').ifEmpty { name }
        val words = base.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace(Regex("[-_.]+"), " ").trim().lowercase()
        return words.replaceFirstChar { it.uppercase() }
    }

    /**
     * Labels for common icon names (Ionicons, Material, Font Awesome, Feather, SF Symbols): what the
     * button does, not what the icon shows. Matched on the name's words, style suffixes left out.
     */
    private val ICON_LABELS: List<Pair<Set<String>, String>> = listOf(
        setOf("trash", "delete", "bin", "remove") to "Delete",
        setOf("close", "x", "xmark", "times", "dismiss", "clear") to "Close",
        setOf("menu", "hamburger", "bars", "navicon") to "Menu",
        setOf("search", "magnify", "magnifyingglass", "find") to "Search",
        setOf("explore", "compass", "discover") to "Explore",
        setOf("settings", "cog", "gear", "gearshape", "sliders", "tune") to "Settings",
        setOf("share", "upload-square") to "Share",
        setOf("heart", "like", "favorite", "favourite") to "Favourite",
        setOf("star") to "Add to favourites",
        setOf("add", "plus", "create-new") to "Add",
        setOf("edit", "pencil", "create", "pen", "square-and-pencil") to "Edit",
        setOf("back", "arrow-back", "chevron-back", "chevron-left", "arrow-left") to "Back",
        setOf("forward", "next", "chevron-forward", "chevron-right", "arrow-forward", "arrow-right") to "Next",
        setOf("home", "house") to "Home",
        setOf("person", "user", "account", "profile") to "Profile",
        setOf("notifications", "notification", "bell", "alarm") to "Notifications",
        setOf("cart", "basket", "bag", "shopping") to "Cart",
        setOf("refresh", "reload", "sync", "redo", "arrow-clockwise") to "Refresh",
        setOf("send", "paper-plane", "paperplane") to "Send",
        setOf("camera") to "Take photo",
        setOf("mic", "microphone") to "Record",
        setOf("play") to "Play",
        setOf("pause") to "Pause",
        setOf("download") to "Download",
        setOf("filter", "funnel") to "Filter",
        setOf("more", "ellipsis", "dots", "kebab") to "More options",
        setOf("info", "information") to "Information",
        setOf("help", "question", "questionmark") to "Help",
        setOf("copy", "clipboard", "duplicate") to "Copy",
        setOf("bookmark") to "Save",
        setOf("logout", "log-out", "exit", "sign-out") to "Sign out",
        setOf("mail", "email", "envelope") to "Email",
        setOf("call", "phone", "telephone") to "Call",
        setOf("calendar") to "Calendar",
        setOf("location", "map-marker", "pin", "mappin", "locate") to "Location",
        setOf("eye-off", "eye-slash", "visibility-off") to "Hide",
        setOf("eye", "visibility") to "Show",
        setOf("lock") to "Lock",
    )
    private val ICON_STYLE = setOf("outline", "outlined", "sharp", "fill", "filled", "circle", "square", "alt", "o", "ios", "md", "solid", "regular", "light", "round", "rounded", "two", "tone", "badge")

    /** The label for an icon name ("trash-outline", "chevron.left", "ios-share"), or null for an unknown icon. */
    fun iconLabel(name: String): String? {
        val base = name.substringAfterLast('/').substringBefore('@').let { if ('.' in it && it.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "svg", "gif")) it.substringBeforeLast('.') else it }
        val words = base.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase().split('-', '_', '.', ' ').filter { it.isNotEmpty() && it !in ICON_STYLE }
        if (words.isEmpty()) return null
        val joined = words.joinToString("-")
        // Two-word names first ("eye-off", "arrow-back"), then single words in order.
        ICON_LABELS.firstOrNull { (keys, _) -> joined in keys }?.let { return it.second }
        for (i in 0 until words.size - 1) {
            val pair = "${words[i]}-${words[i + 1]}"
            ICON_LABELS.firstOrNull { (keys, _) -> pair in keys }?.let { return it.second }
        }
        for (word in words) ICON_LABELS.firstOrNull { (keys, _) -> word in keys }?.let { return it.second }
        return null
    }

    /** A label suggested by what the element shows: an icon's name, or an image's file name. */
    fun suggestedLabel(tag: XmlTag): String? {
        val tags = listOf(tag) + PsiTreeUtil.findChildrenOfType(tag, XmlTag::class.java)
        for (t in tags) {
            literal(t.getAttribute("name"))?.let { return iconLabel(it) ?: humanize(it) }
            val source = raw(t.getAttribute("source")) ?: continue
            val file = Regex("require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)").find(source)?.groupValues?.get(1)
                ?: Regex("uri\\s*:\\s*['\"]([^'\"]+)['\"]").find(source)?.groupValues?.get(1)
            if (file != null) return iconLabel(file) ?: humanize(file)
        }
        return null
    }

    /** The names imported from 'react-native' in this file, with their local names. */
    fun reactNativeImports(file: PsiFile): Map<String, String> {
        val out = mutableMapOf<String, String>()
        Regex("import\\s*\\{([^}]*)\\}\\s*from\\s*['\"]react-native['\"]").findAll(file.text).forEach { m ->
            m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("type ") }.forEach { spec ->
                val parts = spec.split(Regex("\\s+as\\s+"))
                out[parts.last().trim()] = parts.first().trim()
            }
        }
        return out
    }

    /** The element to underline: the tag name. */
    fun nameElement(tag: XmlTag): PsiElement = XmlTagUtil.getStartTagNameElement(tag) ?: tag

    /** The fixes for an issue of [rule] on [tag] (shared by the audit annotations and the inspection). */
    fun fixesFor(rule: String, tag: XmlTag, message: String = ""): List<LocalQuickFixAndIntentionActionOnPsiElement> {
        val label = suggestedLabel(tag)
        return when (rule) {
            "missing-role" -> listOf(AddAttributeFix(tag, "accessibilityRole", "\"button\""))
            "touch-only" -> listOf(AddAttributeFix(tag, "accessible accessibilityRole", "\"button\"", "Make it an accessible button"))
            "heading-not-marked" -> listOf(AddAttributeFix(tag, "accessibilityRole", "\"header\""))
            "missing-label" -> listOf(AddAttributeFix(tag, "accessibilityLabel", "\"${label ?: ""}\""))
            "image-label" -> listOfNotNull(
                AddAttributeFix(tag, "accessibilityLabel", "\"${label ?: ""}\""),
                AddAttributeFix(tag, "accessible", "{false}", "Mark the image as decorative (accessible={false})"),
            )
            "input-label", "placeholder-label" -> listOf(AddAttributeFix(tag, "accessibilityLabel", "\"${literal(tag.getAttribute("placeholder")) ?: ""}\""))
            "input-purpose" -> Regex("autoComplete=\"([^\"]+)\"").find(message)?.groupValues?.get(1)?.let { listOf(AddAttributeFix(tag, "autoComplete", "\"$it\"")) }
                ?: purposeOf(tag)?.let { listOf(AddAttributeFix(tag, "autoComplete", "\"$it\"")) }.orEmpty()
            "no-font-scaling" -> listOf(RemoveAttributeFix(tag, "allowFontScaling"))
            "max-font-scale" -> listOf(RemoveAttributeFix(tag, "maxFontSizeMultiplier"))
            "keyboard-unreachable" -> listOfNotNull(
                tag.getAttribute("focusable")?.let { RemoveAttributeFix(tag, "focusable") },
                tag.getAttribute("tabIndex")?.let { RemoveAttributeFix(tag, "tabIndex") },
            )
            "adjustable-no-actions" -> listOf(
                AddAttributeFix(
                    tag, "accessibilityActions", "{[{ name: 'increment' }, { name: 'decrement' }]} onAccessibilityAction={(event) => {\n" +
                        "  // TODO: change the value by one step\n  if (event.nativeEvent.actionName === 'increment') {} else {}\n}}",
                    "Add increment and decrement actions",
                ),
            )
            "link-colour-only" -> underlineFix(tag)
            "pointer-down" -> listOfNotNull(
                tag.getAttribute("onPressIn")?.let { RenameAttributeFix(tag, "onPressIn", "onPress") },
                tag.getAttribute("onTouchStart")?.let { RenameAttributeFix(tag, "onTouchStart", "onTouchEnd") },
            )
            else -> emptyList()
        }
    }

    /** The purpose a field shows from the code: its keyboard type. */
    fun purposeOf(tag: XmlTag): String? = when (literal(tag.getAttribute("keyboardType"))) {
        "email-address" -> "email"
        "phone-pad" -> "tel"
        else -> null
    }

    private fun underlineFix(tag: XmlTag): List<LocalQuickFixAndIntentionActionOnPsiElement> {
        val style = tag.getAttribute("style") ?: return listOf(AddAttributeFix(tag, "style", "{{ textDecorationLine: 'underline' }}", "Underline the link"))
        return if (raw(style)?.startsWith("{{") == true) listOf(UnderlineFix(tag)) else emptyList()
    }

    /**
     * The family groups fixes of the same kind: "Fix all … in file" applies the fixes of one family
     * (each with its own value, such as a label suggested for that element).
     */
    abstract class JsxFix(tag: XmlTag) : LocalQuickFixAndIntentionActionOnPsiElement(tag) {
        abstract val family: String

        override fun getFamilyName() = family

        override fun invoke(project: Project, file: PsiFile, editor: Editor?, startElement: PsiElement, endElement: PsiElement) {
            val tag = startElement as? XmlTag ?: return
            val documents = PsiDocumentManager.getInstance(project)
            val document = documents.getDocument(file) ?: return
            documents.doPostponedOperationsAndUnblockDocument(document)
            edit(tag, document)
            documents.commitDocument(document)
        }

        abstract fun edit(tag: XmlTag, document: com.intellij.openapi.editor.Document)
    }

    /** Adds `name=value` after the tag name ([name] may hold several attributes, the last one taking [value]). */
    class AddAttributeFix(tag: XmlTag, private val name: String, private val value: String, private val label: String? = null) : JsxFix(tag) {
        override val family = label?.takeIf { "\"" !in it } ?: "Add $name"
        override fun getText() = label ?: "Add $name=${value.lines().first().let { if (value.lines().size > 1) "$it…" else it }}"

        override fun edit(tag: XmlTag, document: com.intellij.openapi.editor.Document) {
            val at = nameElement(tag).textRange.endOffset
            document.insertString(at, " $name=$value")
        }
    }

    class RemoveAttributeFix(tag: XmlTag, private val name: String) : JsxFix(tag) {
        override val family = "Remove $name"
        override fun getText() = "Remove $name"

        override fun edit(tag: XmlTag, document: com.intellij.openapi.editor.Document) {
            val attribute = tag.getAttribute(name) ?: return
            val range = attribute.textRange
            // Also the space before it.
            var start = range.startOffset
            while (start > 0 && document.charsSequence[start - 1].isWhitespace()) start--
            document.deleteString(start, range.endOffset)
        }
    }

    /** Renames an attribute, keeping its value (onPressIn → onPress: act when the finger is lifted). */
    class RenameAttributeFix(tag: XmlTag, private val from: String, private val to: String) : JsxFix(tag) {
        override val family = "Act on release: rename $from to $to"
        override fun getText() = "Act on release: rename $from to $to"

        override fun edit(tag: XmlTag, document: com.intellij.openapi.editor.Document) {
            val name = tag.getAttribute(from)?.nameElement ?: return
            document.replaceString(name.textRange.startOffset, name.textRange.endOffset, to)
        }
    }

    /** Adds textDecorationLine to an inline style object. */
    class UnderlineFix(tag: XmlTag) : JsxFix(tag) {
        override val family = "Underline the link"
        override fun getText() = "Underline the link"

        override fun edit(tag: XmlTag, document: com.intellij.openapi.editor.Document) {
            val value = tag.getAttribute("style")?.valueElement ?: return
            val at = value.textRange.startOffset + 2 // after {{
            document.insertString(at, " textDecorationLine: 'underline',")
        }
    }
}
