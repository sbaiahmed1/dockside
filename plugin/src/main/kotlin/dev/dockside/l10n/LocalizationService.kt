package dev.dockside.l10n

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.dockside.a11y.AccessibilityService
import dev.dockside.preview.PreviewService
import dev.dockside.router.RouterService
import dev.dockside.runtime.RuntimeBridge
import dev.dockside.settings.DeviceSettingsService
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Localization checks of the screen shown: the texts that stay the same in another language (not
 * translated), and the layout with pseudo-localized text (accented, 40% longer), using the
 * accessibility audit's layout comparison.
 */
@Service(Service.Level.PROJECT)
class LocalizationService(private val project: Project) {
    private val bridge get() = RuntimeBridge.getInstance(project)

    /** The texts on the screen now. */
    suspend fun texts(): List<String> {
        val raw = bridge.callAsync("layoutSnapshot", timeoutMillis = 30_000) as? JsonObject ?: return emptyList()
        return (raw["texts"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull?.takeIf { t -> !t.startsWith("image:") } }
    }

    /** Puts the screen back after the app restarted (a language change restarts it): the open preview, or the route. */
    private suspend fun waitAndRestore(preview: dev.dockside.preview.RegisteredPreview?, route: String?) {
        delay(3000)
        withTimeoutOrNull(90_000) {
            while (runCatching { bridge.call("ping") }.getOrNull() != JsonPrimitive("pong")) delay(500)
        }
        delay(3000)
        val previews = PreviewService.getInstance(project)
        if (preview != null) {
            withTimeoutOrNull(60_000) {
                while (true) {
                    // Same title and file (the restarted app reports its locations afresh).
                    val match = runCatching { previews.list() }.getOrDefault(emptyList())
                        .firstOrNull { it.title == preview.title && it.location?.file == preview.location?.file }
                    if (match != null && runCatching { previews.show(match) }.getOrNull() == dev.dockside.preview.PreviewResult.Shown) break
                    delay(1000)
                }
            }
        } else if (route != null) {
            RouterService.getInstance(project).open(route)
        }
        delay(2000)
    }

    /**
     * The texts of the screen that are the same in [locale] as now: probably not translated. Words
     * without letters (numbers, symbols) are left out. The app's language is put back afterwards.
     */
    suspend fun untranslated(locale: String): List<String> {
        val settings = DeviceSettingsService.getInstance(project)
        val preview = PreviewService.getInstance(project).open.value
        val route = RouterService.getInstance(project).current.value?.display
        val before = texts()
        val original = runCatching { settings.appLocale() }.getOrNull()
        try {
            settings.setLocale(locale)
            waitAndRestore(preview, route)
            val after = texts().toSet()
            return before.filter { it in after && it.any { c -> c.isLetter() } && it.length > 1 }.distinct()
        } finally {
            runCatching { if (original != null) settings.setLocale(original) else settings.resetLocale() }
            waitAndRestore(preview, route)
        }
    }

    /** Layout problems with pseudo-localized text: cut off, overlapping, off screen. */
    suspend fun pseudoLayout(): List<dev.dockside.a11y.A11yIssue> {
        val before = bridge.callAsync("layoutSnapshot", timeoutMillis = 30_000) ?: return emptyList()
        try {
            bridge.callAsync("setPseudoLocalization", buildJsonObject { put("on", true) })
            delay(1500)
            val raw = bridge.callAsync("layoutCompare", buildJsonObject {
                put("before", before)
                put("context", CONTEXT)
                put("textSizeIncreased", false)
                put("longerText", true)
            }, timeoutMillis = 60_000) as? JsonObject ?: return emptyList()
            return AccessibilityService.parse(raw).issues
        } finally {
            runCatching { bridge.callAsync("setPseudoLocalization", buildJsonObject { put("on", false) }) }
        }
    }

    /** Pseudo-localization left on, to look at the screen (off again with false). */
    suspend fun setPseudo(on: Boolean) = bridge.callAsync("setPseudoLocalization", buildJsonObject { put("on", on) })

    private fun JsonArray?.orEmpty() = this?.toList() ?: emptyList()

    companion object {
        const val CONTEXT = "With pseudo-localized text (40% longer)"

        fun getInstance(project: Project): LocalizationService = project.service()
    }
}
