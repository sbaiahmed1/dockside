package dev.dockside.a11y

import dev.dockside.device.DevicePlatform
import dev.dockside.inspector.NormalizedRect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

class BaselineExportsTest {
    private fun issue(rule: String, severity: IssueSeverity, message: String, component: String = "Lab", y: Double = 0.1) =
        A11yIssue(rule, severity, message, 1, listOf(1 to component), "RCTView", NormalizedRect(0.1, y, 0.2, 0.05), null)

    private fun result(vararg issues: A11yIssue, screen: String = "/lab") =
        AuditResult(issues.toList(), 10, platform = DevicePlatform.IOS, screenName = screen, inventory = Inventory(3, 0, 1, 0, 2))

    @Test
    fun `tells new, fixed and still open issues apart, ignoring positions and measured values`() {
        val before = result(
            issue("low-contrast", IssueSeverity.ERROR, "Text contrast is 3.10:1; at least 4.5:1 is needed."),
            issue("missing-label", IssueSeverity.ERROR, "Interactive element has no accessible name", component = "IconButton"),
            issue("link-colour-only", IssueSeverity.ERROR, "\"help centre\" is told apart by colour only"),
        )
        val saved = Baseline.of(before, "iPhone")
        val dir = Files.createTempDirectory("baseline").toFile()
        Baseline.write(saved, Baseline.file(dir.path))
        val read = Baseline.read(Baseline.file(dir.path))!!
        assertEquals(saved, read)

        val after = result(
            // Moved and measured differently: the same issue.
            issue("low-contrast", IssueSeverity.ERROR, "Text contrast is 3.40:1; at least 4.5:1 is needed.", y = 0.5),
            issue("link-colour-only", IssueSeverity.ERROR, "\"privacy policy\" is told apart by colour only"),
        )
        val c = Baseline.compare(read, after)!!
        assertEquals(listOf("link-colour-only"), c.new.map { it.rule })
        assertEquals(listOf("low-contrast"), c.open.map { it.rule })
        assertEquals(setOf("missing-label", "link-colour-only"), c.fixed.map { it.rule }.toSet())
        assertTrue(c.isNew(after.issues[1]))
        // Another screen: nothing to compare.
        assertNull(Baseline.compare(read, result(screen = "/other")))
        dir.deleteRecursively()
    }

    @Test
    fun `exports JSON and JUnit XML, failing only new errors against a baseline`() {
        val before = result(issue("low-contrast", IssueSeverity.ERROR, "Text contrast is 3.10:1"))
        val after = result(
            issue("low-contrast", IssueSeverity.ERROR, "Text contrast is 3.10:1"),
            issue("missing-label", IssueSeverity.ERROR, "No name <b>"),
            issue("small-target", IssueSeverity.INFO, "Touch target is 30×30"),
        )
        val json = Json.parseToJsonElement(Exports.json(after, null, "app", "iPhone")).jsonObject
        assertEquals(2, json["summary"]!!.jsonObject["error"]!!.jsonPrimitive.int)
        assertEquals(3, json["issues"]!!.jsonArray.size)
        assertEquals("failed", json["criteria"]!!.jsonArray.map { it.jsonObject }.single { it["wcag"]!!.jsonPrimitive.content == "4.1.2" }["status"]!!.jsonPrimitive.content)

        fun failures(xml: String): List<String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
            val cases = doc.getElementsByTagName("testcase")
            return (0 until cases.length).map { cases.item(it) as org.w3c.dom.Element }
                .filter { it.getElementsByTagName("failure").length > 0 }.map { it.getAttribute("name") }
        }
        // Without a baseline every error fails its criterion.
        assertEquals(listOf("WCAG 1.4.3 Contrast (minimum) (EN 11.1.4.3)", "WCAG 4.1.2 Name, role, value (EN 11.4.1.2.1)"), failures(Exports.junit(after, null, "app")))
        // With one, only the new error fails; the known contrast issue is listed, not failed.
        val comparison = Baseline.compare(Baseline.of(before, null), after)!!
        val junit = Exports.junit(after, comparison, "app")
        assertEquals(listOf("WCAG 4.1.2 Name, role, value (EN 11.4.1.2.1)"), failures(junit))
        assertTrue("known issue in the output", "Low contrast" in junit)
        assertTrue("manual criteria skipped", "<skipped message=\"Manual check\"/>" in junit)

        val html = ConformanceReport.html(after, "app", "iPhone", comparison = comparison)
        assertTrue("baseline section", "Since the baseline" in html && "<strong>2 new</strong>" in html)
        assertEquals("a badge per new issue", 2, Regex("class=\"badge\">new<").findAll(html).count())
    }

    @Test
    fun `the baseline file lives in the project`() {
        assertEquals(File("/p/.dockside/accessibility-baseline.json"), Baseline.file("/p"))
    }
}
