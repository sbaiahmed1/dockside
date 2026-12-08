package dev.dockside.runtime

import com.intellij.javascript.debugger.JavaScriptDebugProcess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import dev.dockside.debugger.DebugService
import dev.dockside.device.DeviceManager
import dev.dockside.device.DevicePlatform
import dev.dockside.device.SessionStatus
import dev.dockside.host.getInstance
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import dev.dockside.project.RunState
import dev.dockside.ide.DocksideSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * Attaches WebStorm's JavaScript debugger to `examples/expo-app` through Dockside's proxy and checks
 * that `debugger;` statements, editor line breakpoints and exception breakpoints stop in the
 * project's source files. Opt in with `DOCKSIDE_DEVICE_TESTS=1` (see AppRunnerIntegrationTest).
 */
class DebuggerIntegrationTest : BasePlatformTestCase() {
    fun testDebuggerStopsInSourceFiles() {
        if (System.getenv("DOCKSIDE_DEVICE_TESTS") != "1") return
        System.setProperty("dockside.simHelper", File("../sim-helper/.build/out/Products/Release/dockside-sim-helper").absolutePath)
        val platform = if (System.getenv("DOCKSIDE_TEST_PLATFORM") == "android") DevicePlatform.ANDROID else DevicePlatform.IOS
        DocksideSettings.getInstance(project).state.appRoot = File("../examples/expo-app").canonicalPath
        // Its own port: never share (or stop) the bundler of an IDE the developer has open.
        DocksideSettings.getInstance(project).state.metroPort = 8099

        val devices = DeviceManager.getInstance(project)
        runBlocking { devices.refresh().join() }
        val wanted = System.getenv("DOCKSIDE_TEST_DEVICE")
        val device = devices.devices.value.filter { it.platform == platform }
            .let { list -> list.firstOrNull { it.id == wanted } ?: list.firstOrNull { it.running } ?: list.first() }
        devices.select(device)
        waitUntil(300_000) { devices.session.value?.status?.value is SessionStatus.Streaming }

        val debug = DebugService.getInstance(project) // auto-attaches when the app connects
        debug.autoAttach = true
        val bridge = RuntimeBridge.getInstance(project)
        val runner = AppRunner.getInstance(project)
        val metro = MetroService.getInstance(project)
        try {
            runner.run()
            waitUntil(45 * 60_000L) { runner.state.value is RunState.Launched || runner.state.value is RunState.Failed }
            assertTrue("run: ${runner.state.value}\n${runner.lastBuildOutput}", runner.state.value is RunState.Launched)
            waitUntil(120_000) { bridge.state.value is BridgeState.Connected }
            assertTrue("bridge: ${bridge.state.value}", bridge.state.value is BridgeState.Connected)
            waitUntil(30_000) { runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }

            // Debugger attached through the proxy.
            waitUntil(30_000) { debug.attached.value }
            assertTrue("debugger attached", debug.attached.value)
            val session = XDebuggerManager.getInstance(project).debugSessions
                .lastOrNull { it.sessionName.startsWith("React Native") && !it.isStopped }
            assertNotNull("IDE debug session", session)
            session!!
            // Let the debugger finish its handshake (Debugger.enable, breakpoints) before pausing.
            waitUntil(5_000) { false }
            runBlocking { bridge.evaluate("setTimeout(function docksidePause() { debugger; }, 300)") }
            waitUntil(30_000) { session.isSuspended }
            assertTrue("debug session paused on `debugger;`", session.isSuspended)
            println("`debugger;` pause: ${describePause(session)}")
            session.resume()
            waitUntil(5_000) { !session.isSuspended }

            val breakpoints = XDebuggerManager.getInstance(project).breakpointManager

            // Editor line breakpoint in a .tsx file (mapped through Metro's source maps): set while the
            // app runs, hit when the Explore screen first renders.
            val explorePath = File("../examples/expo-app/src/app/explore.tsx").canonicalPath
            val exploreFile = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(explorePath)!!
            val exploreLine = exploreFile.contentsToByteArray().toString(Charsets.UTF_8).lines()
                .indexOfFirst { it.contains("export default function TabTwoScreen") } + 1 // first statement, 0-based
            val lineType = com.intellij.xdebugger.breakpoints.XBreakpointType.EXTENSION_POINT_NAME
                .findExtension(com.intellij.javascript.debugger.breakpoints.JavaScriptBreakpointType::class.java)!!
            val lineBreakpoint = com.intellij.openapi.application.runWriteAction {
                breakpoints.addLineBreakpoint(lineType, exploreFile.url, exploreLine, lineType.createBreakpointProperties(exploreFile, exploreLine))
            }
            try {
                waitUntil(3_000) { false }
                dev.dockside.router.RouterService.getInstance(project).open("/explore")
                waitUntil(30_000) { session.isSuspended }
                assertTrue("paused on the editor breakpoint (pause events: ${debug.proxy?.pausedEvents?.get()}); breakpoint commands: " +
                    debug.proxy?.recentCommands?.toList()?.filter { "Breakpoint" in it || it.startsWith("  ->") }, session.isSuspended)
                waitUntil(3_000) { session.currentStackFrame?.sourcePosition?.file?.path == explorePath }
                val position = session.currentStackFrame?.sourcePosition
                println("Line breakpoint pause: ${position?.file?.path}:${position?.line} (expected $explorePath:$exploreLine)")
                println("  ${describePause(session)}")
                assertEquals("line breakpoint shown in the source file", "$explorePath:$exploreLine", "${position?.file?.path}:${position?.line}")
            } finally {
                com.intellij.openapi.application.runWriteAction { breakpoints.removeBreakpoint(lineBreakpoint) }
                repeat(10) { if (session.isSuspended) { session.resume(); waitUntil(1_000) { !session.isSuspended } } }
                runCatching { runBlocking { bridge.client?.send("Debugger.resume") } }
                dev.dockside.router.RouterService.getInstance(project).open("/")
                waitUntil(3_000) { false }
            }

            // Exception breakpoint: a throw added to a project component (src/components/hint-row.tsx,
            // rendered on the home screen); Fast Refresh re-renders it.
            val exceptionType = com.intellij.xdebugger.breakpoints.XBreakpointType.EXTENSION_POINT_NAME
                .findExtension(com.intellij.javascript.debugger.breakpoints.JavaScriptExceptionBreakpointType::class.java)!!
            val exceptionBreakpoint = breakpoints.getDefaultBreakpoints(exceptionType).first()
            val component = File("../examples/expo-app/src/components/hint-row.tsx").canonicalFile
            val original = component.readText()
            val markerAt = original.indexOf("export function HintRow(")
            val bodyStart = original.lastIndexOf('{', original.indexOf('\n', markerAt)) // "...props) {"
            val throwLine = original.substring(0, bodyStart).count { it == '\n' } + 1 // 0-based line of the throw
            try {
                com.intellij.openapi.application.runWriteAction {
                    exceptionBreakpoint.properties.uncaughtOnly = false
                    exceptionBreakpoint.isEnabled = true
                }
                waitUntil(4_000) { false } // the IDE applies the breakpoint
                val pausesBefore = debug.proxy?.pausedEvents?.get() ?: 0
                component.writeText(original.substring(0, bodyStart + 1) + "\n  throw new Error('dockside-exception-check');" + original.substring(bodyStart + 1))
                waitUntil(30_000) { session.isSuspended || (debug.proxy?.pausedEvents?.get() ?: 0) > pausesBefore }
                waitUntil(5_000) { session.isSuspended }
                val stoppedIn = debug.proxy?.recentCommands?.toList()?.lastOrNull { it.startsWith("  paused at") }.orEmpty()
                println("Exception stop in the app: $stoppedIn")
                println("  exception settings sent: " + debug.proxy?.recentCommands?.toList()?.filter { "PauseOnExceptions" in it || "Blackbox" in it || "SkipAllPauses" in it }?.takeLast(6))
                println("  recent: " + debug.proxy?.recentCommands?.toList()?.takeLast(12))
                assertTrue("the app paused on the thrown exception", (debug.proxy?.pausedEvents?.get() ?: 0) > pausesBefore)
                println("  ${describePause(session)}")
                val trace = debug.proxy?.recentCommands?.toList().orEmpty()
                println("  trace after the pause: " + trace.drop(trace.indexOfLast { it.startsWith("  paused at") }).take(25))
                println("  scripts parsed from src/: " + trace.filter { it.startsWith("  scriptParsed") }.takeLast(10))
                val current = XDebuggerManager.getInstance(project).debugSessions.map { "${it.sessionName} stopped=${it.isStopped} suspended=${it.isSuspended}" }
                println("  session stopped=${session.isStopped} attached=${debug.attached.value} frontends=${debug.proxy?.frontendCount} proxy=${debug.proxy?.port} sessions=$current")
                assertTrue("WebStorm shows the exception stop", session.isSuspended)
                waitUntil(3_000) { session.currentStackFrame?.sourcePosition?.file?.path == component.path }
                val position = session.currentStackFrame?.sourcePosition
                println("Exception pause: ${position?.file?.path}:${position?.line} (expected ${component.path}:$throwLine)")
                assertEquals("exception shown in the source file", "${component.path}:$throwLine", "${position?.file?.path}:${position?.line}")
            } finally {
                com.intellij.openapi.application.runWriteAction { exceptionBreakpoint.isEnabled = false }
                component.writeText(original)
                repeat(10) { if (session.isSuspended) { session.resume(); waitUntil(1_000) { !session.isSuspended } } }
                // If the app paused without the IDE showing it, resume it directly.
                runCatching { runBlocking { bridge.client?.send("Debugger.resume") } }
                waitUntil(4_000) { false } // Fast Refresh restores the component
                // The thrown error leaves React Native's error screen up: reload the app.
                runner.reload()
                waitUntil(30_000) { runCatching { runBlocking { bridge.call("ping") } }.getOrNull() == JsonPrimitive("pong") }
            }
        } finally {
            debug.autoAttach = false
            debug.detach()
            XDebuggerManager.getInstance(project).debugSessions.toList().forEach { it.stop() }
            metro.stop()
            waitUntil(3_000) { XDebuggerManager.getInstance(project).debugSessions.isEmpty() }
            // Close the debug tabs so their consoles are released before the project is disposed.
            val contents = com.intellij.execution.ui.RunContentManager.getInstance(project)
            val executor = com.intellij.execution.executors.DefaultDebugExecutor.getDebugExecutorInstance()
            contents.allDescriptors.forEach { contents.removeRunContent(executor, it) }
            waitUntil(1_000) { false }
            val editors = com.intellij.openapi.editor.EditorFactory.getInstance()
            val documents = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            editors.allEditors
                .filter { documents.getFile(it.document)?.name == "JavaScript Console" }
                .forEach { editors.releaseEditor(it) }
        }
    }

