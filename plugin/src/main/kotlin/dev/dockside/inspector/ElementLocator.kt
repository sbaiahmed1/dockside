package dev.dockside.inspector

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import dev.dockside.cdp.StackFrame
import dev.dockside.components.ComponentTreeService
import dev.dockside.runtime.BridgeState
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.style.StyleService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File

/**
 * Finds the elements on the device created by a line of JSX, and (when "Follow Editor Cursor" is
 * on) selects the one under the editor's cursor in Styles, outlined on the device.
 */
@Service(Service.Level.PROJECT)
class ElementLocator(private val project: Project, private val scope: CoroutineScope) {
    data class Element(val id: Int, val name: String, val host: Boolean, val usage: StackFrame)

    /** What following the cursor found last: "View · 1 of 3", or why nothing was selected. */
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    var following: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(FOLLOW, true)
        set(value) {
            PropertiesComponent.getInstance(project).setValue(FOLLOW, value, true)
            if (!value) _status.value = null
        }

    /** Cursor moves until then come from the plugin opening source (a click on the device), not the user. */
    @Volatile private var ignoreUntil = 0L

    /** The plugin is about to move the cursor itself: that move must not change the selection. */
    fun ignoreNextNavigation() {
        ignoreUntil = System.currentTimeMillis() + 1500
    }

    private var installed = false
    private var job: Job? = null
    private var lastKey: String? = null

    /** The elements on screen whose JSX starts at [line] (1-based) of [file], closest column first. */
    suspend fun elementsAt(file: String, line: Int, column: Int): List<Element> {
        val bridge = RuntimeBridge.getInstance(project)
        val raw = bridge.call("elementSites") as? JsonArray ?: return emptyList()
        data class Site(val id: Int, val name: String, val host: Boolean, val frames: List<StackFrame>)
        val sites = raw.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = (o["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: "?"
            val host = (o["host"] as? JsonPrimitive)?.booleanOrNull ?: false
            val source = o["source"] as? JsonObject
            val frames = if (source != null) {
                listOf(StackFrame(name, (source["file"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    (source["line"] as? JsonPrimitive)?.intOrNull ?: 0, (source["column"] as? JsonPrimitive)?.intOrNull ?: 0))
            } else {
                StackParsing.parse((o["stack"] as? JsonPrimitive)?.contentOrNull.orEmpty()).take(6)
            }
            Site(id, name, host, frames)
        }
        // One request for every frame (the symbolicator caches what it has seen).
        val all = sites.flatMap { it.frames }.distinct()
        val mapped = bridge.symbolicator?.symbolicate(all)?.let { all.zip(it).toMap() } ?: all.associateWith { it }
        val wanted = canonical(file)
        return sites.mapNotNull { site ->
            val usage = site.frames.map { mapped[it] ?: it }.firstOrNull { it.isProjectSource } ?: return@mapNotNull null
            if (usage.line != line || canonical(usage.file) != wanted) return@mapNotNull null
            Element(site.id, site.name, site.host, usage)
        }.sortedWith(compareBy({ kotlin.math.abs(it.usage.column - column) }, { it.host }))
    }

    private fun canonical(path: String) = runCatching { File(path).canonicalPath }.getOrDefault(path)

    /** Starts listening to the editors' cursors (once per project). */
    fun install() {
        if (installed) return
        installed = true
        EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) = onCaret(event)
        }, project)
    }

    private fun onCaret(event: CaretEvent) {
        if (!following) return
        val editor = event.editor
        if (editor.project != project) return
        if (RuntimeBridge.getInstance(project).state.value !is BridgeState.Connected) return
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        if (file.extension?.lowercase() !in setOf("js", "jsx", "ts", "tsx")) return
        val offset = editor.caretModel.offset
        // The JSX tag under the cursor; reading the file's structure needs IntelliJ's read lock.
        val (tagName, start) = com.intellij.openapi.application.runReadAction {
            val psi = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) ?: return@runReadAction null
            val tag = PsiTreeUtil.getParentOfType(psi.findElementAt(offset), XmlTag::class.java, false) ?: return@runReadAction null
            tag.name to tag.textRange.startOffset
        } ?: return
        val line = editor.document.getLineNumber(start)
        val column = start - editor.document.getLineStartOffset(line)
        val key = "${file.path}:$line:$column"
        if (key == lastKey) return
        lastKey = key
        // The plugin opened this code for a selection made on the device: that selection stays.
        if (System.currentTimeMillis() < ignoreUntil) return
        job?.cancel()
        job = scope.launch {
            delay(250)
            val found = runCatching { elementsAt(file.path, line + 1, column) }.getOrDefault(emptyList())
            val styles = StyleService.getInstance(project)
            if (found.isEmpty()) {
                // Nothing on the device comes from this tag: don't leave another screen's element selected.
                val shown = dev.dockside.router.RouterService.getInstance(project).current.value?.display
                _status.value = "<$tagName> (${file.name}:${line + 1}) is not on the device's screen" + (shown?.let { ", which shows $it" } ?: "")
                if (styles.target.value != null) styles.select(null)
                ComponentTreeService.getInstance(project).clearHighlight()
                return@launch
            }
            // The selection is already this element or inside it (picked on the device): keep it.
            val current = styles.target.value
            if (current != null) {
                val holder = runCatching {
                    RuntimeBridge.getInstance(project).call("ancestorAmong", kotlinx.serialization.json.buildJsonObject {
                        put("id", JsonPrimitive(current))
                        put("candidates", JsonArray(found.map { JsonPrimitive(it.id) }))
                    })
                }.getOrNull()
                if (holder is JsonPrimitive && holder.intOrNull != null) {
                    _status.value = if (found.size > 1) "<$tagName> · rendered ${found.size} times, showing the one you picked" else null
                    return@launch
                }
            }
            val chosen = found.first()
            _status.value = if (found.size > 1) "<$tagName> · rendered ${found.size} times, showing the first (pick another on the device)" else null
            styles.select(chosen.id)
            ComponentTreeService.getInstance(project).reveal(chosen.id)
            ComponentTreeService.getInstance(project).highlight(chosen.id)
        }
    }

    companion object {
        private const val FOLLOW = "dockside.followEditorCursor"

        fun getInstance(project: Project): ElementLocator = project.service()
    }
}
