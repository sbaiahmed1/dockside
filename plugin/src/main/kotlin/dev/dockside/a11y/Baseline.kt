package dev.dockside.a11y

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.ZonedDateTime

/**
 * A saved audit to compare later audits with: what is new, what was fixed, what is still open.
 * Kept in the project (`.dockside/accessibility-baseline.json`) so it can be shared and reviewed.
 *
 * Issues are matched by a fingerprint that survives unrelated changes: the rule, the screen, the
 * components that created the element, its element type and the text the message quotes; not its
 * position on screen or measured values (contrast ratios, durations).
 */
object Baseline {
    data class Entry(
        val fingerprint: String,
        val rule: String,
        val title: String,
        val severity: IssueSeverity,
        val screen: String?,
        val component: String,
        val message: String,
    )

    /** [screens]: the screens it covers (an issue on another screen is neither new nor fixed). */
    data class Saved(val savedAt: String, val device: String?, val screens: List<String>, val entries: List<Entry>)

    data class Comparison(
        val saved: Saved,
        val new: List<A11yIssue>,
        val open: List<A11yIssue>,
        val fixed: List<Entry>,
    ) {
        private val newSet = new.map { System.identityHashCode(it) }.toSet()
        fun isNew(issue: A11yIssue) = System.identityHashCode(issue) in newSet
    }

    private val QUOTED = Regex("\"([^\"]{1,60})\"")

    fun fingerprint(issue: A11yIssue, screen: String?): String {
        if (issue.file != null) return listOf(issue.rule, issue.file.name).joinToString("|")
        val subject = QUOTED.find(issue.message)?.groupValues?.get(1).orEmpty()
        return listOf(issue.rule, screen.orEmpty(), issue.owners.take(3).joinToString(">") { it.second }, issue.element, subject).joinToString("|")
    }

    /** The screens a result covers: each audited screen, or the one screen it was run on. */
    fun screensOf(result: AuditResult): List<String> =
        if (result.screens.isNotEmpty()) result.screens.filter { it.result != null }.map { it.screen } else listOf(result.screenName ?: "")

    private fun screenOf(issue: A11yIssue, result: AuditResult) = if (issue.file != null) null else issue.screen ?: result.screenName ?: ""

    fun of(result: AuditResult, device: String?, now: ZonedDateTime = ZonedDateTime.now()) = Saved(
        savedAt = now.withNano(0).toString(),
        device = device,
        screens = screensOf(result),
        entries = result.issues.map { issue ->
            val screen = screenOf(issue, result)
            Entry(fingerprint(issue, screen), issue.rule, issue.title, issue.severity, screen, issue.component, issue.message)
        },
    )

    /** Compares [result] with [saved], on the screens both cover (null when they share none). */
    fun compare(saved: Saved, result: AuditResult): Comparison? {
        val screens = screensOf(result).toSet()
        val shared = screens intersect saved.screens.toSet()
        if (shared.isEmpty()) return null
        val remaining = saved.entries.filter { it.screen == null || it.screen in shared }.groupBy { it.fingerprint }.mapValues { it.value.toMutableList() }.toMutableMap()
        val new = mutableListOf<A11yIssue>()
        val open = mutableListOf<A11yIssue>()
        for (issue in result.issues) {
            val screen = screenOf(issue, result)
            if (screen != null && screen !in shared) continue
            val match = remaining[fingerprint(issue, screen)]
            if (match != null && match.isNotEmpty()) {
                match.removeAt(0)
                open += issue
            } else {
                new += issue
            }
        }
        return Comparison(saved, new, open, remaining.values.flatten())
    }

    fun file(basePath: String) = File(basePath, ".dockside/accessibility-baseline.json")

    private val json = Json { prettyPrint = true }

    fun write(saved: Saved, target: File) {
        target.parentFile.mkdirs()
        val obj = buildJsonObject {
            put("savedAt", saved.savedAt)
            saved.device?.let { put("device", it) }
            put("screens", buildJsonArray { saved.screens.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("issues", JsonArray(saved.entries.map { e ->
                buildJsonObject {
                    put("fingerprint", e.fingerprint)
                    put("rule", e.rule)
                    put("title", e.title)
                    put("severity", e.severity.name.lowercase())
                    e.screen?.let { put("screen", it) }
                    put("component", e.component)
                    put("message", e.message)
                }
            }))
        }
        target.writeText(json.encodeToString(JsonObject.serializer(), obj) + "\n")
    }

    fun read(source: File): Saved? = runCatching {
        val obj = Json.parseToJsonElement(source.readText()).jsonObject
        Saved(
            savedAt = obj["savedAt"]!!.jsonPrimitive.content,
            device = obj["device"]?.jsonPrimitive?.content,
            screens = obj["screens"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            entries = obj["issues"]!!.jsonArray.map { element ->
                val e = element.jsonObject
                fun s(k: String) = e[k]?.jsonPrimitive?.content
                Entry(s("fingerprint")!!, s("rule")!!, s("title").orEmpty(), IssueSeverity.valueOf(s("severity")!!.uppercase()), s("screen"), s("component").orEmpty(), s("message").orEmpty())
            },
        )
    }.getOrNull()
}
