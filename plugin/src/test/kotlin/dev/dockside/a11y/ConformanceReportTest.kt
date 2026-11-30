package dev.dockside.a11y

import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage

class ConformanceReportTest {
    private fun issue(rule: String, severity: IssueSeverity, message: String = "m", screen: String? = null) =
        A11yIssue(rule, severity, message, 1, listOf(1 to "Screen"), "RCTView", NormalizedRect(0.1, 0.1, 0.2, 0.05), null, screen = screen)

    private fun criterion(wcag: String) = ConformanceReport.CRITERIA.single { it.wcag == wcag }

    @Test
    fun `every criterion gets a status from the issues, the content and the kind of audit`() {
        val issues = listOf(issue("missing-label", IssueSeverity.ERROR), issue("small-target", IssueSeverity.INFO), issue("target-size", IssueSeverity.WARNING))
        val noVideo = Inventory(texts = 5, images = 1, inputs = 0, videos = 0, interactive = 2)
        fun status(wcag: String, full: Boolean = false) = ConformanceReport.status(criterion(wcag), issues, noVideo, full)
        assertEquals(ConformanceReport.Status.FAILED, status("4.1.2"))
        assertEquals(ConformanceReport.Status.REVIEW, status("2.5.8"))
        assertEquals(ConformanceReport.Status.NO_ISSUES, status("1.4.3"))
        assertEquals(ConformanceReport.Status.NOT_APPLICABLE, status("1.2.2"))
        assertEquals(ConformanceReport.Status.NOT_APPLICABLE, status("3.3.2"))
        assertEquals(ConformanceReport.Status.MANUAL, status("2.4.7"))
        assertEquals(ConformanceReport.Status.NOT_RUN, status("1.4.4"))
        assertEquals(ConformanceReport.Status.NO_ISSUES, status("1.4.4", full = true))
        // A platform guideline (44 pt / 48 dp) is not a success criterion.
        assertTrue(ConformanceReport.CRITERIA.none { c -> ConformanceReport.issuesFor(c, issues).any { it.rule == "small-target" } })
    }

    @Test
    fun `writes a report per criterion and screen, with outlined screenshots`() {
        val home = AuditResult(listOf(issue("missing-label", IssueSeverity.ERROR, "<b>No name</b>")), 12, platform = DevicePlatform.IOS,
            inventory = Inventory(5, 1, 0, 0, 2), screenshot = BufferedImage(100, 200, BufferedImage.TYPE_INT_RGB))
        val explore = AuditResult(emptyList(), 8, platform = DevicePlatform.IOS, inventory = Inventory(3, 0, 1, 0, 1))
        val all = AuditResult(
            home.issues.map { it.copy(screen = "/") }, 20, platform = DevicePlatform.IOS,
            screens = listOf(ScreenAudit("/", home), ScreenAudit("/explore", explore), ScreenAudit("/[id]", null, "Needs parameters")),
            inventory = Inventory(8, 1, 1, 0, 3),
        )
        val html = ConformanceReport.html(all, "expo-app", "iPhone 18 Pro")
        assertTrue(html.startsWith("<!doctype html>"))
        assertTrue("criteria listed", ConformanceReport.CRITERIA.all { "<td>${it.wcag}</td>" in html })
        assertTrue("per-screen columns", "<th>/</th>" in html && "<th>/explore</th>" in html)
        assertTrue("skipped screen explained", "Not audited: Needs parameters" in html)
        assertTrue("screenshot embedded", "data:image/png;base64," in html)
        assertTrue("text escaped", "&lt;b&gt;No name&lt;/b&gt;" in html && "<b>No name</b>" !in html)
        assertTrue("EN clauses", "11.4.1.2.1" in html && "11.2.5.8" in html)
    }

    @Test
    fun `outlines issues on the screenshot`() {
        val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
        val out = ConformanceReport.outlined(image, listOf(issue("missing-label", IssueSeverity.ERROR)))
        // The outline's left edge at x = 10, below the number badge.
        assertTrue(out.getRGB(10, 13) and 0xffffff != 0)
        assertEquals(0, image.getRGB(10, 13) and 0xffffff)
    }

    @Test
    fun `issues found under another condition are drawn on that condition's screenshot`() {
        val portrait = BufferedImage(100, 200, BufferedImage.TYPE_INT_RGB)
        val landscape = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
        val result = AuditResult(
            listOf(
                issue("missing-label", IssueSeverity.ERROR),
                issue("text-clipped", IssueSeverity.WARNING, "${A11yIssue.LANDSCAPE}: clipped").copy(capture = landscape),
            ),
            5, platform = DevicePlatform.IOS, screenshot = portrait, full = true,
        )
        val html = ConformanceReport.html(result, "app", "iPhone")
        assertEquals("two screenshots", 2, Regex("data:image/png;base64,").findAll(html).count())
        assertTrue("captioned", "<figcaption>${A11yIssue.LANDSCAPE}</figcaption>" in html)
    }

    @Test
    fun `screenshots are turned upright`() {
        // A portrait framebuffer (iOS) shown in landscape: one clockwise quarter turn.
        val source = BufferedImage(100, 200, BufferedImage.TYPE_INT_RGB)
        source.setRGB(0, 0, 0xff0000)
        val turned = AccessibilityService.Screenshots.upright(source, 1)
        assertEquals(200, turned.width)
        assertEquals(100, turned.height)
        // The top-left corner goes to the top-right.
        assertTrue(turned.getRGB(199, 0) and 0xff0000 != 0)
        assertEquals(0, turned.getRGB(0, 0) and 0xffffff)
    }
}
