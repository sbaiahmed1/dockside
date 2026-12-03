package dev.dockside.preview

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.cdp.StackFrame
import dev.dockside.cdp.str
import dev.dockside.inspector.StackParsing
import dev.dockside.project.AppRunner
import dev.dockside.runtime.RuntimeBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File

/** A `preview(...)` call registered in the running app. */
data class RegisteredPreview(val id: String, val title: String, val location: StackFrame?)

sealed interface PreviewResult {
    data object Shown : PreviewResult
    data class Failed(val message: String) : PreviewResult
}

/** Shows components registered with `@dockside/preview` in isolation on the device. */
@Service(Service.Level.PROJECT)
class PreviewService(private val project: Project) {
    private val _open = MutableStateFlow<RegisteredPreview?>(null)
    val open: StateFlow<RegisteredPreview?> = _open.asStateFlow()

    suspend fun list(): List<RegisteredPreview> {
        val bridge = RuntimeBridge.getInstance(project)
        val raw = bridge.evaluate("globalThis.__DOCKSIDE_PREVIEW__ ? globalThis.__DOCKSIDE_PREVIEW__.list() : null") as? JsonArray
            ?: return emptyList()
        val entries = raw.map { it.jsonObject }
        val frames = entries.map { e -> e["callSite"].str()?.let { StackParsing.parse(it).firstOrNull() } }
        val symbolicator = bridge.symbolicator
        val known = frames.filterNotNull()
        val mapped = if (symbolicator != null && known.isNotEmpty()) symbolicator.symbolicate(known) else known
        val byFrame = known.zip(mapped).toMap()
        // After Fast Refresh the file registers its previews again (new ids): the latest one counts.
        return entries.mapIndexed { i, e ->
            RegisteredPreview(e["id"].str().orEmpty(), e["title"].str() ?: "Preview", frames[i]?.let { byFrame[it] })
        }.asReversed().distinctBy { p -> p.title to p.location?.let { File(it.file).canonicalPath to it.line } }.asReversed()
    }

    /** Shows the preview whose `preview(...)` call is at [file]:[line] (1-based). */
    suspend fun showAt(file: String, line: Int): PreviewResult {
        if (RuntimeBridge.getInstance(project).client == null) {
            return PreviewResult.Failed("Start the app first (Run App in the Dockside tool window).")
        }
        val canonical = File(file).canonicalPath
        var previews = list()
        var match = previews.firstOrNull { p -> p.location?.let { File(it.file).canonicalPath == canonical && kotlin.math.abs(it.line - line) <= 1 } == true }
        if (match == null) {
            // The file may not have been loaded yet, or was just edited: reload once and look again.
            AppRunner.getInstance(project).reload().join()
            delay(2500)
            previews = list()
            match = previews.firstOrNull { p -> p.location?.let { File(it.file).canonicalPath == canonical && kotlin.math.abs(it.line - line) <= 1 } == true }
        }
        if (match == null) {
            return PreviewResult.Failed(
                if (previews.isEmpty()) "No previews are registered. Is this file imported by the app, and is @dockside/preview installed?"
                else "This preview is not registered in the running app. Save the file and try again.",
            )
        }
        return show(match)
    }

    suspend fun show(preview: RegisteredPreview): PreviewResult {
        val bridge = RuntimeBridge.getInstance(project)
        val call = "globalThis.__DOCKSIDE_PREVIEW__.show(${JsonPrimitive(preview.id)})"
        val result = bridge.evaluate(call)
        return if ((result as? JsonPrimitive)?.content == "true") {
            _open.value = preview
            PreviewResult.Shown
        } else {
            PreviewResult.Failed("The app did not open the preview.")
        }
    }

    /** Lays the shown preview out in [width] points (null: the screen's width). */
    suspend fun setFrame(width: Int?): Boolean =
        (RuntimeBridge.getInstance(project).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.setFrame ? globalThis.__DOCKSIDE_PREVIEW__.setFrame(${width ?: "null"}) : false") as? JsonPrimitive)?.content == "true"

    /** One prop of a preview's element, for the preview controls. */
    data class Prop(val name: String, val type: String, val editable: Boolean, val value: kotlinx.serialization.json.JsonElement)

    suspend fun props(preview: RegisteredPreview): List<Prop> {
        val raw = RuntimeBridge.getInstance(project).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.props ? globalThis.__DOCKSIDE_PREVIEW__.props(${JsonPrimitive(preview.id)}) : null")
            as? kotlinx.serialization.json.JsonObject ?: return emptyList()
        return raw.map { (name, v) ->
            val o = v.jsonObject
            Prop(name, o["type"].str() ?: "string", (o["editable"] as? JsonPrimitive)?.content == "true", o["value"] ?: kotlinx.serialization.json.JsonNull)
        }
    }

    /** Sets props of a preview (JSON values; JsonNull removes the IDE's value). */
    suspend fun setProps(preview: RegisteredPreview, values: Map<String, kotlinx.serialization.json.JsonElement>): Boolean {
        val json = kotlinx.serialization.json.JsonObject(values).toString()
        return (RuntimeBridge.getInstance(project).evaluate("globalThis.__DOCKSIDE_PREVIEW__.setProps(${JsonPrimitive(preview.id)}, $json)") as? JsonPrimitive)?.content == "true"
    }

    suspend fun close() {
        runCatching { RuntimeBridge.getInstance(project).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.hide()") }
        _open.value = null
    }

    companion object {
        fun getInstance(project: Project): PreviewService = project.service()
    }
}
