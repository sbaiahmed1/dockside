package dev.tandem.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import dev.tandem.debugger.DebugService
import dev.tandem.logs.NativeLogService
import dev.tandem.project.AppRunner
import dev.tandem.project.MetroService
import java.lang.ref.WeakReference
import javax.swing.JComponent

/**
 * Two tool windows: the device on its own (docked on the right by default), and the tools that work
 * on what it shows (Styles, Components, Accessibility…) at the bottom, so both are visible together.
 */
object DeviceWindow {
    const val DEVICE_ID = "Tandem"

    private val panels = mutableMapOf<Project, WeakReference<DevicePanel>>()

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

    private val tabsByProject = mutableMapOf<Project, WeakReference<com.intellij.ui.tabs.JBTabs>>()

    internal fun registerTabs(project: Project, tabs: com.intellij.ui.tabs.JBTabs) {
        tabsByProject[project] = WeakReference(tabs)
    }

    /** Shows the Tandem window on the tab named [title]. */
    fun showTab(project: Project, title: String) {
        val window = ToolWindowManager.getInstance(project).getToolWindow(DEVICE_ID) ?: return
        window.activate {
            val tabs = tabsByProject[project]?.get() ?: return@activate
            tabs.tabs.firstOrNull { it.text == title }?.let { tabs.select(it, true) }
        }
    }

    /** Services that follow the app whichever window opens first. */
    internal fun startServices(project: Project) {
        // Announces the app's crashes.
        dev.tandem.crash.CrashService.getInstance(project)
        // The debugger attaches whenever the app connects.
        DebugService.getInstance(project)
        // Measures each launch's startup time when the app connects.
        dev.tandem.perf.StartupService.getInstance(project)
        // Puts network conditions and mocks back in place when the app reconnects.
        dev.tandem.network.NetworkLabService.getInstance(project)
        // Keeps the instant-replay buffer filling while a device is shown.
        dev.tandem.recording.RecordingService.getInstance(project)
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
class TandemToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        DeviceWindow.startServices(project)
        val d = toolWindow.disposable
        val tabs = com.intellij.ui.tabs.JBTabsFactory.createTabs(project, d)
        fun addTab(component: JComponent, title: String) {
            tabs.addTab(com.intellij.ui.tabs.TabInfo(component).setText(title))
        }
        addTab(StylePanel(project, d), "Styles")
        addTab(ComponentsPanel(project, d), "Components")
        addTab(AccessibilityPanel(project, d), "Accessibility")
        addTab(PreviewsPanel(project, d), "Previews")
        addTab(DesignPanel(project, d), "Design")
        addTab(AnimationsPanel(project, d), "Animations")
        addTab(LogsPanel(project, d), "Logs")
        addTab(CrashesPanel(project, d), "Crashes")
        addTab(NetworkPanel(project, d), "Network")
        addTab(PerformancePanel(project, d), "Performance")
        addTab(BundlePanel(project, d), "Bundle")
        addTab(StoragePanel(project, d), "Storage")
        addTab(StatePanel(project, d), "State")
        addTab(EasPanel(project, d), "EAS")
        addTab(PushPanel(project, d), "Push & Links")
        addTab(LocalizationPanel(project, d), "Localization")
        addTab(ArchitecturePanel(project, d), "New Arch")
        addTab(ReleasePanel(project, d), "Release")
        addTab(ProcessConsoleTab(project, NativeLogService.getInstance(project).process, d,
            placeholder = "The app's native log appears here once Tandem launches the app (Run)."), "Native Logs")
        addTab(ProcessConsoleTab(project, MetroService.getInstance(project).process, d,
            placeholder = "The bundler's output appears here once Tandem starts it (Run).",
            note = MetroService.getInstance(project).note), "Metro")
        addTab(ProcessConsoleTab(project, AppRunner.getInstance(project).buildProcess, d,
            placeholder = "Native build output appears here when Run needs to build the app.",
            note = AppRunner.getInstance(project).buildNote), "Build")

        DeviceWindow.registerTabs(project, tabs)
        val split = com.intellij.ui.OnePixelSplitter(false, "tandem.deviceToolsSplit", 0.42f).apply {
            // The tabs' toolbars ask for a wide minimum; ignoring it lets the divider give the device more room.
            setHonorComponentsMinimumSize(false)
            firstComponent = DevicePanel(project, d)
            secondComponent = tabs.component
        }
        DeviceWindow.addTab(toolWindow, split, "")

        // Everything on the right side panel.
        val properties = PropertiesComponent.getInstance(project)
        if (!properties.getBoolean("tandem.sideBySideDocked")) {
            properties.setValue("tandem.sideBySideDocked", true)
            ApplicationManager.getApplication().invokeLater({
                toolWindow.setAnchor(com.intellij.openapi.wm.ToolWindowAnchor.RIGHT, null)
                toolWindow.setSplitMode(false, null)
            }, project.disposed)
        }
    }
}
