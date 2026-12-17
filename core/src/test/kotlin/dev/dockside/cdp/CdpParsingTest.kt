package dev.dockside.cdp

import dev.dockside.logs.LogService
import dev.dockside.project.AppIdentityResolver
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CdpParsingTest {
    private val targets = """
        [
          {"id":"1-1","title":"Hermes (legacy)","description":"","appId":"dev.example","deviceName":"iPhone",
           "webSocketDebuggerUrl":"ws://127.0.0.1:8081/inspector/debug?device=1&page=1",
           "reactNative":{"logicalDeviceId":"d1","capabilities":{}}},
          {"id":"1-2","title":"React Native","description":"dev.example","appId":"dev.example","deviceName":"iPhone",
           "webSocketDebuggerUrl":"ws://127.0.0.1:8081/inspector/debug?device=1&page=2",
           "reactNative":{"logicalDeviceId":"d1","capabilities":{"nativePageReloads":true,"supportsMultipleDebuggers":true}}},
          {"id":"2-1","title":"React Native","description":"other.app","appId":"other.app","deviceName":"Pixel",
           "webSocketDebuggerUrl":"ws://127.0.0.1:8081/inspector/debug?device=2&page=1",
           "reactNative":{"capabilities":{"nativePageReloads":true}}}
        ]
    """.trimIndent()

    @Test
    fun `parses inspector targets and capabilities`() {
        val parsed = InspectorTargets.parse(targets)
        assertEquals(3, parsed.size)
        assertTrue(parsed[1].supportsMultipleDebuggers)
        assertFalse(parsed[0].nativePageReloads)
        assertEquals("d1", parsed[1].logicalDeviceId)
    }

    @Test
    fun `chooses the modern page of the requested app`() {
        val parsed = InspectorTargets.parse(targets)
        assertEquals("1-2", InspectorTargets.choose(parsed, "dev.example")?.id)
        assertEquals("2-1", InspectorTargets.choose(parsed, "other.app")?.id)
        assertNull(InspectorTargets.choose(emptyList(), "dev.example"))
    }

    @Test
    fun `never chooses the same app running on another device`() {
        val shared = """
            [{"id":"ios-1","title":"dev.example (iPhone 18 Pro)","appId":"dev.example","deviceName":"iPhone 18 Pro",
              "webSocketDebuggerUrl":"ws://x/1","reactNative":{"capabilities":{"nativePageReloads":true}}},
             {"id":"android-1","title":"dev.example (Google sdk_gphone64_arm64)","appId":"dev.example",
              "deviceName":"sdk_gphone64_arm64 - 17 - API 37",
              "webSocketDebuggerUrl":"ws://x/2","reactNative":{"capabilities":{"nativePageReloads":true}}}]
        """.trimIndent()
        val parsed = InspectorTargets.parse(shared)
        val onIphone = { t: InspectorTarget -> InspectorTargets.runsOn(t, "iPhone 18 Pro", null) }
        val onAndroid = { t: InspectorTarget -> InspectorTargets.runsOn(t, null, "sdk_gphone64_arm64") }
        val onOtherSimulator = { t: InspectorTarget -> InspectorTargets.runsOn(t, "iPad Air", null) }
        assertEquals("ios-1", InspectorTargets.choose(parsed, "dev.example", onIphone)?.id)
        assertEquals("android-1", InspectorTargets.choose(parsed, "dev.example", onAndroid)?.id)
        assertNull(InspectorTargets.choose(parsed, "dev.example", onOtherSimulator))
    }

    @Test
    fun `finds the app on a physical iPad that Metro knows only as iPad`() {
        val shared = """
            [{"id":"sim-1","title":"dev.example (iPhone 18 Pro)","appId":"dev.example","deviceName":"iPhone 18 Pro",
              "webSocketDebuggerUrl":"ws://x/1","reactNative":{"capabilities":{"nativePageReloads":true}}},
             {"id":"ipad-1","title":"iPad | dev.example (iPad)","appId":"dev.example","deviceName":"iPad",
              "webSocketDebuggerUrl":"ws://x/2","reactNative":{"capabilities":{"nativePageReloads":true}}}]
        """.trimIndent()
        val parsed = InspectorTargets.parse(shared)
        assertEquals("ipad-1", InspectorTargets.chooseOnPhysicalIos(parsed, "dev.example", "TYRFR1761TA2", alone = true)?.id)
        assertNull(InspectorTargets.chooseOnPhysicalIos(parsed.filter { it.id == "sim-1" }, "dev.example", "TYRFR1761TA2", alone = true))
        // Another physical device is connected: "iPad" could be either of them.
        assertNull(InspectorTargets.chooseOnPhysicalIos(parsed, "dev.example", "TYRFR1761TA2", alone = false))
    }

    @Test
    fun `prefers the target with the physical device's own name`() {
        val shared = """
            [{"id":"named","title":"dev.example (Ahmed's iPhone)","appId":"dev.example","deviceName":"Ahmed's iPhone",
              "webSocketDebuggerUrl":"ws://x/1","reactNative":{"capabilities":{"nativePageReloads":true}}},
             {"id":"generic","title":"iPhone | dev.example (iPhone)","appId":"dev.example","deviceName":"iPhone",
              "webSocketDebuggerUrl":"ws://x/2","reactNative":{"capabilities":{"nativePageReloads":true}}}]
        """.trimIndent()
        val parsed = InspectorTargets.parse(shared)
        assertEquals("named", InspectorTargets.chooseOnPhysicalIos(parsed, "dev.example", "Ahmed's iPhone", alone = true)?.id)
        assertEquals("named", InspectorTargets.chooseOnPhysicalIos(parsed, "dev.example", "Ahmed's iPhone", alone = false)?.id)
    }

    @Test
    fun `parses symbolicated stacks and CDP stacks`() {
        val frames = Symbolicator.parse(
            """{"stack":[{"methodName":"onPress","file":"/app/src/Home.tsx","lineNumber":12,"column":4},
                         {"methodName":"x","file":"/app/node_modules/react/index.js","lineNumber":1,"column":0}]}""",
        )
        assertEquals("/app/src/Home.tsx", frames[0].file)
        assertTrue(frames[0].isProjectSource)
        assertFalse(frames[1].isProjectSource)

        val cdp = CdpClient.json.parseToJsonElement(
            """{"callFrames":[{"functionName":"","url":"http://localhost:8081/index.bundle","lineNumber":99,"columnNumber":7}]}""",
        ).jsonObject
        val fromCdp = Symbolicator.fromCdp(cdp)
        assertEquals(StackFrame("<anonymous>", "http://localhost:8081/index.bundle", 100, 7), fromCdp.single())
    }

    @Test
    fun `formats console arguments`() {
        fun fmt(json: String) = LogService.formatRemoteObject(CdpClient.json.parseToJsonElement(json).jsonObject)
        assertEquals("hello", fmt("""{"type":"string","value":"hello"}"""))
        assertEquals("42", fmt("""{"type":"number","value":42}"""))
        assertEquals("undefined", fmt("""{"type":"undefined"}"""))
        assertEquals("NaN", fmt("""{"type":"number","unserializableValue":"NaN"}"""))
        assertEquals(
            "{a: 1, b: \"x\"}",
            fmt("""{"type":"object","preview":{"properties":[{"name":"a","type":"number","value":"1"},{"name":"b","type":"string","value":"x"}]}}"""),
        )
        assertEquals("[1, 2]", fmt("""{"type":"object","subtype":"array","preview":{"subtype":"array","properties":[{"name":"0","type":"number","value":"1"},{"name":"1","type":"number","value":"2"}]}}"""))
    }

    @Test
    fun `recognizes React Native's notices about the debugging connection`() {
        assertTrue(LogService.isDebuggerNotice("NOTE: You are using an unsupported debugging client. Use the Dev Menu in your app (or type `j` in the Metro terminal) to open React Native DevTools."))
        assertTrue(LogService.isDebuggerNotice(LogService.stripAnsi("\u001B[48;2;253;247;231m\u001B[30mDebugger integration: iOS Bridgeless (RCTHost)")))
        assertFalse(LogService.isDebuggerNotice("Running \"main\" with {\"rootTag\":11}"))
    }

    @Test
    fun `reads the frames of a logged error's stack`() {
        val stack = """
            TypeError: Cannot read property 'lines' of undefined
                at ReceiptView (http://localhost:8081/index.bundle?platform=ios&dev=true:1234:56)
                at anonymous (address at /data/app.bundle:1:999)
                at apply (native)
                at http://localhost:8081/index.bundle?platform=ios:20:1
        """.trimIndent()
        val frames = LogService.parseJsStack(stack)
        assertEquals(2, frames.size)
        assertEquals("ReceiptView", frames[0].functionName)
        assertEquals("http://localhost:8081/index.bundle?platform=ios&dev=true", frames[0].file)
        assertEquals(1234, frames[0].line)
        assertEquals(55, frames[0].column)
        assertEquals("<anonymous>", frames[1].functionName)
        assertEquals(20, frames[1].line)
    }

    @Test
    fun `recognizes logged errors`() {
        fun o(json: String) = CdpClient.json.parseToJsonElement(json).jsonObject
        assertTrue(LogService.isErrorLike(o("""{"type":"object","subtype":"error","description":"Error: x"}""")))
        assertTrue(LogService.isErrorLike(o("""{"type":"object","preview":{"properties":[{"name":"message","type":"string","value":"m"},{"name":"stack","type":"string","value":"s"}]}}""")))
        assertFalse(LogService.isErrorLike(o("""{"type":"object","preview":{"properties":[{"name":"a","type":"number","value":"1"}]}}""")))
        assertFalse(LogService.isErrorLike(o("""{"type":"string","value":"stack"}""")))
    }

    @Test
    fun `strips terminal colors from log text`() {
        assertEquals("Debugger integration: iOS", LogService.stripAnsi("\u001B[48;2;253;247;231m\u001B[30mDebugger integration: iOS\u001B[0m"))
        assertEquals("Debugger integration: iOS", LogService.stripAnsi("[48;2;253;247;231m[30mDebugger integration: iOS[0m"))
        assertEquals("items [1, 2] and [x]", LogService.stripAnsi("items [1, 2] and [x]"))
    }

    @Test
    fun `reads app identifiers from expo config and native projects`() {
        val expo = AppIdentityResolver.parseExpoConfig("""warning\n{"name":"a","scheme":"myapp","ios":{"bundleIdentifier":"com.a"},"android":{"package":"com.a.android"}}""")!!
        assertEquals("com.a", expo.iosBundleId)
        assertEquals("com.a.android", expo.androidPackage)
        assertEquals("myapp", expo.scheme)
        assertEquals(
            "org.example.app",
            AppIdentityResolver.parseBundleId("PRODUCT_BUNDLE_IDENTIFIER = \"\$(PRODUCT_NAME)\";\nPRODUCT_BUNDLE_IDENTIFIER = org.example.app;\nPRODUCT_BUNDLE_IDENTIFIER = org.example.appTests;"),
        )
        assertEquals("com.example", AppIdentityResolver.parseApplicationId("android {\n  namespace \"ns\"\n  defaultConfig { applicationId \"com.example\" }\n}"))
        assertEquals("ns.only", AppIdentityResolver.parseApplicationId("android { namespace = \"ns.only\" }"))
    }
}
