package dev.dockside.a11y

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.imageio.ImageIO

/**
 * A conformance report in the style of EN 301 549 / RAAM evaluations: every success criterion of
 * clause 11 (software) with a status per screen, the issues found, and screenshots with the issues
 * outlined. Automated checks cannot establish conformance on their own: criteria without findings
 * are reported as "No issues found", and those Dockside cannot check as "Manual check".
 */
object ConformanceReport {
    enum class Status(val text: String, val css: String) {
        FAILED("Failed", "failed"),
        REVIEW("To review", "review"),
        NO_ISSUES("No issues found", "ok"),
        NOT_APPLICABLE("Not applicable", "na"),
        NOT_RUN("Run Full Audit", "notrun"),
        MANUAL("Manual check", "manual"),
    }

    /** A success criterion: its EN 301 549 clauses (V3.2.1, V4.1.1) and WCAG number. */
    data class Criterion(
        val wcag: String,
        val title: String,
        val enV3: String?,
        val enV4: String?,
        /** Dockside has automated checks for it. */
        val automated: Boolean,
        /** Whether it applies to a screen with this content (null: unknown, assumed to apply). */
        val applies: (Inventory?) -> Boolean = { true },
        /** Its checks run only in the full audit (text size, landscape, motion). */
        val needsFullAudit: Boolean = false,
        val note: String? = null,
    )

    private val withVideo: (Inventory?) -> Boolean = { it == null || it.videos > 0 }
    private val withImages: (Inventory?) -> Boolean = { it == null || it.images > 0 }
    private val withInputs: (Inventory?) -> Boolean = { it == null || it.inputs > 0 }

