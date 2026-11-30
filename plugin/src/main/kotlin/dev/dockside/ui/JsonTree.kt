package dev.dockside.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.awt.datatransfer.StringSelection
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * A JSON value as a foldable tree, as in Redux DevTools: keys and values in the editor's colours,
 * folded objects and lists summed up (`{3 keys}`, `[12 items]`), and folds kept when the value is
 * replaced by another (the next state of the same store). Values the runtime could not put in JSON
 * (`{"__dockside": "undefined"}`, a function, a cut list) are shown as their text, in grey.
 */
class JsonTree(
    /** Strings without quotes, in the normal colour: for headers and form fields rather than JSON. */
    private val plainStrings: Boolean = false,
    /** Levels unfolded the first time (0: the top-level keys are folded, as in Redux DevTools). */
    private val unfoldDepth: Int = 0,
) : Tree(DefaultTreeModel(DefaultMutableTreeNode())) {
    /** One key (or list index) and its value. */
    class Item(val key: String?, val index: Int?, val value: JsonElement)

    private var value: JsonElement? = null

    init {
        // The setters, not JTree's protected fields of the same names (which Kotlin would assign here):
        // the tree UI only hears of a change through them.
        setRootVisible(false)
        setShowsRootHandles(true)
        setCellRenderer(Renderer())
        PopupHandler.installPopupMenu(this, DefaultActionGroup().apply {
            add(object : DumbAwareAction("Copy Value") {
                override fun actionPerformed(e: AnActionEvent) {
                    val item = selectedItem() ?: return
                    CopyPasteManager.getInstance().setContents(StringSelection(pretty(item.value)))
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Copy Path") {
                override fun actionPerformed(e: AnActionEvent) {
                    val path = selectionPath ?: return
                    CopyPasteManager.getInstance().setContents(StringSelection(pathText(path)))
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            add(object : DumbAwareAction("Expand All") {
                override fun actionPerformed(e: AnActionEvent) = expandAllNodes()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("Collapse All") {
                override fun actionPerformed(e: AnActionEvent) = collapseAllNodes()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }, "DocksideJsonTree")
    }

    /**
     * Shows [json]. With [keepFolds] (the next state of the same store), what was unfolded stays
     * unfolded (by path); otherwise it starts folded.
     */
    fun show(json: JsonElement?, keepFolds: Boolean = true) {
        val unfolded = if (value != null && keepFolds) unfoldedPaths() else null
        value = json
        val root = DefaultMutableTreeNode()
        if (json != null) {
            if (json is JsonObject || json is JsonArray) children(json).forEach { root.add(node(it)) }
            else root.add(node(Item(null, null, json)))
        }
        (model as DefaultTreeModel).setRoot(root)
        expandPath(TreePath(root))
        if (unfolded != null) {
            unfold(root, emptyList(), unfolded)
        } else {
            // The first time the top-level keys are folded (summed up), like Redux DevTools; a lone
            // value (a list of one query) is unfolded down to where there is more than one.
            var node = root
            var depth = 0
            while (node.childCount == 1 && depth++ < 4) {
                node = node.getChildAt(0) as DefaultMutableTreeNode
                expandPath(TreePath(node.path))
            }
            fun open(n: DefaultMutableTreeNode, level: Int) {
                if (level >= unfoldDepth) return
                for (i in 0 until n.childCount) {
                    val child = n.getChildAt(i) as DefaultMutableTreeNode
                    expandPath(TreePath(child.path))
                    open(child, level + 1)
                }
            }
            open(root, 0)
        }
    }

    /** Unfolds the way to [path] (keys, and `[i]` for list items) and selects it. */
    fun reveal(path: List<String>) {
        var node = model.root as DefaultMutableTreeNode
        for (key in path) {
            node = (0 until node.childCount).map { node.getChildAt(it) as DefaultMutableTreeNode }.firstOrNull { keyOf(it) == key } ?: break
        }
        val treePath = TreePath(node.path)
        expandPath(treePath.parentPath)
        selectionPath = treePath
        scrollPathToVisible(treePath)
        requestFocusInWindow()
    }

    fun expandAllNodes() = TreeUtil.expandAll(this)

    fun collapseAllNodes() {
        TreeUtil.collapseAll(this, 0)
    }

    fun selectedItem(): Item? = ((selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Item)

    private fun node(item: Item): DefaultMutableTreeNode = DefaultMutableTreeNode(item).also { n ->
        if (!isSpecial(item.value)) children(item.value).forEach { n.add(node(it)) }
    }

    private fun children(json: JsonElement): List<Item> = when (json) {
        is JsonObject -> when {
            isSpecial(json) -> emptyList()
            // A Map or Set: its entries.
            json.size == 1 && json.keys.first().startsWith("$SPECIAL:") && json.keys.first() != "$SPECIAL:more" -> children(json.values.first())
            else -> json.entries.map { (k, v) -> Item(if (k == "$SPECIAL:more") null else k, null, v) }
        }
        is JsonArray -> json.mapIndexed { i, v -> Item(null, if (isSpecial(v)) null else i, v) }
        else -> emptyList()
    }

    private fun keyOf(node: DefaultMutableTreeNode): String? = (node.userObject as? Item)?.let { it.key ?: it.index?.let { i -> "[$i]" } }

    private fun unfoldedPaths(): Set<List<String>> {
        val root = model.root as DefaultMutableTreeNode
        val out = HashSet<List<String>>()
        fun visit(node: DefaultMutableTreeNode, path: List<String>) {
            for (i in 0 until node.childCount) {
                val child = node.getChildAt(i) as DefaultMutableTreeNode
                val key = keyOf(child) ?: continue
                val childPath = path + key
                if (isExpanded(TreePath(child.path))) {
                    out += childPath
                    visit(child, childPath)
                }
            }
        }
        visit(root, emptyList())
        return out
    }

    private fun unfold(node: DefaultMutableTreeNode, path: List<String>, unfolded: Set<List<String>>) {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            val key = keyOf(child) ?: continue
            val childPath = path + key
            if (childPath in unfolded) {
                expandPath(TreePath(child.path))
                unfold(child, childPath, unfolded)
            }
        }
    }

    private fun pathText(path: TreePath): String =
        path.path.drop(1).mapNotNull { keyOf(it as DefaultMutableTreeNode) }.fold("") { acc, k -> if (k.startsWith("[")) acc + k else if (acc.isEmpty()) k else "$acc.$k" }

    private inner class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val item = (value as? DefaultMutableTreeNode)?.userObject as? Item ?: return
            when {
                item.key != null -> {
                    append(item.key, attributes(DefaultLanguageHighlighterColors.INSTANCE_FIELD))
                    append(": ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                item.index != null -> append("${item.index}: ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            val v = item.value
            if (plainStrings && v is JsonPrimitive && v.isString) append(v.content) else appendValue(this, v, expanded)
        }
    }

    companion object {
        const val SPECIAL = "__dockside"

        private val pretty = Json { prettyPrint = true }

        fun isSpecial(json: JsonElement) = json is JsonObject && json.size == 1 && json.keys.first() == SPECIAL

        fun specialText(json: JsonElement) = ((json as JsonObject)[SPECIAL] as? JsonPrimitive)?.contentOrNull.orEmpty()

        /** [json] as indented JSON text, special values as their text. */
        fun pretty(json: JsonElement): String = when {
            isSpecial(json) -> specialText(json)
            json is JsonObject && json.size == 1 && json.keys.first() == JSON_TEXT -> pretty(json.values.first())
            else -> pretty.encodeToString(JsonElement.serializer(), json)
        }

        internal fun attributes(key: TextAttributesKey): SimpleTextAttributes =
            EditorColorsManager.getInstance().globalScheme.getAttributes(key)?.let { SimpleTextAttributes.fromTextAttributes(it) }
                ?: SimpleTextAttributes.REGULAR_ATTRIBUTES

        /** A value on one line: primitives in the editor's colours, containers summed up (or a short preview). */
        fun appendValue(renderer: com.intellij.ui.SimpleColoredComponent, json: JsonElement, expanded: Boolean = false) {
            when {
                isSpecial(json) -> renderer.append(specialText(json), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                json is JsonNull -> renderer.append("null", attributes(DefaultLanguageHighlighterColors.KEYWORD))
                json is JsonPrimitive && json.isString -> renderer.append("\"${json.content}\"", attributes(DefaultLanguageHighlighterColors.STRING))
                json is JsonPrimitive && json.booleanOrNull != null -> renderer.append(json.content, attributes(DefaultLanguageHighlighterColors.KEYWORD))
                json is JsonPrimitive && json.doubleOrNull != null -> renderer.append(json.content, attributes(DefaultLanguageHighlighterColors.NUMBER))
                json is JsonPrimitive -> renderer.append(json.content)
                json is JsonObject && json.size == 1 && json.keys.first() == JSON_TEXT -> {
                    appendValue(renderer, json.values.first(), expanded)
                    renderer.append("   JSON string", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                }
                json is JsonObject && json.size == 1 && json.keys.first() == "$SPECIAL:Map" -> renderer.append("Map(${(json.values.first() as? JsonArray)?.size ?: 0})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                json is JsonObject && json.size == 1 && json.keys.first() == "$SPECIAL:Set" -> renderer.append("Set(${(json.values.first() as? JsonArray)?.size ?: 0})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                json is JsonObject -> renderer.append(if (expanded) "{${count(json.size, "key")}}" else summary(json), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                json is JsonArray -> renderer.append(if (expanded) "[${count(json.size, "item")}]" else summary(json), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }

        private fun count(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"

        /** A folded value's first keys or items, as Redux DevTools shows them: `{ id: 1, name: "Ada", … }`. */
        fun summary(json: JsonElement, budget: Int = 60): String {
            fun short(v: JsonElement): String = when {
                isSpecial(v) -> specialText(v)
                v is JsonObject && v.size == 1 && v.keys.first() == JSON_TEXT -> short(v.values.first())
                v is JsonObject -> if (v.isEmpty()) "{}" else "{…}"
                v is JsonArray -> if (v.isEmpty()) "[]" else "Array(${v.size})"
                v is JsonPrimitive && v.isString -> "\"${v.content.take(20)}${if (v.content.length > 20) "…" else ""}\""
                else -> v.toString()
            }
            val parts = when (json) {
                is JsonObject -> json.entries.filter { !it.key.startsWith(SPECIAL) }.map { (k, v) -> "$k: ${short(v)}" }
                is JsonArray -> json.map { short(it) }
                else -> return short(json)
            }
            val (open, close) = if (json is JsonArray) "[" to "]" else "{" to "}"
            if (parts.isEmpty()) return "$open$close"
            val out = StringBuilder()
            for ((i, p) in parts.withIndex()) {
                if (out.length + p.length > budget && i > 0) {
                    out.append(", …")
                    break
                }
                if (i > 0) out.append(", ")
                out.append(p)
            }
            return "$open $out $close" + if (json is JsonArray) "  ${count(json.size, "item")}" else ""
        }

        /** A string that holds JSON (redux-persist's slices, a value stored with JSON.stringify): `{"__dockside:json": value}`. */
        const val JSON_TEXT = "$SPECIAL:json"

        /**
         * [json] with the JSON written inside its strings decoded, as redux-persist and most key-value
         * stores keep it, so it unfolds like the rest. Decoded strings are marked [JSON_TEXT].
         */
        fun decodeNested(json: JsonElement, depth: Int = 0): JsonElement {
            if (depth > 6) return json
            return when {
                json is JsonPrimitive && json.isString -> {
                    val t = json.content.trim()
                    val inner = if (t.length >= 2 && ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]")))) parse(t) else null
                    if (inner != null) JsonObject(mapOf(JSON_TEXT to decodeNested(inner, depth + 1))) else json
                }
                json is JsonObject && !isSpecial(json) -> JsonObject(json.mapValues { decodeNested(it.value, depth + 1) })
                json is JsonArray -> JsonArray(json.map { decodeNested(it, depth + 1) })
                else -> json
            }
        }

        fun parse(text: String?): JsonElement? = text?.takeIf { it.isNotBlank() }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    }
}
