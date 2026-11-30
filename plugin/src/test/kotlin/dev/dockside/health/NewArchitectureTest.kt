package dev.dockside.health

import junit.framework.TestCase
import java.io.File
import java.nio.file.Files

class NewArchitectureTest : TestCase() {
    private lateinit var root: File

    override fun setUp() {
        root = Files.createTempDirectory("arch").toFile()
    }

    override fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun library(name: String, extra: String = "", native: Boolean = true, files: Map<String, String> = emptyMap()) {
        write("node_modules/$name/package.json", """{"name": "$name", "version": "1.2.3"$extra}""")
        if (native) File(root, "node_modules/$name/android").mkdirs()
        files.forEach { (f, t) -> write("node_modules/$name/$f", t) }
    }

    fun testLibrariesByHowTheySupportTheNewArchitecture() {
        write("package.json", """{"dependencies": {"expo-camera": "1", "react-native-svg": "1", "react-native-mmkv": "1", "old-native-lib": "1", "lodash": "1"}}""")
        library("expo-camera", files = mapOf("expo-module.config.json" to "{}"))
        library("react-native-svg", extra = """, "codegenConfig": {"name": "rnsvg"}""")
        library("react-native-mmkv", files = mapOf("nitro.json" to "{}"))
        library("old-native-lib")
        library("lodash", native = false)
        val libs = NewArchitecture.libraries(root).associate { it.name to it.support }
        assertEquals(
            mapOf(
                "expo-camera" to NewArchitecture.Support.EXPO_MODULE,
                "old-native-lib" to NewArchitecture.Support.INTEROP_ONLY,
                "react-native-mmkv" to NewArchitecture.Support.NITRO,
                "react-native-svg" to NewArchitecture.Support.CODEGEN,
            ),
            libs,
        )
    }

    fun testSettingsAndTheVersionThatRemovedTheOldArchitecture() {
        write("node_modules/react-native/package.json", """{"version": "0.79.2"}""")
        write("android/gradle.properties", "org.gradle.jvmargs=-Xmx2g\nnewArchEnabled=false\n")
        write("ios/Podfile.properties.json", """{"newArchEnabled": "true"}""")
        val old = NewArchitecture.config(root)
        assertFalse(old.alwaysOn)
        assertEquals(listOf(NewArchitecture.Setting("android/gradle.properties", false)), old.disabledSomewhere)
        write("node_modules/react-native/package.json", """{"version": "0.88.1"}""")
        val new = NewArchitecture.config(root)
        assertTrue(new.alwaysOn)
        assertEquals(emptyList<NewArchitecture.Setting>(), new.disabledSomewhere)
    }

    fun testOldArchitectureApisInTheAppsCode() {
        write("src/Map.tsx", """
            import { NativeModules, requireNativeComponent, UIManager, findNodeHandle } from 'react-native';
            const MapView = requireNativeComponent('RNMap');
            // NativeModules.Commented is not counted
            export function zoom(ref) {
              NativeModules.MapManager.zoom(2);
              UIManager.dispatchViewManagerCommand(findNodeHandle(ref.current), 'zoom', []);
              ref.current.setNativeProps({ opacity: 0.5 });
            }
        """.trimIndent())
        write("node_modules/x/index.js", "NativeModules.Ignored.call()")
        val uses = NewArchitecture.legacyUses(root)
        assertEquals(
            listOf("requireNativeComponent" to 2, "NativeModules.MapManager" to 5, "UIManager.dispatchViewManagerCommand" to 6, "findNodeHandle" to 6, "setNativeProps" to 7),
            uses.map { it.api to it.line },
        )
    }
}
