package dev.dockside.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import dev.dockside.debugger.DebugService
import dev.dockside.host.getInstance
import dev.dockside.logs.NativeLogService
import dev.dockside.project.AppRunner
import dev.dockside.project.MetroService
import java.lang.ref.WeakReference
import javax.swing.JComponent

/**
 * Two tool windows: the device on its own (docked on the right by default), and the tools that work
 * on what it shows (Styles, Components, Accessibility…) at the bottom, so both are visible together.
 */
object DeviceWindow {
    const val DEVICE_ID = "Dockside"

    // Each entry is removed when its window goes (see register/registerTabs): a key kept here would
    // keep a closed project, and everything it holds, alive.
    private val panels = java.util.concurrent.ConcurrentHashMap<Project, WeakReference<DevicePanel>>()

    internal fun register(project: Project, panel: DevicePanel) {
        panels[project] = WeakReference(panel)
    }

    internal fun unregister(project: Project, panel: DevicePanel) {
        if (panels[project]?.get() === panel) panels.remove(project)
    }

    /** Shows the device and turns on Inspect Element: the next click on the device picks an element. */
    fun pickElement(project: Project) {
        val window = ToolWindowManager.getInstance(project).getToolWindow(DEVICE_ID) ?: return
        window.activate { panels[project]?.get()?.startInspect() }
    }

    private val tabsByProject = java.util.concurrent.ConcurrentHashMap<Project, WeakReference<ToolTabs>>()

    internal fun registerTabs(project: Project, tabs: ToolTabs, parent: com.intellij.openapi.Disposable) {
        tabsByProject[project] = WeakReference(tabs)
        com.intellij.openapi.util.Disposer.register(parent) {
            if (tabsByProject[project]?.get() === tabs) tabsByProject.remove(project)
        }
    }

    /** How many projects are registered (for tests: none once their windows are gone). */
    internal val registered: Int get() = panels.size + tabsByProject.size

    /** Shows the Dockside window on the tab named [title]. */
    fun showTab(project: Project, title: String) {
        val window = ToolWindowManager.getInstance(project).getToolWindow(DEVICE_ID) ?: return
        window.activate {
            val tabs = tabsByProject[project]?.get() ?: return@activate
            tabs.select(title)
        }
    }

    /** Services that follow the app whichever window opens first. */
    internal fun startServices(project: Project) {
        // Announces the app's crashes.
        dev.dockside.crash.CrashService.getInstance(project)
        // The debugger attaches whenever the app connects.
        DebugService.getInstance(project)
        // Measures each launch's startup time when the app connects.
        dev.dockside.perf.StartupService.getInstance(project)
        // Puts network conditions and mocks back in place when the app reconnects.
        dev.dockside.network.NetworkLabService.getInstance(project)
        // Keeps the instant-replay buffer filling while a device is shown.
        dev.dockside.recording.RecordingService.getInstance(project)
        // Lets go of caches and the replay when the IDE runs low on memory.
        dev.dockside.host.DocksideCoreHost.getInstance(project).relieveOnLowMemory()
        // Refreshes the editors' audit highlights when an audit finishes.
        dev.dockside.ide.AuditHighlighting.follow(project)
    }

    internal fun addTab(toolWindow: ToolWindow, component: JComponent, title: String) {
        val content = ContentFactory.getInstance().createContent(component, title, false)
        content.isCloseable = false
        toolWindow.contentManager.addContent(content)
    }
}

/**
 * One window on the right: the device, and beside it the tools (Styles, Components, Accessibility,
 * Logs…) in IntelliJ tabs. A divider sets how much room each gets.
 */
class DocksideToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        DeviceWindow.startServices(project)
        val d = toolWindow.disposable
        val tabs = ToolTabs(project)
        // Four groups, each in a fixed order: what acts on the screen, the app's data, its output, shipping.
        tabs.addLazyGroup("Inspect",
            "Styles" to { StylePanel(project, d) },
            "Components" to { ComponentsPanel(project, d) },
            "Accessibility" to { AccessibilityPanel(project, d) },
            "Previews" to { PreviewsPanel(project, d) },
            "Design" to { DesignPanel(project, d) },
            "Animations" to { AnimationsPanel(project, d) },
        )
        tabs.addLazyGroup("Data",
            "Timeline" to { TimelinePanel(project, d) },
            "Logs" to { LogsPanel(project, d) },
            "Network" to { NetworkPanel(project, d) },
            "State" to { StatePanel(project, d) },
            "Storage" to { StoragePanel(project, d) },
            "Crashes" to { CrashesPanel(project, d) },
            "Performance" to { PerformancePanel(project, d) },
            "App" to { AppToolsPanel(project, d) },
        )
        tabs.addLazyGroup("Output",
            "Metro" to { ProcessConsoleTab(project, MetroService.getInstance(project).process, d,
                placeholder = "The bundler's output appears here once Dockside starts it (Run).",
                note = MetroService.getInstance(project).note) },
            "Build" to { ProcessConsoleTab(project, AppRunner.getInstance(project).buildProcess, d,
                placeholder = "Native build output appears here when Run needs to build the app.",
                note = AppRunner.getInstance(project).buildNote) },
            "Native Logs" to { ProcessConsoleTab(project, NativeLogService.getInstance(project).process, d,
                placeholder = "The app's native log appears here once Dockside launches the app (Run).",
                note = NativeLogService.getInstance(project).note) },
        )
        tabs.addLazyGroup("Ship",
            "Release" to { ReleasePanel(project, d) },
            "Bundle" to { BundlePanel(project, d) },
            "EAS" to { EasPanel(project, d) },
            "Health" to { HealthPanel(project, d) },
            "New Arch" to { ArchitecturePanel(project, d) },
            "Localization" to { LocalizationPanel(project, d) },
            "Push & Links" to { PushPanel(project, d) },
        )
        tabs.restore()

        DeviceWindow.registerTabs(project, tabs, d)
        // Frames are decoded at full rate only while this window shows the device (see StreamDemand).
        val key = project.locationHash
        dev.dockside.device.StreamDemand.setShown(key, toolWindow.isVisible)
        project.messageBus.connect(d).subscribe(com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC, object : com.intellij.openapi.wm.ex.ToolWindowManagerListener {
            override fun stateChanged(manager: com.intellij.openapi.wm.ToolWindowManager) {
                dev.dockside.device.StreamDemand.setShown(key, toolWindow.isVisible)
            }
        })
        com.intellij.openapi.util.Disposer.register(d) { dev.dockside.device.StreamDemand.forget(key) }
        val split = com.intellij.ui.OnePixelSplitter(false, "dockside.deviceToolsSplit", 0.42f).apply {
            // The tabs' toolbars ask for a wide minimum; ignoring it lets the divider give the device more room.
            setHonorComponentsMinimumSize(false)
            firstComponent = DevicePanel(project, d)
            secondComponent = tabs
        }
        DeviceWindow.addTab(toolWindow, split, "")

        // Everything on the right side panel.
        val properties = PropertiesComponent.getInstance(project)
        if (!properties.getBoolean("dockside.sideBySideDocked")) {
            properties.setValue("dockside.sideBySideDocked", true)
            ApplicationManager.getApplication().invokeLater({
                toolWindow.setAnchor(com.intellij.openapi.wm.ToolWindowAnchor.RIGHT, null)
                toolWindow.setSplitMode(false, null)
            }, project.disposed)
        }
    }
}
