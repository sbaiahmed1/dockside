package dev.dockside.ide.health

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class LegacyArchitectureInspectionTest : BasePlatformTestCase() {
    fun testWarnsOnOldArchitectureApis() {
        myFixture.enableInspections(LegacyArchitectureInspection())
        myFixture.configureByText("Map.tsx", """
            import { NativeModules, findNodeHandle } from 'react-native';
            export function zoom(ref: any) {
              NativeModules.MapManager.zoom(2);
              return findNodeHandle(ref.current);
            }
        """.trimIndent())
        val found = myFixture.doHighlighting().mapNotNull { it.description }.filter { it.startsWith("Old architecture") }
        assertEquals(found.toString(), 2, found.size)
        assertTrue(found.any { "NativeModules" in it })
        assertTrue(found.any { "findNodeHandle" in it })
    }

    fun testIgnoresFilesWithoutReactNative() {
        myFixture.enableInspections(LegacyArchitectureInspection())
        myFixture.configureByText("util.ts", "export const x = (a: any) => a.setNativeProps({});")
        assertEquals(emptyList<String>(), myFixture.doHighlighting().mapNotNull { it.description }.filter { it.startsWith("Old architecture") })
    }
}
