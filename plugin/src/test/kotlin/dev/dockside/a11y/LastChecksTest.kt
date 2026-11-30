package dev.dockside.a11y

import dev.dockside.inspector.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.nio.file.Files

class LastChecksTest {
    /** A 200×100 screen with [text] drawn in [fg] over [bg]. */
    private fun screen(bg: Color, fg: Color, text: String = "Summer collection"): BufferedImage {
        val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = bg
            fillRect(0, 0, 200, 100)
            color = fg
            font = Font(Font.SANS_SERIF, Font.PLAIN, 18)
            drawString(text, 10, 60)
            dispose()
        }
        return image
    }

    private val frame = NormalizedRect(10 / 200.0, 42 / 100.0, 150 / 200.0, 24 / 100.0)

    @Test
    fun `measures text against the pixels behind it`() {
        val white = Color.WHITE.rgb and 0xFFFFFF
        val pale = PixelContrast.measure(screen(Color(250, 240, 200), Color.WHITE), PixelContrast.Candidate(frame, white, 4.5))!!
        assertTrue("white on pale yellow: $pale", pale < 1.5)
        val dark = PixelContrast.measure(screen(Color(30, 30, 30), Color.WHITE), PixelContrast.Candidate(frame, white, 4.5))!!
        assertTrue("white on near black: $dark", dark > 12)
        // Half the background as light as the text: the light half is what readers struggle with.
        val half = screen(Color(20, 20, 20), Color.WHITE).also { img ->
            img.createGraphics().apply { color = Color(245, 245, 245); fillRect(0, 0, 90, 100); color = Color.WHITE; font = Font(Font.SANS_SERIF, Font.PLAIN, 18); drawString("Summer collection", 10, 60); dispose() }
        }
        val mixed = PixelContrast.measure(half, PixelContrast.Candidate(frame, white, 4.5))!!
        assertTrue("half light: $mixed", mixed < 4.5)
        assertNull("too small to measure", PixelContrast.measure(screen(Color.BLACK, Color.WHITE), PixelContrast.Candidate(NormalizedRect(0.0, 0.0, 0.01, 0.01), white, 4.5)))
    }

    @Test
    fun `finds code that reacts to moving the device`() {
        val root = Files.createTempDirectory("app").toFile()
        File(root, "src").mkdirs()
        File(root, "src/shake.ts").writeText("// undo on shake\nimport { DeviceMotion } from 'expo-sensors';\nDeviceMotion.addListener(() => {});\n")
        File(root, "src/other.ts").writeText("import { View } from 'react-native';\n")
        File(root, "node_modules/expo-sensors").mkdirs()
        File(root, "node_modules/expo-sensors/index.js").writeText("import { x } from 'expo-sensors';")
        val found = ConfigChecks.motionActuation(root)
        assertEquals(listOf("shake.ts" to 2), found.map { it.file!!.name to it.line })
        assertTrue(found.single().message.contains("DeviceMotion"))
        assertEquals("2.5.4", found.single().reference.wcag)
        root.deleteRecursively()
    }

    @Test
    fun `compares the TalkBack run with the model`() {
        fun stop(order: Int, label: String, y: Double) = FocusStop(order, order, "RCTView", listOf(order to "Lab"), NormalizedRect(0.1, y, 0.8, 0.05), null, label, "button", "$label, Button", true)
        val model = listOf(stop(1, "Archive", 0.3), stop(2, "Delete", 0.4), stop(3, "Hidden", 0.5))
        fun step(label: String, y: Double) = TalkBackWalk.Step(label, "TextView", NormalizedRect(0.1, y, 0.8, 0.05))
        val walk = TalkBackWalk.Walk(listOf(step("Archive", 0.3), step("Delete", 0.4), step("Inbox", 0.15)), finished = true)
        val issues = TalkBackWalk.issues(walk, model)
        assertEquals(listOf("talkback-order", "talkback-unreached"), issues.map { it.rule })
        assertTrue(issues[0].message.contains("\"Inbox\" after \"Delete\""))
        assertEquals("Hidden", model.first { it.id == issues[1].id }.label)
        // A walk that stopped early says nothing about what was not reached.
        assertEquals(listOf("talkback-order"), TalkBackWalk.issues(walk.copy(finished = false), model).map { it.rule })
    }

    @Test
    fun `reads the command line and fails on errors only`() {
        val (o, problem) = HeadlessAudit.parse(listOf("app", "--platform", "android", "--scope=full", "--out", "reports", "--metro-port", "8093"), "/work")
        assertNull(problem)
        assertEquals(HeadlessAudit.Options("/work/app", dev.dockside.device.DevicePlatform.ANDROID, scope = "full", out = "/work/reports", metroPort = 8093), o)
        assertTrue(HeadlessAudit.parse(listOf("app", "--scope", "everything")).second!!.contains("--scope"))
        assertTrue(HeadlessAudit.parse(listOf("app", "--colour", "red")).second!!.contains("Unknown option --colour"))
        assertTrue(HeadlessAudit.parse(listOf("app", "--out")).second!!.contains("needs a value"))
        fun issue(severity: IssueSeverity) = A11yIssue("x", severity, "m", 1, emptyList(), "View", null, null)
        val warnings = AuditResult(listOf(issue(IssueSeverity.WARNING)), 1)
        assertEquals(0, HeadlessAudit.exitCode(warnings, null, "error"))
        assertEquals(1, HeadlessAudit.exitCode(warnings, null, "warning"))
        val errors = AuditResult(listOf(issue(IssueSeverity.ERROR)), 1)
        assertEquals(1, HeadlessAudit.exitCode(errors, null, "error"))
        assertEquals(0, HeadlessAudit.exitCode(errors, null, "none"))
        // Known in the baseline: not a failure.
        val known = Baseline.Comparison(Baseline.Saved("t", null, listOf(""), emptyList()), emptyList(), errors.issues, emptyList())
        assertEquals(0, HeadlessAudit.exitCode(errors, known, "error"))
    }

    private fun File(parent: java.io.File, child: String) = java.io.File(parent, child)
}
