package dev.dockside.testing

import dev.dockside.device.TouchPoint
import dev.dockside.network.RequestQuery
import dev.dockside.testing.FlowRecorder.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowYamlTest {
    @Test
    fun `launch arguments keep their type`() {
        val yaml = """
            - launchApp:
                appId: dev.example
                arguments:
                  onboarded: true
                  retries: 3
                  ratio: 0.5
                  user: "42"
                  name: Ada L
        """.trimIndent()
        val step = Step.LaunchApp("dev.example", dev.dockside.project.LaunchArguments(mapOf("onboarded" to true, "retries" to 3L, "ratio" to 0.5, "user" to "42", "name" to "Ada L")))
        assertEquals(listOf(step), steps(yaml))
        assertEquals("a log has no values", "launchApp: \"dev.example\" with onboarded, retries, ratio, user, name", FlowYaml.line(step))
        assertEquals("written so that it reads the same", listOf(step), steps(FlowYaml.write(step).trim().let { if (it.startsWith("- ")) it else "- $it" }))
        assertEquals(listOf(Step.LaunchApp(null, dev.dockside.project.LaunchArguments(mapOf("a" to 1L, "b" to "1")))), steps("- launchApp:\n    arguments: {a: 1, b: \"1\"}"))
        val odd = Step.LaunchApp(null, dev.dockside.project.LaunchArguments(mapOf("a_b.c-2" to 1.0E-7, "big" to 1.0E30)))
        assertEquals(listOf(odd), steps(FlowYaml.write(odd).trim().let { if (it.startsWith("- ")) it else "- $it" }))
        assertTrue("a name iOS or Android cannot take", steps("- launchApp:\n    arguments:\n      RCT_jsLocation: x").single() is Step.Unsupported)
    }

    private fun steps(yaml: String) = FlowYaml.read(yaml).steps

    @Test
    fun `reads what it writes`() {
        val steps = listOf(
            Step.LaunchApp(), Step.LaunchApp("dev.example"), Step.TapOn(id = "row", text = "It's # \"1\": a\\b"), Step.InputText("a\r\nb\t{c}"),
            Step.InputText("\${APP_PASSWORD}"), Step.PressKey("volume up"), Step.Swipe(TouchPoint(0.5, 0.29), TouchPoint(0.5, 0.1), 900),
            Step.AssertVisible(id = "total"), Step.AssertNotVisible("Loading…"), Step.WaitUntil(false, null, "spinner", 30_000),
            Step.WaitUntil(true, "Done", "status", 5_000), Step.WaitForStill(), Step.WaitForStill(2_000), Step.OpenLink("app://a?b=c#d"),
        )
        assertEquals(Flow("dev.example", steps), FlowYaml.read(FlowYaml.write("dev.example", steps)))
    }

    @Test
    fun `reads what people write`() {
        val flow = FlowYaml.read("""
            appId: dev.example # the app
            tags:
              - smoke
            ---
            # Opens the form
            - launchApp:
                stopApp: true
            - tapOn: Don't ask   # plain
            - tapOn: 'Don''t ask'
            - tapOn: {id: "save", label: 'Save, please'}
            - tapOn: {text: 'Don''t, please # 1'}
            - assertVisible: {"text": "a: b, c"}

            - tapOn:
                text: Next
            - extendedWaitUntil:
                visible:
                  id: list
                timeout: 5000
            - swipe:
                direction: UP
            - eraseText
        """.trimIndent())
        assertEquals("dev.example", flow.appId)
        assertEquals(listOf(
            Step.LaunchApp(), Step.TapOn("Don't ask"), Step.TapOn("Don't ask"), Step.TapOn(id = "save"), Step.TapOn("Don't, please # 1"), Step.AssertVisible("a: b, c"),
            Step.TapOn("Next"), Step.WaitUntil(true, null, "list", 5000), Step.Swipe(TouchPoint(0.5, 0.5), TouchPoint(0.5, 0.1)), Step.EraseText(50),
        ), flow.steps)
    }

    @Test
    fun `an app that cannot be read is not taken for the one that runs`() {
        assertEquals(listOf(Step.Unsupported("appId: \${output.target}", 1), Step.LaunchApp()), steps("appId: \${output.target}\n---\n- launchApp"))
        assertEquals("\${APP_ID}", FlowYaml.read("appId: \${APP_ID}\n---\n- back").appId)
    }

    @Test
    fun `warns of a flow that checks nothing`() {
        assertEquals(true, Flow(null, listOf(Step.LaunchApp(), Step.TapOn("Go"))).warning?.startsWith("It checks nothing"))
        for (check in listOf(Step.AssertVisible("Done"), Step.AssertNotVisible("Error"), Step.WaitUntil(true, "Done", null, 1000))) assertEquals(null, Flow(null, listOf(Step.Back, check)).warning)
    }

    @Test
    fun `a request check is a comment to Maestro`() {
        val steps = listOf(
            Step.AssertRequest(RequestQuery("/login", "POST", "2xx", "\"user\": \"Ada\"")), Step.AssertRequest(RequestQuery(url = "https://a.b/c?d=1,2"), absent = true, timeoutMs = 500),
        )
        val yaml = FlowYaml.write("a", steps)
        assertEquals("""# dockside: - assertRequest: {"url": "/login", "method": "POST", "status": "2xx", "body": "\"user\": \"Ada\""}""", yaml.lines()[3])
        assertEquals("""# dockside: - assertNoRequest: {"url": "https://a.b/c?d=1,2", "timeout": 500}""", yaml.lines()[4])
        assertEquals(steps, steps(yaml))
        // As an agent gives them.
        assertEquals(listOf(Step.AssertRequest(RequestQuery("/a")), Step.AssertRequest(RequestQuery("/b", method = "GET"), absent = true)),
            steps("- assertRequest: /a\n- assertNoRequest:\n    url: /b\n    method: GET"))
        for (one in listOf("assertRequest", "assertRequest: {status: \"ok\"}", "assertNoRequest: {url: a, status: \"200\"}", "assertRequest: {url: a, header: b}", "assertRequest: {timeout: 5}"))
            assertEquals(one, 1, steps("- $one").filterIsInstance<Step.Unsupported>().size)
        assertEquals("what Dockside alone should do is never lost", listOf(Step.Unsupported("assertTraffic: a", 1)), steps("# dockside: - assertTraffic: a"))
        assertEquals(true, Flow(null, steps).warning?.startsWith("It checks requests only"))
    }

    @Test
    fun `an ID with signs of a regular expression is written so that it finds itself`() {
        assertEquals("tab-explore_1", FlowYaml.idPattern("tab-explore_1"))
        assertEquals("save\\.form", FlowYaml.idPattern("save.form"))
        assertEquals("row\\[1\\]", FlowYaml.idPattern("row[1]"))
        assertEquals(true, Regex(FlowYaml.idPattern("a(b)*")).matches("a(b)*"))
    }

    @Test
    fun `says what it cannot play, and where, instead of leaving it out`() {
        assertEquals(listOf(
            Step.Unsupported("env", 2), Step.TapOn("Go"), Step.Unsupported("runFlow: login.yaml", 6), Step.Unsupported("tapOn: text: \"Go\" index: 2", 7),
            Step.Unsupported("repeat: times: 2 commands: - tapOn: Go", 10), Step.Back,
        ), steps("appId: a\nenv:\n  A: b\n---\n- tapOn: Go\n- runFlow: login.yaml\n- tapOn:\n    text: \"Go\"\n    index: 2\n- repeat:\n    times: 2\n    commands:\n      - tapOn: Go\n- back\n"))
        for (one in listOf(
            "tapOn", "tapOn: \"\"", "assertVisible: \" \"", "tapOn:\n    text: a\n    id: \"\"", "tapOn:\n    text: a\n    retryTapIfNoChange: true", "tapOn:\n  text: a", "tapOn:\n    point: 100,200", "tapOn:\n    point: 50%,120%", "tapOn:\n    id: a\n    point: 1%,1%", "launchApp:\n    clearState: true", "launchApp:\n    stopApp: false", "pressKey: Power",
            "inputText: \${output.name}", "inputText: |\n    a\n    b", "tapOn: \"open", "swipe:\n    from: a\n    direction: UP", "extendedWaitUntil:\n    visible: a", "eraseText: some", "back: now",
        )) assertEquals(one, 1, steps("- $one").filterIsInstance<Step.Unsupported>().size)
    }
}
