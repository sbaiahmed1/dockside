package dev.dockside.a11y

import dev.dockside.cdp.CdpClient
import dev.dockside.inspector.NormalizedRect
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class AccessibilityParsingTest {
    @Test
    fun `parses issues, most severe first, with frames as fractions of the screen`() {
        val raw = CdpClient.json.parseToJsonElement(
            """{"root":{"width":400,"height":800},"checked":12,"issues":[
                 {"rule":"image-label","severity":"info","message":"m1","id":3,"owners":[],"element":"RCTImageView","frame":{"x":0,"y":0,"width":100,"height":100},"site":{}},
                 {"rule":"missing-label","severity":"error","message":"m2","id":5,"owners":[{"id":9,"name":"Toolbar"}],"element":"RCTView","frame":{"x":200,"y":400,"width":40,"height":80},"site":{"stack":"s"}}
               ]}""",
        ).jsonObject
        val result = AccessibilityService.parse(raw)
        assertEquals(12, result.checked)
        assertEquals(listOf("missing-label", "image-label"), result.issues.map { it.rule })
        val first = result.issues.first()
        assertEquals("Missing accessible name", first.title)
        assertEquals("Toolbar", first.component)
        assertEquals(NormalizedRect(0.5, 0.5, 0.1, 0.1), first.frame)
        assertEquals("RCTImageView", result.issues.last().component)
    }

    @Test
    fun `maps rules to EN 301 549 clauses and WCAG criteria`() {
        assertEquals("EN 11.1.4.3 · WCAG 1.4.3", StandardReference.of("low-contrast").short)
        assertEquals("EN 11.4.1.2.1 · WCAG 4.1.2", StandardReference.of("missing-label").short)
        // Target size is a V4.1.1 (WCAG 2.2) requirement only.
        val target = StandardReference.of("target-size")
        assertEquals(null, target.enV3)
        assertEquals("11.2.5.8", target.enV4)
        assertEquals("EN 11.2.5.8 · WCAG 2.5.8 (WCAG 2.2)", target.short)
        assertEquals("Platform guideline", StandardReference.of("small-target").short)
    }

    @Test
    fun `finds orientation locks in Expo, Android and iOS configuration`() {
        val root = kotlin.io.path.createTempDirectory("app").toFile()
        java.io.File(root, "app.json").writeText("{\n  \"expo\": {\n    \"name\": \"a\",\n    \"orientation\": \"portrait\"\n  }\n}\n")
        java.io.File(root, "android/app/src/main").apply { mkdirs() }.resolve("AndroidManifest.xml")
            .writeText("<manifest>\n<activity android:name=\".Main\" android:screenOrientation=\"portrait\"/>\n</manifest>")
        java.io.File(root, "ios/App").apply { mkdirs() }.resolve("Info.plist").writeText(
            "<plist><dict>\n<key>UISupportedInterfaceOrientations</key>\n<array><string>UIInterfaceOrientationPortrait</string></array>\n</dict></plist>",
        )
        val android = ConfigChecks.orientationLocks(root, dev.dockside.device.DevicePlatform.ANDROID)
        assertEquals(listOf("app.json" to 4, "AndroidManifest.xml" to 2), android.map { it.file!!.name to it.line })
        val ios = ConfigChecks.orientationLocks(root, dev.dockside.device.DevicePlatform.IOS)
        assertEquals(listOf("app.json", "Info.plist"), ios.map { it.file!!.name })
        assertEquals("EN 11.1.3.4 · WCAG 1.3.4", ios.first().reference.short)
        // Both orientations allowed: nothing to report.
        java.io.File(root, "app.json").writeText("{\"expo\": {\"orientation\": \"default\"}}")
        java.io.File(root, "ios/App/Info.plist").writeText("<key>UISupportedInterfaceOrientations</key><array><string>UIInterfaceOrientationPortrait</string><string>UIInterfaceOrientationLandscapeLeft</string></array>")
        assertEquals(emptyList<A11yIssue>(), ConfigChecks.orientationLocks(root, dev.dockside.device.DevicePlatform.IOS))
    }
}
