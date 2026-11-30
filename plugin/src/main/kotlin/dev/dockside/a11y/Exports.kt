package dev.dockside.a11y

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZonedDateTime

/**
 * The audit for machines: JSON (every issue and criterion) and JUnit XML, which CI servers show as
 * test results. In JUnit, each screen is a test suite and each success criterion a test case: it
 * fails on errors (on new errors only, when compared with a baseline), passes with its warnings
 * listed, and is skipped when it needs a manual check, does not apply or needs the full audit.
 */
object Exports {
    private val json = Json { prettyPrint = true }

    private fun issueJson(issue: A11yIssue, comparison: Baseline.Comparison?) = buildJsonObject {
        put("rule", issue.rule)
        put("title", issue.title)
        put("severity", issue.severity.name.lowercase())
        issue.screen?.let { put("screen", it) }
        put("component", issue.component)
        put("element", issue.element)
        put("message", issue.message)
        put("reference", buildJsonObject {
            issue.reference.enV3?.let { put("en301549v3", it) }
            issue.reference.enV4?.let { put("en301549v4", it) }
            issue.reference.wcag?.let { put("wcag", it) }
            put("title", issue.reference.title)
        })
        issue.frame?.let { f -> put("frame", buildJsonObject { put("x", f.x); put("y", f.y); put("width", f.width); put("height", f.height) }) }
        issue.file?.let { put("file", it.path); put("line", issue.line) }
        if (comparison != null) put("baseline", if (comparison.isNew(issue)) "new" else if (issue in comparison.open) "open" else "not compared")
    }

    fun json(result: AuditResult, comparison: Baseline.Comparison?, app: String, device: String, now: ZonedDateTime = ZonedDateTime.now()): String {
        val screens = ConformanceReport.screens(result)
        val obj = buildJsonObject {
            put("app", app)
            put("device", device)
            put("platform", result.platform.name.lowercase())
            put("generated", now.withNano(0).toString())
            put("fullAudit", result.full)
            put("summary", buildJsonObject {
                for (s in IssueSeverity.entries) put(s.name.lowercase(), result.issues.count { it.severity == s })
            })
            put("criteria", JsonArray(ConformanceReport.CRITERIA.map { c ->
                buildJsonObject {
                    put("wcag", c.wcag)
                    put("title", c.title)
                    c.enV3?.let { put("en301549v3", it) }
                    c.enV4?.let { put("en301549v4", it) }
                    put("status", ConformanceReport.status(c, result.issues, result.inventory, result.full).name.lowercase())
                }
            }))
            put("screens", JsonArray(screens.map { s ->
                buildJsonObject {
                    put("name", s.screen)
                    s.note?.let { put("notAudited", it) }
                    s.result?.let { r -> put("issues", r.issues.count { it.file == null }) }
                }
            }))
            put("issues", JsonArray(result.issues.map { issueJson(it, comparison) }))
            if (comparison != null) {
                put("baseline", buildJsonObject {
                    put("savedAt", comparison.saved.savedAt)
                    put("new", comparison.new.size)
                    put("open", comparison.open.size)
                    put("fixed", JsonArray(comparison.fixed.map { e ->
                        buildJsonObject {
                            put("rule", e.rule); put("title", e.title); put("severity", e.severity.name.lowercase())
                            e.screen?.let { put("screen", it) }; put("component", e.component); put("message", e.message)
                        }
                    }))
                })
            }
        }
        return json.encodeToString(JsonObject.serializer(), obj) + "\n"
    }

    fun junit(result: AuditResult, comparison: Baseline.Comparison?, app: String, now: ZonedDateTime = ZonedDateTime.now()): String {
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        val screens = ConformanceReport.screens(result).filter { it.result != null }
        var allTests = 0
        var allFailures = 0
        val suites = StringBuilder()
        for (screen in screens) {
            val r = screen.result!!
            // The combined result's issues (those the baseline comparison knows), for this screen.
            val screenIssues = if (result.screens.isEmpty()) result.issues else result.issues.filter { it.file != null || it.screen == screen.screen }
            var tests = 0
            var failures = 0
            var skipped = 0
            val cases = StringBuilder()
            for (c in ConformanceReport.CRITERIA) {
                tests++
                val status = ConformanceReport.status(c, screenIssues, r.inventory, r.full || result.full)
                val found = ConformanceReport.issuesFor(c, screenIssues)
                val failing = found.filter { it.severity == IssueSeverity.ERROR && (comparison == null || comparison.isNew(it) || it !in comparison.open) }
                val name = "WCAG ${c.wcag} ${c.title}" + (c.enV3 ?: c.enV4)?.let { " (EN $it)" }.orEmpty()
                cases.append("    <testcase classname=\"${xml("$app.${screen.screen}")}\" name=\"${xml(name)}\">\n")
                when {
                    failing.isNotEmpty() -> {
                        failures++
                        cases.append("      <failure message=\"${xml("${failing.size} ${if (comparison != null) "new " else ""}error${if (failing.size > 1) "s" else ""}")}\" type=\"${c.wcag}\">")
                        cases.append(xml(failing.joinToString("\n") { "${it.title} · ${it.component} · ${it.element}: ${it.message}" }))
                        cases.append("</failure>\n")
                    }
                    status == ConformanceReport.Status.MANUAL || status == ConformanceReport.Status.NOT_APPLICABLE || status == ConformanceReport.Status.NOT_RUN -> {
                        skipped++
                        cases.append("      <skipped message=\"${xml(status.text)}\"/>\n")
                    }
                }
                if (found.isNotEmpty() && failing.size < found.size) {
                    cases.append("      <system-out>${xml((found - failing.toSet()).joinToString("\n") { "${it.severity.name.lowercase()}: ${it.title} · ${it.component}: ${it.message}" })}</system-out>\n")
                }
                cases.append("    </testcase>\n")
            }
            allTests += tests
            allFailures += failures
            suites.append("  <testsuite name=\"${xml("Accessibility · ${screen.screen}")}\" tests=\"$tests\" failures=\"$failures\" errors=\"0\" skipped=\"$skipped\" timestamp=\"${now.withNano(0).toLocalDateTime()}\">\n")
            suites.append(cases)
            suites.append("  </testsuite>\n")
        }
        out.append("<testsuites name=\"${xml("Accessibility: $app")}\" tests=\"$allTests\" failures=\"$allFailures\">\n")
        out.append(suites)
        out.append("</testsuites>\n")
        return out.toString()
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        .filter { it == '\n' || it == '\t' || it >= ' ' }
}