    val CRITERIA = listOf(
        Criterion("1.1.1", "Non-text content", "11.1.1.1.1", "11.1.1.1", true, withImages),
        Criterion("1.2.1", "Audio-only and video-only (prerecorded)", "11.1.2.1.1", "11.1.2.1", false),
        Criterion("1.2.2", "Captions (prerecorded)", "11.1.2.2", "11.1.2.2", true, withVideo),
        Criterion("1.2.3", "Audio description or media alternative (prerecorded)", "11.1.2.3.1", "11.1.2.3", false, withVideo),
        Criterion("1.2.5", "Audio description (prerecorded)", "11.1.2.5", "11.1.2.5", false, withVideo),
        Criterion("1.3.1", "Info and relationships", "11.1.3.1.1", "11.1.3.1", true),
        Criterion("1.3.2", "Meaningful sequence", "11.1.3.2.1", "11.1.3.2", true),
        Criterion("1.3.3", "Sensory characteristics", "11.1.3.3", "11.1.3.3", false),
        Criterion("1.3.4", "Orientation", "11.1.3.4", "11.1.3.4", true),
        Criterion("1.3.5", "Identify input purpose", "11.1.3.5.1", "11.1.3.5", true, withInputs),
        Criterion("1.4.1", "Use of colour", "11.1.4.1", "11.1.4.1", true),
        Criterion("1.4.2", "Audio control", "11.1.4.2", "11.1.4.2", true, withVideo),
        Criterion("1.4.3", "Contrast (minimum)", "11.1.4.3", "11.1.4.3", true),
        Criterion("1.4.4", "Resize text", "11.1.4.4.1", "11.1.4.4", true, needsFullAudit = true),
        Criterion("1.4.5", "Images of text", "11.1.4.5.1", "11.1.4.5", false),
        Criterion("1.4.10", "Reflow", "11.1.4.10", "11.1.4.10", true, needsFullAudit = true),
        Criterion("1.4.11", "Non-text contrast", "11.1.4.11", "11.1.4.11", true),
        Criterion("1.4.12", "Text spacing", "11.1.4.12", "11.1.4.12", true, needsFullAudit = true),
        Criterion("1.4.13", "Content on hover or focus", "11.1.4.13", "11.1.4.13", false),
        Criterion("2.1.1", "Keyboard", "11.2.1.1.1", "11.2.1.1", true),
        Criterion("2.1.2", "No keyboard trap", "11.2.1.2", "11.2.1.2", false),
        Criterion("2.1.4", "Character key shortcuts", "11.2.1.4.1", "11.2.1.4", false),
        Criterion("2.2.1", "Timing adjustable", "11.2.2.1", "11.2.2.1", true, note = "Automated for messages that appear and go while the app runs; other time limits need a manual check."),
        Criterion("2.2.2", "Pause, stop, hide", "11.2.2.2", "11.2.2.2", true, needsFullAudit = true),
        Criterion("2.3.1", "Three flashes or below threshold", "11.2.3.1", "11.2.3.1", true, needsFullAudit = true),
        Criterion("2.4.2", "Titled (non-web software titled)", null, "11.2.4.2", true, note = "Void for software in V3.2.1; required by V4.1.1."),
        Criterion("2.4.3", "Focus order", "11.2.4.3", "11.2.4.3", true),
        Criterion("2.4.4", "Link purpose (in context)", "11.2.4.4", "11.2.4.4", false),
        Criterion("2.4.6", "Headings and labels", "11.2.4.6", "11.2.4.6", true),
        Criterion("2.4.7", "Focus visible", "11.2.4.7", "11.2.4.7", false),
        Criterion("2.4.11", "Focus not obscured (minimum)", null, "11.2.4.11", false, note = "WCAG 2.2; V4.1.1 only."),
        Criterion("2.5.1", "Pointer gestures", "11.2.5.1", "11.2.5.1", true),
        Criterion("2.5.2", "Pointer cancellation", "11.2.5.2", "11.2.5.2", true),
        Criterion("2.5.3", "Label in name", "11.2.5.3.1", "11.2.5.3", true),
        Criterion("2.5.4", "Motion actuation", "11.2.5.4", "11.2.5.4", true),
        Criterion("2.5.7", "Dragging movements", null, "11.2.5.7", false, note = "WCAG 2.2; V4.1.1 only."),
        Criterion("2.5.8", "Target size (minimum)", null, "11.2.5.8", true, note = "WCAG 2.2; V4.1.1 only."),
        Criterion("3.1.1", "Language of software", "11.3.1.1.1", "11.3.1.1", false),
        Criterion("3.2.1", "On focus", "11.3.2.1", "11.3.2.1", false),
        Criterion("3.2.2", "On input", "11.3.2.2", "11.3.2.2", false),
        Criterion("3.3.1", "Error identification", "11.3.3.1.1", "11.3.3.1", true, withInputs),
        Criterion("3.3.2", "Labels or instructions", "11.3.3.2", "11.3.3.2", true, withInputs),
        Criterion("3.3.3", "Error suggestion", "11.3.3.3", "11.3.3.3", false, withInputs),
        Criterion("3.3.4", "Error prevention (legal, financial, data)", "11.3.3.4", "11.3.3.4", false),
        Criterion("3.3.7", "Redundant entry", null, "11.3.3.7", false, note = "WCAG 2.2; V4.1.1 only."),
        Criterion("3.3.8", "Accessible authentication (minimum)", null, "11.3.3.8", false, note = "WCAG 2.2; V4.1.1 only."),
        Criterion("4.1.1", "Parsing", "11.4.1.1.1", null, false, { false }, note = "Native apps expose no markup to parse; removed in WCAG 2.2."),
        Criterion("4.1.2", "Name, role, value", "11.4.1.2.1", "11.4.1.2", true),
        Criterion("4.1.3", "Status messages", "11.4.1.3.1", "11.4.1.3", true),
    )

    /** The issues that fall under a criterion (by the WCAG criterion each rule references). */
    fun issuesFor(criterion: Criterion, issues: List<A11yIssue>): List<A11yIssue> =
        issues.filter { issue -> issue.reference.wcag?.substringBefore(' ') == criterion.wcag }

    fun status(criterion: Criterion, issues: List<A11yIssue>, inventory: Inventory?, full: Boolean): Status {
        if (!criterion.applies(inventory)) return Status.NOT_APPLICABLE
        val found = issuesFor(criterion, issues)
        if (found.any { it.severity == IssueSeverity.ERROR }) return Status.FAILED
        if (found.isNotEmpty()) return Status.REVIEW
        if (!criterion.automated) return Status.MANUAL
        if (criterion.needsFullAudit && !full) return Status.NOT_RUN
        return Status.NO_ISSUES
    }

    /** The screens of the result: each audited screen, or the single screen audited. */
    fun screens(result: AuditResult): List<ScreenAudit> =
        result.screens.ifEmpty { listOf(ScreenAudit("Current screen", result)) }

