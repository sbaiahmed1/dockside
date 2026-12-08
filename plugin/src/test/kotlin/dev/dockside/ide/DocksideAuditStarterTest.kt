package dev.dockside.ide

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class DocksideAuditStarterTest : BasePlatformTestCase() {
    fun testTheCommandLineAuditIsRegistered() {
        // The extension point holds descriptors (ApplicationStarterEP) naming the class in `implementation`.
        val implementations = ExtensionPointName.create<Any>("com.intellij.appStarter").extensionList
            .mapNotNull { runCatching { it.javaClass.getField("implementation").get(it) as? String }.getOrNull() }
        val ours = implementations.filter { it.startsWith("dev.dockside.") }
        assertEquals(listOf(DocksideAuditStarter::class.java.name), ours)
        Class.forName(ours.single(), false, DocksideAuditStarter::class.java.classLoader)
    }
}
