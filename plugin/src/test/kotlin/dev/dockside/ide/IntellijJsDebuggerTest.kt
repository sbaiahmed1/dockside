package dev.dockside.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.dockside.debugger.DebugService

import dev.dockside.host.dockside
import dev.dockside.host.getInstance

class IntellijJsDebuggerTest : BasePlatformTestCase() {
    fun testTheDebuggerIsTheOptionalJavaScriptDebuggerIntegration() {
        val registered = ApplicationManager.getApplication().getService(JsDebuggerSupport::class.java) != null
        println("JavaScript Debugger integration loaded: $registered")
        assertTrue(project.dockside.debugger is IntellijJsDebugger)
        assertEquals(registered, project.dockside.debugger.isAvailable)
        assertEquals(registered, DebugService.getInstance(project).isAvailable)
    }
}