    fun html(
        result: AuditResult,
        appName: String,
        deviceName: String,
        now: ZonedDateTime = ZonedDateTime.now(),
        comparison: Baseline.Comparison? = null,
    ): String {
        val screens = screens(result)
        val audited = screens.filter { it.result != null }
        val overall = CRITERIA.map { it to status(it, result.issues, result.inventory, result.full) }
        val counts = Status.entries.associateWith { s -> overall.count { it.second == s } }
        val reader = result.screenReader
        val out = StringBuilder()
        out.append(
            """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Accessibility report: ${esc(appName)}</title>
<style>
:root { --bg:#ffffff; --fg:#1f2328; --muted:#59636e; --line:#d1d9e0; --card:#f6f8fa;
  --failed:#cf222e; --review:#9a6700; --ok:#1a7f37; --na:#59636e; --manual:#6639ba; --notrun:#0969da; }
@media (prefers-color-scheme: dark) { :root { --bg:#0d1117; --fg:#e6edf3; --muted:#9198a1; --line:#3d444d; --card:#151b23;
  --failed:#ff7b72; --review:#d29922; --ok:#3fb950; --na:#9198a1; --manual:#bc8cff; --notrun:#58a6ff; } }
* { box-sizing: border-box; }
body { margin:0; background:var(--bg); color:var(--fg); font:15px/1.5 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
main { max-width:1100px; margin:0 auto; padding:24px 16px 64px; }
h1 { font-size:26px; margin:0 0 4px; } h2 { font-size:20px; margin:40px 0 12px; border-bottom:1px solid var(--line); padding-bottom:6px; }
h3 { font-size:17px; margin:28px 0 8px; }
.meta, .note { color:var(--muted); } .note { font-size:13px; }
.chips { display:flex; flex-wrap:wrap; gap:8px; margin:16px 0; }
.chip { border:1px solid var(--line); border-radius:999px; padding:4px 12px; background:var(--card); }
.status { font-weight:600; white-space:nowrap; }
.failed { color:var(--failed); } .review { color:var(--review); } .ok { color:var(--ok); } .na { color:var(--na); } .manual { color:var(--manual); } .notrun { color:var(--notrun); }
.table-wrap { overflow-x:auto; }
table { border-collapse:collapse; width:100%; font-size:14px; }
th, td { text-align:left; vertical-align:top; padding:6px 10px; border-bottom:1px solid var(--line); }
th { color:var(--muted); font-weight:600; }
.screen { display:grid; grid-template-columns:minmax(0, 300px) minmax(0, 1fr); gap:24px; align-items:start; }
.screen img { width:100%; border:1px solid var(--line); border-radius:12px; }
.screen figure { margin:16px 0 0; }
.screen figcaption { font-size:13px; color:var(--muted, inherit); margin-top:4px; }
@media (max-width: 720px) { .screen { grid-template-columns:1fr; } .screen img { max-width:300px; } }
ol.issues { padding-left:22px; margin:0; } ol.issues li { margin-bottom:10px; }
.sev { font-size:12px; font-weight:700; text-transform:uppercase; letter-spacing:.03em; }
.badge { font-size:11px; font-weight:700; text-transform:uppercase; padding:1px 6px; border-radius:6px; background:var(--failed); color:var(--bg); margin-left:4px; }
code { font-family:ui-monospace, SFMono-Regular, Menlo, monospace; font-size:13px; }
</style></head><body><main>
<h1>Accessibility report</h1>
<div class="meta">${esc(appName)} · ${esc(deviceName)} (${if (result.platform == dev.dockside.device.DevicePlatform.ANDROID) "Android, TalkBack" else "iOS, VoiceOver"}) · ${esc(now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))}</div>
<p>Checked against <strong>EN 301 549</strong> clause 11 (software): V3.2.1, the version cited in the EU Official Journal (WCAG 2.1 level AA), and V4.1.1 (WCAG 2.2 level AA). National references such as RAAM build on it.
${audited.size} screen${if (audited.size == 1) "" else "s"} audited${if (result.full) ", including the largest text size, dark mode, landscape and moving content" else ""}.</p>
<p class="note">Automated checks find many problems but cannot establish conformance: “No issues found” means Dockside's checks found nothing, and criteria marked “Manual check” need a person with a screen reader. Run Full Audit to check text size, reflow and moving content.</p>
<div class="chips">""",
        )
        for ((s, n) in counts) if (n > 0) out.append("<span class=\"chip\"><span class=\"status ${s.css}\">${s.text}</span> $n</span>")
        out.append("</div>\n<h2>Success criteria</h2>\n<div class=\"table-wrap\"><table><thead><tr><th>WCAG</th><th>Criterion</th><th>EN V3.2.1</th><th>EN V4.1.1</th><th>Status</th>")
        val multi = audited.size > 1
        if (multi) audited.forEach { out.append("<th>${esc(it.screen)}</th>") }
        out.append("<th>Findings</th></tr></thead><tbody>\n")
        for ((criterion, status) in overall) {
            val found = issuesFor(criterion, result.issues)
            out.append("<tr><td>${criterion.wcag}</td><td>${esc(criterion.title)}")
            criterion.note?.let { out.append("<div class=\"note\">${esc(it)}</div>") }
            out.append("</td><td>${criterion.enV3 ?: "–"}</td><td>${criterion.enV4 ?: "–"}</td><td class=\"status ${status.css}\">${status.text}</td>")
            if (multi) {
                for (screen in audited) {
                    val r = screen.result!!
                    val s = status(criterion, r.issues, r.inventory, r.full)
                    out.append("<td class=\"status ${s.css}\">${s.text}</td>")
                }
            }
            out.append("<td>")
            if (found.isNotEmpty()) {
                out.append(found.groupBy { it.title }.entries.joinToString("<br>") { (title, list) -> "${esc(title)} ×${list.size}" })
            }
            out.append("</td></tr>\n")
        }
        out.append("</tbody></table></div>\n")

        if (comparison != null) {
            out.append("<h2>Since the baseline</h2>\n<p>Compared with the baseline saved ${esc(comparison.saved.savedAt.take(16).replace('T', ' '))}${comparison.saved.device?.let { " on ${esc(it)}" }.orEmpty()}: ")
            out.append("<strong>${comparison.new.size} new</strong>, ${comparison.fixed.size} fixed, ${comparison.open.size} still open.</p>\n")
            if (comparison.fixed.isNotEmpty()) {
                out.append("<details><summary>Fixed since the baseline</summary><ul>")
                comparison.fixed.forEach { e -> out.append("<li><strong>${esc(e.title)}</strong> · ${esc(e.component)}${e.screen?.takeIf { it.isNotEmpty() }?.let { " · ${esc(it)}" }.orEmpty()}<br>${esc(e.message)}</li>") }
                out.append("</ul></details>\n")
            }
        }
        out.append("<h2>Screens</h2>\n")
        for (screen in screens) {
            val r = screen.result
            out.append("<h3>${esc(screen.screen)}</h3>\n")
            if (r == null) {
                out.append("<p class=\"note\">Not audited: ${esc(screen.note ?: "")}</p>\n")
                continue
            }
            // The combined result's issues for this screen (the ones the baseline comparison knows).
            val issues = (if (result.screens.isEmpty()) result.issues else result.issues.filter { it.screen == screen.screen }).filter { it.file == null }
            out.append("<div class=\"screen\"><div>")
            // Each issue is drawn on the screen it was measured on: issues found under another
            // condition (largest text, landscape, dark mode) get that condition's screenshot.
            val numbered = issues.mapIndexed { i, issue -> i + 1 to issue }
            r.screenshot?.let { shot ->
                out.append("<img alt=\"${esc(screen.screen)} with the issues outlined and numbered\" src=\"data:image/png;base64,${png(outlined(shot, numbered.filter { it.second.capture == null }))}\">")
            }
            val captures = numbered.filter { it.second.capture != null }.groupBy { System.identityHashCode(it.second.capture) }.values
            for (group in captures) {
                val shot = group.first().second.capture!!
                val condition = conditionOf(group.first().second)
                out.append("<figure><img alt=\"${esc(screen.screen)} ${esc(condition.lowercase())}, with its issues outlined\" src=\"data:image/png;base64,${png(outlined(shot, group))}\">")
                out.append("<figcaption>${esc(condition)}</figcaption></figure>")
            }
            out.append("</div><div>")
            out.append("<p class=\"meta\">${r.checked} elements checked · $reader focus: ${r.focus.size} stops · ${issues.size} issue${if (issues.size == 1) "" else "s"}</p>")
            if (issues.isNotEmpty()) {
                out.append("<ol class=\"issues\">")
                for (issue in issues) {
                    out.append("<li><span class=\"sev ${severityCss(issue.severity)}\">${issue.severity.name.lowercase()}</span> <strong>${esc(issue.title)}</strong>${if (comparison?.isNew(issue) == true) "<span class=\"badge\">new</span>" else ""} · ${esc(issue.component)} <code>${esc(issue.element)}</code> · ${esc(issue.reference.short)}<br>${esc(issue.message)}</li>")
                }
                out.append("</ol>")
            }
            r.talkback?.let { steps ->
                out.append("<details><summary>TalkBack run: ${steps.size} element${if (steps.size == 1) "" else "s"}, in the order TalkBack read them</summary><ol class=\"issues\">")
                steps.forEach { out.append("<li>${esc(it.label.ifEmpty { "(no name)" })} <code>${esc(it.className)}</code></li>") }
                out.append("</ol></details>")
            }
            out.append("</div></div>\n")
        }
        val config = result.issues.filter { it.file != null }
        if (config.isNotEmpty()) {
            out.append("<h2>App configuration</h2><ol class=\"issues\">")
            config.forEach { out.append("<li><strong>${esc(it.title)}</strong> · <code>${esc(it.file!!.name)}:${it.line}</code> · ${esc(it.reference.short)}<br>${esc(it.message)}</li>") }
            out.append("</ol>")
        }
        out.append("\n<p class=\"note\">Generated by Dockside.</p></main></body></html>\n")
        return out.toString()
    }