    /** What WebStorm's debugger resolved for the current pause: script, source map and mapping. */
    private fun describePause(session: XDebugSession): String {
        val process = session.debugProcess as? JavaScriptDebugProcess<*> ?: return "process=${session.debugProcess.javaClass.name}"
        val vm = process.activeOrMainVm ?: return "no vm"
        val frame = vm.suspendContextManager.context?.topFrame ?: return "no suspend context"
        val script = vm.scriptManager.getScript(frame)
        val out = StringBuilder("process=${process.javaClass.simpleName} frame=${frame.functionName}@${frame.line}:${frame.column} " +
            "script=${script?.url} map=${script?.sourceMap != null} mapUrl=${script?.sourceMapUrl?.take(160)}")
        val map = script?.sourceMap
        if (map != null) {
            val urls = map.sourceResolver.canonicalizedUrls
            out.append("\n  sources=${urls.size} app sources=${urls.filter { "/src/" in it.toString() }.take(4)}")
            val entry = map.generatedMappings.get(frame.line, frame.column)
            out.append("\n  mapping=" + (entry?.let {
                "source#${it.source} ${it.sourceLine}:${it.sourceColumn} -> ${map.sourceResolver.getSource(it)} (local: ${map.sourceResolver.getUrlIfLocalFile(it)})"
            } ?: "none"))
        }
        out.append("\n  session position=${session.currentPosition?.file?.path}:${session.currentPosition?.line}")
        return out.toString()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }
}
