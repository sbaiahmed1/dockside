package dev.dockside.preview

import com.intellij.openapi.application.runReadAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class DeclaredPropsTest : BasePlatformTestCase() {
    fun testReadsTheWrappedComponentsPropsThroughAnImport() {
        myFixture.addFileToProject(
            "src/components/Header.tsx",
            """
            interface HeaderProps {
              showSignIn?: boolean;
              size?: 'small' | 'large';
              title: string;
              count?: number;
              onClose?: () => void;
            }
            export function Header({ showSignIn = false, size = 'small', count = 2 }: HeaderProps) {
              return null;
            }
            """.trimIndent(),
        )
        val screen = myFixture.addFileToProject(
            "src/screens/Preview.tsx",
            """
            import { preview } from 'dockside-preview';
            import { Header } from '../components/Header';
            const store = {};
            preview(
              <Provider store={store}>
                <NavigationContainer>
                  <Header title="Hi" />
                </NavigationContainer>
              </Provider>,
            );
            """.trimIndent(),
        )
        val declared = runReadAction { dev.dockside.ide.PsiCodeModel(project).find(screen.virtualFile, 4) }.associateBy { it.name }
        assertEquals(setOf("showSignIn", "size", "title", "count", "onClose"), declared.keys)
        assertEquals("boolean", declared.getValue("showSignIn").type)
        assertEquals(JsonPrimitive(false), declared.getValue("showSignIn").default)
        assertEquals(listOf("small", "large"), declared.getValue("size").choices)
        assertEquals(JsonPrimitive("small"), declared.getValue("size").default)
        assertEquals("number", declared.getValue("count").type)
        assertEquals("function", declared.getValue("onClose").type)
        assertFalse(declared.getValue("title").optional)

        // Set by the element: kept as the app reports it; the others are added, not set.
        val raw = buildJsonObject { putJsonObject("title") { put("type", "string"); put("editable", true); put("value", "Hi") } }
        val merged = PreviewService.merge(raw, declared.values.toList())
        assertEquals(listOf("title", "showSignIn", "size", "count", "onClose"), merged.map { it.name })
        assertTrue(merged.first().set)
        assertTrue(merged.drop(1).none { it.set })
        assertFalse(merged.single { it.name == "onClose" }.editable)
    }

    fun testKeepsOnlyTheRegistrationsTheSourceStillHas() {
        fun p(id: String, title: String, file: String, line: Int) =
            RegisteredPreview(id, title, dev.dockside.cdp.StackFrame("preview", file, line, 1))
        // Header.tsx was edited (its preview moved from line 101 to 108) and the app ran it again.
        val registered = listOf(
            p("a", "Header", "/app/Header.tsx", 101),
            p("b", "Button", "/app/Button.tsx", 20),
            p("c", "Button (primary)", "/app/Button.tsx", 24),
            p("d", "Header", "/app/Header.tsx", 108),
        )
        val calls = mapOf("/app/Header.tsx" to 1, "/app/Button.tsx" to 2)
        assertEquals(listOf("b", "c", "d"), PreviewService.latest(registered) { calls[it] }.map { it.id })
        // A file that can't be read keeps all its previews.
        assertEquals(listOf("a", "b", "c", "d"), PreviewService.latest(registered) { null }.map { it.id })
    }

    fun testClassifiesTypeScriptTypes() {
        assertEquals("boolean" to emptyList<String>(), DeclaredProps.classify("boolean | undefined"))
        assertEquals("string" to listOf("a", "b|c"), DeclaredProps.classify("\"a\" | 'b|c'"))
        assertEquals("function", DeclaredProps.classify("(x: number) => void").first)
        assertEquals("object", DeclaredProps.classify("Array<string>").first)
    }
}
