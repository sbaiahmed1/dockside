package dev.dockside.ui

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.cdp.StackFrame
import dev.dockside.host.getInstance
import dev.dockside.logs.LogEntry
import dev.dockside.logs.LogLevel
import dev.dockside.logs.LogService
import java.awt.datatransfer.DataFlavor

/** Copy error and Fix in chat after an error in the Logs panel: the links print, and clicking them fills the clipboard. */
class LogsPanelErrorActionsTest : BasePlatformTestCase() {
    fun testErrorLinksCopyTheReportAndTheRequest() {
        val root = project.basePath!!
        LogService.getInstance(project).add(
            LogEntry(
                level = LogLevel.ERROR,
                text = "TypeError: Cannot read property 'lines' of undefined",
                location = StackFrame("ReceiptView", "$root/src/app/shop/crash.tsx", 7, 54),
                stack = listOf(
                    StackFrame("ReceiptView", "$root/src/app/shop/crash.tsx", 7, 54),
                    StackFrame("renderWithHooks", "$root/node_modules/react-native/Libraries/Renderer/ReactFabric-dev.js", 5926, 40),
                ),
            ),
        )
        val panel = LogsPanel(project, testRootDisposable)
        val console = panel.console as ConsoleViewImpl
        console.flushDeferredText()
        val editor = console.editor!!
        val text = editor.document.text
        assertTrue(text, text.contains("Copy error · Fix in chat"))

        val links = EditorHyperlinkSupport.get(editor)
        fun click(label: String) = links.getHyperlinkAt(text.indexOf(label) + 1)!!.navigate(project)
        fun clipboard() = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)

        click("Copy error")
        // No app runs in the test, so paths stay whole and there is no screen.
        assertEquals(
            "TypeError: Cannot read property 'lines' of undefined\n" +
                "    at ReceiptView ($root/src/app/shop/crash.tsx:7:55)\n" +
                "    (1 frame in libraries and React Native left out)",
            clipboard(),
        )

        click("Fix in chat")
        val request = clipboard()!!
        assertTrue(request, request.startsWith("My React Native app threw this error at $root/src/app/shop/crash.tsx:7. Find the cause and fix it."))
        assertTrue(request, request.contains("```\nTypeError: Cannot read property 'lines' of undefined"))
    }
}
