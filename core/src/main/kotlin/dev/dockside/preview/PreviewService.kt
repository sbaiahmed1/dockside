package dev.dockside.preview

import dev.dockside.core.host.DocksideContext
import dev.dockside.core.host.ServiceKey
import dev.dockside.core.host.docksideLogger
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

/** Shows components registered with `dockside-preview` in isolation on the device. */
class PreviewService(private val ctx: DocksideContext) {
    private val _open = MutableStateFlow<RegisteredPreview?>(null)
    val open: StateFlow<RegisteredPreview?> = _open.asStateFlow()

    suspend fun list(): List<RegisteredPreview> {
        val bridge = RuntimeBridge.getInstance(ctx)
        val raw = bridge.evaluate("globalThis.__DOCKSIDE_PREVIEW__ ? globalThis.__DOCKSIDE_PREVIEW__.list() : null") as? JsonArray
            ?: return emptyList()
        val entries = raw.map { it.jsonObject }
        val frames = entries.map { e -> e["callSite"].str()?.let { StackParsing.parse(it).firstOrNull() } }
        val symbolicator = bridge.symbolicator
        val known = frames.filterNotNull()
        val mapped = if (symbolicator != null && known.isNotEmpty()) symbolicator.symbolicate(known) else known
        val byFrame = known.zip(mapped).toMap()
        val all = entries.mapIndexed { i, e ->
            RegisteredPreview(e["id"].str().orEmpty(), e["title"].str() ?: "Preview", frames[i]?.let { byFrame[it] })
        }
        val counts = all.mapNotNull { it.location?.file }.distinct().associateWith { ctx.code.previewCallCount(it) }
        return latest(all) { file -> counts[file] }
    }

    /** Shows the preview whose `preview(...)` call is at [file]:[line] (1-based). */
    suspend fun showAt(file: String, line: Int): PreviewResult {
        if (RuntimeBridge.getInstance(ctx).client == null) {
            return PreviewResult.Failed("Run the app first: previews are shown in the running app.")
        }
        val canonical = File(file).canonicalPath
        var previews = list()
        var match = nearest(previews, canonical, line)
        if (match == null) {
            // The file may not have been loaded yet, or was just edited: reload once and look again.
            AppRunner.getInstance(ctx).reload().join()
            delay(2500)
            previews = list()
            match = nearest(previews, canonical, line)
        }
        if (match == null) {
            return PreviewResult.Failed(
                if (previews.isEmpty()) "No previews are registered. Is this file imported by the app, and is dockside-preview installed?"
                else "This preview is not registered in the running app. Save the file and try again.",
            )
        }
        return show(match)
    }

    suspend fun show(preview: RegisteredPreview): PreviewResult {
        val bridge = RuntimeBridge.getInstance(ctx)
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
        (RuntimeBridge.getInstance(ctx).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.setFrame ? globalThis.__DOCKSIDE_PREVIEW__.setFrame(${width ?: "null"}) : false") as? JsonPrimitive)?.content == "true"

    /**
     * One prop of a preview's component, for the preview controls. [set]: the preview's element sets
     * it (else it is only declared, and [value] is its default, or null). [choices]: a union of strings.
     */
    data class Prop(
        val name: String,
        val type: String,
        val editable: Boolean,
        val value: kotlinx.serialization.json.JsonElement,
        val set: Boolean = true,
        val choices: List<String> = emptyList(),
    )

    /** The props the preview's element sets, then those its component declares and it leaves out. */
    suspend fun props(preview: RegisteredPreview): List<Prop> {
        // Each half on its own: the app not answering must not hide the props the code declares.
        val raw = try {
            RuntimeBridge.getInstance(ctx).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.props ? globalThis.__DOCKSIDE_PREVIEW__.props(${JsonPrimitive(preview.id)}) : null")
                as? kotlinx.serialization.json.JsonObject
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.info("The app did not report the props of ${preview.title}", e)
            null
        }
        val declared = preview.location?.let { ctx.code.declaredProps(it.file, it.line) }.orEmpty()
        return merge(raw, declared)
    }

    companion object : ServiceKey<PreviewService>(::PreviewService) {
        private val LOG = docksideLogger<PreviewService>()

        /**
         * The previews as the source has them now. After Fast Refresh or a reload, an edited file
         * registers its previews again, under new ids (their lines moved), and the old ones stay
         * registered: of each file's previews, in the order registered, only the last [calls] (as many
         * as the file has `preview(…)` calls) are current.
         */
        fun latest(all: List<RegisteredPreview>, calls: (String) -> Int?): List<RegisteredPreview> {
            val byLocation = all.asReversed().distinctBy { p -> p.title to p.location?.let { File(it.file).canonicalPath to it.line } }.asReversed()
            val keep = byLocation.groupBy { it.location?.file }.flatMap { (file, previews) ->
                val n = file?.let(calls)
                if (n == null || n <= 0) previews else previews.takeLast(n)
            }.toSet()
            return byLocation.filter { it in keep }
        }

        /**
         * The preview whose call is on [line] of the file at [canonical], else one a line away (the app's line can be
         * off by one). The nearest wins: previews are often one per line.
         */
        fun nearest(previews: List<RegisteredPreview>, canonical: String, line: Int): RegisteredPreview? =
            previews.mapNotNull { p ->
                val at = p.location ?: return@mapNotNull null
                val distance = kotlin.math.abs(at.line - line)
                if (distance <= 1 && File(at.file).canonicalPath == canonical) p to distance else null
            }.minByOrNull { it.second }?.first

        fun merge(raw: kotlinx.serialization.json.JsonObject?, declared: List<dev.dockside.core.code.DeclaredProp>): List<Prop> {
            val byName = declared.associateBy { it.name }
            val set = raw.orEmpty().map { (name, v) ->
                val o = v.jsonObject
                Prop(name, o["type"].str() ?: "string", (o["editable"] as? JsonPrimitive)?.content == "true", o["value"] ?: kotlinx.serialization.json.JsonNull,
                    choices = byName[name]?.choices.orEmpty())
            }
            val missing = declared.filter { d -> set.none { it.name == d.name } }.map { d ->
                Prop(d.name, d.type, d.type in setOf("boolean", "number", "string"), d.default ?: kotlinx.serialization.json.JsonNull, set = false, choices = d.choices)
            }
            return set + missing
        }
    }

    /** Sets props of a preview (JSON values; JsonNull removes the IDE's value). */
    suspend fun setProps(preview: RegisteredPreview, values: Map<String, kotlinx.serialization.json.JsonElement>): Boolean {
        val json = kotlinx.serialization.json.JsonObject(values).toString()
        return (RuntimeBridge.getInstance(ctx).evaluate("globalThis.__DOCKSIDE_PREVIEW__.setProps(${JsonPrimitive(preview.id)}, $json)") as? JsonPrimitive)?.content == "true"
    }

    suspend fun close() {
        runCatching { RuntimeBridge.getInstance(ctx).evaluate("globalThis.__DOCKSIDE_PREVIEW__ && globalThis.__DOCKSIDE_PREVIEW__.hide()") }
        _open.value = null
    }
}
