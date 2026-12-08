package dev.dockside.ide.l10n

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Files

class HardcodedTextInspectionTest : BasePlatformTestCase() {
    private fun highlights(code: String): List<String> {
        myFixture.enableInspections(HardcodedTextInspection())
        myFixture.configureByText("Screen.tsx", code)
        return myFixture.doHighlighting().mapNotNull { it.description }.filter { it.startsWith("Not translated") }
    }

    private val screen = """
        import { Text, View } from 'react-native';
        IMPORT
        export function Screen({ t }: { t: (k: string) => string }) {
          return (
            <View>
              <Text>{t('greeting')}</Text>
              <Text>Settings</Text>
              <Text>42</Text>
            </View>
          );
        }
    """.trimIndent()

    fun testReportsTextInTranslatedFiles() {
        val found = highlights(screen.replace("IMPORT", "import { useTranslation } from 'react-i18next';"))
        assertEquals(found.toString(), 1, found.size)
        assertTrue(found.single().contains("\"Settings\""))
    }

    fun testIgnoresAppsWithoutTranslations() {
        assertEquals(emptyList<String>(), highlights(screen.replace("IMPORT", "")))
    }

    fun testFindsTheLibraryInPackageJson() {
        val root = Files.createTempDirectory("i18n").toFile()
        File(root, "package.json").writeText("""{"dependencies": {"i18next": "24.0.0"}}""")
        File(root, "src").mkdirs()
        assertTrue(HardcodedTextInspection.usesI18n(File(root, "src/Screen.tsx").path))
        File(root, "package.json").writeText("""{"dependencies": {"react-native": "0.88.1"}}""")
        assertFalse(HardcodedTextInspection.usesI18n(File(root, "src/Screen.tsx").path))
        root.deleteRecursively()
    }
}
