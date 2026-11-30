package dev.dockside.a11y.editor

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class AccessibilityJsxInspectionTest : BasePlatformTestCase() {
    private val code = """
        import { Image, Pressable, Text, TextInput, View } from 'react-native';
        import { Icon } from './icon';

        export function Screen() {
          return (
            <View>
              <Pressable onPress={() => {}}>
                <Image source={require('./assets/share-alt.png')} />
              </Pressable>
              <Pressable accessibilityRole="button" onPress={() => {}}><Text>Save</Text></Pressable>
              <Pressable accessibilityRole="button" focusable={false} onPress={() => {}}><Text>Skip</Text></Pressable>
              <Text allowFontScaling={false}>Small print</Text>
              <TextInput placeholder="Email" keyboardType="email-address" />
              <View onResponderRelease={() => {}} onStartShouldSetResponder={() => true} />
              <View accessible accessibilityRole="adjustable" accessibilityLabel="Volume" />
              <Icon onPress={() => {}} />
            </View>
          );
        }
    """.trimIndent()

    fun testReportsWhatTheCodeShows() {
        myFixture.enableInspections(AccessibilityJsxInspection())
        myFixture.configureByText("Screen.tsx", code)
        val found = myFixture.doHighlighting().filter { it.description?.contains("WCAG") == true }.map { it.description!! }
        val expected = listOf(
            "Pressable element without accessibilityRole", "Pressable element without text or accessibilityLabel",
            "focusable={false}", "allowFontScaling={false}", "named by its placeholder", "autoComplete=\"email\"",
            "Responds to touch but is not an accessible element", "Adjustable element without increment and decrement",
        )
        for (e in expected) assertTrue("$e in $found", found.any { e in it })
        assertEquals("one problem each, none for the labelled button or the app's own Icon: $found", expected.size, found.size)
    }

    fun testFixesEditTheJsx() {
        myFixture.enableInspections(AccessibilityJsxInspection())
        myFixture.configureByText("Screen.tsx", code)
        myFixture.doHighlighting()
        fun apply(name: String) {
            val fix = myFixture.getAllQuickFixes().firstOrNull { it.text == name } ?: error("no fix '$name' in ${myFixture.getAllQuickFixes().map { it.text }}")
            myFixture.launchAction(fix)
        }
        apply("Add accessibilityRole=\"button\"")
        apply("Add accessibilityLabel=\"Share\"")
        apply("Remove focusable")
        apply("Remove allowFontScaling")
        apply("Add autoComplete=\"email\"")
        apply("Add accessibilityLabel=\"Email\"")
        val text = myFixture.editor.document.text
        assertTrue(text, "<Pressable accessibilityLabel=\"Share\" accessibilityRole=\"button\" onPress" in text)
        assertTrue(text, "<Pressable accessibilityRole=\"button\" onPress={() => {}}><Text>Skip" in text)
        assertTrue(text, "<Text>Small print</Text>" in text)
        assertTrue(text, "<TextInput accessibilityLabel=\"Email\" autoComplete=\"email\" placeholder=\"Email\"" in text)
    }

    fun testIgnoresFilesWithoutReactNative() {
        myFixture.enableInspections(AccessibilityJsxInspection())
        myFixture.configureByText("Web.tsx", "export const A = () => <button onClick={() => {}}><img src='x.png' /></button>;")
        assertTrue(myFixture.doHighlighting().none { it.description?.contains("WCAG") == true })
    }

    fun testActionsOnTouchDown() {
        myFixture.enableInspections(AccessibilityJsxInspection())
        myFixture.configureByText("Send.tsx", """
            import { Pressable, Text, View } from 'react-native';
            export function Send() {
              return (
                <View>
                  <Pressable accessibilityRole="button" onPressIn={() => send()}><Text>Send</Text></Pressable>
                  <Pressable accessibilityRole="button" onPressIn={() => highlight()} onPress={() => send()}><Text>Save</Text></Pressable>
                </View>
              );
            }
        """.trimIndent())
        val found = myFixture.doHighlighting().mapNotNull { it.description }.filter { "WCAG 2.5.2" in it }
        assertEquals(found.toString(), 1, found.size)
        val fix = myFixture.getAllQuickFixes().first { it.text == "Act on release: rename onPressIn to onPress" }
        myFixture.launchAction(fix)
        assertTrue(myFixture.editor.document.text, "<Pressable accessibilityRole=\"button\" onPress={() => send()}><Text>Send" in myFixture.editor.document.text)
    }

    fun testIconLabels() {
        val cases = mapOf(
            "trash-outline" to "Delete", "chevron.left" to "Back", "ios-share" to "Share", "heart-o" to "Favourite", "eye-off" to "Hide",
            "eye" to "Show", "ellipsis-horizontal" to "More options", "icons/close_circle.png" to "Close", "align-left" to null, "logo" to null,
        )
        for ((name, label) in cases) assertEquals(name, label, JsxA11y.iconLabel(name))
    }

    fun testFixAllInFile() {
        myFixture.enableInspections(AccessibilityJsxInspection())
        myFixture.configureByText("Toolbar.tsx", """
            import { Pressable, View } from 'react-native';
            import { Ionicons } from '@expo/vector-icons';
            export function Toolbar() {
              return (
                <View>
                  <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="trash-outline" /></Pressable>
                  <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="share-social" /></Pressable>
                  <Pressable accessibilityRole="button" onPress={() => {}}><Ionicons name="settings-sharp" /></Pressable>
                </View>
              );
            }
        """.trimIndent())
        myFixture.doHighlighting()
        val fix = myFixture.getAllQuickFixes().first { it.text == "Add accessibilityLabel=\"Delete\"" }
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("<Pressable") + 1)
        val all = myFixture.availableIntentions.map { it.text }
        println("Intentions: $all")
        val fixAll = myFixture.availableIntentions.firstOrNull { it.text.startsWith("Fix all") && "accessibility" in it.text }
            ?: error("no fix-all among $all (fix: ${fix.familyName})")
        myFixture.launchAction(fixAll)
        val text = myFixture.editor.document.text
        for (label in listOf("Delete", "Share", "Settings")) assertTrue(text, "<Pressable accessibilityLabel=\"$label\" accessibilityRole" in text)
    }
}
