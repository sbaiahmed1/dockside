package dev.dockside.logs

import dev.dockside.cdp.StackFrame
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The text Copy Error and Fix in Chat give for a JavaScript error; the same as `vscode/test/unit/errorReport.test.ts`. */
class ErrorReportTest {
    private val root = File("/work/shop")
    private val entry = LogEntry(
        level = LogLevel.ERROR,
        text = "TypeError: Cannot read property 'price' of undefined",
        location = StackFrame("Total", "/work/shop/src/cart/Total.tsx", 12, 20),
        stack = listOf(
            StackFrame("Total", "/work/shop/src/cart/Total.tsx", 12, 20),
            StackFrame("renderWithHooks", "/work/shop/node_modules/react-native/Libraries/Renderer/ReactFabric-dev.js", 7000, 3),
            StackFrame("", "/work/shop/src/cart/Cart.tsx", 40, 7),
        ),
        timestamp = 0,
    )

    @Test
    fun testListsProjectFramesFromTheAppFolderAndNamesTheScreen() {
        assertEquals(
            listOf(
                "TypeError: Cannot read property 'price' of undefined",
                "    at Total (src/cart/Total.tsx:12:21)",
                "    at (anonymous) (src/cart/Cart.tsx:40:8)",
                "    (1 frame in libraries and React Native left out)",
                "",
                "Screen: /cart",
            ).joinToString("\n"),
            ErrorReport.text(entry, root, "/cart"),
        )
    }

    @Test
    fun testSaysHowManyProjectFramesTheLimitLeftOut() {
        fun ours(count: Int) = (1..count).map { StackFrame("f$it", "/work/shop/src/a.ts", it, 0) }
        val long = ErrorReport.text(entry.copy(stack = ours(11) + entry.stack[1]), root).lines()
        assertEquals("    at f8 (src/a.ts:8:1)", long[ErrorReport.MAX_FRAMES])
        assertEquals("    (3 more of the project's frames and 1 frame in libraries and React Native left out)", long.last())
        assertEquals("    (1 more of the project's frames left out)", ErrorReport.text(entry.copy(stack = ours(9)), root).lines().last())
        assertEquals("    at f8 (src/a.ts:8:1)", ErrorReport.text(entry.copy(stack = ours(8)), root).lines().last())
    }

    @Test
    fun testAsksToFixItWhereTheProjectThrewIt() {
        val prompt = ErrorReport.fixPrompt(entry, root)
        assertEquals("My React Native app threw this error at src/cart/Total.tsx:12. Find the cause and fix it.", prompt.lines().first())
        assertTrue(prompt.contains("```\nTypeError: Cannot read property"))
        assertFalse(prompt.contains("Screen:"))
    }

    @Test
    fun testFallsBackToTheLocationThenToNoFrame() {
        assertEquals(listOf(12), ErrorReport.projectFrames(entry.copy(stack = emptyList())).map { it.line })
        val nothing = entry.copy(stack = emptyList(), location = null)
        assertEquals(emptyList<StackFrame>(), ErrorReport.projectFrames(nothing))
        assertEquals("My React Native app threw this error. Find the cause and fix it.", ErrorReport.fixPrompt(nothing).lines().first())
        // Outside the app folder, the path stays whole.
        val elsewhere = entry.copy(stack = listOf(StackFrame("x", "/elsewhere/x.ts", 12, 20)))
        assertTrue(ErrorReport.text(elsewhere, root).contains("(/elsewhere/x.ts:12:21)"))
    }
}