    private fun severityCss(s: IssueSeverity) = when (s) {
        IssueSeverity.ERROR -> "failed"
        IssueSeverity.WARNING -> "review"
        IssueSeverity.INFO -> "notrun"
    }

    /** The condition an issue with its own screenshot was found under (its message starts with it). */
    private fun conditionOf(issue: A11yIssue): String =
        listOf(A11yIssue.LARGEST_TEXT, A11yIssue.LANDSCAPE, A11yIssue.DARK_MODE, A11yIssue.INCREASED_CONTRAST)
            .firstOrNull { issue.message.startsWith(it) }
            ?: when (issue.rule) {
                "moving-content", "flashing" -> "While watching the screen"
                "reduce-motion" -> "With Reduce Motion on"
                else -> "When found"
            }

    /** The screenshot with each issue outlined and numbered as in the list. */
    fun outlined(image: BufferedImage, issues: List<A11yIssue>): BufferedImage =
        outlined(image, issues.mapIndexed { i, issue -> i + 1 to issue })

    /** The screenshot with each issue outlined and labelled with its number in the list. */
    @JvmName("outlinedNumbered")
    fun outlined(image: BufferedImage, issues: List<Pair<Int, A11yIssue>>): BufferedImage {
        val copy = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = copy.createGraphics()
        g.drawImage(image, 0, 0, null)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.font = Font(Font.SANS_SERIF, Font.BOLD, maxOf(11, image.width / 32))
        val badges = mutableListOf<java.awt.Rectangle>()
        for ((number, issue) in issues) {
            val f = issue.frame ?: continue
            val color = when (issue.severity) {
                IssueSeverity.ERROR -> Color(0xcf, 0x22, 0x2e)
                IssueSeverity.WARNING -> Color(0xbf, 0x87, 0x00)
                IssueSeverity.INFO -> Color(0x09, 0x69, 0xda)
            }
            val x = (f.x * image.width).toInt()
            val y = (f.y * image.height).toInt()
            val w = maxOf(4, (f.width * image.width).toInt())
            val h = maxOf(4, (f.height * image.height).toInt())
            g.color = color
            g.stroke = BasicStroke(2f)
            g.drawRect(x, y, w, h)
            val label = number.toString()
            val metrics = g.fontMetrics
            val bw = metrics.stringWidth(label) + 8
            val bh = metrics.height
            var bx = x.coerceIn(0, maxOf(0, image.width - bw))
            val by = (y - bh).coerceAtLeast(0)
            // Badges of elements at the same place go side by side instead of on top of each other.
            while (badges.any { it.intersects(java.awt.Rectangle(bx, by, bw, bh)) } && bx + bw * 2 <= image.width) bx += bw + 2
            badges += java.awt.Rectangle(bx, by, bw, bh)
            g.fillRect(bx, by, bw, bh)
            g.color = Color.WHITE
            g.drawString(label, bx + 4, by + metrics.ascent)
        }
        g.dispose()
        return copy
    }

    private fun png(image: BufferedImage): String {
        val bytes = ByteArrayOutputStream()
        ImageIO.write(image, "png", bytes)
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
